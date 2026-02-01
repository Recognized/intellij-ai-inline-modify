package com.github.recognized.intellijaiinlinemodify.toolWindow

import com.github.recognized.intellijaiinlinemodify.settings.PluginSettings
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.terminal.JBTerminalSystemSettingsProviderBase
import com.intellij.terminal.JBTerminalWidget
import com.intellij.ui.content.ContentFactory
import com.jediterm.core.util.TermSize
import com.jediterm.terminal.TtyConnector
import kotlinx.coroutines.*
import java.awt.Dimension
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import javax.swing.JComponent

private val LOG = logger<ClaudeCodeToolWindowFactory>()

/**
 * Tool window factory for the Claude Code terminal.
 * Creates a terminal connected to the claude-code tmux session.
 */
class ClaudeCodeToolWindowFactory : ToolWindowFactory, DumbAware {

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val terminalContent = ClaudeCodeTerminalContent(project)
        val content = ContentFactory.getInstance().createContent(
            terminalContent.component,
            "Claude Code",
            false
        )
        content.setDisposer(terminalContent)
        toolWindow.contentManager.addContent(content)
    }

    override fun shouldBeAvailable(project: Project): Boolean = true
}

/**
 * Terminal content that connects to the claude-code tmux session.
 */
class ClaudeCodeTerminalContent(private val project: Project) : com.intellij.openapi.Disposable {
    
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val terminalWidget: JBTerminalWidget
    private var ttyConnector: TmuxTtyConnector? = null
    
    val component: JComponent
        get() = terminalWidget
    
    init {
        val settingsProvider = JBTerminalSystemSettingsProviderBase()
        terminalWidget = JBTerminalWidget(project, settingsProvider, this)
        
        // Start connection to tmux session
        scope.launch {
            connectToTmuxSession()
        }
    }
    
    private suspend fun connectToTmuxSession() {
        val sessionName = PluginSettings.getInstance().tmuxSessionName
        
        try {
            // Create a tty connector that attaches to the tmux session
            ttyConnector = TmuxTtyConnector(sessionName, project)
            
            withContext(Dispatchers.Main) {
                terminalWidget.start(ttyConnector)
            }
            
            LOG.info("Connected to tmux session: $sessionName")
        } catch (e: Exception) {
            LOG.error("Failed to connect to tmux session: $sessionName", e)
        }
    }
    
    override fun dispose() {
        scope.cancel()
        ttyConnector?.close()
    }
}

/**
 * TtyConnector implementation that connects to a tmux session.
 * Uses `tmux attach-session` to connect to an existing session or creates one if needed.
 */
class TmuxTtyConnector(
    private val sessionName: String,
    private val project: Project
) : TtyConnector {
    
    private var process: Process? = null
    private var reader: InputStreamReader? = null
    private var writer: OutputStreamWriter? = null
    
    @Volatile
    private var connected = false
    
    init {
        startProcess()
    }
    
    private fun startProcess() {
        try {
            val command = buildCommand()
            LOG.info("Starting tmux process with command: ${command.joinToString(" ")}")
            
            val processBuilder = ProcessBuilder(command)
                .redirectErrorStream(true)
            
            // Set environment variables for proper terminal behavior
            processBuilder.environment()["TERM"] = "xterm-256color"
            
            process = processBuilder.start()
            reader = InputStreamReader(process!!.inputStream, StandardCharsets.UTF_8)
            writer = OutputStreamWriter(process!!.outputStream, StandardCharsets.UTF_8)
            connected = true
            
            LOG.info("Successfully started tmux process")
        } catch (e: Exception) {
            LOG.error("Failed to start tmux process", e)
            connected = false
        }
    }
    
    private fun buildCommand(): List<String> {
        val projectPath = getProjectPathForTmux()
        
        return if (SystemInfo.isWindows) {
            // On Windows, use WSL with bash login shell
            listOf(
                "wsl", "--", "bash", "-lc",
                "tmux attach-session -t $sessionName 2>/dev/null || " +
                "(cd '$projectPath' && tmux new-session -s $sessionName claude)"
            )
        } else {
            // On Unix, use native tmux
            listOf(
                "bash", "-c",
                "tmux attach-session -t $sessionName 2>/dev/null || " +
                "(cd '$projectPath' && tmux new-session -s $sessionName claude)"
            )
        }
    }
    
    private fun getProjectPathForTmux(): String {
        val basePath = project.basePath ?: return "~"
        
        return if (SystemInfo.isWindows) {
            // Convert Windows path to WSL path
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
    
    override fun close() {
        connected = false
        try {
            writer?.close()
            reader?.close()
            process?.destroyForcibly()
        } catch (e: Exception) {
            LOG.debug("Error closing tmux connector", e)
        }
    }
    
    override fun getName(): String = "claude-code-tmux"
    
    override fun read(buf: CharArray, offset: Int, length: Int): Int {
        if (!connected) return -1
        
        return try {
            reader?.read(buf, offset, length) ?: -1
        } catch (e: IOException) {
            if (connected) {
                LOG.debug("Read error", e)
            }
            -1
        }
    }
    
    override fun write(bytes: ByteArray) {
        if (!connected) return
        
        try {
            writer?.write(String(bytes, StandardCharsets.UTF_8))
            writer?.flush()
        } catch (e: IOException) {
            if (connected) {
                LOG.debug("Write error", e)
            }
        }
    }
    
    override fun write(string: String) {
        if (!connected) return
        
        try {
            writer?.write(string)
            writer?.flush()
        } catch (e: IOException) {
            if (connected) {
                LOG.debug("Write error", e)
            }
        }
    }
    
    override fun isConnected(): Boolean = connected && (process?.isAlive == true)
    
    override fun waitFor(): Int {
        return try {
            process?.waitFor() ?: -1
        } catch (e: InterruptedException) {
            -1
        }
    }
    
    override fun ready(): Boolean {
        return try {
            reader?.ready() ?: false
        } catch (e: IOException) {
            false
        }
    }
    
    override fun resize(termSize: TermSize) {
        // Resize the tmux pane when terminal is resized
        if (!connected) return
        
        try {
            val resizeCommand = if (SystemInfo.isWindows) {
                listOf("wsl", "--", "tmux", "resize-pane", "-t", sessionName, 
                       "-x", termSize.columns.toString(), "-y", termSize.rows.toString())
            } else {
                listOf("tmux", "resize-pane", "-t", sessionName,
                       "-x", termSize.columns.toString(), "-y", termSize.rows.toString())
            }
            
            ProcessBuilder(resizeCommand)
                .redirectErrorStream(true)
                .start()
                .waitFor()
        } catch (e: Exception) {
            LOG.debug("Failed to resize tmux pane", e)
        }
    }
}

