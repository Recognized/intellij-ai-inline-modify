package com.github.recognized.intellijaiinlinemodify.ui

import com.github.recognized.intellijaiinlinemodify.MyBundle
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.components.JBTextField
import java.awt.Dimension
import java.awt.event.ActionListener
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import javax.swing.BorderFactory
import javax.swing.JPanel
import javax.swing.border.EmptyBorder

/**
 * Lightweight popup that appears near the caret/selection for entering prompts.
 */
object PromptPopup {

    fun show(editor: Editor, onSubmit: (String) -> Unit) {
        val textField = createTextField()
        val panel = createPanel(textField)
        
        val popup = JBPopupFactory.getInstance()
            .createComponentPopupBuilder(panel, textField)
            .setRequestFocus(true)
            .setFocusable(true)
            .setMovable(false)
            .setResizable(false)
            .setCancelOnClickOutside(true)
            .setCancelOnOtherWindowOpen(true)
            .setCancelKeyEnabled(true)
            .setTitle(MyBundle.message("popup.title"))
            .createPopup()

        setupKeyListeners(textField, popup, onSubmit)
        showPopupAtCaret(popup, editor)
    }

    private fun createTextField(): JBTextField {
        return JBTextField().apply {
            preferredSize = Dimension(400, 30)
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(java.awt.Color(100, 100, 100)),
                EmptyBorder(4, 8, 4, 8)
            )
            toolTipText = MyBundle.message("popup.tooltip")
        }
    }

    private fun createPanel(textField: JBTextField): JPanel {
        return JPanel().apply {
            border = EmptyBorder(8, 8, 8, 8)
            add(textField)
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

    private fun showPopupAtCaret(popup: JBPopup, editor: Editor) {
        val visualPosition = editor.caretModel.visualPosition
        val point = editor.visualPositionToXY(visualPosition)
        
        // Show popup below the caret
        popup.showInBestPositionFor(editor)
    }
}

