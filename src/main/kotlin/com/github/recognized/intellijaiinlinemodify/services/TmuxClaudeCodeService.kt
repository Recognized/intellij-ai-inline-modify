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
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.BufferedReader
import java.io.File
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
    private var lastSeenSpinnerTime: Long? = null
    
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
        
        // Send prompt as literal text using -l flag (preserves newlines)
        executeTmuxCommandAsync("send-keys", "-l", "-t", settings.tmuxSessionName, escapedPrompt)
        
        // Small delay to ensure text is received
        delay(100)
        
        // Send Enter separately to submit the prompt
        executeTmuxCommandAsync("send-keys", "-t", settings.tmuxSessionName, "Enter")
        
        LOG.info("Sent prompt to Claude Code: ${request.prompt.take(50)}...")
        
        // Wait for Claude to acknowledge the input and start processing
        delay(500)
        
        return true
    }

    private fun formatPrompt(request: ClaudeCodeRequest): String {
        val lineRange = if (request.startLine == request.endLine) {
            "line ${request.startLine}"
        } else {
            "lines ${request.startLine}-${request.endLine}"
        }
        return """
            |In file: ${request.filePath}
            |Selected: $lineRange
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
            // Get project directory and convert to appropriate path
            val projectPath = getProjectPathForTmux()
            
            // Create new session with claude in the project directory
            LOG.info("Creating new tmux session: $sessionName in directory: $projectPath")
            executeTmuxCommandAsync("new-session", "-d", "-s", sessionName, "-c", projectPath, "bash", "-lc", "claude")
            
            // Wait a bit for Claude to initialize (non-blocking delay)
            delay(3000)
            
            // Send Enter presses to auto-trust the project folder
            LOG.info("Sending Enter presses to auto-trust project folder")
            repeat(5) {
                executeTmuxCommandAsync("send-keys", "-t", sessionName, "Enter")
                delay(500)
            }
            
            // Wait a bit more for Claude to settle after trust prompts
            delay(1000)
        }
        return true
    }
    
    /**
     * Get the project path in a format suitable for tmux.
     * On Windows, converts Windows path to WSL path (e.g., E:\foo -> /mnt/e/foo)
     */
    private fun getProjectPathForTmux(): String {
        val basePath = project.basePath ?: return "~"
        
        return if (SystemInfo.isWindows) {
            // Convert Windows path to WSL path
            // E:\IdeaProjects\project -> /mnt/e/IdeaProjects/project
            val windowsPath = basePath.replace("\\", "/")
            if (windowsPath.length >= 2 && windowsPath[1] == ':') {
                val driveLetter = windowsPath[0].lowercaseChar()
                "/mnt/$driveLetter${windowsPath.substring(2)}"
            } else {
                windowsPath
            }
        } else {
            basePath
        }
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

    private fun startPolling() {
        val pollingInterval = settings.pollingIntervalMs
        // Initialize lastSeenSpinnerTime to now to prevent premature idle detection
        lastSeenSpinnerTime = System.currentTimeMillis()
        
        pollingJob = serviceScope.launch {
            // Initial delay to give Claude time to acknowledge input and start processing
            // This prevents premature probing before Claude has even started
            delay(2000)
            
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
        lastSeenSpinnerTime = null
    }

    /**
     * Check Claude status and return whether to continue polling.
     */
    private suspend fun checkClaudeStatusAsync(): Boolean {
        if (probeClaudeIdleAsync()) {
            LOG.info("Claude Code completed task")
            onRequestCompletedAsync()
            return false // Stop polling
        }
        
        return true // Continue polling
    }

    private suspend fun probeClaudeIdleAsync(): Boolean {
        // First, do a passive check to see if Claude is clearly still processing
        // Look for indicators that Claude is actively working
        val preOutput = captureTerminalOutputAsync()
        if (isClaudeClearlyProcessing(preOutput)) {
            lastSeenSpinnerTime = System.currentTimeMillis()
            LOG.debug("Claude is clearly still processing, skipping active probe")
            return false
        }
        return System.currentTimeMillis() - (lastSeenSpinnerTime ?: 0) > 2000
    }
    
    /**
     * Check if Claude is clearly still processing (has progress indicators, spinner, etc.)
     * This is a passive check that doesn't send any input.
     * 
     * Layout when processing:
     * <spinner> status message          (spinner at start of line, ABOVE the dashes)
     * ──────────────────────────────── (dash separator line)
     * ... content
     * ──────────────────────────────── (dash separator line)
     * ... something
     * input prompt
     */
    private fun isClaudeClearlyProcessing(output: String): Boolean {
        val lines = output.lines()
        val lastLines = lines.takeLast(15) // Look at last 20 lines to find the status area
        
        // Find lines with dash separators (─)
        val dashLinePattern = """^─{5,}$""".toRegex() // Line of dashes (at least 5)
        
        // Find the index of the first dash line
        val firstDashIndex = lastLines.indexOfFirst { dashLinePattern.matches(it.trim()) }
        
        // Lines to check for spinner: lines ABOVE the first dash line
        val linesToCheck = if (firstDashIndex > 0) {
            // Get the few lines just above the first dash separator
            lastLines.subList(maxOf(0, firstDashIndex - 3), firstDashIndex)
        } else {
            // Fallback: check last few non-empty lines if no dash line found
            lastLines.filter { it.isNotBlank() }.takeLast(5)
        }
        
        // Spinner pattern - must be at the start of the line (after optional whitespace)
        val spinnerStartPattern = """^\s*[⠁⠂⠃⠄⠅⠆⠇⠈⠉⠊⠋⠌⠍⠎⠏⠐⠑⠒⠓⠔⠕⠖⠗⠘⠙⠚⠛⠜⠝⠞⠟⠠⠡⠢⠣⠤⠥⠦⠧⠨⠩⠪⠫⠬⠭⠮⠯⠰⠱⠲⠳⠴⠵⠶⠷⠸⠹⠺⠻⠼⠽⠾⠿⡀⡁⡂⡃⡄⡅⡆⡇⡈⡉⡊⡋⡌⡍⡎⡏⡐⡑⡒⡓⡔⡕⡖⡗⡘⡙⡚⡛⡜⡝⡞⡟⡠⡡⡢⡣⡤⡥⡦⡧⡨⡩⡪⡫⡬⡭⡮⡯⡰⡱⡲⡳⡴⡵⡶⡷⡸⡹⡺⡻⡼⡽⡾⡿⢀⢁⢂⢃⢄⢅⢆⢇⢈⢉⢊⢋⢌⢍⢎⢏⢐⢑⢒⢓⢔⢕⢖⢗⢘⢙⢚⢛⢜⢝⢞⢟⢠⢡⢢⢣⢤⢥⢦⢧⢨⢩⢪⢫⢬⢭⢮⢯⢰⢱⢲⢳⢴⢵⢶⢷⢸⢹⢺⢻⢼⢽⢾⢿⣀⣁⣂⣃⣄⣅⣆⣇⣈⣉⣊⣋⣌⣍⣎⣏⣐⣑⣒⣓⣔⣕⣖⣗⣘⣙⣚⣛⣜⣝⣞⣟⣠⣡⣢⣣⣤⣥⣦⣧⣨⣩⣪⣫⣬⣭⣮⣯⣰⣱⣲⣳⣴⣵⣶⣷⣸⣹⣺⣻⣼⣽⣾⣿✶✷✸✹✺✻✼✽✾✿❀❁❂❃❇❈❉❊❋✦✧✩✪✫✬✭✮✯✰▁▂▃▄▅▆▇█▏▎▍▌▋▊▉◐◑◒◓◴◵◶◷○●◌◍◎⊶⊷▫▪□■▮▯⦾⦿⧇⧆←↖↑↗→↘↓↙↺↻]""".toRegex()
        
        return linesToCheck.any { line -> spinnerStartPattern.containsMatchIn(line) }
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

    private suspend fun onRequestCompletedAsync() {
        stopPolling()
        
        val request = currentRequest
        if (request == null) {
            LOG.warn("onRequestCompletedAsync called but currentRequest is null!")
        } else {
            val indicatorId = request.indicatorId
            if (indicatorId == null) {
                LOG.warn("onRequestCompletedAsync: request has no indicatorId!")
            } else {
                LOG.info("onRequestCompletedAsync: removing indicator #$indicatorId")
                withContext(Dispatchers.EDT) {
                    indicatorManager.removeIndicator(indicatorId)
                }
            }
            
            // Refresh the file from disk to load Claude's changes
            refreshFileFromDisk(request.filePath)
        }
        
        stateMutex.withLock {
            currentRequest = null
            isProcessing.value = false
        }
    }
    
    /**
     * Refresh a file from disk to load external changes (made by Claude).
     */
    private suspend fun refreshFileFromDisk(filePath: String) {
        withContext(Dispatchers.IO) {
            try {
                val file = File(filePath)
                if (file.exists()) {
                    val virtualFile = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(file)
                    virtualFile?.let { vf ->
                        // Force refresh from disk, not from cache
                        VfsUtil.markDirtyAndRefresh(false, false, false, vf)
                        LOG.info("Refreshed file from disk: $filePath")
                    }
                }
            } catch (e: Exception) {
                LOG.warn("Failed to refresh file from disk: $filePath", e)
            }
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
    val startLine: Int,  // 1-based line number
    val endLine: Int,    // 1-based line number
    val editor: Editor,
    var indicatorId: Long? = null
)

