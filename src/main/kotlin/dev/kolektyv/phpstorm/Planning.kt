package dev.kolektyv.phpstorm

import com.google.gson.JsonObject
import com.google.gson.JsonParser

/** Something that waits for the user: [kind] — `question`, `plan` or `blocked` (a step of a running task). */
data class PlanningItem(val kind: String, val taskId: String, val task: String, val text: String, val project: String?)

/** A task that does not run yet: a draft, a task in planning, a plan to approve. */
data class PlanningTask(val id: String, val title: String, val status: String, val project: String?)

/** `GET /api/v1/planning`: what waits for the user and what does not run yet (the page «Planning» of the web). */
data class Planning(val waiting: List<PlanningItem>, val tasks: List<PlanningTask>)

object PlanningJson {
    fun parse(json: String): Planning {
        val d = JsonParser.parseString(json).asJsonObject.objOrNull("data") ?: JsonObject()
        fun list(key: String) = d.arr(key).filter { it.isJsonObject }.map { it.asJsonObject }
        return Planning(
            list("waiting").map { PlanningItem(it.str("kind"), it.str("task_id"), it.str("task"), it.str("text"), it.strOrNull("project")) },
            list("tasks").map { PlanningTask(it.str("id"), it.str("title"), it.str("status"), it.strOrNull("project")) },
        )
    }
}

/** The task that a line of the tab «Planning» opens. */
data class TaskRef(val id: String, val title: String)
