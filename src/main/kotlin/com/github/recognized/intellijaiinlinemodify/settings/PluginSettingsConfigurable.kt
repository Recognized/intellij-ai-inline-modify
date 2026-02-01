package com.github.recognized.intellijaiinlinemodify.settings

import com.github.recognized.intellijaiinlinemodify.MyBundle
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.dsl.builder.*
import javax.swing.JComponent

/**
 * Settings configurable for the plugin settings page.
 */
class PluginSettingsConfigurable : Configurable {

    private var panel: DialogPanel? = null
    private val settings = PluginSettings.getInstance()

    // Temporary state for editing
    private var tempSessionName = settings.tmuxSessionName
    private var tempIdlePattern = settings.idleDetectionPattern
    private var tempPollingInterval = settings.pollingIntervalMs
    private var tempEnableNotifications = settings.enableNotifications

    override fun getDisplayName(): String = MyBundle.message("settings.displayName")

    override fun createComponent(): JComponent {
        panel = panel {
            group(MyBundle.message("settings.group.tmux")) {
                row(MyBundle.message("settings.sessionName")) {
                    textField()
                        .bindText(::tempSessionName)
                        .comment(MyBundle.message("settings.sessionName.comment"))
                        .align(Align.FILL)
                }
                row(MyBundle.message("settings.idlePattern")) {
                    textField()
                        .bindText(::tempIdlePattern)
                        .comment(MyBundle.message("settings.idlePattern.comment"))
                        .align(Align.FILL)
                }
                row(MyBundle.message("settings.pollingInterval")) {
                    spinner(100..10000, 100)
                        .bindIntValue(
                            { tempPollingInterval.toInt() },
                            { tempPollingInterval = it.toLong() }
                        )
                        .comment(MyBundle.message("settings.pollingInterval.comment"))
                }
            }
            group(MyBundle.message("settings.group.notifications")) {
                row {
                    checkBox(MyBundle.message("settings.enableNotifications"))
                        .bindSelected(::tempEnableNotifications)
                }
            }
        }
        return panel!!
    }

    override fun isModified(): Boolean {
        return tempSessionName != settings.tmuxSessionName ||
               tempIdlePattern != settings.idleDetectionPattern ||
               tempPollingInterval != settings.pollingIntervalMs ||
               tempEnableNotifications != settings.enableNotifications
    }

    override fun apply() {
        settings.tmuxSessionName = tempSessionName
        settings.idleDetectionPattern = tempIdlePattern
        settings.pollingIntervalMs = tempPollingInterval
        settings.enableNotifications = tempEnableNotifications
    }

    override fun reset() {
        tempSessionName = settings.tmuxSessionName
        tempIdlePattern = settings.idleDetectionPattern
        tempPollingInterval = settings.pollingIntervalMs
        tempEnableNotifications = settings.enableNotifications
        panel?.reset()
    }

    override fun disposeUIResources() {
        panel = null
    }
}

