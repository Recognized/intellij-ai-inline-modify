package com.github.recognized.intellijaiinlinemodify.services

import com.github.recognized.intellijaiinlinemodify.settings.PluginSettings
import com.github.recognized.intellijaiinlinemodify.ui.IndicatorState
import com.github.recognized.intellijaiinlinemodify.ui.ProcessingIndicatorManager
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private val LOG = logger<TmuxClaudeCodeService>()

/**
 * Service for managing communication with Claude Code via tmux.
 * Handles session management, request queuing, and completion/stall detection.
 */
@Service(Service.Level.PROJECT)
class TmuxClaudeCodeService(private val project: Project) : Disposable {

    private val requestQueue = ConcurrentLinkedQueue<ClaudeCodeRequest>()
    private val isProcessing = AtomicBoolean(false)
    private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    private var pollingTask: ScheduledFuture<*>? = null
    private var currentRequest: ClaudeCodeRequest? = null

    private val settings: PluginSettings
        get() = PluginSettings.getInstance()

    private val indicatorManager: ProcessingIndicatorManager
        get() = project.service()

    /**
     * Queue a new request to be sent to Claude Code.
     */
    fun queueRequest(request: ClaudeCodeRequest) {
        requestQueue.add(request)
        LOG.info("Request queued: ${request.prompt.take(50)}...")
        processNextRequest()
    }

    /**
     * Cancel the current request (sends Ctrl+C to tmux).
     */
    fun cancelCurrent() {
        currentRequest?.let { request ->
            sendCtrlC()
            request.indicatorId?.let { indicatorManager.removeIndicator(it) }
            currentRequest = null
            isProcessing.set(false)
            stopPolling()
            processNextRequest()
        }
    }

    /**
     * Cancel a queued request.
     */
    fun cancelQueued(request: ClaudeCodeRequest) {
        requestQueue.remove(request)
        request.indicatorId?.let { indicatorManager.removeIndicator(it) }
    }

    /**
     * Cancel all requests.
     */
    fun cancelAll() {
        cancelCurrent()
        requestQueue.forEach { request ->
            request.indicatorId?.let { indicatorManager.removeIndicator(it) }
        }
        requestQueue.clear()
    }

    private fun processNextRequest() {
        if (isProcessing.compareAndSet(false, true)) {
            val request = requestQueue.poll()
            if (request != null) {
                currentRequest = request
                request.indicatorId?.let { 
                    indicatorManager.updateState(it, IndicatorState.PROCESSING) 
                }
                sendToClaudeCode(request)
                startPolling()
            } else {
                isProcessing.set(false)
            }
        }
    }

    private fun sendToClaudeCode(request: ClaudeCodeRequest) {
        ensureSessionExists()
        
        val prompt = formatPrompt(request)
        val escapedPrompt = escapeForTmux(prompt)
        
        executeTmuxCommand("send-keys", "-t", settings.tmuxSessionName, escapedPrompt, "Enter")
        LOG.info("Sent prompt to Claude Code: ${request.prompt.take(50)}...")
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

    private fun ensureSessionExists() {
        val sessionName = settings.tmuxSessionName
        
        // Check if session exists
        val checkResult = executeTmuxCommand("has-session", "-t", sessionName)
        if (checkResult != 0) {
            // Create new session with claude
            LOG.info("Creating new tmux session: $sessionName")
            executeTmuxCommand("new-session", "-d", "-s", sessionName, "claude")
            // Wait a bit for Claude to initialize
            Thread.sleep(2000)
        }
    }

    private fun startPolling() {
        val pollingInterval = settings.pollingIntervalMs
        pollingTask = executor.scheduleAtFixedRate(
            { checkClaudeStatus() },
            pollingInterval,
            pollingInterval,
            TimeUnit.MILLISECONDS
        )
    }

    private fun stopPolling() {
        pollingTask?.cancel(false)
        pollingTask = null
    }

    private fun checkClaudeStatus() {
        val output = captureTerminalOutput()
        
        when {
            isClaudeIdle(output) -> {
                LOG.info("Claude Code completed task")
                onRequestCompleted()
            }
            isClaudeStalled(output) -> {
                LOG.info("Claude Code is stalled - needs user input")
                currentRequest?.indicatorId?.let {
                    ApplicationManager.getApplication().invokeLater {
                        indicatorManager.updateState(it, IndicatorState.STALLED)
                    }
                }
            }
        }
    }

    private fun captureTerminalOutput(): String {
        val result = StringBuilder()
        val process = createTmuxProcess("capture-pane", "-t", settings.tmuxSessionName, "-p")
        
        process?.let {
            BufferedReader(InputStreamReader(it.inputStream)).use { reader ->
                reader.lines().forEach { line -> result.appendLine(line) }
            }
            it.waitFor(5, TimeUnit.SECONDS)
        }
        
        return result.toString()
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

    private fun onRequestCompleted() {
        stopPolling()
        
        currentRequest?.let { request ->
            request.indicatorId?.let { 
                ApplicationManager.getApplication().invokeLater {
                    indicatorManager.removeIndicator(it)
                }
            }
        }
        
        currentRequest = null
        isProcessing.set(false)
        
        // Process next request in queue
        processNextRequest()
    }

    private fun sendCtrlC() {
        executeTmuxCommand("send-keys", "-t", settings.tmuxSessionName, "C-c")
    }

    private fun executeTmuxCommand(vararg args: String): Int {
        val process = createTmuxProcess(*args)
        return process?.waitFor() ?: -1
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
        cancelAll()
        executor.shutdown()
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                executor.shutdownNow()
            }
        } catch (e: InterruptedException) {
            executor.shutdownNow()
        }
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

