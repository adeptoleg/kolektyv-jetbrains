package dev.kolektyv.phpstorm

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/** Task statuses of the Collective API (`TaskStatus`). */
object TaskStatuses {
    const val PLAN_REVIEW = "plan_review"
    const val RUNNING = "running"
    const val PLANNING = "planning"
    const val PAUSED = "paused"
    const val DONE = "done"
    const val DRAFT = "draft"
    const val FAILED = "failed"
    const val CANCELLED = "cancelled"

    /** Statuses after which a task does not change any more. */
    val TERMINAL = setOf(DONE, FAILED, CANCELLED)

    /** Statuses whose task card is polled also when the task is not selected (see [PollScheduler]). */
    val ACTIVE = setOf(PLANNING, PLAN_REVIEW, RUNNING)
}

/** Node status that needs a human decision. Exists only on nodes. */
const val NODE_BLOCKED = "blocked"

data class TaskSummary(val id: String, val title: String, val status: String, val project: String? = null) {
    val label: String get() = buildString {
        append('[').append(status).append("] ").append(title)
        if (!project.isNullOrBlank()) append(" (").append(project).append(')')
    }
}

/**
 * [statusRev]: `status_rev`, which occurrence of the status this is (a node can be `blocked` twice). [verifyRev]: `verify_rev`, the
 * changed check [verifyCommand] that waits for the user. Null: nothing to name, or an older server.
 */
data class NodeInfo(
    val id: String,
    val title: String,
    val status: String,
    val attempts: Int,
    val statusRev: String? = null,
    val verifyRev: String? = null,
    val verifyCommand: String? = null,
)

/** [createdAt]: ISO-8601 time of the question (`created_at`); null when the server does not send it. */
data class Question(
    val id: String,
    val nodeId: String?,
    val askedBy: String,
    val body: String,
    val status: String,
    val createdAt: String? = null,
)

/** [createdAt]: ISO-8601 time of the task start on the server (`created_at`); null when the server does not send it. */
data class TaskCard(
    val id: String,
    val title: String,
    val status: String,
    val spentUsd: Double,
    val budgetUsd: Double?,
    val nodes: List<NodeInfo>,
    val openQuestions: List<Question>,
    val createdAt: String? = null,
    /** `plan_waits.plan_rev`: the revision of the plan that waits for the decision; null — no plan waits, or an older server. */
    val planRev: Int? = null,
) {
    val summary: TaskSummary get() = TaskSummary(id, title, status)
}

data class FeedEvent(
    val id: Long,
    val kind: String,
    val actorRole: String,
    val actor: String,
    val summary: String,
    val createdAt: String?,
)

data class FeedPage(val events: List<FeedEvent>, val lastId: Long?, val hasMore: Boolean)

/** One page of the task list: [page] of [lastPage] (`meta.current_page` / `meta.last_page`). */
data class TaskPage(val entries: List<TaskSummary>, val page: Int, val lastPage: Int) {
    val hasMore: Boolean get() = page < lastPage
}

/** Pure paging of `GET /api/v1/tasks`. */
object TaskPages {
    /**
     * Reads every page with [fetch] (page number from 1) up to the last reported page and returns all entries.
     * The read stops when a response does not advance the page number (a broken `meta` never makes an endless loop).
     * [beforeEach] runs before each request; its exception stops the read.
     */
    fun all(beforeEach: () -> Unit = {}, fetch: (Int) -> TaskPage): List<TaskSummary> {
        val out = mutableListOf<TaskSummary>()
        var page = 1
        while (true) {
            beforeEach()
            val p = fetch(page)
            out += p.entries
            if (!p.hasMore || p.page < page || p.page == Int.MAX_VALUE) break
            page = p.page + 1
        }
        return out
    }
}

data class StatusInfo(val activeTasks: List<TaskSummary>, val openQuestions: Int, val lastEventId: Long?)

/** Pure parsing of Collective API responses (see docs/samples). */
object CollectiveJson {
    fun parseStatus(json: String): StatusInfo {
        val root = JsonParser.parseString(json).asJsonObject
        val active = root.arr("active_tasks").map { el ->
            val o = el.asJsonObject
            TaskSummary(o.str("id"), o.str("title"), o.str("status"), o.strOrNull("project"))
        }
        return StatusInfo(active, root.intOrNull("open_questions") ?: 0, root.longOrNull("last_event_id"))
    }

    fun parseTaskCard(json: String): TaskCard = taskCard(dataObject(json))

    fun parseTaskList(json: String): List<TaskSummary> = parseTaskPage(json).entries

    /** One page of `GET /api/v1/tasks`; a response without `meta` is the last page. */
    fun parseTaskPage(json: String): TaskPage {
        val root = JsonParser.parseString(json).asJsonObject
        val entries = root.arr("data").map { el ->
            el.asJsonObject.let { TaskSummary(it.str("id"), it.str("title"), it.str("status")) }
        }
        val meta = root.objOrNull("meta")
        val current = meta?.intOrNull("current_page") ?: 1
        val last = meta?.intOrNull("last_page") ?: current
        return TaskPage(entries, current, last)
    }

    fun parseFeedPage(json: String): FeedPage {
        val root = JsonParser.parseString(json).asJsonObject
        val events = root.arr("data").map { el ->
            val o = el.asJsonObject
            FeedEvent(
                id = o.longOrNull("id") ?: 0L,
                kind = o.str("kind"),
                actorRole = o.str("actor_role"),
                actor = o.str("actor"),
                summary = o.str("summary"),
                createdAt = o.strOrNull("created_at"),
            )
        }
        val cursor = root.objOrNull("cursor")
        return FeedPage(events, cursor?.longOrNull("last_id"), cursor?.boolOrNull("has_more") ?: false)
    }

    private fun dataObject(json: String): JsonObject {
        val root = JsonParser.parseString(json).asJsonObject
        return root.objOrNull("data") ?: root
    }

    private fun taskCard(o: JsonObject): TaskCard = TaskCard(
        id = o.str("id"),
        title = o.str("title"),
        status = o.str("status"),
        spentUsd = o.doubleOrNull("spent_usd") ?: 0.0,
        budgetUsd = o.objOrNull("limits")?.doubleOrNull("budget_usd"),
        nodes = o.arr("nodes").map { el ->
            val n = el.asJsonObject
            NodeInfo(n.str("id"), n.str("title"), n.str("status"), n.intOrNull("attempts") ?: 0,
                n.strOrNull("status_rev"), n.strOrNull("verify_rev"), n.strOrNull("verify_command"))
        },
        openQuestions = o.arr("open_questions").map { el ->
            val q = el.asJsonObject
            Question(q.str("id"), q.strOrNull("node_id"), q.str("asked_by"), q.str("body"), q.str("status"), q.strOrNull("created_at"))
        },
        createdAt = o.strOrNull("created_at"),
        planRev = o.objOrNull("plan_waits")?.intOrNull("plan_rev"),
    )
}

private fun JsonObject.value(key: String): JsonElement? = get(key)?.takeUnless { it.isJsonNull }

internal fun JsonObject.strOrNull(key: String): String? =
    value(key)?.takeIf { it.isJsonPrimitive }?.asString

internal fun JsonObject.str(key: String): String = strOrNull(key) ?: ""

/** Reads an integer that the API can send as a number or a numeric string (`cursor.last_id`). */
internal fun JsonObject.longOrNull(key: String): Long? {
    val p = value(key)?.takeIf { it.isJsonPrimitive }?.asJsonPrimitive ?: return null
    return if (p.isNumber) p.asLong else p.asString.trim().toLongOrNull()
}

internal fun JsonObject.intOrNull(key: String): Int? = longOrNull(key)?.toInt()

internal fun JsonObject.doubleOrNull(key: String): Double? {
    val p = value(key)?.takeIf { it.isJsonPrimitive }?.asJsonPrimitive ?: return null
    return if (p.isNumber) p.asDouble else p.asString.trim().toDoubleOrNull()
}

internal fun JsonObject.boolOrNull(key: String): Boolean? =
    value(key)?.takeIf { it.isJsonPrimitive }?.asBoolean

internal fun JsonObject.objOrNull(key: String): JsonObject? = value(key)?.takeIf { it.isJsonObject }?.asJsonObject

internal fun JsonObject.arr(key: String): JsonArray = value(key)?.takeIf { it.isJsonArray }?.asJsonArray ?: JsonArray()

internal fun JsonObject.objects(key: String): List<JsonObject> = arr(key).filter { it.isJsonObject }.map { it.asJsonObject }
