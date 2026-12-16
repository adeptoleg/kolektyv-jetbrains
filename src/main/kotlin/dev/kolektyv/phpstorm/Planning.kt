package dev.kolektyv.phpstorm

import com.google.gson.JsonObject
import com.google.gson.JsonParser

/** Something that waits for the user: [kind] — `question`, `plan` or `blocked` (a step of a running task). */
data class PlanningItem(val kind: String, val taskId: String, val task: String, val text: String, val project: String?)

/** A step (node) of a task; [steps] — the parts of a step that the replanner split. */
data class PlanningStep(val id: String, val title: String, val status: String, val attempts: Int, val steps: List<PlanningStep>)

/** A task with its [steps]; [iterations] — the tasks that followed the review of this one. */
data class PlanningTask(
    val id: String,
    val title: String,
    val status: String,
    val project: String?,
    val steps: List<PlanningStep> = emptyList(),
    val iterations: List<PlanningTask> = emptyList(),
)

/**
 * `GET /api/v1/planning` (the page «Planning» of the web): what waits for the user, the [tasks] that do not run yet, the
 * [active] ones (running, paused, failed) and the [done] ones; [truncated] — the server has older tasks too. An older
 * server sends only the first two lists.
 */
data class Planning(
    val waiting: List<PlanningItem>,
    val tasks: List<PlanningTask>,
    val active: List<PlanningTask> = emptyList(),
    val done: List<PlanningTask> = emptyList(),
    val truncated: Boolean = false,
)

object PlanningJson {
    fun parse(json: String): Planning {
        val d = JsonParser.parseString(json).asJsonObject.objOrNull("data") ?: JsonObject()
        fun list(key: String) = d.objects(key)
        return Planning(
            list("waiting").map { PlanningItem(it.str("kind"), it.str("task_id"), it.str("task"), it.str("text"), it.strOrNull("project")) },
            list("tasks").map(::task), list("active").map(::task), list("done").map(::task),
            d.get("work_truncated")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false,
        )
    }

    private fun JsonObject.objects(key: String): List<JsonObject> = arr(key).filter { it.isJsonObject }.map { it.asJsonObject }

    private fun task(o: JsonObject): PlanningTask = PlanningTask(
        o.str("id"), o.str("title"), o.str("status"), o.strOrNull("project"), o.objects("steps").map(::step), o.objects("iterations").map(::task),
    )

    private fun step(o: JsonObject): PlanningStep =
        PlanningStep(o.str("id"), o.str("title"), o.str("status"), o.intOrNull("attempts") ?: 0, o.objects("steps").map(::step))
}

/** The task that a line of the tab «Planning» opens, its [status] when the line knows it, and the [step] of the line. */
data class TaskRef(val id: String, val title: String, val status: String? = null, val step: String? = null)

/** What the Collective knows about one step: `nodes[]` of `GET /api/v1/tasks/{id}` and the last events of the step. */
data class StepDetails(val info: PlanningStep, val goal: String, val doneWhen: String, val check: String, val events: List<FeedEvent>)

/** Pure: the read-only page of a step. Every text of a model goes into a fence that it cannot close. */
object StepPage {
    /** Null — the task has no such step any more. */
    fun parse(taskJson: String, stepId: String, events: List<FeedEvent>): StepDetails? {
        val root = JsonParser.parseString(taskJson).asJsonObject
        val o = (root.objOrNull("data") ?: root).arr("nodes").filter { it.isJsonObject }.map { it.asJsonObject }.firstOrNull { it.str("id") == stepId } ?: return null
        return StepDetails(PlanningStep(stepId, o.str("title"), o.str("status"), o.intOrNull("attempts") ?: 0, emptyList()),
            o.str("goal"), o.str("definition_of_done"), o.str("verify_command"), events)
    }

    fun page(s: StepDetails): Page {
        val parts = listOf(
            null to I18n.message("card.node", "#", s.info.title, s.info.status, s.info.attempts),
            "task.goal" to s.goal, "step.done_when" to s.doneWhen, "step.check" to s.check,
            "step.events" to s.events.joinToString("\n") { "${it.createdAt?.take(16)?.replace('T', ' ') ?: ""}  ${it.actorRole.ifBlank { it.actor }}  ${it.summary}" },
        )
        return Page(s.info.title, parts.filter { it.second.isNotBlank() }.joinToString("\n") { (key, text) ->
            (key?.let { "## ${I18n.message(it)}\n\n" } ?: "") + MarkdownText.fenced(text)
        })
    }
}
