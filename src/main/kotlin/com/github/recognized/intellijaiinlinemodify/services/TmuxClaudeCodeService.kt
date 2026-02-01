package com.github.recognized.intellijaiinlinemodify.services

import com.github.recognized.intellijaiinlinemodify.MyBundle
import com.github.recognized.intellijaiinlinemodify.settings.PluginSettings
import com.github.recognized.intellijaiinlinemodify.ui.IndicatorState
import com.github.recognized.intellijaiinlinemodify.ui.ProcessingIndicatorManager
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * Result of prerequisite verification.
 */
sealed class PrerequisiteResult {
    object Ready : PrerequisiteResult()
    object WslNotInstalled : PrerequisiteResult()
    object WslNoDistribution : PrerequisiteResult()
    object TmuxNotInstalled : PrerequisiteResult()
    object ClaudeNotInstalled : PrerequisiteResult()
    data class UnknownError(val message: String) : PrerequisiteResult()
    
    fun getErrorMessage(): String? = when (this) {
        is Ready -> null
        is WslNotInstalled -> MyBundle.message("prerequisite.wsl.notInstalled")
        is WslNoDistribution -> MyBundle.message("prerequisite.wsl.noDistro")
        is TmuxNotInstalled -> if (SystemInfo.isWindows) {
            MyBundle.message("prerequisite.tmux.notInstalled")
        } else {
            MyBundle.message("prerequisite.tmux.notInstalledUnix")
        }
        is ClaudeNotInstalled -> MyBundle.message("prerequisite.claude.notInstalled")
        is UnknownError -> message
    }
}

private val LOG = logger<TmuxClaudeCodeService>()

/**
 * Service for managing communication with Claude Code via tmux.
 * Handles session management, request queuing, and completion/stall detection.
 * 
 * Uses Kotlin coroutines for all async operations to avoid blocking threads.
 */
@Service(Service.Level.PROJECT)
class TmuxClaudeCodeService(private val project: Project) : Disposable {

    // Coroutine scope tied to this service's lifecycle
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    
    // Channel for queueing requests (acts as an async queue)
    private val requestChannel = Channel<ClaudeCodeRequest>(Channel.UNLIMITED)
    
    // Mutex for protecting shared state
    private val stateMutex = Mutex()
    
    // Current processing state
    private val isProcessing = MutableStateFlow(false)
    private var currentRequest: ClaudeCodeRequest? = null
    private var pollingJob: Job? = null
    
    // Prerequisite verification state
    private var prerequisitesVerified = false
    private var lastPrerequisiteResult: PrerequisiteResult = PrerequisiteResult.Ready

    private val settings: PluginSettings
        get() = PluginSettings.getInstance()

    private val indicatorManager: ProcessingIndicatorManager
        get() = project.service()

    init {
        // Start the request processor coroutine
        serviceScope.launch {
            processRequestsFromChannel()
        }
    }

    /**
     * Queue a new request to be sent to Claude Code (async, non-blocking).
     */
    suspend fun queueRequestAsync(request: ClaudeCodeRequest) {
        requestChannel.send(request)
        LOG.info("Request queued: ${request.prompt.take(50)}...")
    }

    /**
     * Queue a new request to be sent to Claude Code (fire-and-forget from non-coroutine context).
     */
    fun queueRequest(request: ClaudeCodeRequest) {
        serviceScope.launch {
            queueRequestAsync(request)
        }
    }

    /**
     * Cancel the current request (sends Ctrl+C to tmux).
     */
    fun cancelCurrent() {
        serviceScope.launch {
            cancelCurrentAsync()
        }
    }

    private suspend fun cancelCurrentAsync() {
        stateMutex.withLock {
            currentRequest?.let { request ->
                sendCtrlCAsync()
                request.indicatorId?.let { 
                    withContext(Dispatchers.EDT) {
                        indicatorManager.removeIndicator(it) 
                    }
                }
                currentRequest = null
                isProcessing.value = false
                stopPolling()
            }
        }
    }

    /**
     * Cancel a queued request.
     */
    fun cancelQueued(request: ClaudeCodeRequest) {
        serviceScope.launch {
            request.indicatorId?.let { 
                withContext(Dispatchers.EDT) {
                    indicatorManager.removeIndicator(it) 
                }
            }
        }
    }

    /**
     * Cancel all requests.
     */
    fun cancelAll() {
        serviceScope.launch {
            cancelCurrentAsync()
            // Drain and cancel all queued requests
            while (true) {
                val request = requestChannel.tryReceive().getOrNull() ?: break
                request.indicatorId?.let { 
                    withContext(Dispatchers.EDT) {
                        indicatorManager.removeIndicator(it) 
                    }
                }
            }
        }
    }

    /**
     * Continuously process requests from the channel.
     */
    private suspend fun processRequestsFromChannel() {
        for (request in requestChannel) {
            processRequest(request)
        }
    }

    private suspend fun processRequest(request: ClaudeCodeRequest) {
        stateMutex.withLock {
            currentRequest = request
            isProcessing.value = true
        }
        
        request.indicatorId?.let { 
            withContext(Dispatchers.EDT) {
                indicatorManager.updateState(it, IndicatorState.PROCESSING) 
            }
        }
        
        val sent = sendToClaudeCodeAsync(request)
        if (!sent) {
            // Prerequisites failed - clean up and abort
            LOG.warn("Failed to send request - prerequisites not met")
            request.indicatorId?.let { 
                withContext(Dispatchers.EDT) {
                    indicatorManager.removeIndicator(it)
                }
            }
            stateMutex.withLock {
                currentRequest = null
                isProcessing.value = false
            }
            return
        }
        
        startPolling()
        
        // Wait for completion (polling job will complete this)
        pollingJob?.join()
    }

    /**
     * Send a request to Claude Code. Returns true if successful, false if prerequisites failed.
     */
    private suspend fun sendToClaudeCodeAsync(request: ClaudeCodeRequest): Boolean {
        if (!ensureSessionExistsAsync()) {
            return false
        }
        
        val prompt = formatPrompt(request)
        val escapedPrompt = escapeForTmux(prompt)
        
        executeTmuxCommandAsync("send-keys", "-t", settings.tmuxSessionName, escapedPrompt, "Enter")
        LOG.info("Sent prompt to Claude Code: ${request.prompt.take(50)}...")
        return true
    }

    private fun formatPrompt(request: ClaudeCodeRequest): String {
        return """
            |In file: ${request.filePath}
            |
            |${request.prompt}
        """.trimMargin()
    }

    private fun escapeForTmux(text: String): String {
        // Escape special characters for tmux send-keys
        return text
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("$", "\\$")
            .replace("`", "\\`")
    }

    private suspend fun ensureSessionExistsAsync(): Boolean {
        // Verify prerequisites first (cached after first successful check)
        if (!prerequisitesVerified) {
            val result = verifyPrerequisitesAsync()
            if (result !is PrerequisiteResult.Ready) {
                lastPrerequisiteResult = result
                showPrerequisiteError(result)
                return false
            }
            prerequisitesVerified = true
            lastPrerequisiteResult = result
        }
        
        val sessionName = settings.tmuxSessionName
        
        // Check if session exists
        val checkResult = executeTmuxCommandAsync("has-session", "-t", sessionName)
        if (checkResult != 0) {
            // Create new session with claude
            LOG.info("Creating new tmux session: $sessionName")
            executeTmuxCommandAsync("new-session", "-d", "-s", sessionName, "claude")
            // Wait a bit for Claude to initialize (non-blocking delay)
            delay(2000)
        }
        return true
    }
    
    /**
     * Verify all prerequisites are met for running Claude Code.
     * On Windows: checks WSL, tmux in WSL, claude in WSL
     * On Unix: checks tmux, claude
     */
    suspend fun verifyPrerequisitesAsync(): PrerequisiteResult = withContext(Dispatchers.IO) {
        try {
            if (SystemInfo.isWindows) {
                verifyWindowsPrerequisites()
            } else {
                verifyUnixPrerequisites()
            }
        } catch (e: Exception) {
            LOG.error("Error verifying prerequisites", e)
            PrerequisiteResult.UnknownError(e.message ?: "Unknown error during verification")
        }
    }
    
    private suspend fun verifyWindowsPrerequisites(): PrerequisiteResult {
        // Check if WSL is installed and has a default distribution
        val wslCheck = executeCommandAsync("wsl", "--status")
        if (wslCheck.exitCode != 0) {
            // Try alternative check - just see if wsl command exists and responds
            val wslListCheck = executeCommandAsync("wsl", "--list", "--quiet")
            if (wslListCheck.exitCode != 0) {
                LOG.warn("WSL not installed or not properly configured")
                return PrerequisiteResult.WslNotInstalled
            }
            // Check if there's at least one distribution
            if (wslListCheck.output.isBlank()) {
                LOG.warn("No WSL distribution found")
                return PrerequisiteResult.WslNoDistribution
            }
        }
        
        // Check if tmux is installed in WSL
        val tmuxCheck = executeCommandAsync("wsl", "which", "tmux")
        if (tmuxCheck.exitCode != 0 || tmuxCheck.output.isBlank()) {
            LOG.warn("tmux not installed in WSL")
            return PrerequisiteResult.TmuxNotInstalled
        }
        
        // Check if claude CLI is installed in WSL
        val claudeCheck = executeCommandAsync("wsl", "which", "claude")
        if (claudeCheck.exitCode != 0 || claudeCheck.output.isBlank()) {
            LOG.warn("Claude CLI not installed in WSL")
            return PrerequisiteResult.ClaudeNotInstalled
        }
        
        LOG.info("All Windows/WSL prerequisites verified successfully")
        return PrerequisiteResult.Ready
    }
    
    private suspend fun verifyUnixPrerequisites(): PrerequisiteResult {
        // Check if tmux is installed
        val tmuxCheck = executeCommandAsync("which", "tmux")
        if (tmuxCheck.exitCode != 0 || tmuxCheck.output.isBlank()) {
            LOG.warn("tmux not installed")
            return PrerequisiteResult.TmuxNotInstalled
        }
        
        // Check if claude CLI is installed
        val claudeCheck = executeCommandAsync("which", "claude")
        if (claudeCheck.exitCode != 0 || claudeCheck.output.isBlank()) {
            LOG.warn("Claude CLI not installed")
            return PrerequisiteResult.ClaudeNotInstalled
        }
        
        LOG.info("All Unix prerequisites verified successfully")
        return PrerequisiteResult.Ready
    }
    
    private data class CommandResult(val exitCode: Int, val output: String)
    
    private suspend fun executeCommandAsync(vararg args: String): CommandResult = withContext(Dispatchers.IO) {
        try {
            val process = ProcessBuilder(args.toList())
                .redirectErrorStream(true)
                .start()
            
            val output = StringBuilder()
            BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                reader.lines().forEach { line -> output.appendLine(line) }
            }
            
            // Wait with timeout
            withTimeoutOrNull(10000) {
                while (process.isAlive) {
                    delay(50)
                }
            }
            
            val exitCode = if (process.isAlive) {
                process.destroyForcibly()
                -1
            } else {
                process.exitValue()
            }
            
            CommandResult(exitCode, output.toString().trim())
        } catch (e: Exception) {
            LOG.debug("Command execution failed: ${args.joinToString(" ")}", e)
            CommandResult(-1, "")
        }
    }
    
    private fun showPrerequisiteError(result: PrerequisiteResult) {
        val message = result.getErrorMessage() ?: return
        
        NotificationGroupManager.getInstance()
            .getNotificationGroup("Claude Code Notifications")
            .createNotification(
                MyBundle.message("notification.title"),
                message,
                NotificationType.ERROR
            )
            .notify(project)
    }
    
    /**
     * Force re-verification of prerequisites (e.g., after user installs missing components).
     */
    fun resetPrerequisiteCheck() {
        prerequisitesVerified = false
    }

    private fun startPolling() {
        val pollingInterval = settings.pollingIntervalMs
        pollingJob = serviceScope.launch {
            while (isActive) {
                delay(pollingInterval)
                val shouldContinue = checkClaudeStatusAsync()
                if (!shouldContinue) break
            }
        }
    }

    private fun stopPolling() {
        pollingJob?.cancel()
        pollingJob = null
    }

    /**
     * Check Claude status and return whether to continue polling.
     */
    private suspend fun checkClaudeStatusAsync(): Boolean {
        val output = captureTerminalOutputAsync()
        
        return when {
            isClaudeIdle(output) -> {
                LOG.info("Claude Code completed task")
                onRequestCompletedAsync()
                false // Stop polling
            }
            isClaudeStalled(output) -> {
                LOG.info("Claude Code is stalled - needs user input")
                currentRequest?.indicatorId?.let {
                    withContext(Dispatchers.EDT) {
                        indicatorManager.updateState(it, IndicatorState.STALLED)
                    }
                }
                true // Continue polling
            }
            else -> true // Continue polling
        }
    }

    private suspend fun captureTerminalOutputAsync(): String = withContext(Dispatchers.IO) {
        val result = StringBuilder()
        val process = createTmuxProcess("capture-pane", "-t", settings.tmuxSessionName, "-p")
        
        process?.let {
            BufferedReader(InputStreamReader(it.inputStream)).use { reader ->
                reader.lines().forEach { line -> result.appendLine(line) }
            }
            // Use withTimeout for non-blocking wait
            withTimeoutOrNull(5000) {
                while (it.isAlive) {
                    delay(50)
                }
            }
            if (it.isAlive) {
                it.destroyForcibly()
            }
        }
        
        result.toString()
    }

    private fun isClaudeIdle(output: String): Boolean {
        // Look for the idle prompt pattern (configurable)
        // Default: Claude shows ">" at the start of line when ready
        val pattern = settings.idleDetectionPattern.toRegex(RegexOption.MULTILINE)
        val lastLines = output.lines().takeLast(10).joinToString("\n")
        return pattern.containsMatchIn(lastLines)
    }

    private fun isClaudeStalled(output: String): Boolean {
        // Look for patterns indicating Claude needs user input
        val stallPatterns = listOf(
            """(?i)\(Y/n\)""",           // Y/n prompts
            """(?i)\(y/N\)""",           // y/N prompts  
            """(?i)yes/no""",            // yes/no prompts
            """(?i)continue\?""",        // continue? prompts
            """(?i)proceed\?""",         // proceed? prompts
            """\[\d+\]""",               // numbered options like [1], [2]
            """(?i)permission""",        // permission related
            """(?i)allow""",             // allow prompts
            """(?i)approve"""            // approve prompts
        )
        
        val lastLines = output.lines().takeLast(15).joinToString("\n")
        return stallPatterns.any { pattern ->
            pattern.toRegex().containsMatchIn(lastLines)
        }
    }

    private suspend fun onRequestCompletedAsync() {
        stopPolling()
        
        currentRequest?.let { request ->
            request.indicatorId?.let { 
                withContext(Dispatchers.EDT) {
                    indicatorManager.removeIndicator(it)
                }
            }
        }
        
        stateMutex.withLock {
            currentRequest = null
            isProcessing.value = false
        }
    }

    private suspend fun sendCtrlCAsync() {
        executeTmuxCommandAsync("send-keys", "-t", settings.tmuxSessionName, "C-c")
    }

    private suspend fun executeTmuxCommandAsync(vararg args: String): Int = withContext(Dispatchers.IO) {
        val process = createTmuxProcess(*args)
        if (process == null) {
            -1
        } else {
            // Non-blocking wait for process completion
            withTimeoutOrNull(30000) {
                while (process.isAlive) {
                    delay(50)
                }
            }
            if (process.isAlive) {
                process.destroyForcibly()
                -1
            } else {
                process.exitValue()
            }
        }
    }

    private fun createTmuxProcess(vararg args: String): Process? {
        return try {
            val command = buildTmuxCommand(*args)
            LOG.debug("Executing: ${command.joinToString(" ")}")
            ProcessBuilder(command)
                .redirectErrorStream(true)
                .start()
        } catch (e: Exception) {
            LOG.error("Failed to execute tmux command", e)
            null
        }
    }

    private fun buildTmuxCommand(vararg args: String): List<String> {
        return if (SystemInfo.isWindows) {
            // On Windows, use WSL
            listOf("wsl", "tmux") + args
        } else {
            // On macOS/Linux, use native tmux
            listOf("tmux") + args
        }
    }

    override fun dispose() {
        // Cancel all coroutines and close the channel
        requestChannel.close()
        serviceScope.cancel()
    }
}

/**
 * Represents a request to be sent to Claude Code.
 */
data class ClaudeCodeRequest(
    val prompt: String,
    val filePath: String,
    val startOffset: Int,
    val endOffset: Int,
    val editor: Editor,
    var indicatorId: Long? = null
)

