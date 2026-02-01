package com.github.recognized.intellijaiinlinemodify.ui

import com.github.recognized.intellijaiinlinemodify.MyBundle
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBUI
import java.awt.*
import java.awt.event.ActionListener
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.geom.RoundRectangle2D
import javax.swing.*
import javax.swing.border.EmptyBorder

/**
 * Stylish popup that appears on the right side of the editor for entering prompts.
 * Features a modern, minimal design with smooth styling.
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
    private val ACCENT = JBColor(
        Color(80, 120, 200),   // Light: blue accent
        Color(110, 160, 255)    // Dark: bright blue accent
    )

    fun show(editor: Editor, onSubmit: (String) -> Unit) {
        val textField = createTextField()
        val panel = createStyledPanel(textField)
        
        val popup = JBPopupFactory.getInstance()
            .createComponentPopupBuilder(panel, textField)
            .setRequestFocus(true)
            .setFocusable(true)
            .setMovable(true)
            .setResizable(false)
            .setCancelOnClickOutside(true)
            .setCancelOnOtherWindowOpen(true)
            .setCancelKeyEnabled(true)
            .createPopup()

        setupKeyListeners(textField, popup, onSubmit)
        showPopupAtRightEdge(popup, editor)
    }

    private fun createTextField(): JBTextField {
        return object : JBTextField() {
            init {
                font = Font("JetBrains Mono", Font.PLAIN, JBUI.scaleFontSize(13f).toInt())
                    .let { f -> if (f.family == "JetBrains Mono") f else Font("Consolas", Font.PLAIN, JBUI.scaleFontSize(13f).toInt()) }
                foreground = TEXT_PRIMARY
                caretColor = ACCENT
                preferredSize = Dimension(JBUI.scale(380), JBUI.scale(36))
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

    private fun createStyledPanel(textField: JBTextField): JPanel {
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
            // Header with icon
            val headerPanel = JPanel().apply {
                layout = BoxLayout(this, BoxLayout.X_AXIS)
                isOpaque = false
                border = JBUI.Borders.empty(0, 0, 10, 0)
                
                // Claude icon/text indicator
                add(JLabel("⚡").apply {
                    font = Font("Segoe UI Emoji", Font.PLAIN, JBUI.scaleFontSize(14f).toInt())
                })
                add(Box.createHorizontalStrut(6))
                add(JLabel(MyBundle.message("popup.title")).apply {
                    font = Font("Segoe UI", Font.BOLD, JBUI.scaleFontSize(13f).toInt())
                        .let { f -> if (f.family == "Segoe UI") f else UIManager.getFont("Label.font").deriveFont(Font.BOLD, JBUI.scaleFontSize(13f).toFloat()) }
                    foreground = TEXT_PRIMARY
                })
                add(Box.createHorizontalGlue())
                
                // Hint text on the right
                add(JLabel("Enter ↵").apply {
                    font = Font("Segoe UI", Font.PLAIN, JBUI.scaleFontSize(11f).toInt())
                        .let { f -> if (f.family == "Segoe UI") f else UIManager.getFont("Label.font").deriveFont(Font.PLAIN, JBUI.scaleFontSize(11f).toFloat()) }
                    foreground = TEXT_HINT
                })
            }
            headerPanel.alignmentX = Component.LEFT_ALIGNMENT
            add(headerPanel)
            
            // Text field
            textField.alignmentX = Component.LEFT_ALIGNMENT
            add(textField)
            
            // Bottom hint
            val hintLabel = JLabel("Describe what you want Claude to do").apply {
                font = Font("Segoe UI", Font.ITALIC, JBUI.scaleFontSize(11f).toInt())
                    .let { f -> if (f.family == "Segoe UI") f else UIManager.getFont("Label.font").deriveFont(Font.ITALIC, JBUI.scaleFontSize(11f).toFloat()) }
                foreground = TEXT_HINT
                border = JBUI.Borders.empty(8, 2, 0, 0)
                alignmentX = Component.LEFT_ALIGNMENT
            }
            add(hintLabel)
        }
    }

    private fun setupKeyListeners(
        textField: JBTextField,
        popup: JBPopup,
        onSubmit: (String) -> Unit
    ) {
        // Use ActionListener for Enter key - this is the standard Swing way
        // and works reliably in IntelliJ popups where KeyListener may not receive Enter events
        textField.addActionListener(ActionListener {
            val text = textField.text.trim()
            if (text.isNotEmpty()) {
                popup.closeOk(null)
                onSubmit(text)
            }
        })
        
        // Keep KeyListener only for Escape handling
        textField.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_ESCAPE) {
                    popup.cancel()
                }
            }
        })
    }

    private fun showPopupAtRightEdge(popup: JBPopup, editor: Editor) {
        val editorComponent = editor.component
        val scrollPane = editor.scrollingModel.visibleArea
        
        // Calculate position at right edge of the editor
        val editorBounds = editorComponent.bounds
        val editorLocationOnScreen = editorComponent.locationOnScreen
        
        // Get caret Y position for vertical alignment
        val caretVisualPosition = editor.caretModel.visualPosition
        val caretPoint = editor.visualPositionToXY(caretVisualPosition)
        
        // Position popup:
        // - X: Right edge of visible area minus popup width (with some padding)
        // - Y: At caret line level, adjusted for scroll
        val popupWidth = JBUI.scale(420)  // Approximate popup width
        val popupHeight = JBUI.scale(120) // Approximate popup height
        
        val rightEdgeX = editorLocationOnScreen.x + scrollPane.x + scrollPane.width - popupWidth - JBUI.scale(20)
        
        // Vertical position: caret line, but ensure it's visible
        val caretScreenY = editorLocationOnScreen.y + caretPoint.y - editor.scrollingModel.verticalScrollOffset
        val adjustedY = caretScreenY.coerceIn(
            editorLocationOnScreen.y + JBUI.scale(10),
            editorLocationOnScreen.y + editorBounds.height - popupHeight - JBUI.scale(10)
        )
        
        // Show at calculated position
        val point = Point(rightEdgeX, adjustedY)
        popup.setLocation(point)
        popup.showInFocusCenter()
        
        // Immediately reposition (showInFocusCenter might override position)
        SwingUtilities.invokeLater {
            popup.setLocation(point)
        }
    }
}

