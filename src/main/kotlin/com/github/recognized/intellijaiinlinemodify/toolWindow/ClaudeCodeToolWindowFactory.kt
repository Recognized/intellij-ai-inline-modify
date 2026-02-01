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
        actionGroup.add(RecreateSessionAction(project, terminalContent))
        
        toolWindow.setTitleActions(actionGroup.getChildren(null).toList())
    }

    override fun shouldBeAvailable(project: Project): Boolean = true
}

/**
 * Action to recreate the tmux session (kill existing and start fresh with claude).
 */
class RecreateSessionAction(
    private val project: Project,
    private val terminalContent: ClaudeCodeTerminalContent
) : AnAction(
    "Recreate Session",
    "Kill existing session and start fresh with Claude Code",
    AllIcons.Actions.Restart
), DumbAware {
    override fun actionPerformed(e: AnActionEvent) {
        val sessionName = PluginSettings.getInstance().tmuxSessionName
        
        val result = Messages.showYesNoDialog(
            project,
            "This will kill the existing tmux session '$sessionName' and start a fresh one with Claude Code.\n\nContinue?",
            "Recreate Session",
            Messages.getQuestionIcon()
        )
        
        if (result == Messages.YES) {
            terminalContent.recreateSession()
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
    
    private suspend fun connectToTmuxSession(startClaude: Boolean = false) {
        val sessionName = PluginSettings.getInstance().tmuxSessionName
        
        try {
            // Create a PTY connector that attaches to the tmux session
            ttyConnector = withContext(Dispatchers.IO) {
                TmuxPtyConnector(sessionName, project, startClaude)
            }
            
            withContext(Dispatchers.Main) {
                terminalWidget.start(ttyConnector)
            }
            
            LOG.info("Connected to tmux session: $sessionName (startClaude=$startClaude)")
        } catch (e: Exception) {
            LOG.error("Failed to connect to tmux session: $sessionName", e)
        }
    }
    
    /**
     * Recreate the tmux session: kill existing session and start fresh with claude.
     */
    fun recreateSession() {
        scope.launch {
            val sessionName = PluginSettings.getInstance().tmuxSessionName
            
            // First detach from current connection
            ttyConnector?.detach()
            ttyConnector = null
            
            // Kill the existing session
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
                    // Session might not exist, that's fine
                    LOG.debug("Could not kill tmux session (may not exist): $sessionName", e)
                }
            }
            
            // Small delay before creating new session
            delay(500)
            
            // Create new session with claude
            connectToTmuxSession(startClaude = true)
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
 * 
 * @param sessionName The tmux session name to connect to
 * @param project The current project
 * @param startClaude If true, creates a new session with claude command. If false, just attaches to existing session.
 */
class TmuxPtyConnector(
    private val sessionName: String,
    private val project: Project,
    private val startClaude: Boolean = false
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
        
        // Build tmux command based on whether we're starting fresh with claude or just attaching
        val tmuxCmd = if (startClaude) {
            // Create new session and run claude
            "cd '$projectPath' && tmux new-session -s $sessionName claude"
        } else {
            // Attach if exists, create empty session if not (use -A flag)
            "cd '$projectPath' && tmux new-session -A -s $sessionName"
        }
        
        val command = if (SystemInfo.isWindows) {
            // On Windows, use WSL with bash login shell
            arrayOf("wsl", "--", "bash", "-lc", tmuxCmd)
        } else {
            // On Unix, use native bash
            arrayOf("/bin/bash", "-lc", tmuxCmd)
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
