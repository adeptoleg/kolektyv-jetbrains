package dev.kolektyv.phpstorm

import com.intellij.icons.AllIcons
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileEditor.impl.EditorTabTitleProvider
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.DeprecatedVirtualFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.testFramework.LightVirtualFile
import java.util.concurrent.ConcurrentHashMap
import javax.swing.Icon

/**
 * The address of a task tab: `kolektyv://task/<id>`. The id is a ULID of the Collective (26 characters of the
 * Crockford alphabet, lower case as the API sends it); any other path is no task.
 */
object TaskPaths {
    const val PROTOCOL = "kolektyv"
    private const val PREFIX = "task/"
    private val ID = Regex("[0-9a-hjkmnp-tv-z]{26}")

    fun path(taskId: String): String = PREFIX + taskId

    fun url(taskId: String): String = "$PROTOCOL://" + path(taskId)

    /** The task id of [path] (`task/<id>`, also with a leading slash); null for any other path. */
    fun taskId(path: String): String? {
        val p = path.trimStart('/')
        if (!p.startsWith(PREFIX)) return null
        val id = p.removePrefix(PREFIX)
        return id.takeIf { ID.matches(it) }
    }
}

/** File type of the task tabs: binary, so no text editor or indexing ever touches them. */
object TaskFileType : FileType {
    override fun getName(): String = "KolektyvTask"
    override fun getDescription(): String = "Kolektyv task"
    override fun getDefaultExtension(): String = ""
    override fun getIcon(): Icon = AllIcons.Toolwindows.ToolWindowMessages
    override fun isBinary(): Boolean = true
    override fun isReadOnly(): Boolean = true
}

/**
 * One task tab. The file has no content: the editor ([TaskRoomProvider]) shows the room of the task. [title] is the
 * last known task title (tab name); the file name stays the id, so the IDE restores the tab by its URL.
 */
class TaskVirtualFile(val taskId: String) : LightVirtualFile(taskId, TaskFileType, "") {
    @Volatile var title: String? = null

    init {
        isWritable = false
    }

    override fun getFileSystem(): DeprecatedVirtualFileSystem = TaskFileSystem.getInstance() ?: TaskFileSystem.detached
    override fun getPath(): String = TaskPaths.path(taskId)
    override fun getUrl(): String = TaskPaths.url(taskId)
    override fun getPresentableName(): String = TaskTitles.tab(taskId, title)
    override fun isValid(): Boolean = true
    override fun equals(other: Any?): Boolean = other is TaskVirtualFile && other.taskId == taskId
    override fun hashCode(): Int = taskId.hashCode()
}

/** Pure tab title: `#<last 6 of id> <title>`, short enough for a tab. */
object TaskTitles {
    const val MAX = 48

    fun tab(taskId: String, title: String?): String {
        val tag = "#" + taskId.takeLast(6)
        val t = title?.trim()?.replace(Regex("\\s+"), " ").orEmpty()
        if (t.isEmpty()) return tag
        val cut = if (t.length > MAX) t.take(MAX - 1).trimEnd() + "…" else t
        return "$tag $cut"
    }
}

/**
 * Virtual file system `kolektyv://`: makes the task tabs real editor tabs that the IDE reopens after a restart
 * (the editor history keeps the URL, [findFileByPath] gives the file back). Read-only; one file object per task.
 */
class TaskFileSystem : DeprecatedVirtualFileSystem() {
    private val files = ConcurrentHashMap<String, TaskVirtualFile>()

    override fun getProtocol(): String = TaskPaths.PROTOCOL

    override fun findFileByPath(path: String): VirtualFile? = TaskPaths.taskId(path)?.let(::file)

    fun file(taskId: String): TaskVirtualFile = files.computeIfAbsent(taskId) { TaskVirtualFile(it) }

    override fun refresh(asynchronous: Boolean) {}

    override fun refreshAndFindFileByPath(path: String): VirtualFile? = findFileByPath(path)

    override fun isReadOnly(): Boolean = true

    companion object {
        /**
         * The registered `kolektyv://` file system, or null when the registry holds the instance of another class
         * loader: after a plugin update without an IDE restart, tabs and recent files of the old loader stay in memory
         * and a hard cast threw `ClassCastException` (TaskFileSystem cannot be cast to TaskFileSystem) on every
         * recent-files refresh. The descriptor asks for a restart on update; this is the second line.
         */
        fun getInstance(): TaskFileSystem? =
            VirtualFileManager.getInstance().getFileSystem(TaskPaths.PROTOCOL) as? TaskFileSystem

        /** Owner of task files when [getInstance] is null: unregistered, never resolves a path by itself. */
        internal val detached: TaskFileSystem by lazy { TaskFileSystem() }
    }
}

/** Tab title of a task tab (the file name stays the id): the presentable name of [TaskVirtualFile]. */
class TaskTabTitleProvider : EditorTabTitleProvider {
    override fun getEditorTabTitle(project: Project, file: VirtualFile): String? =
        (file as? TaskVirtualFile)?.presentableName
}

/** Opens task tabs. EDT. */
object TaskTabs {
    /** True when task tabs can open: the room editor is registered (the bundled JCEF plugin is enabled). */
    fun available(): Boolean = TaskRoomAvailability.registered

    /** Opens (or selects) the tab of [taskId]; [title] names the tab until the room loads the card. */
    fun open(project: Project, taskId: String, title: String? = null) {
        if (!available() || TaskPaths.taskId(TaskPaths.path(taskId)) == null) return
        val file = (TaskFileSystem.getInstance() ?: return).file(taskId)
        if (!title.isNullOrBlank()) file.title = title
        OpenFileDescriptor(project, file).navigate(true)
    }

    /** Renames the open tab of [taskId] after a card with a new title arrived. EDT. */
    fun retitle(project: Project, file: TaskVirtualFile, title: String) {
        if (file.title == title) return
        file.title = title
        FileEditorManager.getInstance(project).updateFilePresentation(file)
    }
}

/**
 * Whether the optional descriptor `kolektyv-jcef.xml` (the room editor) is loaded: it registers [TaskRoomMarker], a
 * service without JCEF classes, so the check never loads the browser.
 */
object TaskRoomAvailability {
    val registered: Boolean
        get() = com.intellij.openapi.application.ApplicationManager.getApplication()
            ?.getService(TaskRoomMarker::class.java) != null
}

/** Registered only by `kolektyv-jcef.xml`; see [TaskRoomAvailability]. */
class TaskRoomMarker
