package com.github.recognized.intellijaiinlinemodify.actions

import com.github.recognized.intellijaiinlinemodify.services.ClaudeCodeRequest
import com.github.recognized.intellijaiinlinemodify.services.TmuxClaudeCodeService
import com.github.recognized.intellijaiinlinemodify.ui.ProcessingIndicatorManager
import com.github.recognized.intellijaiinlinemodify.ui.PromptPopup
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile

/**
 * Main action that triggers the Claude Code integration.
 * User selects code → presses shortcut → prompt popup appears → submit sends to Claude Code.
 */
class SendToClaudeCodeAction : AnAction() {

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        val virtualFile = e.getData(CommonDataKeys.VIRTUAL_FILE) ?: return

        showPromptPopup(project, editor, virtualFile)
    }

    override fun update(e: AnActionEvent) {
        val project = e.project
        val editor = e.getData(CommonDataKeys.EDITOR)
        e.presentation.isEnabledAndVisible = project != null && editor != null
    }

    private fun showPromptPopup(project: Project, editor: Editor, virtualFile: VirtualFile) {
        val selectionModel = editor.selectionModel
        val hasSelection = selectionModel.hasSelection()
        
        // Get selection range or caret position
        val startOffset = if (hasSelection) selectionModel.selectionStart else editor.caretModel.offset
        val endOffset = if (hasSelection) selectionModel.selectionEnd else editor.caretModel.offset

        PromptPopup.show(editor) { userPrompt ->
            submitToClaudeCode(project, editor, virtualFile, userPrompt, startOffset, endOffset)
        }
    }

    private fun submitToClaudeCode(
        project: Project,
        editor: Editor,
        virtualFile: VirtualFile,
        userPrompt: String,
        startOffset: Int,
        endOffset: Int
    ) {
        val filePath = virtualFile.path
        val indicatorManager = project.service<ProcessingIndicatorManager>()
        val tmuxService = project.service<TmuxClaudeCodeService>()

        // Create request with context
        val request = ClaudeCodeRequest(
            prompt = userPrompt,
            filePath = filePath,
            startOffset = startOffset,
            endOffset = endOffset,
            editor = editor
        )

        // Add visual indicator
        val indicatorId = indicatorManager.addIndicator(editor, startOffset, endOffset)
        request.indicatorId = indicatorId

        // Queue request
        tmuxService.queueRequest(request)
    }
}

