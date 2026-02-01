package com.github.recognized.intellijaiinlinemodify.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorCustomElementRenderer
import com.intellij.openapi.editor.Inlay
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.project.Project
import com.intellij.ui.JBColor
import java.awt.Color
import java.awt.Font
import java.awt.Graphics
import java.awt.Rectangle
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

private val LOG = logger<ProcessingIndicatorManager>()

/**
 * Manages visual indicators for processing requests in the editor.
 * Shows different states: Processing, Queued, Stalled.
 */
@Service(Service.Level.PROJECT)
class ProcessingIndicatorManager(private val project: Project) : Disposable {

    private val indicators = ConcurrentHashMap<Long, ProcessingIndicator>()
    private val idGenerator = AtomicLong(0)

    fun addIndicator(editor: Editor, startOffset: Int, endOffset: Int, prompt: String = ""): Long {
        val id = idGenerator.incrementAndGet()
        LOG.info("Adding indicator #$id for range [$startOffset, $endOffset] with prompt: ${prompt.take(50)}...")
        val indicator = ProcessingIndicator(
            id = id,
            editor = editor,
            startOffset = startOffset,
            endOffset = endOffset,
            prompt = prompt
        )
        indicator.show(IndicatorState.QUEUED)
        indicators[id] = indicator
        return id
    }

    fun updateState(id: Long, state: IndicatorState) {
        LOG.info("Updating indicator #$id state to $state")
        indicators[id]?.updateState(state)
    }

    fun removeIndicator(id: Long) {
        LOG.info("Removing indicator #$id (highlighting will be cleared), existing indicators: ${indicators.keys}")
        val indicator = indicators.remove(id)
        if (indicator != null) {
            LOG.info("Found and removing indicator #$id")
            indicator.dispose()
        } else {
            LOG.warn("Indicator #$id was not found in the map!")
        }
    }

    fun removeAllIndicators() {
        LOG.info("Removing all indicators (${indicators.size} total)")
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
 * Shows a background highlight on the selected region and an inline hint with the prompt text.
 */
class ProcessingIndicator(
    val id: Long,
    private val editor: Editor,
    private val startOffset: Int,
    private val endOffset: Int,
    private val prompt: String = ""
) {
    private var highlighter: RangeHighlighter? = null
    private var inlay: Inlay<*>? = null
    private var currentState: IndicatorState = IndicatorState.QUEUED
    @Volatile
    private var disposed = false

    companion object {
        // Colors for different states (background highlighting)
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
        if (disposed) {
            LOG.warn("Attempted to show disposed indicator #$id")
            return
        }
        currentState = state
        createHighlighter()
        createInlinePromptHint()
    }

    fun updateState(state: IndicatorState) {
        if (disposed) {
            LOG.warn("Attempted to update state of disposed indicator #$id")
            return
        }
        if (currentState != state) {
            currentState = state
            removeHighlighter()
            createHighlighter()
            // Update inlay as well to reflect state
            removeInlay()
            createInlinePromptHint()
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
    
    private fun createInlinePromptHint() {
        if (prompt.isBlank()) return
        
        try {
            val effectiveEndOffset = maxOf(startOffset, minOf(endOffset, editor.document.textLength))
            val effectiveStartOffset = minOf(startOffset, effectiveEndOffset)
            
            // Determine line number for hint placement
            val lineNumber = editor.document.getLineNumber(effectiveStartOffset)
            val lineEndOffset = editor.document.getLineEndOffset(lineNumber)
            
            // Create the renderer
            val renderer = PromptInlayRenderer(prompt, currentState)
            
            // Add as an after-line-end inlay (shows after the line content)
            inlay?.dispose()
            inlay = editor.inlayModel.addAfterLineEndElement(
                lineEndOffset,
                true, // relatesToPrecedingText
                renderer
            )
            
            LOG.info("Created inline prompt hint for indicator #$id at line $lineNumber: ${prompt.take(30)}...")
        } catch (e: Exception) {
            LOG.warn("Failed to create inline prompt hint for indicator #$id", e)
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
        val currentHighlighter = highlighter
        highlighter = null
        currentHighlighter?.let { 
            LOG.info("Removing highlighter for indicator #$id, isValid=${it.isValid}")
            try {
                if (it.isValid) {
                    editor.markupModel.removeHighlighter(it)
                }
            } catch (e: Exception) {
                LOG.warn("Failed to remove highlighter for indicator #$id", e)
            }
        }
    }
    
    private fun removeInlay() {
        val currentInlay = inlay
        inlay = null
        currentInlay?.let {
            LOG.info("Removing inline prompt hint for indicator #$id, isValid=${it.isValid}")
            try {
                // Always try to dispose, even if marked invalid - the platform will handle it
                it.dispose()
            } catch (e: Exception) {
                LOG.warn("Failed to dispose inlay for indicator #$id", e)
            }
        }
    }

    fun dispose() {
        if (disposed) {
            LOG.warn("Indicator #$id already disposed, skipping")
            return
        }
        disposed = true
        LOG.info("Disposing indicator #$id (removing highlight and inline hint)")
        removeHighlighter()
        removeInlay()
    }
}

/**
 * Custom renderer for the inline prompt hint.
 */
private class PromptInlayRenderer(
    private val prompt: String,
    private val state: IndicatorState
) : EditorCustomElementRenderer {
    
    companion object {
        private const val MAX_PROMPT_LENGTH = 50
        private const val PADDING_X = 8
        private const val PADDING_Y = 2
        
        private val HINT_BG_QUEUED = JBColor(
            Color(180, 170, 100, 50),
            Color(120, 110, 60, 60)
        )
        private val HINT_BG_PROCESSING = JBColor(
            Color(100, 140, 200, 50),
            Color(70, 110, 170, 60)
        )
        private val HINT_BG_STALLED = JBColor(
            Color(200, 140, 100, 50),
            Color(170, 100, 70, 60)
        )
        private val HINT_FG = JBColor(
            Color(80, 80, 100),
            Color(180, 180, 200)
        )
    }
    
    private val displayText: String
        get() {
            val stateIcon = when (state) {
                IndicatorState.QUEUED -> "⏳"
                IndicatorState.PROCESSING -> "⚡"
                IndicatorState.STALLED -> "⚠️"
            }
            val truncated = if (prompt.length > MAX_PROMPT_LENGTH) {
                prompt.take(MAX_PROMPT_LENGTH) + "…"
            } else {
                prompt
            }
            return "$stateIcon $truncated"
        }
    
    override fun calcWidthInPixels(inlay: Inlay<*>): Int {
        val editor = inlay.editor
        val fontMetrics = editor.contentComponent.getFontMetrics(
            editor.colorsScheme.getFont(EditorFontType.PLAIN)
        )
        return fontMetrics.stringWidth(displayText) + PADDING_X * 2
    }
    
    override fun paint(inlay: Inlay<*>, g: Graphics, targetRegion: Rectangle, textAttributes: TextAttributes) {
        val editor = inlay.editor
        val baseFont = editor.colorsScheme.getFont(EditorFontType.PLAIN)
        val font = baseFont.deriveFont(Font.ITALIC, baseFont.size2D * 0.9f)
        
        g.font = font
        val fontMetrics = g.fontMetrics
        
        // Draw background with rounded corners
        val bgColor = when (state) {
            IndicatorState.QUEUED -> HINT_BG_QUEUED
            IndicatorState.PROCESSING -> HINT_BG_PROCESSING
            IndicatorState.STALLED -> HINT_BG_STALLED
        }
        g.color = bgColor
        g.fillRoundRect(
            targetRegion.x + 4,
            targetRegion.y + 1,
            targetRegion.width - 8,
            targetRegion.height - 2,
            6, 6
        )
        
        // Draw text
        g.color = HINT_FG
        val textY = targetRegion.y + (targetRegion.height + fontMetrics.ascent - fontMetrics.descent) / 2
        g.drawString(displayText, targetRegion.x + PADDING_X + 4, textY)
    }
}

