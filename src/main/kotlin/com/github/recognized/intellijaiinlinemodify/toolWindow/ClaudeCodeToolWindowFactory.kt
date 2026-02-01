package com.github.recognized.intellijaiinlinemodify.toolWindow

import com.github.recognized.intellijaiinlinemodify.settings.PluginSettings
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.terminal.JBTerminalSystemSettingsProviderBase
import com.intellij.terminal.JBTerminalWidget
import com.intellij.ui.content.ContentFactory
import com.jediterm.core.util.TermSize
import com.jediterm.terminal.TtyConnector
import com.pty4j.PtyProcess
import com.pty4j.PtyProcessBuilder
import kotlinx.coroutines.*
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
        
        // Add toolbar actions
        val actionGroup = DefaultActionGroup()
        actionGroup.add(ReconnectAction(terminalContent))
        actionGroup.add(KillSessionAction(project, terminalContent))
        
        toolWindow.setTitleActions(actionGroup.getChildren(null).toList())
    }

    override fun shouldBeAvailable(project: Project): Boolean = true
}

/**
 * Action to reconnect to the tmux session.
 */
class ReconnectAction(private val terminalContent: ClaudeCodeTerminalContent) : AnAction(
    "Reconnect",
    "Reconnect to the Claude Code tmux session",
    AllIcons.Actions.Refresh
), DumbAware {
    override fun actionPerformed(e: AnActionEvent) {
        terminalContent.reconnect()
    }
}

/**
 * Action to kill the tmux session.
 */
class KillSessionAction(
    private val project: Project,
    private val terminalContent: ClaudeCodeTerminalContent
) : AnAction(
    "Kill Session",
    "Kill the Claude Code tmux session",
    AllIcons.Actions.Suspend
), DumbAware {
    override fun actionPerformed(e: AnActionEvent) {
        val sessionName = PluginSettings.getInstance().tmuxSessionName
        
        val result = Messages.showYesNoDialog(
            project,
            "Are you sure you want to kill the tmux session '$sessionName'?\nThis will terminate Claude Code.",
            "Kill Session",
            Messages.getWarningIcon()
        )
        
        if (result == Messages.YES) {
            terminalContent.killSession()
        }
    }
}

/**
 * Terminal content that connects to the claude-code tmux session.
 */
class ClaudeCodeTerminalContent(private val project: Project) : com.intellij.openapi.Disposable {
    
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var terminalWidget: JBTerminalWidget
    private var ttyConnector: TmuxPtyConnector? = null
    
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
            // Create a PTY connector that attaches to the tmux session
            ttyConnector = withContext(Dispatchers.IO) {
                TmuxPtyConnector(sessionName, project)
            }
            
            withContext(Dispatchers.Main) {
                terminalWidget.start(ttyConnector)
            }
            
            LOG.info("Connected to tmux session: $sessionName")
        } catch (e: Exception) {
            LOG.error("Failed to connect to tmux session: $sessionName", e)
        }
    }
    
    /**
     * Reconnect to the tmux session.
     */
    fun reconnect() {
        scope.launch {
            // Close existing connection (detaches, doesn't kill)
            ttyConnector?.detach()
            ttyConnector = null
            
            // Small delay before reconnecting
            delay(500)
            
            // Reconnect
            connectToTmuxSession()
        }
    }
    
    /**
     * Kill the tmux session.
     */
    fun killSession() {
        scope.launch {
            val sessionName = PluginSettings.getInstance().tmuxSessionName
            
            // First detach
            ttyConnector?.detach()
            ttyConnector = null
            
            // Then kill the session
            withContext(Dispatchers.IO) {
                try {
                    val command = if (SystemInfo.isWindows) {
                        arrayOf("wsl", "--", "tmux", "kill-session", "-t", sessionName)
                    } else {
                        arrayOf("tmux", "kill-session", "-t", sessionName)
                    }
                    
                    ProcessBuilder(*command)
                        .redirectErrorStream(true)
                        .start()
                        .waitFor()
                    
                    LOG.info("Killed tmux session: $sessionName")
                } catch (e: Exception) {
                    LOG.error("Failed to kill tmux session: $sessionName", e)
                }
            }
        }
    }
    
    override fun dispose() {
        scope.cancel()
        // Only detach, don't kill the session
        ttyConnector?.detach()
    }
}

/**
 * TtyConnector implementation using PTY to connect to a tmux session.
 * Uses pty4j for proper pseudo-terminal support required by tmux.
 */
class TmuxPtyConnector(
    private val sessionName: String,
    private val project: Project
) : TtyConnector {
    
    private var ptyProcess: PtyProcess? = null
    private var reader: InputStreamReader? = null
    private var writer: OutputStreamWriter? = null
    
    @Volatile
    private var connected = false
    
    init {
        startProcess()
    }
    
    private fun startProcess() {
        try {
            val (command, workingDir) = buildCommand()
            LOG.info("Starting PTY process with command: ${command.joinToString(" ")}")
            
            val env = buildEnvironment()
            
            ptyProcess = PtyProcessBuilder()
                .setCommand(command)
                .setDirectory(workingDir)
                .setEnvironment(env)
                .setConsole(false)
                .setCygwin(false)
                .start()
            
            reader = InputStreamReader(ptyProcess!!.inputStream, StandardCharsets.UTF_8)
            writer = OutputStreamWriter(ptyProcess!!.outputStream, StandardCharsets.UTF_8)
            connected = true
            
            LOG.info("Successfully started PTY process for tmux")
        } catch (e: Exception) {
            LOG.error("Failed to start PTY process", e)
            connected = false
        }
    }
    
    private fun buildEnvironment(): Map<String, String> {
        val env = mutableMapOf<String, String>()
        env.putAll(System.getenv())
        env["TERM"] = "xterm-256color"
        env["LC_ALL"] = "en_US.UTF-8"
        env["LANG"] = "en_US.UTF-8"
        return env
    }
    
    private fun buildCommand(): Pair<Array<String>, String> {
        val projectPath = getProjectPathForTmux()
        val workingDir = if (SystemInfo.isWindows) {
            System.getenv("USERPROFILE") ?: "C:\\"
        } else {
            project.basePath ?: System.getProperty("user.home")
        }
        
        // Use -A flag: attach if session exists, create if it doesn't
        val command = if (SystemInfo.isWindows) {
            // On Windows, use WSL with bash login shell
            arrayOf(
                "wsl", "--", "bash", "-lc",
                "cd '$projectPath' && tmux new-session -A -s $sessionName"
            )
        } else {
            // On Unix, use native bash
            arrayOf(
                "/bin/bash", "-lc",
                "cd '$projectPath' && tmux new-session -A -s $sessionName"
            )
        }
        
        return command to workingDir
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
    
    /**
     * Detach from the tmux session without killing it.
     */
    fun detach() {
        connected = false
        try {
            // Close streams and destroy process - tmux will auto-detach
            writer?.close()
            reader?.close()
            ptyProcess?.destroy()
        } catch (e: Exception) {
            LOG.debug("Error detaching from tmux", e)
        }
    }
    
    override fun close() {
        detach()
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
    
    override fun isConnected(): Boolean = connected && (ptyProcess?.isAlive == true)
    
    override fun waitFor(): Int {
        return try {
            ptyProcess?.waitFor() ?: -1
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
        if (!connected) return
        
        try {
            // Resize the PTY directly
            ptyProcess?.winSize = com.pty4j.WinSize(termSize.columns, termSize.rows)
        } catch (e: Exception) {
            LOG.debug("Failed to resize PTY", e)
        }
    }
}
