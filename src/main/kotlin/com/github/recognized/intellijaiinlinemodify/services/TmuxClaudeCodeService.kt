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
import java.nio.file.Files
import java.nio.file.StandardCopyOption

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
    private var signalWatchJob: Job? = null
    
    // Signal file monitoring - timestamp when request was sent
    private var requestSentTimestamp: Long = 0
    
    // Prerequisite verification state
    private var prerequisitesVerified = false
    private var lastPrerequisiteResult: PrerequisiteResult = PrerequisiteResult.Ready
    
    // Hooks setup state
    private var hooksSetUp = false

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
        
        startWatchingSignals()
        
        // Wait for completion (signal watch job will complete this)
        signalWatchJob?.join()
    }

    /**
     * Send a request to Claude Code. Returns true if successful, false if prerequisites failed.
     */
    private suspend fun sendToClaudeCodeAsync(request: ClaudeCodeRequest): Boolean {
        if (!ensureSessionExistsAsync()) {
            return false
        }
        
        // Record timestamp before sending - we'll use this to detect new stop signals
        requestSentTimestamp = System.currentTimeMillis()
        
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
        
        // Set up hooks in project directory (cached after first successful setup)
        if (!hooksSetUp) {
            setupHooksInProject()
            hooksSetUp = true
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
     * Set up Claude Code hooks in the project directory.
     * Creates .claude/settings.json and .claude/hooks/ with notification scripts.
     */
    private suspend fun setupHooksInProject() = withContext(Dispatchers.IO) {
        val basePath = project.basePath ?: return@withContext
        val claudeDir = File(basePath, ".claude")
        val hooksDir = File(claudeDir, "hooks")
        val signalsDir = File(claudeDir, "signals")
        
        // Create directories
        claudeDir.mkdirs()
        hooksDir.mkdirs()
        signalsDir.mkdirs()
        
        // Copy hook scripts from resources
        copyResourceToFile("/hooks/notify-start.sh", File(hooksDir, "notify-start.sh"))
        copyResourceToFile("/hooks/notify-stop.sh", File(hooksDir, "notify-stop.sh"))
        
        // Make scripts executable (on Unix) - on Windows/WSL this is handled differently
        if (!SystemInfo.isWindows) {
            File(hooksDir, "notify-start.sh").setExecutable(true)
            File(hooksDir, "notify-stop.sh").setExecutable(true)
        }
        
        // Create settings.json with hooks configuration (merge with existing if present)
        val settingsFile = File(claudeDir, "settings.local.json")
        copyResourceToFile("/hooks/claude-settings.json", settingsFile)
        
        LOG.info("Set up Claude Code hooks in: $claudeDir")
    }
    
    /**
     * Copy a resource file to a target file.
     */
    private fun copyResourceToFile(resourcePath: String, targetFile: File) {
        try {
            javaClass.getResourceAsStream(resourcePath)?.use { input ->
                Files.copy(input, targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } ?: LOG.warn("Resource not found: $resourcePath")
        } catch (e: Exception) {
            LOG.error("Failed to copy resource $resourcePath to ${targetFile.absolutePath}", e)
        }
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

    /**
     * Start watching for the stop signal file.
     * The hook writes to .claude/signals/stop when Claude finishes responding.
     */
    private fun startWatchingSignals() {
        val pollingInterval = settings.pollingIntervalMs
        
        signalWatchJob = serviceScope.launch {
            // Initial delay to give Claude time to acknowledge input and start processing
            delay(2000)
            
            while (isActive) {
                delay(pollingInterval)
                if (checkStopSignal()) {
                    LOG.info("Claude Code completed task (detected via hook signal)")
                    onRequestCompletedAsync()
                    break
                }
            }
        }
    }

    private fun stopWatchingSignals() {
        signalWatchJob?.cancel()
        signalWatchJob = null
    }

    /**
     * Check if the stop signal file has been updated since we sent the request.
     * Returns true if Claude has finished responding.
     */
    private suspend fun checkStopSignal(): Boolean = withContext(Dispatchers.IO) {
        val basePath = project.basePath ?: return@withContext false
        val signalFile = File(basePath, ".claude/signals/stop")
        
        if (!signalFile.exists()) {
            return@withContext false
        }
        
        try {
            // Read the timestamp from the signal file
            val signalTimestamp = signalFile.readText().trim()
            
            // The hook writes nanosecond timestamp, but we can compare with file modification time
            val fileModified = signalFile.lastModified()
            
            // If file was modified after we sent the request, Claude has finished
            if (fileModified > requestSentTimestamp) {
                LOG.debug("Stop signal detected: file modified at $fileModified, request sent at $requestSentTimestamp")
                return@withContext true
            }
        } catch (e: Exception) {
            LOG.debug("Error reading stop signal file", e)
        }
        
        false
    }

    private suspend fun onRequestCompletedAsync() {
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

        stopWatchingSignals()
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

