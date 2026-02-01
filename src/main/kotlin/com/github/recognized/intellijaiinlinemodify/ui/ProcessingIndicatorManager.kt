package com.github.recognized.intellijaiinlinemodify.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.project.Project
import com.intellij.ui.JBColor
import java.awt.Color
import java.awt.Font
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Manages visual indicators for processing requests in the editor.
 * Shows different states: Processing, Queued, Stalled.
 */
@Service(Service.Level.PROJECT)
class ProcessingIndicatorManager(private val project: Project) : Disposable {

    private val indicators = ConcurrentHashMap<Long, ProcessingIndicator>()
    private val idGenerator = AtomicLong(0)

    fun addIndicator(editor: Editor, startOffset: Int, endOffset: Int): Long {
        val id = idGenerator.incrementAndGet()
        val indicator = ProcessingIndicator(
            id = id,
            editor = editor,
            startOffset = startOffset,
            endOffset = endOffset
        )
        indicator.show(IndicatorState.QUEUED)
        indicators[id] = indicator
        return id
    }

    fun updateState(id: Long, state: IndicatorState) {
        indicators[id]?.updateState(state)
    }

    fun removeIndicator(id: Long) {
        indicators.remove(id)?.dispose()
    }

    fun removeAllIndicators() {
        indicators.values.forEach { it.dispose() }
        indicators.clear()
    }

    override fun dispose() {
        removeAllIndicators()
    }
}

enum class IndicatorState {
    QUEUED,      // Request is waiting in queue
    PROCESSING,  // Agent is actively working
    STALLED      // Agent needs user input (check terminal)
}

/**
 * Visual indicator for a single processing request.
 */
class ProcessingIndicator(
    val id: Long,
    private val editor: Editor,
    private val startOffset: Int,
    private val endOffset: Int
) {
    private var highlighter: RangeHighlighter? = null
    private var currentState: IndicatorState = IndicatorState.QUEUED

    companion object {
        // Colors for different states
        private val QUEUED_COLOR = JBColor(
            Color(200, 200, 100, 40),  // Light yellow (light theme)
            Color(100, 100, 50, 40)    // Dark yellow (dark theme)
        )
        private val PROCESSING_COLOR = JBColor(
            Color(100, 150, 255, 50),  // Light blue (light theme)
            Color(50, 100, 200, 50)    // Dark blue (dark theme)
        )
        private val STALLED_COLOR = JBColor(
            Color(255, 150, 100, 50),  // Light orange/warning (light theme)
            Color(200, 100, 50, 50)    // Dark orange/warning (dark theme)
        )
    }

    fun show(state: IndicatorState) {
        currentState = state
        createHighlighter()
    }

    fun updateState(state: IndicatorState) {
        if (currentState != state) {
            currentState = state
            removeHighlighter()
            createHighlighter()
        }
    }

    private fun createHighlighter() {
        val markupModel = editor.markupModel
        val effectiveEndOffset = maxOf(startOffset, minOf(endOffset, editor.document.textLength))
        val effectiveStartOffset = minOf(startOffset, effectiveEndOffset)

        if (effectiveStartOffset == effectiveEndOffset) {
            // No selection - highlight the line
            val lineNumber = editor.document.getLineNumber(effectiveStartOffset)
            val lineStartOffset = editor.document.getLineStartOffset(lineNumber)
            val lineEndOffset = editor.document.getLineEndOffset(lineNumber)
            
            highlighter = markupModel.addRangeHighlighter(
                lineStartOffset,
                lineEndOffset,
                HighlighterLayer.SELECTION - 1,
                createTextAttributes(),
                HighlighterTargetArea.EXACT_RANGE
            )
        } else {
            highlighter = markupModel.addRangeHighlighter(
                effectiveStartOffset,
                effectiveEndOffset,
                HighlighterLayer.SELECTION - 1,
                createTextAttributes(),
                HighlighterTargetArea.EXACT_RANGE
            )
        }
    }

    private fun createTextAttributes(): TextAttributes {
        return TextAttributes().apply {
            backgroundColor = when (currentState) {
                IndicatorState.QUEUED -> QUEUED_COLOR
                IndicatorState.PROCESSING -> PROCESSING_COLOR
                IndicatorState.STALLED -> STALLED_COLOR
            }
        }
    }

    private fun removeHighlighter() {
        highlighter?.let { 
            editor.markupModel.removeHighlighter(it)
        }
        highlighter = null
    }

    fun dispose() {
        removeHighlighter()
    }
}

