package com.github.recognized.intellijaiinlinemodify.actions

import com.github.recognized.intellijaiinlinemodify.services.ClaudeCodeRequest
import com.github.recognized.intellijaiinlinemodify.services.TmuxClaudeCodeService
import com.github.recognized.intellijaiinlinemodify.ui.ProcessingIndicatorManager
import com.github.recognized.intellijaiinlinemodify.ui.PromptPopup
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Main action that triggers the Claude Code integration.
 * User selects code → presses shortcut → prompt popup appears → submit sends to Claude Code.
 * 
 * Uses coroutines for all async operations to avoid blocking any threads.
 */
class SendToClaudeCodeAction : AnAction() {

    // Action-scoped coroutine scope for launching background tasks
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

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
        
        // Get line numbers (1-based for display and sending to Claude)
        val document = editor.document
        val startLine = document.getLineNumber(startOffset) + 1
        val endLine = document.getLineNumber(endOffset) + 1
        
        // Build selection context for display in popup
        val selectionContext = if (hasSelection) {
            val selectedText = selectionModel.selectedText ?: ""
            PromptPopup.SelectionContext(startLine, endLine, selectedText)
        } else {
            null
        }

        PromptPopup.show(editor, selectionContext) { userPrompt ->
            // Launch coroutine for async submission - don't block the EDT
            scope.launch {
                submitToClaudeCodeAsync(project, editor, virtualFile, userPrompt, startOffset, endOffset, startLine, endLine)
            }
        }
    }

    private suspend fun submitToClaudeCodeAsync(
        project: Project,
        editor: Editor,
        virtualFile: VirtualFile,
        userPrompt: String,
        startOffset: Int,
        endOffset: Int,
        startLine: Int,
        endLine: Int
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
            startLine = startLine,
            endLine = endLine,
            editor = editor
        )

        // Add visual indicator (must run on EDT since it modifies editor markup)
        val indicatorId = withContext(Dispatchers.EDT) {
            indicatorManager.addIndicator(editor, startOffset, endOffset, userPrompt)
        }
        request.indicatorId = indicatorId

        // Queue request asynchronously
        tmuxService.queueRequestAsync(request)
    }
}

