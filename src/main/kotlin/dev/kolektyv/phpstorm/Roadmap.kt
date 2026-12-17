package dev.kolektyv.phpstorm

import com.google.gson.JsonObject
import com.google.gson.JsonParser

/** One item of the development plan; [change] — `added` / `changed` in a draft, [suggest] — the status that its tasks suggest. */
data class RoadmapItem(
    val key: String,
    val parent: String?,
    val title: String,
    val status: String,
    val summary: String = "",
    val details: String = "",
    /** Date and text, the oldest first. */
    val history: List<Pair<String, String>> = emptyList(),
    val sources: List<String> = emptyList(),
    val prs: List<Int> = emptyList(),
    val change: String? = null,
    val done: Int = 0,
    val total: Int = 0,
    val suggest: String? = null,
    val tasks: List<PlanningTask> = emptyList(),
    val items: List<RoadmapItem> = emptyList(),
)

/** A version of the plan; [removed] — title and reason of the items that a draft leaves out. */
data class RoadmapVersion(
    val id: String,
    val version: Int,
    val collectedAt: String?,
    val summary: String,
    val removed: List<Pair<String, String>>,
    val items: List<RoadmapItem>,
) {
    /** Every item with its depth, as the tree shows them. */
    fun flat(): List<Pair<Int, RoadmapItem>> {
        fun walk(list: List<RoadmapItem>, depth: Int): List<Pair<Int, RoadmapItem>> = list.flatMap { listOf(depth to it) + walk(it.items, depth + 1) }
        return walk(items, 0)
    }

    fun item(key: String): RoadmapItem? = flat().firstOrNull { it.second.key == key }?.second
}

/** `GET /api/v1/projects/{id}/roadmap`: the [active] plan, the [draft] that waits for the user and the state of the collection. */
data class Roadmap(
    val active: RoadmapVersion?,
    val draft: RoadmapVersion?,
    /** `none` / `collecting` / `nothing` / `submitted` / `failed`. */
    val collect: String,
    val round: Int,
    val error: String?,
    /** Sessions that no collection has read yet. */
    val unread: Int,
    /** The server accepts the mode `older` (kolektyv#146); an older server does not say it: then only [unread] counts. */
    val hasOlder: Boolean,
) {
    val collecting: Boolean get() = collect == "collecting"
}

object RoadmapJson {
    fun parse(json: String): Roadmap {
        val d = JsonParser.parseString(json).asJsonObject.objOrNull("data") ?: JsonObject()
        val c = d.objOrNull("collect") ?: JsonObject()
        return Roadmap(
            d.objOrNull("active")?.let(::version), d.objOrNull("draft")?.let(::version), c.str("state").ifEmpty { "none" }, c.intOrNull("round") ?: 1,
            c.strOrNull("error")?.takeIf { it.isNotBlank() }, d.intOrNull("unread_sessions") ?: 0,
            d.boolOrNull("has_older") ?: ((d.intOrNull("unread_sessions") ?: 0) > 0),
        )
    }

    private fun version(o: JsonObject) = RoadmapVersion(
        o.str("id"), o.intOrNull("version") ?: 0, o.strOrNull("collected_at"), o.str("summary"),
        o.objects("removed").map { it.str("title") to it.str("reason") }, o.objects("items").map(::item),
    )

    private fun item(o: JsonObject): RoadmapItem = RoadmapItem(
        o.str("key"), o.strOrNull("parent")?.takeIf { it.isNotEmpty() }, o.str("title"), o.str("status"), o.str("summary"), o.str("details"),
        o.objects("history").map { it.str("date") to it.str("text") }, o.objects("sources").map { "${it.str("kind")}: ${it.str("ref")}" },
        o.arr("prs").filter { it.isJsonPrimitive }.mapNotNull { it.asString.toIntOrNull() }, o.strOrNull("change"),
        o.intOrNull("done") ?: 0, o.intOrNull("total") ?: 0, o.strOrNull("suggest")?.takeIf { it in RoadmapRules.STATUSES }, o.objects("tasks").map(PlanningJson::task), o.objects("items").map(::item),
    )
}

/** The last answer about the plan: [map] stays after a failure, marked by [error]. */
data class RoadmapState(val map: Roadmap? = null, val error: String? = null) {
    fun after(previous: RoadmapState): RoadmapState = if (map == null) copy(map = previous.map) else this
}

/** What a line of the tab «Planning» opens: an item of the plan ([draft] — of the draft, read only) or a task, under an item or beside the plan. */
sealed class RoadmapTarget {
    data class Item(val item: RoadmapItem, val draft: Boolean) : RoadmapTarget()
    data class Work(val task: TaskRef) : RoadmapTarget()
}

/** What the user typed in the form of an item; a null [parent] — the top level. */
data class RoadmapForm(
    val title: String = "",
    val summary: String = "",
    val details: String = "",
    val status: String = "planned",
    val parent: String? = null,
    val note: String = "",
) {
    companion object {
        fun of(i: RoadmapItem) = RoadmapForm(i.title, i.summary, i.details, i.status, i.parent)
    }
}

/** Which items of the approved plan the tab shows; [statuses] null — all of them. [id] is what the settings keep. */
enum class RoadmapFilter(val id: String, private val statuses: Set<String>?) {
    ALL("all", null), OPEN("open", setOf("planned", "active")), ACTIVE("active", setOf("active"));

    fun fits(i: RoadmapItem): Boolean = statuses == null || i.status in statuses

    /** The item fits, or something inside it does: then it stays as the way to that item. */
    fun shows(i: RoadmapItem): Boolean = fits(i) || i.items.any(::shows)

    companion object {
        fun of(id: String?): RoadmapFilter = entries.firstOrNull { it.id == id } ?: ALL
    }
}

/** Pure rules of the development plan and of the tab «Planning» that shows it. */
object RoadmapRules {
    val STATUSES = listOf("planned", "active", "done", "dropped")
    /** The levels that the server accepts. */
    private const val MAX_DEPTH = 4

    fun status(s: String): String = if (s in STATUSES) I18n.message("roadmap.st_$s") else s

    /** [filter] is for the approved plan only: the user decides about a draft and must see all of it. */
    fun tree(s: RoadmapState, filter: RoadmapFilter = RoadmapFilter.ALL): List<SideNode<RoadmapTarget>> = buildList {
        s.error?.let { add(SideNode(I18n.message("error.prefix", it), key = "error")) }
        val m = s.map ?: return@buildList
        if (m.collect == "failed") add(SideNode(I18n.message("roadmap.failed", m.error ?: "—"), key = "failed"))
        m.draft?.let { d ->
            val removed = if (d.removed.isEmpty()) emptyList() else listOf(
                SideNode<RoadmapTarget>(I18n.message("roadmap.removed"), d.removed.size.toString(), kind = SideNode.Kind.GROUP, key = "removed",
                    children = d.removed.mapIndexed { i, (title, reason) -> SideNode(title, reason, key = "removed:$i") }),
            )
            add(SideNode(I18n.message("roadmap.draft", d.version), kind = SideNode.Kind.GROUP, key = "draft", children = removed + d.items.map { node(it, true) }))
        }
        m.active?.let { a -> add(SideNode(I18n.message("roadmap.active", a.version), kind = SideNode.Kind.GROUP, key = "active", children =
            a.items.filter(filter::shows).map { node(it, false, filter) }.ifEmpty { if (a.items.isEmpty()) emptyList() else listOf(SideNode(I18n.message("roadmap.filter_none"), key = "filter_none")) })) }
    }

    /**
     * The whole tab: what waits for the user, the plan with the tasks of its items, then the tasks that belong to no item
     * — a task stands once, with its state from the newest list of tasks: the plan is read less often and can be old.
     * Without a plan the tasks stand at the top level. A task of an item that [filter] hides is hidden with it: it is
     * not one of the «other» tasks.
     */
    fun planning(s: RoadmapState, p: PlanningState, everyProject: Boolean = false, filter: RoadmapFilter = RoadmapFilter.ALL): List<SideNode<RoadmapTarget>> {
        fun ids(t: PlanningTask): List<String> = listOf(t.id) + t.iterations.flatMap(::ids)
        val shown = s.map?.active?.flat().orEmpty().flatMap { (_, i) -> i.tasks.flatMap(::ids) }.toSet()
        val (first, tasks) = SideRules.planning(p.without(shown), everyProject).partition { it.key in setOf("failed", "old", "waiting") }
        val rest = tasks.map(::wrap)
        val hasPlan = s.map?.active != null || s.map?.draft != null
        val none = when {
            everyProject -> "scope.one_project"
            s.map != null && !hasPlan && !s.map.collecting -> "roadmap.none"
            else -> null
        }
        return first.map(::wrap) + tree(withTasks(s, p), filter) + listOfNotNull(none?.let { SideNode(I18n.message(it), key = "none") }) +
            if (hasPlan && rest.isNotEmpty()) listOf(SideNode(I18n.message("planning.other"), kind = SideNode.Kind.GROUP, key = "other", children = rest)) else rest
    }

    /** The plan with the tasks as [p] knows them now; after a failure of [p] they stay as they are. */
    private fun withTasks(s: RoadmapState, p: PlanningState): RoadmapState {
        val now = (p as? PlanningState.Known)?.planning ?: return s
        fun all(t: PlanningTask): List<PlanningTask> = listOf(t) + t.iterations.flatMap(::all)
        val fresh = (now.tasks + now.active + now.done).flatMap(::all).associateBy { it.id }
        // a list without steps or iterations does not say that there are none
        fun task(t: PlanningTask): PlanningTask = (fresh[t.id] ?: t).let { n ->
            n.copy(steps = n.steps.ifEmpty { t.steps }, iterations = n.iterations.ifEmpty { t.iterations.map(::task) })
        }
        fun item(i: RoadmapItem): RoadmapItem = i.copy(tasks = i.tasks.map(::task), items = i.items.map(::item))
        fun version(v: RoadmapVersion?) = v?.copy(items = v.items.map(::item))
        return s.copy(map = s.map?.let { it.copy(active = version(it.active), draft = version(it.draft)) })
    }

    /** The target keeps the whole item, with the parts that [filter] hides: the actions and the numbers are about all of it. */
    private fun node(i: RoadmapItem, draft: Boolean, filter: RoadmapFilter = RoadmapFilter.ALL): SideNode<RoadmapTarget> {
        val hint = listOfNotNull(
            status(i.status), if (i.items.isEmpty()) null else "${i.done}/${i.total}",
            when (i.change) { "added" -> I18n.message("roadmap.new"); "changed" -> I18n.message("roadmap.changed"); else -> null },
        ).joinToString(" · ")
        return SideNode(i.title, hint, RoadmapTarget.Item(i, draft), i.tasks.map(::work) + i.items.filter(filter::shows).map { node(it, draft, filter) }, key = i.key)
    }

    private fun work(t: PlanningTask): SideNode<RoadmapTarget> = wrap(SideRules.task(t, false))

    private fun wrap(n: SideNode<TaskRef>): SideNode<RoadmapTarget> =
        SideNode(n.text, n.hint, n.open?.let { RoadmapTarget.Work(it) }, n.children.map(::wrap), n.kind, "task:${n.key}")

    /** The read-only page of an item. Every text of a model goes into a fence that it cannot close. */
    fun page(i: RoadmapItem): Page {
        val parts = listOf(
            null to i.title + "\n" + status(i.status) + (if (i.summary.isBlank()) "" else "\n\n" + i.summary),
            "roadmap.details" to i.details,
            "roadmap.history" to i.history.joinToString("\n") { "${it.first}  ${it.second}" },
            "roadmap.sources" to (i.sources + i.prs.map { "PR #$it" }).joinToString("\n"),
        )
        return Page(i.title, parts.filter { it.second.isNotBlank() }.joinToString("\n") { (key, text) ->
            (key?.let { "## ${I18n.message(it)}\n\n" } ?: "") + MarkdownText.fenced(text)
        })
    }

    /** The items that can hold [key] (null — a new item) with their depth: not the item itself and not what is inside it. */
    fun parents(v: RoadmapVersion?, key: String?): List<Pair<Int, RoadmapItem>> {
        val own = key?.let { v?.item(it) }
        fun keys(i: RoadmapItem): Set<String> = i.items.flatMap { keys(it) }.toSet() + i.key
        fun height(i: RoadmapItem): Int = 1 + (i.items.maxOfOrNull(::height) ?: 0)
        val inside = own?.let(::keys).orEmpty()
        val room = MAX_DEPTH - (own?.let(::height) ?: 1)
        return v?.flat().orEmpty().filter { (depth, i) -> i.key !in inside && depth < room }
    }

    /**
     * One change for the server: for an item of the plan only the fields that the user really changed, so a field that
     * somebody else changed meanwhile stays. Null — nothing changed.
     */
    fun change(was: RoadmapItem?, f: RoadmapForm): Map<String, Any>? {
        val fields = linkedMapOf("title" to f.title.trim(), "summary" to f.summary.trim(), "details" to f.details.trim(), "status" to f.status, "parent" to (f.parent ?: ""))
        val note = if (f.note.isBlank()) emptyMap() else mapOf("note" to f.note.trim())
        if (was == null) return mapOf("op" to "add") + fields + note
        val old = mapOf("title" to was.title.trim(), "summary" to was.summary.trim(), "details" to was.details.trim(), "status" to was.status, "parent" to (was.parent ?: ""))
        val changed = fields.filter { (k, v) -> old[k] != v }
        return if (changed.isEmpty() && note.isEmpty()) null else mapOf("op" to "update", "key" to was.key) + changed + note
    }

    /** The server refused the change and the plan was read again: what the user typed stays, the other fields are as they are [now]. */
    fun rebase(was: RoadmapItem, f: RoadmapForm, now: RoadmapItem): RoadmapForm {
        val old = RoadmapForm.of(was)
        val new = RoadmapForm.of(now)
        fun <T> pick(of: (RoadmapForm) -> T): T = if (of(f) == of(old)) of(new) else of(f)
        return RoadmapForm(pick { it.title }, pick { it.summary }, pick { it.details }, pick { it.status }, pick { it.parent }, f.note)
    }

    /** What the user typed, as a page to copy from: the form has no place to come back to. */
    fun typed(f: RoadmapForm): Page = Page(f.title.ifBlank { I18n.message("tab.roadmap") }, listOf(
        "task.title" to f.title, "roadmap.summary" to f.summary, "roadmap.details" to f.details, "roadmap.note" to f.note,
    ).filter { it.second.isNotBlank() }.joinToString("\n") { (key, text) -> "## ${I18n.message(key)}\n\n" + MarkdownText.fenced(text) })

    /** A task is made under an item that has no parts and is not finished. */
    fun canHaveTask(i: RoadmapItem): Boolean = i.items.isEmpty() && (i.status == "planned" || i.status == "active")

    /** Collection modes that the server accepts now; `older` also adds to a draft. */
    fun modes(m: Roadmap?): List<String> = when {
        m == null || m.collecting -> emptyList()
        else -> listOfNotNull(
            "partial".takeIf { m.active != null && m.draft == null },
            "older".takeIf { (m.active != null || m.draft != null) && m.hasOlder },
            "full".takeIf { m.draft == null },
        )
    }
}
