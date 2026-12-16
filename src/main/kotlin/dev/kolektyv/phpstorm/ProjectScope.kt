package dev.kolektyv.phpstorm

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros
import com.intellij.openapi.project.Project
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

/**
 * A project of the Collective (`GET /api/v1/projects`). [repoPath] is the path on the machine of the core; [syncFrom] —
 * the live folder of the user that the core updates its clone from, when there is one.
 */
data class KolektyvProject(val id: String, val slug: String, val name: String, val repoPath: String, val syncFrom: String? = null)

/**
 * Which tasks the IDE project shows.
 * - [Bound]: the tasks of one Collective project (matched by the folder or chosen by the user);
 * - [All]: every task of the server (chosen by the user);
 * - [Unbound]: the folder of the IDE project is no Collective project and nothing was chosen: no tasks.
 */
sealed class Scope {
    data class Bound(val project: KolektyvProject, val chosen: Boolean) : Scope()
    data object All : Scope()
    data object Unbound : Scope()

    /** The `project` query value of `GET /api/v1/tasks` (slug); null for every task. */
    val query: String? get() = (this as? Bound)?.project?.slug

    /** True when the task of Collective project [slug] belongs to this scope (the `project` field of the status). */
    fun admits(slug: String?): Boolean = when (this) {
        is Bound -> slug == project.slug
        All -> true
        Unbound -> false
    }
}

/**
 * Pure match of the IDE project folder to a Collective project by `repo_path`, or by `sync_from`: the Collective can work in
 * a clone while the user has the live folder open. At the same depth `repo_path` wins; a live folder of several projects
 * names none of them.
 *
 * Both sides are compared as real paths when they exist on this machine (symbolic links resolved), else normalized.
 * A Collective project matches when its folder is the IDE folder or a parent of it (the IDE opened a subfolder of
 * the repository); the deepest such folder wins. A linked git worktree (`.git` is a file `gitdir: <main>/.git/worktrees/<n>`)
 * also matches the project of its main repository. Only the `.git` file is read: no git command runs.
 */
object ProjectMatch {
    fun match(
        base: String,
        projects: List<KolektyvProject>,
        real: (Path) -> Path = ::realOrNormal,
        gitFile: (Path) -> String? = ::readGitFile,
    ): KolektyvProject? {
        val dir = path(base)?.let(real) ?: return null
        val candidates = listOfNotNull(dir, inMainRepository(dir, gitFile)?.let(real))
        // several projects for one folder: the user chooses, a wider folder does not answer for them
        return candidates.map { deepest(it, projects, real) }.firstOrNull { it.isNotEmpty() }?.singleOrNull()
    }

    /** The projects of the deepest folder that holds [dir]: one, none, or several that share a live folder. */
    private fun deepest(dir: Path, projects: List<KolektyvProject>, real: (Path) -> Path): List<KolektyvProject> {
        fun holding(folder: (KolektyvProject) -> String?) = projects
            .mapNotNull { p -> folder(p)?.let(::path)?.let(real)?.let { p to it } }
            .filter { (_, root) -> dir.startsWith(root) }
        val own = holding { it.repoPath }.maxByOrNull { (_, root) -> root.nameCount }
        val live = holding { it.syncFrom }
        val depth = live.maxOfOrNull { (_, root) -> root.nameCount } ?: return listOfNotNull(own?.first)
        if (own != null && own.second.nameCount >= depth) return listOf(own.first)
        return live.filter { (_, root) -> root.nameCount == depth }.map { it.first }
    }

    /**
     * [dir] translated into the main repository when it lies in a linked worktree: the nearest folder up from [dir]
     * with a `.git` is the git root; when that `.git` is a worktree file, the same relative path under the main
     * repository (`/w/repo-feature/backend` → `/w/repo/backend`). Null in a main repository or outside git.
     * [gitFile] gives the text of a `.git` file, "" for a `.git` folder and null when there is none.
     */
    fun inMainRepository(dir: Path, gitFile: (Path) -> String? = ::readGitFile): Path? {
        var root: Path? = dir
        while (root != null) {
            val text = gitFile(root.resolve(".git"))
            if (text != null) {
                val main = worktreeMain(root, text) ?: return null
                return main.resolve(root.relativize(dir)).normalize()
            }
            root = root.parent
        }
        return null
    }

    /** The main repository of the linked worktree [dir] whose `.git` file says [text]; null for anything else. */
    fun worktreeMain(dir: Path, text: String): Path? {
        if (text.isEmpty()) return null
        val line = text.lineSequence().firstOrNull { it.startsWith("gitdir:") } ?: return null
        val gitdir = path(line.removePrefix("gitdir:").trim())?.let { if (it.isAbsolute) it else dir.resolve(it) }?.normalize()
            ?: return null
        // <main>/.git/worktrees/<name>
        val worktrees = gitdir.parent ?: return null
        if (worktrees.fileName?.toString() != "worktrees") return null
        val dotGit = worktrees.parent ?: return null
        if (dotGit.fileName?.toString() != ".git") return null
        return dotGit.parent
    }

    private fun path(s: String): Path? = try {
        if (s.isBlank()) null else Path.of(s)
    } catch (_: InvalidPathException) {
        null
    }

    /** The real path of [p]; a part that does not exist yet is kept after the real path of its nearest existing parent. */
    fun realOrNormal(p: Path): Path {
        val abs = p.toAbsolutePath().normalize()
        var existing: Path? = abs
        while (existing != null) {
            try {
                return existing.toRealPath().resolve(existing.relativize(abs)).normalize()
            } catch (_: Exception) {
                existing = existing.parent
            }
        }
        return abs
    }

    /** The text of a small `.git` file (a linked worktree), "" for a `.git` folder or another `.git`, null when absent. */
    private fun readGitFile(p: Path): String? = try {
        when {
            !Files.exists(p, java.nio.file.LinkOption.NOFOLLOW_LINKS) -> null
            Files.isRegularFile(p, java.nio.file.LinkOption.NOFOLLOW_LINKS) && Files.size(p) < 4096 -> Files.readString(p)
            else -> ""
        }
    } catch (_: Exception) {
        null
    }
}

/** Pure parsing of `GET /api/v1/projects`. */
object ProjectJson {
    fun parse(json: String): List<KolektyvProject> {
        val root = com.google.gson.JsonParser.parseString(json)
        val arr = if (root.isJsonArray) root.asJsonArray else root.asJsonObject.arr("data")
        return arr.filter { it.isJsonObject }.map { el ->
            val o = el.asJsonObject
            KolektyvProject(o.str("id"), o.str("slug"), o.str("name"), o.str("repo_path"), o.strOrNull("sync_from")?.takeIf { it.isNotBlank() })
        }.filter { it.slug.isNotEmpty() }
    }
}

/**
 * The scope of one IDE project ([Scope]): the choice of the user is stored per IDE project (workspace file, not
 * shared through VCS) together with the server origin it was made for; another server starts from the folder match.
 */
@Service(Service.Level.PROJECT)
@State(name = "KolektyvProjectScope", storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])
class ProjectScopes(private val project: Project) : PersistentStateComponent<ProjectScopes.Choice> {
    class Choice {
        /** "" — by the folder; "*" — every task; else the slug of a Collective project. */
        var value: String = ""
        /** [ServerOrigin] of the server the choice belongs to. */
        var origin: String = ""
    }

    private var choice = Choice()

    /** The scope of the last resolution by connection generation (see [resolve]). */
    @Volatile private var resolved: Pair<Long, Scope>? = null

    override fun getState(): Choice = choice

    override fun loadState(state: Choice) {
        choice = state
    }

    /** The scope resolved for connection [gen]; null before the first resolution of that connection. */
    fun current(gen: Long): Scope? = resolved?.takeIf { it.first == gen }?.second

    /**
     * Resolves the scope for connection [c] (poll thread): `GET /api/v1/projects`, then the choice of the user or the
     * folder match. Cached per connection generation until [choose] or [forget].
     */
    fun resolve(api: CollectiveApi, c: Connection): Scope {
        current(c.gen)?.let { return it }
        val scope = decide(api.projects(), c.url)
        resolved = c.gen to scope
        return scope
    }

    private fun decide(projects: List<KolektyvProject>, url: String): Scope {
        val saved = synchronized(this) { choice.value.takeIf { choice.origin == ServerOrigin.of(url) } ?: "" }
        return ScopeRules.decide(saved, projects, project.basePath)
    }

    /** EDT: the user chose [value] ("*", a slug or "" for the folder match) for the server [url]. */
    fun choose(value: String, url: String) {
        synchronized(this) {
            choice.value = value
            choice.origin = ServerOrigin.of(url) ?: ""
        }
        resolved = null
    }

    /** Drops the cached resolution: the next poll asks the server again (a project was added). */
    fun forget() {
        resolved = null
    }

    companion object {
        fun getInstance(project: Project): ProjectScopes = project.getService(ProjectScopes::class.java)
    }
}

/** Pure rule of [ProjectScopes]: the saved choice first, then the folder match. */
object ScopeRules {
    /** A project whose name or slug is [name] (case and spaces ignored as the server slugs it); null — none. */
    fun sameName(projects: List<KolektyvProject>, name: String): KolektyvProject? {
        val slug = slugOf(name)
        return projects.firstOrNull { it.slug == slug || it.name.equals(name.trim(), ignoreCase = true) }
    }

    /** Close to Laravel `Str::slug` for Latin names: lower case, runs of other characters → «-». */
    fun slugOf(name: String): String = name.trim().lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), "-").trim('-')

    const val ALL = "*"

    fun decide(saved: String, projects: List<KolektyvProject>, basePath: String?): Scope {
        if (saved == ALL) return Scope.All
        if (saved.isNotEmpty()) projects.firstOrNull { it.slug == saved }?.let { return Scope.Bound(it, chosen = true) }
        val matched = basePath?.let { ProjectMatch.match(it, projects) }
        return if (matched != null) Scope.Bound(matched, chosen = false) else Scope.Unbound
    }
}

/** What the tool window asks the user to do first (the line above the task picker). */
enum class SetupStep {
    CONNECT_APP, OPEN_SETTINGS, ADD_FOLDER,
    // the folder is a project: what the Collective knows about it ([KnowledgeRules])
    COLLECT_KNOWLEDGE, REVIEW_DRAFTS, OPEN_KNOWLEDGE,
    NONE,
}

/**
 * The state of the link to the server as the last poll saw it. A token alone is not a connection: only a task list the
 * server answered makes it [OK]; a refused token ([REJECTED]) or no answer ([UNREACHABLE]) keeps the way to fix it open.
 */
enum class Link { UNKNOWN, NO_TOKEN, REJECTED, UNREACHABLE, OK }

/** Pure rules of [SetupStep] and [Link]: connect first (to the running app when there is one), then add the folder. */
object Setup {
    fun step(link: Link, appFound: Boolean, scope: Scope?): SetupStep = when (link) {
        Link.NO_TOKEN, Link.REJECTED -> if (appFound) SetupStep.CONNECT_APP else SetupStep.OPEN_SETTINGS
        Link.UNREACHABLE -> SetupStep.OPEN_SETTINGS
        Link.OK -> if (scope == Scope.Unbound) SetupStep.ADD_FOLDER else SetupStep.NONE
        // a scope of this connection means the server already answered its project list (the roster poll may be
        // first): the folder can be added without waiting for the task list
        Link.UNKNOWN -> if (scope == Scope.Unbound) SetupStep.ADD_FOLDER else SetupStep.NONE
    }

    /** «Змінити…» (choose another project) needs the project list of this connection: a list or a scope proves it. */
    fun canChooseScope(link: Link, scope: Scope?): Boolean = link == Link.OK || (link == Link.UNKNOWN && scope != null)

    /**
     * The link after an answer that is not the own task list of the window: the list of the background poll or the
     * knowledge of the project. The server accepted the token, so an unknown link becomes [Link.OK]; a link that a
     * failure set stays until the next task list.
     */
    fun afterAnswer(previous: Link): Link = if (previous == Link.UNKNOWN) Link.OK else previous

    /**
     * The link after a failed task list: 401/403 — the token was refused; 0 — no answer; any other error (5xx…) says
     * nothing about the token, so the link stays [previous] (only a list the server answered makes it [Link.OK]).
     */
    fun afterFailure(status: Int, previous: Link): Link = when (status) {
        401, 403 -> Link.REJECTED
        0 -> Link.UNREACHABLE
        else -> previous
    }
}

/** The buttons under the setup line of the panel. */
object SetupRow {
    /** In a narrow window a button goes to the next row and the preferred height counts that row (WrapLayout). */
    fun buttons(vararg b: javax.swing.JComponent): javax.swing.JPanel =
        javax.swing.JPanel(com.intellij.util.ui.WrapLayout(java.awt.FlowLayout.LEFT, 4, 2)).apply { b.forEach { add(it) } }
}
