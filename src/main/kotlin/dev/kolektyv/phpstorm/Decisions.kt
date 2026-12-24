package dev.kolektyv.phpstorm

import java.util.Locale

/** Which decisions the tool window offers, and their Ukrainian button labels. */
object Decisions {
    const val PLAN = "plan"
    const val APPROVE = "approve"
    const val REJECT = "reject"
    const val PAUSE = "pause"
    const val RESUME = "resume"
    const val ACCEPT = "accept"
    const val RETRY = "retry"
    const val CANCEL = "cancel"

    /** Task decisions for a task [status]: plan (starts the planner) for a draft; approve / reject only in `plan_review`; pause / resume. */
    fun forTask(status: String): List<String> = when (status) {
        TaskStatuses.DRAFT -> listOf(PLAN)
        TaskStatuses.PLAN_REVIEW -> listOf(APPROVE, REJECT)
        TaskStatuses.RUNNING, TaskStatuses.PLANNING -> listOf(PAUSE)
        TaskStatuses.PAUSED -> listOf(RESUME)
        else -> emptyList()
    }

    /**
     * The body of a task decision. Approve / reject name the plan that the user saw ([shownPlanRev], `plan_waits.plan_rev` of the
     * shown card): the server refuses the decision when the plan changed since. An older server gives no revision and ignores the
     * field, so it is sent only when the card had it; other decisions never carry it (the server refuses it there).
     */
    fun taskBody(decision: String, reason: String, shownPlanRev: Int?): Map<String, Any> =
        mapOf<String, Any>("decision" to decision, "reason" to reason) +
            (if (shownPlanRev != null && (decision == APPROVE || decision == REJECT)) mapOf("plan_rev" to shownPlanRev) else emptyMap())

    /** What a line of the tab «Planning» offers. A plan is approved in the room of the task, where the user reads it. */
    fun fromTree(status: String?): String? = forTask(status ?: "").firstOrNull { it == PLAN || it == PAUSE || it == RESUME }

    /** Node decisions: accept / retry / cancel only for a `blocked` node. */
    fun forNode(status: String): List<String> =
        if (status == NODE_BLOCKED) listOf(ACCEPT, RETRY, CANCEL) else emptyList()

    fun label(decision: String): String = when (decision) {
        PLAN -> I18n.message("decision.plan")
        APPROVE -> I18n.message("decision.approve")
        REJECT -> I18n.message("decision.reject")
        PAUSE -> I18n.message("decision.pause")
        RESUME -> I18n.message("decision.resume")
        ACCEPT -> I18n.message("decision.accept")
        RETRY -> I18n.message("decision.retry")
        CANCEL -> I18n.message("decision.cancel")
        else -> decision
    }

    /** Spend / budget line of the task header, for example `$2.11 / $3.00`. */
    fun spend(card: TaskCard): String =
        money(card.spentUsd) + " / " + (card.budgetUsd?.let { money(it) } ?: "—")

    private fun money(v: Double) = "$" + String.format(Locale.US, "%.2f", v)
}
