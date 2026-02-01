package com.github.recognized.intellijaiinlinemodify.ui

import com.github.recognized.intellijaiinlinemodify.MyBundle
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import java.awt.*
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.geom.RoundRectangle2D
import javax.swing.*

/**
 * Stylish popup that appears on the left side of the editor for entering prompts.
 * Features a modern, minimal design with smooth styling and multiline input support.
 */
object PromptPopup {

    // Color scheme - elegant dark theme-friendly
    private val POPUP_BG = JBColor(
        Color(252, 252, 254),  // Light: almost white with hint of blue
        Color(40, 44, 52)       // Dark: soft dark gray
    )
    private val INPUT_BG = JBColor(
        Color(245, 246, 250),  // Light: very subtle gray
        Color(50, 54, 62)       // Dark: slightly lighter than popup
    )
    private val INPUT_BORDER = JBColor(
        Color(200, 205, 220),  // Light: subtle blue-gray
        Color(70, 76, 90)       // Dark: muted border
    )
    private val INPUT_BORDER_FOCUS = JBColor(
        Color(100, 140, 220),  // Light: nice blue
        Color(100, 150, 230)    // Dark: bright blue
    )
    private val TEXT_PRIMARY = JBColor(
        Color(40, 42, 54),     // Light: dark text
        Color(220, 225, 235)    // Dark: light text
    )
    private val TEXT_HINT = JBColor(
        Color(140, 145, 160),  // Light: subtle gray
        Color(120, 125, 140)    // Dark: muted hint text
    )
    private val TEXT_CODE = JBColor(
        Color(80, 90, 110),    // Light: code preview text
        Color(160, 170, 190)    // Dark: code preview text
    )
    private val ACCENT = JBColor(
        Color(80, 120, 200),   // Light: blue accent
        Color(110, 160, 255)    // Dark: bright blue accent
    )
    private val SELECTION_BG = JBColor(
        Color(235, 240, 250),  // Light: subtle highlight
        Color(55, 60, 72)       // Dark: subtle highlight
    )

    /**
     * Selection context to display in the popup
     */
    data class SelectionContext(
        val startLine: Int,
        val endLine: Int,
        val selectedText: String
    )

    fun show(editor: Editor, selectionContext: SelectionContext?, onSubmit: (String) -> Unit) {
        val textArea = createTextArea()
        val panel = createStyledPanel(textArea, selectionContext)
        
        val popup = JBPopupFactory.getInstance()
            .createComponentPopupBuilder(panel, textArea)
            .setRequestFocus(true)
            .setFocusable(true)
            .setMovable(true)
            .setResizable(true)
            .setCancelOnClickOutside(true)
            .setCancelOnOtherWindowOpen(true)
            .setCancelKeyEnabled(true)
            .createPopup()

        setupKeyListeners(textArea, popup, onSubmit)
        showPopupAtLeftEdge(popup, editor)
    }

    private fun createTextArea(): JTextArea {
        return object : JTextArea() {
            init {
                font = Font("JetBrains Mono", Font.PLAIN, JBUI.scaleFontSize(13f).toInt())
                    .let { f -> if (f.family == "JetBrains Mono") f else Font("Consolas", Font.PLAIN, JBUI.scaleFontSize(13f).toInt()) }
                foreground = TEXT_PRIMARY
                caretColor = ACCENT
                rows = 3
                columns = 40
                lineWrap = true
                wrapStyleWord = true
                border = JBUI.Borders.empty(8, 12)
                isOpaque = false
            }
            
            override fun paintComponent(g: Graphics) {
                val g2 = g.create() as Graphics2D
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                
                // Draw rounded background
                g2.color = INPUT_BG
                g2.fill(RoundRectangle2D.Float(0f, 0f, width.toFloat(), height.toFloat(), 10f, 10f))
                
                // Draw border
                g2.color = if (hasFocus()) INPUT_BORDER_FOCUS else INPUT_BORDER
                g2.stroke = BasicStroke(1.5f)
                g2.draw(RoundRectangle2D.Float(0.75f, 0.75f, (width - 1.5f), (height - 1.5f), 10f, 10f))
                
                g2.dispose()
                super.paintComponent(g)
            }
        }.apply {
            toolTipText = MyBundle.message("popup.tooltip")
            addFocusListener(object : FocusAdapter() {
                override fun focusGained(e: FocusEvent) = repaint()
                override fun focusLost(e: FocusEvent) = repaint()
            })
        }
    }

    private fun createStyledPanel(textArea: JTextArea, selectionContext: SelectionContext?): JPanel {
        return object : JPanel() {
            init {
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                border = JBUI.Borders.empty(16, 16, 12, 16)
                isOpaque = false
            }
            
            override fun paintComponent(g: Graphics) {
                val g2 = g.create() as Graphics2D
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                
                // Main background with rounded corners
                g2.color = POPUP_BG
                g2.fill(RoundRectangle2D.Float(0f, 0f, width.toFloat(), height.toFloat(), 16f, 16f))
                
                // Subtle top accent line
                g2.color = ACCENT
                g2.fillRoundRect(16, 4, width - 32, 3, 2, 2)
                
                g2.dispose()
                super.paintComponent(g)
            }
        }.apply {
            // Header
            val headerPanel = JPanel().apply {
                layout = BoxLayout(this, BoxLayout.X_AXIS)
                isOpaque = false
                border = JBUI.Borders.empty(0, 0, 10, 0)
                
                add(JLabel(MyBundle.message("popup.title")).apply {
                    font = Font("Segoe UI", Font.BOLD, JBUI.scaleFontSize(13f).toInt())
                        .let { f -> if (f.family == "Segoe UI") f else UIManager.getFont("Label.font").deriveFont(Font.BOLD, JBUI.scaleFontSize(13f).toFloat()) }
                    foreground = TEXT_PRIMARY
                })
                add(Box.createHorizontalGlue())
            }
            headerPanel.alignmentX = Component.LEFT_ALIGNMENT
            add(headerPanel)
            
            // Selection context display (if any)
            if (selectionContext != null) {
                add(createSelectionContextPanel(selectionContext))
                add(Box.createVerticalStrut(JBUI.scale(8)))
            }
            
            // Text area in scroll pane
            val scrollPane = JBScrollPane(textArea).apply {
                alignmentX = Component.LEFT_ALIGNMENT
                border = JBUI.Borders.empty()
                isOpaque = false
                viewport.isOpaque = false
                preferredSize = Dimension(JBUI.scale(380), JBUI.scale(80))
            }
            add(scrollPane)
            
            // Bottom hint
            val hintLabel = JLabel("Describe what you want Claude to do (Ctrl+Enter to submit)").apply {
                font = Font("Segoe UI", Font.ITALIC, JBUI.scaleFontSize(11f).toInt())
                    .let { f -> if (f.family == "Segoe UI") f else UIManager.getFont("Label.font").deriveFont(Font.ITALIC, JBUI.scaleFontSize(11f).toFloat()) }
                foreground = TEXT_HINT
                border = JBUI.Borders.empty(8, 2, 0, 0)
                alignmentX = Component.LEFT_ALIGNMENT
            }
            add(hintLabel)
        }
    }

    private fun createSelectionContextPanel(selectionContext: SelectionContext): JPanel {
        return object : JPanel() {
            init {
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                isOpaque = false
                border = JBUI.Borders.empty(0, 0, 4, 0)
                alignmentX = Component.LEFT_ALIGNMENT
            }
            
            override fun paintComponent(g: Graphics) {
                val g2 = g.create() as Graphics2D
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.color = SELECTION_BG
                g2.fill(RoundRectangle2D.Float(0f, 0f, width.toFloat(), height.toFloat(), 8f, 8f))
                g2.dispose()
                super.paintComponent(g)
            }
        }.apply {
            // Line range label
            val rangeText = if (selectionContext.startLine == selectionContext.endLine) {
                "Line ${selectionContext.startLine}"
            } else {
                "Lines ${selectionContext.startLine}-${selectionContext.endLine}"
            }
            
            val rangeLabel = JLabel(rangeText).apply {
                font = Font("JetBrains Mono", Font.BOLD, JBUI.scaleFontSize(11f).toInt())
                    .let { f -> if (f.family == "JetBrains Mono") f else Font("Consolas", Font.BOLD, JBUI.scaleFontSize(11f).toInt()) }
                foreground = ACCENT
                border = JBUI.Borders.empty(6, 10, 2, 10)
                alignmentX = Component.LEFT_ALIGNMENT
            }
            add(rangeLabel)
            
            // Preview of selected text (truncated if too long)
            val previewText = selectionContext.selectedText
                .let { text ->
                    // Normalize whitespace and truncate
                    val normalized = text.replace(Regex("\\s+"), " ").trim()
                    if (normalized.length > 80) {
                        normalized.take(77) + "..."
                    } else {
                        normalized
                    }
                }
            
            if (previewText.isNotEmpty()) {
                val previewLabel = JLabel(previewText).apply {
                    font = Font("JetBrains Mono", Font.PLAIN, JBUI.scaleFontSize(10f).toInt())
                        .let { f -> if (f.family == "JetBrains Mono") f else Font("Consolas", Font.PLAIN, JBUI.scaleFontSize(10f).toInt()) }
                    foreground = TEXT_CODE
                    border = JBUI.Borders.empty(0, 10, 6, 10)
                    alignmentX = Component.LEFT_ALIGNMENT
                }
                add(previewLabel)
            }
        }
    }

    private fun setupKeyListeners(
        textArea: JTextArea,
        popup: JBPopup,
        onSubmit: (String) -> Unit
    ) {
        textArea.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                when {
                    // Ctrl+Enter to submit
                    e.keyCode == KeyEvent.VK_ENTER && e.isControlDown -> {
                        val text = textArea.text.trim()
                        if (text.isNotEmpty()) {
                            popup.closeOk(null)
                            onSubmit(text)
                        }
                        e.consume()
                    }
                    // Shift+Enter to add newline explicitly
                    e.keyCode == KeyEvent.VK_ENTER && e.isShiftDown -> {
                        textArea.insert("\n", textArea.caretPosition)
                        e.consume()
                    }
                    // Escape to cancel
                    e.keyCode == KeyEvent.VK_ESCAPE -> {
                        popup.cancel()
                        e.consume()
                    }
                }
            }
        })
    }

    private fun showPopupAtLeftEdge(popup: JBPopup, editor: Editor) {
        val editorComponent = editor.component
        val scrollPane = editor.scrollingModel.visibleArea
        
        // Calculate position at left edge of the editor
        val editorBounds = editorComponent.bounds
        val editorLocationOnScreen = editorComponent.locationOnScreen
        
        // Get caret Y position for vertical alignment
        val caretVisualPosition = editor.caretModel.visualPosition
        val caretPoint = editor.visualPositionToXY(caretVisualPosition)
        
        // Position popup:
        // - X: Left edge of visible area with some padding
        // - Y: At caret line level, adjusted for scroll
        val popupHeight = JBUI.scale(160) // Approximate popup height
        
        val leftEdgeX = editorLocationOnScreen.x + scrollPane.x + JBUI.scale(20)
        
        // Vertical position: caret line, but ensure it's visible
        val caretScreenY = editorLocationOnScreen.y + caretPoint.y - editor.scrollingModel.verticalScrollOffset
        val adjustedY = caretScreenY.coerceIn(
            editorLocationOnScreen.y + JBUI.scale(10),
            editorLocationOnScreen.y + editorBounds.height - popupHeight - JBUI.scale(10)
        )
        
        // Show at calculated position
        val point = Point(leftEdgeX, adjustedY)
        popup.setLocation(point)
        popup.showInFocusCenter()
        
        // Immediately reposition (showInFocusCenter might override position)
        SwingUtilities.invokeLater {
            popup.setLocation(point)
        }
    }
}

