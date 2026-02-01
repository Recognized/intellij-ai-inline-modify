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
            // Create new session with claude (using login shell to ensure PATH includes user dirs)
            LOG.info("Creating new tmux session: $sessionName")
            executeTmuxCommandAsync("new-session", "-d", "-s", sessionName, "bash", "-lc", "claude")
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
        // First, check if wsl.exe command exists at all
        val wslExistsCheck = executeCommandAsync("where", "wsl")
        if (wslExistsCheck.exitCode != 0 || wslExistsCheck.output.isBlank()) {
            LOG.warn("WSL command not found - WSL is not installed")
            return PrerequisiteResult.WslNotInstalled
        }
        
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
        
        // Check if tmux is installed in WSL (using login shell to ensure PATH is loaded)
        val tmuxCheck = executeCommandAsync("wsl", "--", "bash", "-lc", "which tmux")
        if (tmuxCheck.exitCode != 0 || tmuxCheck.output.isBlank()) {
            LOG.warn("tmux not installed in WSL")
            return PrerequisiteResult.TmuxNotInstalled
        }
        
        // Check if claude CLI is installed in WSL (using login shell to ensure user PATH is loaded)
        // Claude CLI is often installed via npm in user-specific dirs like ~/.local/bin or ~/.npm-global/bin
        val claudeCheck = executeCommandAsync("wsl", "--", "bash", "-lc", "which claude")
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
        // First, do a quick passive check of the terminal output
        val output = captureTerminalOutputAsync()
        
        // Check for stall patterns first (Y/n prompts, etc.)
        if (isClaudeStalled(output)) {
            LOG.info("Claude Code is stalled - needs user input")
            currentRequest?.indicatorId?.let {
                withContext(Dispatchers.EDT) {
                    indicatorManager.updateState(it, IndicatorState.STALLED)
                }
            }
            return true // Continue polling
        }
        
        // Use active probe to check if Claude is idle (at input prompt)
        if (probeClaudeIdleAsync()) {
            LOG.info("Claude Code completed task")
            onRequestCompletedAsync()
            return false // Stop polling
        }
        
        return true // Continue polling
    }
    
    /**
     * Actively probe if Claude is idle by sending '/' and checking for command menu.
     * This is more reliable than passive pattern matching.
     * 
     * When Claude is at the input prompt, sending '/' shows a command menu like:
     * ❯ /
     * ────────────────────────────────────────────────────────
     *   /add-dir                Add a new working directory
     *   /agents                 Manage agent configurations
     *   /clear                  Clear conversation history...
     *   ...
     */
    private suspend fun probeClaudeIdleAsync(): Boolean {
        val sessionName = settings.tmuxSessionName
        
        // Send '/' to trigger command menu
        executeTmuxCommandAsync("send-keys", "-t", sessionName, "/")
        
        // Wait for UI to update
        delay(150)
        
        // Capture the output
        val output = captureTerminalOutputAsync()
        
        // Check if command menu appeared
        val isIdle = isCommandMenuVisible(output)
        
        // Clean up: send Escape to close menu and clear the '/'
        executeTmuxCommandAsync("send-keys", "-t", sessionName, "Escape")
        
        // Small delay to let the UI settle
        delay(50)
        
        return isIdle
    }
    
    /**
     * Check if the Claude command menu is visible in the output.
     * The menu shows commands like /add-dir, /agents, /clear, /config, etc.
     */
    private fun isCommandMenuVisible(output: String): Boolean {
        // Look for known Claude commands in the output
        val commandPatterns = listOf(
            """/add-dir""",
            """/agents""",
            """/clear""",
            """/compact""",
            """/config""",
            """/help""",
            """/init""",
            """/login""",
            """/logout""",
            """/mcp""",
            """/memory""",
            """/model""",
            """/permissions""",
            """/pr-comments""",
            """/review""",
            """/status""",
            """/terminal-setup""",
            """/vim"""
        )
        
        val lastLines = output.lines().takeLast(25).joinToString("\n")
        // If at least 3 commands are visible, we're likely looking at the menu
        val matchCount = commandPatterns.count { pattern ->
            lastLines.contains(pattern)
        }
        return matchCount >= 3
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

    private fun isClaudeStalled(output: String): Boolean {
        // Claude is stalled when it's asking questions DURING processing.
        // This happens when Claude needs user confirmation for actions like:
        // - File modifications (Y/n)
        // - Permission requests
        // - Numbered choice selections
        
        // Look for patterns indicating Claude needs user input during processing
        val stallPatterns = listOf(
            """(?i)\(Y/n\)""",           // Y/n prompts
            """(?i)\(y/N\)""",           // y/N prompts  
            """(?i)yes/no""",            // yes/no prompts
            """(?i)continue\?""",        // continue? prompts
            """(?i)proceed\?""",         // proceed? prompts
            """\[\d+\]\s""",             // numbered options like [1], [2] (with trailing space to avoid false positives)
            """(?i)allow\s+this""",      // allow this action prompts
            """(?i)approve""",           // approve prompts
            """(?i)do you want to"""     // "do you want to..." questions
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

