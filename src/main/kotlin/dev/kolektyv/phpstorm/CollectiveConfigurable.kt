package dev.kolektyv.phpstorm

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.util.ThrowableComputable
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPasswordField
import com.intellij.ui.components.JBTextField
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.FormBuilder
import java.awt.FlowLayout
import java.util.concurrent.Callable
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * Settings → Tools → Колектив: server URL (in [CollectiveSettings]) and API token (in PasswordSafe via
 * [CollectiveToken]). The token field starts empty: an empty field keeps the stored token.
 *
 * Apply order: every Apply runs on one serial thread ([tokenWriter]) and Apply waits for it under a modal progress.
 * So an older write never overrides a newer Apply, a failed write throws [ConfigurationException] (the dialog stays
 * open and keeps the entered values), and «Токен збережено» appears only after the write succeeded.
 */
class CollectiveConfigurable : Configurable {
    private var panel: JPanel? = null
    private val urlField = JBTextField()
    private val tokenField = JBPasswordField()
    private val tokenState = JBLabel()
    private val testResult = JBLabel()
    private val languageBox = ComboBox((listOf(I18n.AUTO) + I18n.LANGUAGES.map { it.first }).toTypedArray()).apply {
        renderer = SimpleListCellRenderer.create { label, code, _ ->
            label.text = when (code) {
                null -> ""
                I18n.AUTO -> I18n.message("settings.language_auto", I18n.LANGUAGES.first { it.first == I18n.systemLanguage() }.second)
                else -> I18n.LANGUAGES.first { it.first == code }.second
            }
        }
    }
    private var clearToken = false
    /** Id of the last «Перевірити з'єднання» request (EDT only); an older result or one from before an Apply is dropped. */
    private var testSeq = 0L

    override fun getDisplayName(): String = I18n.message("product.name")

    override fun createComponent(): JComponent {
        val testButton = JButton(I18n.message("settings.test")).apply { addActionListener { testConnection() } }
        val appButton = JButton(I18n.message("settings.connect_app")).apply { addActionListener { connectToApp() } }
        val clearButton = JButton(I18n.message("settings.delete_token")).apply {
            addActionListener {
                clearToken = true
                tokenField.text = ""
                tokenState.text = I18n.message("settings.token_will_delete")
            }
        }
        val buttons = JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
            add(appButton)
            add(testButton)
            add(clearButton)
        }
        val p = FormBuilder.createFormBuilder()
            .addLabeledComponent(I18n.message("settings.url"), urlField)
            .addLabeledComponent(I18n.message("settings.token"), tokenField)
            .addComponentToRightColumn(tokenState)
            .addComponentToRightColumn(JBLabel(I18n.message("settings.hint_app")))
            .addComponentToRightColumn(JBLabel(I18n.message("settings.hint_server")))
            .addComponent(buttons)
            .addLabeledComponent(I18n.message("settings.language"), languageBox)
            .addComponentToRightColumn(JBLabel(I18n.message("settings.language_hint")))
            .addComponent(testResult)
            .addComponentFillVertically(JPanel(), 0)
            .panel
        panel = p
        return p
    }

    override fun isModified(): Boolean =
        urlField.text.trim() != CollectiveSettings.getInstance().serverUrl || tokenField.password.isNotEmpty() || clearToken ||
            languageBox.item != CollectiveSettings.getInstance().language

    override fun apply() {
        val url = urlField.text.trim().ifBlank { CollectiveSettings.DEFAULT_URL }
        if (ServerOrigin.of(url) == null) {
            throw ConfigurationException(I18n.message("settings.url_invalid"))
        }
        val newToken = String(tokenField.password)
        val remove = clearToken
        val writeToken = newToken.isNotBlank() || remove
        val token = if (remove && newToken.isBlank()) null else newToken
        val urlChanged = url != CollectiveSettings.getInstance().serverUrl
        // PasswordSafe can block: the write (bound to the origin of [url]) runs off the EDT on the serial
        // [tokenWriter]. Apply waits for it under a modal progress, so the Settings transaction completes only
        // after the write finished, and no form edit can happen while it runs. URL-only applies pass through the
        // same serial thread, so they are ordered after any earlier credential write.
        val failed = ProgressManager.getInstance().runProcessWithProgressSynchronously(
            ThrowableComputable<Boolean, RuntimeException> {
                tokenWriter.submit(Callable {
                    if (writeToken) {
                        try {
                            CollectiveToken.set(url, token)
                        } catch (_: RuntimeException) {
                            return@Callable true
                        }
                    }
                    // Publish the URL only after the write succeeded: a poll never pairs the new URL with a stale
                    // token. A new URL or token bumps the connection generation now, so a result fetched with the
                    // old token is dropped also before any poll reads the new settings.
                    // a URL typed by hand: stop following the desktop app's connect file
                    if (url != CollectiveSettings.getInstance().serverUrl) CollectiveSettings.getInstance().followApp = false
                    CollectiveConnection.applied(url, tokenChanged = writeToken)
                    false
                }).get()
            },
            I18n.message("settings.saving"),
            false,
            null,
        )
        if (failed) {
            // The form keeps the entered values (and the pending removal); the dialog stays open with this error.
            throw ConfigurationException(I18n.message("settings.save_failed"))
        }
        // Only after the URL and the token are saved: a failed Apply changes nothing, the language included.
        (languageBox.item as String?)?.let { CollectiveSettings.getInstance().language = it }
        if (writeToken || urlChanged) {
            // New credentials: a pending or shown test result belongs to the old ones.
            testSeq++
            testResult.text = ""
        }
        if (writeToken) {
            tokenField.text = ""
            clearToken = false
            tokenState.text = if (token != null) I18n.message("settings.token_saved") else I18n.message("settings.token_deleted")
        }
    }

    override fun reset() {
        val url = CollectiveSettings.getInstance().serverUrl
        urlField.text = url
        languageBox.item = CollectiveSettings.getInstance().language
        tokenField.text = ""
        clearToken = false
        testResult.text = ""
        val modality = panel?.let { ModalityState.stateForComponent(it) } ?: ModalityState.any()
        ApplicationManager.getApplication().executeOnPooledThread {
            val has = !CollectiveToken.get(url).isNullOrBlank()
            ApplicationManager.getApplication().invokeLater({
                tokenState.text = if (has) I18n.message("settings.token_kept") else I18n.message("settings.token_none")
            }, modality)
        }
    }

    /** Calls `GET /api/v1/status` off the EDT with the values of the form. */
    private fun testConnection() {
        val url = urlField.text.trim().ifBlank { CollectiveSettings.DEFAULT_URL }
        val typed = String(tokenField.password).trim()
        val clear = clearToken
        val modality = panel?.let { ModalityState.stateForComponent(it) } ?: ModalityState.any()
        val seq = ++testSeq
        val gen = CollectiveConnection.generations.current
        testResult.text = I18n.message("settings.testing")
        ApplicationManager.getApplication().executeOnPooledThread {
            val text = try {
                // A saved token is used only for its own origin: the token of server A never goes to server B.
                val token = typed.ifBlank { if (clear) null else CollectiveToken.get(url) }
                val status = CollectiveApi(url, token).status()
                I18n.message("settings.test_ok", status.activeTasks.size, status.openQuestions)
            } catch (e: CollectiveApiException) {
                I18n.message("error.prefix", e.message)
            } catch (e: RuntimeException) {
                I18n.message("error.prefix", I18n.message("error.unexpected"))
            }
            ApplicationManager.getApplication().invokeLater({
                // A newer test or an Apply of new credentials made this result stale: never show it.
                if (seq != testSeq) return@invokeLater
                testResult.text = if (CollectiveConnection.generations.isCurrent(gen)) text else ""
            }, modality)
        }
    }

    /** One click: finds the running desktop app (its connect file, also inside WSL), saves its URL and token, tests. */
    private fun connectToApp() {
        val modality = panel?.let { ModalityState.stateForComponent(it) } ?: ModalityState.any()
        val seq = ++testSeq
        testResult.text = I18n.message("settings.searching")
        ApplicationManager.getApplication().executeOnPooledThread {
            val found = DesktopLink.discover()
            val text = if (found == null) {
                I18n.message("settings.app_not_found")
            } else try {
                // the same serial writer as Apply: credential writes keep their order
                tokenWriter.submit(Callable { DesktopLink.connect(found) }).get()
                val status = CollectiveApi(found.url, found.token).status()
                I18n.message("settings.app_ok", found.url, status.activeTasks.size, status.openQuestions)
            } catch (e: CollectiveApiException) {
                I18n.message("settings.app_error", e.message)
            } catch (e: Exception) {
                I18n.message("app.connect_failed", e.message)
            }
            ApplicationManager.getApplication().invokeLater({
                if (seq != testSeq) return@invokeLater
                testResult.text = text
                if (found != null) {
                    urlField.text = CollectiveSettings.getInstance().serverUrl
                    tokenField.text = ""
                    clearToken = false
                    tokenState.text = I18n.message("settings.app_token_saved")
                }
            }, modality)
        }
    }

    override fun disposeUIResources() {
        panel = null
    }

    private companion object {
        /** Serial thread for the PasswordSafe writes of all Settings dialogs: writes keep the Apply order. */
        val tokenWriter = AppExecutorUtil.createBoundedApplicationPoolExecutor("Kolektyv token write", 1)
    }
}
