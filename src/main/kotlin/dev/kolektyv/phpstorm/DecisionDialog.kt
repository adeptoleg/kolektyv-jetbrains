package dev.kolektyv.phpstorm

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.event.DocumentEvent

/**
 * The question before a decision on a task or a step. Where a role works by the reason ([Decisions.needsReason]), the user
 * writes it here and the decision is not sent without it; the other decisions are a plain yes or no.
 */
class DecisionDialog private constructor(project: Project, decision: String, private val question: String, draft: String) : DialogWrapper(project, true) {
    private val reason = JBTextArea(draft, 6, 60).apply {
        lineWrap = true
        wrapStyleWord = true
    }

    init {
        title = Decisions.label(decision)
        setOKButtonText(Decisions.label(decision))
        init()
        isOKActionEnabled = Decisions.reasonFits(draft)
        reason.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                isOKActionEnabled = Decisions.reasonFits(reason.text)
            }
        })
    }

    override fun getPreferredFocusedComponent(): JComponent = reason

    override fun createCenterPanel(): JComponent = JPanel(BorderLayout(0, JBUI.scale(8))).apply {
        // a text area: the title and the check come from a model, and stay plain text that wraps
        add(JBTextArea(question, 0, 60).apply {
            isEditable = false
            isFocusable = false
            isOpaque = false
            lineWrap = true
            wrapStyleWord = true
        }, BorderLayout.NORTH)
        add(JBScrollPane(reason), BorderLayout.CENTER)
    }

    companion object {
        /**
         * EDT: the reason to send with [decision], or null when the user changed their mind. What the user wrote stays in [drafts]
         * under [key] until the caller removes it after a success: a refused decision does not lose the text.
         */
        fun ask(project: Project, decision: String, question: String, drafts: MutableMap<String, String>, key: String): String? {
            val text = DialogText.plain(question)
            if (!Decisions.needsReason(decision)) {
                val yes = Messages.showYesNoDialog(project, text, I18n.message("product.name"), Messages.getQuestionIcon()) == Messages.YES
                return if (yes) CollectiveApi.DEFAULT_REASON else null
            }
            val dialog = DecisionDialog(project, decision, text, drafts[key] ?: "")
            val ok = dialog.showAndGet()
            drafts[key] = dialog.reason.text
            return if (ok) dialog.reason.text.trim() else null
        }
    }
}
