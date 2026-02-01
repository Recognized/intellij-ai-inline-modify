package com.github.recognized.intellijaiinlinemodify.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage

/**
 * Persistent settings for the Claude Code integration plugin.
 */
@Service(Service.Level.APP)
@State(
    name = "ClaudeCodeIntegrationSettings",
    storages = [Storage("ClaudeCodeIntegration.xml")]
)
class PluginSettings : PersistentStateComponent<PluginSettings.State> {

    data class State(
        var tmuxSessionName: String = DEFAULT_SESSION_NAME,
        var idleDetectionPattern: String = DEFAULT_IDLE_PATTERN,
        var pollingIntervalMs: Long = DEFAULT_POLLING_INTERVAL,
        var enableNotifications: Boolean = true
    )

    private var state = State()

    override fun getState(): State = state

    override fun loadState(state: State) {
        this.state = state
    }

    var tmuxSessionName: String
        get() = state.tmuxSessionName
        set(value) { state.tmuxSessionName = value }

    var idleDetectionPattern: String
        get() = state.idleDetectionPattern
        set(value) { state.idleDetectionPattern = value }

    var pollingIntervalMs: Long
        get() = state.pollingIntervalMs
        set(value) { state.pollingIntervalMs = value }

    var enableNotifications: Boolean
        get() = state.enableNotifications
        set(value) { state.enableNotifications = value }

    companion object {
        const val DEFAULT_SESSION_NAME = "claude-code"
        const val DEFAULT_IDLE_PATTERN = "^>"  // Claude shows > when ready
        const val DEFAULT_POLLING_INTERVAL = 1000L  // 1 second

        fun getInstance(): PluginSettings {
            return ApplicationManager.getApplication().getService(PluginSettings::class.java)
        }
    }
}

