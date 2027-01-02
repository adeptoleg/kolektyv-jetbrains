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

    /**
     * The body of a decision on the [shown] node. It names what the user saw: the occurrence of the status, and for accept / retry
     * also the changed check that waits ([nodeQuestion] shows it). The server refuses a decision about anything else. What the
     * card did not have (an older server) is not sent.
     */
    fun nodeBody(decision: String, reason: String, shown: NodeInfo): Map<String, Any> =
        mapOf<String, Any>("decision" to decision, "reason" to reason) +
            (shown.statusRev?.let { mapOf("status_rev" to it) } ?: emptyMap()) +
            (shown.verifyRev?.takeIf { namesCheck(decision) }?.let { mapOf("verify_rev" to it) } ?: emptyMap())

    /** The server takes at most this many characters of a reason. */
    const val MAX_REASON = 2000

    /**
     * A role reads the reason and works by it: the planner — of a rejected plan, the worker — of a step to repeat. The user writes it.
     * Nobody works by the reason of the other decisions ([CollectiveApi.DEFAULT_REASON] goes there).
     */
    fun needsReason(decision: String): Boolean = decision == REJECT || decision == RETRY

    fun reasonFits(text: String?): Boolean = (text?.trim()?.length ?: 0) in 1..MAX_REASON

    /** Why [decision] on [card] cannot be made now though its status allows it; null — it can. */
    fun refusal(decision: String, card: TaskCard): String? =
        if (decision == APPROVE && card.planWaits && card.plan.criticPending) I18n.message("plan.critic") else null

    /** The question before a decision on the task of [card]; about a plan — with what the approval covers. */
    fun taskQuestion(decision: String, card: TaskCard): String = when (decision) {
        REJECT -> I18n.message("reason.reject", card.title)
        APPROVE -> I18n.message("confirm.task", label(decision), decision, card.title) + "\n\n" + PlanText.summary(card).joinToString("\n")
        else -> I18n.message("confirm.task", label(decision), decision, card.title)
    }

    /** The question before a decision on [node]: with the changed check, when the decision is about it too. */
    fun nodeQuestion(decision: String, node: NodeInfo): String =
        (if (decision == RETRY) I18n.message("reason.retry", node.title) else I18n.message("confirm.node", label(decision), decision, node.title)) +
            (if (node.verifyRev != null && namesCheck(decision)) "\n\n" + I18n.message("confirm.node_check", node.verifyCommand ?: "—") else "")

    /** Retry approves the changed check, accept goes round it; cancel says nothing about it. */
    private fun namesCheck(decision: String) = decision == ACCEPT || decision == RETRY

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
