package dev.kolektyv.phpstorm

import com.intellij.ide.BrowserUtil
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.jcef.JBCefApp
import com.intellij.ui.jcef.JBCefBrowser
import com.intellij.ui.jcef.JBCefBrowserBase
import com.intellij.ui.jcef.JBCefJSQuery
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.handler.CefContextMenuHandlerAdapter
import org.cef.handler.CefLifeSpanHandlerAdapter
import org.cef.handler.CefLoadHandlerAdapter
import org.cef.handler.CefRequestHandlerAdapter
import org.cef.callback.CefContextMenuParams
import org.cef.callback.CefMenuModel
import org.cef.network.CefRequest
import java.awt.BorderLayout
import java.awt.Color
import java.awt.event.HierarchyEvent
import java.beans.PropertyChangeListener
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.Future
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingConstants

/**
 * Editor of the task tabs ([TaskVirtualFile]); registered only with the bundled JCEF plugin (`kolektyv-jcef.xml`).
 * Without a usable JCEF (remote development, disabled browser) the tab shows a short note instead of the room.
 */
class TaskRoomProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile): Boolean = file is TaskVirtualFile

    override fun acceptRequiresReadAction(): Boolean = false

    override fun createEditor(project: Project, file: VirtualFile): FileEditor = TaskRoomEditor(project, file as TaskVirtualFile)

    override fun getEditorTypeId(): String = "kolektyv-task-room"

    override fun getPolicy(): FileEditorPolicy = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

/**
 * The room of one task in an editor tab: a page of the plugin (`resources/kolektyv/room.*`) in the IDE browser.
 *
 * Trust: the page is loaded from a `data:` URL built here and may not navigate anywhere else ([RoomGuard]); its
 * Content-Security-Policy allows only its own inline script and style and `data:` images, so it loads nothing from
 * the network. All server data reaches it as JSON and goes into the DOM as text. The page asks for actions through
 * one bridge query ([RoomRequests] checks each request); the token stays in Kotlin. A decision is confirmed in a
 * dialog of the IDE, not in the page, so nothing in the page can decide alone.
 *
 * Polling: while the tab is showing, the card and the feed of the task every [PollIntervals.SELECTED_MS] on one
 * thread of this editor; a hidden tab issues no request (the tool window or the background poll give the balloons).
 * A new connection generation (settings, app restart) clears the room and restarts the feed.
 */
class TaskRoomEditor(private val project: Project, private val file: TaskVirtualFile) : UserDataHolderBase(), FileEditor {
    private val taskId = file.taskId
    private val root = JPanel(BorderLayout())
    private val browser: JBCefBrowser? = if (JBCefApp.isSupported()) JBCefBrowser.createBuilder().setOffScreenRendering(false).build() else null
    private val query: JBCefJSQuery? = browser?.let { JBCefJSQuery.create(it as JBCefBrowserBase) }
    private val pageUrl: String = RoomPage.dataUrl()
    private val executor = AppExecutorUtil.createBoundedScheduledExecutorService("Kolektyv room", 1)
    @Volatile private var clock: ScheduledFuture<*>? = null
    @Volatile private var job: Future<*>? = null
    @Volatile private var disposed = false
    @Volatile private var showing = false

    // Poll-thread state.
    private var pollConn = 0L
    private var cursor = FeedCursor()

    // EDT state.
    private var pageReady = false
    private var uiConn = 0L
    private var card: TaskCard? = null
    private val events = ArrayDeque<Map<String, Any?>>()
    private val decisionsInFlight = mutableSetOf<String>()
    private val answersInFlight = mutableSetOf<String>()
    /** Reasons of decisions that did not go through (the plan changed, no connection): the next question starts with them. */
    private val reasonDrafts = mutableMapOf<String, String>()
    private var sending = false
    private var status: String? = null

    private val removeConnectionListener = CollectiveConnection.generations.addListener { gen -> ui { resetConnection(gen) } }

    init {
        if (browser == null || query == null) {
            root.add(JBLabel(I18n.message("room.no_browser"), SwingConstants.CENTER), BorderLayout.CENTER)
        } else {
            Disposer.register(this, browser)
            Disposer.register(this, query)
            query.addHandler { raw ->
                RoomRequests.parse(raw)?.let { r -> ui { onRequest(r) } }
                null
            }
            val client = browser.jbCefClient
            client.addRequestHandler(RoomGuard(pageUrl), browser.cefBrowser)
            client.addLifeSpanHandler(object : CefLifeSpanHandlerAdapter() {
                // no pop-up windows: a link of the page goes through the bridge
                override fun onBeforePopup(b: CefBrowser?, f: CefFrame?, url: String?, name: String?): Boolean = true
            }, browser.cefBrowser)
            client.addContextMenuHandler(object : CefContextMenuHandlerAdapter() {
                // copy only (no «view source», «reload», «back»)
                override fun onBeforeContextMenu(b: CefBrowser?, f: CefFrame?, p: CefContextMenuParams?, model: CefMenuModel?) {
                    model?.clear()
                }
            }, browser.cefBrowser)
            client.addLoadHandler(object : CefLoadHandlerAdapter() {
                override fun onLoadEnd(b: CefBrowser?, frame: CefFrame?, code: Int) {
                    if (frame?.isMain != true) return
                    // the only way of the page to the plugin; defined after the load, so no other page gets it
                    b?.executeJavaScript(
                        "window.kolektyvPost=function(payload){" + query.inject("payload") + "};" +
                            "window.kolektyvBridgeReady&&window.kolektyvBridgeReady();",
                        pageUrl, 0,
                    )
                }
            }, browser.cefBrowser)
            browser.loadURL(pageUrl)
            root.add(browser.component, BorderLayout.CENTER)
        }
        // native, above the page: the roles of the task open as an IDE dialog (the page has no forms of its own)
        root.add(JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, JBUI.scale(4), JBUI.scale(2))).apply {
            add(javax.swing.JButton(I18n.message("roles.button")).apply {
                addActionListener { RolesDialog.show(project, taskId, card?.title ?: file.name) }
            })
        }, BorderLayout.NORTH)
        root.addHierarchyListener { e ->
            if (e.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L) onShowing(root.isShowing)
        }
    }

    // ---- FileEditor ----

    override fun getComponent(): JComponent = root
    override fun getPreferredFocusedComponent(): JComponent? = browser?.component
    override fun getName(): String = "Kolektyv"
    override fun setState(state: FileEditorState) {}
    override fun isModified(): Boolean = false
    override fun isValid(): Boolean = !disposed
    override fun getFile(): VirtualFile = file
    override fun addPropertyChangeListener(listener: PropertyChangeListener) {}
    override fun removePropertyChangeListener(listener: PropertyChangeListener) {}

    override fun dispose() {
        disposed = true
        removeConnectionListener()
        clock?.cancel(false)
        job?.cancel(true)
        executor.shutdownNow()
    }

    // ---- visibility (EDT) ----

    private fun onShowing(visible: Boolean) {
        if (disposed || visible == showing) return
        showing = visible
        if (visible) {
            clock = AppExecutorUtil.getAppScheduledExecutorService()
                .scheduleWithFixedDelay(::tick, 0, PollIntervals.SELECTED_MS, TimeUnit.MILLISECONDS)
        } else {
            clock?.cancel(false)
            clock = null
        }
    }

    /** Clock thread: one poll at a time; a busy poll skips this slot. */
    private fun tick() {
        if (disposed || !showing) return
        if (job?.isDone == false) return
        try {
            job = executor.submit(::poll)
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // disposed meanwhile
        }
    }

    private fun pollNow() {
        if (!disposed && showing) AppExecutorUtil.getAppScheduledExecutorService().execute(::tick)
    }

    // ---- polling (room thread) ----

    private fun poll() {
        if (disposed || !showing) return
        val c = try {
            CollectiveConnection.read()
        } catch (e: CredentialReadFailed) {
            ui { setStatus(I18n.message("error.prefix", I18n.message("error.token_read", e.message))) }
            return
        }
        if (c.gen != pollConn) {
            pollConn = c.gen
            cursor = FeedCursor()
        }
        ui { resetConnection(c.gen) }
        if (c.token.isNullOrBlank()) {
            val text = if (CollectiveSettings.getInstance().followApp && DesktopLink.appDown) {
                I18n.message("panel.app_down")
            } else I18n.message("panel.no_token")
            ui { if (isCurrent(c)) setStatus(text) }
            return
        }
        val api = CollectiveApi(c.url, c.token)
        try {
            val fresh = api.task(taskId)
            ui { if (isCurrent(c)) showCard(fresh) }
            val got = mutableListOf<FeedEvent>()
            try {
                var pages = 0
                do {
                    if (disposed || CollectiveConnection.generations.current != c.gen) return
                    val page = api.events(taskId, cursor.after)
                    got += cursor.accept(page)
                    pages++
                } while (page.hasMore && pages < MAX_PAGES_PER_TICK)
            } finally {
                // the cursor moved past the accepted pages: they reach the page also when a later page fails
                val shown = got.toList()
                if (shown.isNotEmpty()) ui { if (isCurrent(c)) appendEvents(shown) }
            }
            ui { if (isCurrent(c)) setStatus(null) }
        } catch (e: CollectiveApiException) {
            ui { if (isCurrent(c)) setStatus(I18n.message("error.prefix", e.message)) }
        } catch (e: RuntimeException) {
            ui { if (isCurrent(c)) setStatus(I18n.message("error.prefix", I18n.message("error.unexpected_with", e.javaClass.simpleName))) }
        }
    }

    // ---- page (EDT) ----

    private fun ui(block: () -> Unit) {
        ApplicationManager.getApplication().invokeLater({ if (!disposed) block() }, project.disposed)
    }

    /** EDT: [c] is still the connection of the room and the newest one, with the URL of the settings. */
    private fun isCurrent(c: Connection): Boolean =
        uiConn == c.gen && CollectiveConnection.generations.isCurrent(c.gen) && CollectiveSettings.getInstance().serverUrl == c.url

    private fun resetConnection(gen: Long) {
        if (gen <= uiConn) return
        uiConn = gen
        card = null
        events.clear()
        decisionsInFlight.clear()
        answersInFlight.clear()
        sending = false
        status = null
        push(mapOf("type" to "reset"))
    }

    private fun push(message: Map<String, Any?>) {
        if (!pageReady) return
        browser?.cefBrowser?.executeJavaScript("window.kolektyv&&window.kolektyv.receive(" + RoomModel.json(message) + ");", pageUrl, 0)
    }

    private fun exists(relative: String) = ProjectFiles.exists(project, relative)

    private fun showCard(fresh: TaskCard) {
        card = fresh
        TaskTabs.retitle(project, file, fresh.title)
        renderCard()
    }

    private fun renderCard() {
        val c = card ?: return
        val view = CardViews.of(c, decisionsInFlight, answersInFlight)
        push(mapOf("type" to "card", "card" to RoomModel.card(view, c, ::exists)))
    }

    private fun appendEvents(fresh: List<FeedEvent>) {
        val mapped = fresh.map { RoomModel.event(it, ::exists) }
        mapped.forEach { events.addLast(it) }
        while (events.size > MAX_EVENTS) events.removeFirst()
        push(mapOf("type" to "events", "events" to mapped))
    }

    private fun setStatus(text: String?) {
        status = text
        push(mapOf("type" to "status", "text" to text))
    }

    private fun action(text: String, error: Boolean) = push(mapOf("type" to "action", "text" to text, "error" to error))

    /** Everything the page needs after a (re)load: texts, theme, the card, the kept events, the status. */
    private fun sendAll() {
        push(mapOf("type" to "init", "texts" to RoomModel.texts(), "theme" to RoomTheme.current(), "max" to MAX_EVENTS))
        renderCard()
        if (events.isNotEmpty()) push(mapOf("type" to "events", "events" to events.toList()))
        push(mapOf("type" to "sending", "on" to sending))
        push(mapOf("type" to "status", "text" to status))
    }

    private fun onRequest(r: RoomRequest) {
        when (r) {
            RoomRequest.Ready -> {
                pageReady = true
                sendAll()
                pollNow()
            }
            RoomRequest.Refresh -> pollNow()
            is RoomRequest.Send -> sendMessage(r.text)
            is RoomRequest.Answer -> answer(r.questionId, r.text)
            is RoomRequest.Decide -> decide(r.key, r.decision)
            is RoomRequest.Open -> if (!ProjectFiles.open(project, r.path, r.line)) action(I18n.message("panel.no_file", r.path), true)
            is RoomRequest.Image -> image(r.path)
            is RoomRequest.Url -> BrowserUtil.browse(r.url)
        }
    }

    private fun image(path: String) {
        val base = project.basePath ?: return
        ApplicationManager.getApplication().executeOnPooledThread {
            val data = RoomImages.dataUri(Path.of(base), path)
            ui { push(mapOf("type" to "image", "path" to path, "data" to data)) }
        }
    }

    // ---- actions (EDT) ----

    private fun sendMessage(text: String) {
        if (sending) return
        sending = true
        push(mapOf("type" to "sending", "on" to true))
        run(I18n.message("done.message"), onSuccess = { push(mapOf("type" to "sent")) }, onFinish = {
            sending = false
            push(mapOf("type" to "sending", "on" to false))
        }) { api, _ -> api.sendMessage(taskId, text) }
    }

    private fun answer(questionId: String, text: String) {
        val q = card?.openQuestions?.firstOrNull { it.id == questionId } ?: return
        if (!answersInFlight.add(q.id)) return
        renderCard()
        run(I18n.message("done.answer"), onSuccess = { push(mapOf("type" to "answered", "id" to q.id)) }, onFinish = {
            answersInFlight -= q.id
            renderCard()
        }) { api, _ -> api.answer(q.id, text) }
    }

    /** After Yes in an IDE dialog, re-reads the card and sends [decision] only when the server state still allows it. */
    private fun decide(key: String, decision: String) {
        val c = card ?: return
        if (key in decisionsInFlight) return
        val node = c.nodes.firstOrNull { CardViews.nodeKey(it.id) == key }
        val offered = if (key == CardViews.taskKey(c.id)) Decisions.forTask(c.status) else node?.let { Decisions.forNode(it.status) }
        if (offered == null || decision !in offered) return
        if (node == null) Decisions.refusal(decision, c)?.let { return action(it, true) }
        val text = if (node == null) Decisions.taskQuestion(decision, c) else Decisions.nodeQuestion(decision, node)
        val conn = uiConn
        val reason = DecisionDialog.ask(project, decision, text, reasonDrafts, key) ?: return
        // the dialog took its time: the decision belongs to the connection of the click
        if (conn != uiConn || disposed) return
        decisionsInFlight += key
        renderCard()
        run(I18n.message("done.decision"), onSuccess = { reasonDrafts -= key }, onFinish = {
            decisionsInFlight -= key
            renderCard()
        }) { api, ensure ->
            val now = api.task(c.id)
            if (node == null) {
                if (decision !in Decisions.forTask(now.status)) stale()
                Decisions.refusal(decision, now)?.let { throw CollectiveApiException(409, "plan_critic_pending", it) }
                ensure()
                // the plan of the card that the page showed, not of `now`: the server compares
                api.decideTask(c.id, decision, reason, c.planRev)
            } else {
                val n = now.nodes.firstOrNull { it.id == node.id } ?: stale()
                if (decision !in Decisions.forNode(n.status)) stale()
                ensure()
                // the node that the page showed, not `n`: the server compares
                api.decideNode(node, decision, reason)
            }
        }
    }

    private fun stale(): Nothing = throw CollectiveApiException(409, "stale_decision", I18n.message("error.stale_decision"))

    private class Changed : RuntimeException(null, null, false, false)

    /**
     * Runs [call] off the EDT for the connection of the click; the result reaches the page only while that connection
     * is current (a settings change meanwhile drops it: [resetConnection] already cleared the locks).
     */
    private fun run(
        done: String,
        onSuccess: () -> Unit = {},
        onFinish: () -> Unit = {},
        call: (CollectiveApi, ensure: () -> Unit) -> Unit,
    ) {
        val conn = uiConn
        ApplicationManager.getApplication().executeOnPooledThread {
            var c: Connection? = null
            val failure: String? = try {
                val read = CollectiveConnection.read()
                c = read
                if (read.gen != conn) throw Changed()
                call(CollectiveApi(read.url, read.token)) { if (CollectiveConnection.read().gen != conn) throw Changed() }
                null
            } catch (_: Changed) {
                // a newer connection: [resetConnection] already freed the locks of this one
                return@executeOnPooledThread
            } catch (e: CredentialReadFailed) {
                // no new generation here, so nothing else frees the locks: free them now and say why
                val text = I18n.message("error.token_read", e.message)
                ui {
                    if (uiConn != conn || !CollectiveConnection.generations.isCurrent(conn)) return@ui
                    onFinish()
                    action(text, true)
                }
                return@executeOnPooledThread
            } catch (e: CollectiveApiException) {
                e.message
            } catch (e: RuntimeException) {
                I18n.message("error.unexpected")
            }
            val read = c ?: return@executeOnPooledThread
            ui {
                if (!isCurrent(read)) return@ui
                onFinish()
                if (failure == null) onSuccess()
                action(failure ?: done, failure != null)
                pollNow()
            }
        }
    }

    companion object {
        const val MAX_EVENTS = 1000
        private const val MAX_PAGES_PER_TICK = 10
    }
}

/**
 * Navigation rule of the room browser: only the page itself ([pageUrl], not a user click) loads; a click on an
 * http(s) link never navigates the room (the page sends it through the bridge, this is the second line).
 */
class RoomGuard(private val pageUrl: String) : CefRequestHandlerAdapter() {
    override fun onBeforeBrowse(b: CefBrowser?, frame: CefFrame?, request: CefRequest?, userGesture: Boolean, isRedirect: Boolean): Boolean =
        !RoomNavigation.allowed(request?.url, pageUrl, userGesture, isRedirect)
}

/** Pure navigation rule of [RoomGuard]. */
object RoomNavigation {
    fun allowed(url: String?, pageUrl: String, userGesture: Boolean, isRedirect: Boolean): Boolean =
        url == pageUrl && !userGesture && !isRedirect
}

/** The room page: `room.html` with its style and script inlined, as a `data:` URL (no file, no network). */
object RoomPage {
    private val html: String by lazy { build() }

    fun dataUrl(): String = "data:text/html;charset=utf-8;base64," +
        Base64.getEncoder().encodeToString(html.toByteArray(Charsets.UTF_8))

    private fun resource(name: String): String =
        RoomPage::class.java.getResourceAsStream("/kolektyv/$name")?.use { it.readBytes().toString(Charsets.UTF_8) }
            ?: error("missing resource kolektyv/$name")

    /**
     * The page with its style and script; [nonce] (random per IDE run) is the only inline script and style the CSP of
     * the page allows. The resources are ours and contain no placeholder, so one pass of each replacement is enough.
     */
    internal fun build(
        page: String = resource("room.html"),
        css: String = resource("room.css"),
        js: String = resource("room.js"),
        nonce: String = newNonce(),
    ): String = page.replace("%NONCE%", nonce).replace("/*ROOM_CSS*/", css).replace("/*ROOM_JS*/", js)

    private fun newNonce(): String {
        val bytes = ByteArray(18)
        java.security.SecureRandom().nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }
}

/** Colors and font of the IDE theme for the page (CSS custom properties). */
object RoomTheme {
    fun current(): Map<String, String> = mapOf(
        "bg" to hex(UIUtil.getPanelBackground()),
        "fg" to hex(UIUtil.getLabelForeground()),
        "muted" to hex(UIUtil.getContextHelpForeground()),
        "border" to hex(JBColor.border()),
        "link" to hex(JBUI.CurrentTheme.Link.Foreground.ENABLED),
        "error" to hex(JBColor.RED),
        "field" to hex(UIUtil.getTextFieldBackground()),
        "accent" to hex(JBUI.CurrentTheme.Focus.focusColor()),
        "font" to UIUtil.getLabelFont().family,
        "size" to UIUtil.getLabelFont().size.toString() + "px",
    ) + Tone.entries.associate { it.id to hex(it.color) }

    private fun hex(c: Color): String = String.format("#%02x%02x%02x", c.red, c.green, c.blue)
}
