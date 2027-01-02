package dev.kolektyv.phpstorm

import java.math.BigDecimal
import java.time.LocalDate

/** A choice about the benefit or the dates of the items; [id] is what the settings keep, [label] — what the user reads. */
interface PlanChoice {
    val id: String
    val label: String
}

/** What the server knows about an item besides its text; a line says it when the order or a filter is about it. */
enum class PlanFact { BENEFIT, SCORE, ADDED, CHANGED }

/**
 * The order of the approved plan. Items without the value stand last, and equal ones stay as in the plan. An order other than
 * [PLAN] is a flat list: inside a tree the best item could stand in a closed section, far from the top.
 */
enum class PlanOrder(override val id: String, val fact: PlanFact?, private val by: Comparator<RoadmapItem>?) : PlanChoice {
    PLAN("plan", null, null),
    BENEFIT("benefit", PlanFact.BENEFIT, highest { it.benefit }),
    /** The benefit divided by the effort, as the server counts it. */
    SCORE("score", PlanFact.SCORE, highest { it.score }),
    ADDED("added", PlanFact.ADDED, highest { it.added }),
    CHANGED("changed", PlanFact.CHANGED, highest { it.changed });

    override val label: String get() = I18n.message("roadmap.order_$id")

    /** [items] come in the order of the plan. */
    fun sort(items: List<RoadmapItem>): List<RoadmapItem> = by?.let(items::sortedWith) ?: items

    companion object {
        fun of(id: String?): PlanOrder = entries.firstOrNull { it.id == id } ?: PLAN
    }
}

private fun <T : Comparable<T>> highest(value: (RoadmapItem) -> T?): Comparator<RoadmapItem> = compareBy(nullsLast(reverseOrder<T>()), value)

/** [min] null — the benefit does not matter; an item without a benefit fits only then. */
enum class PlanBenefit(override val id: String, private val min: Int?) : PlanChoice {
    ANY("any", null), SCORED("scored", 0), HALF("50", 50), HIGH("75", 75);

    override val label: String get() = if (min == null || min == 0) I18n.message("roadmap.benefit_$id") else I18n.message("roadmap.benefit_min", min)

    fun fits(i: RoadmapItem): Boolean = min == null || (i.benefit != null && i.benefit >= min)

    companion object {
        fun of(id: String?): PlanBenefit = entries.firstOrNull { it.id == id } ?: ANY
    }
}

/**
 * Items added or changed in the last [days] days, today included; an item without that date fits only [ANY]. So does one whose
 * date of adding is «that day or earlier» ([RoadmapItem.addedExact]): it can be months old, and the filter promises new items.
 */
enum class PlanPeriod(override val id: String, val fact: PlanFact?, private val days: Int) : PlanChoice {
    ANY("any", null, 0),
    ADDED_7("added7", PlanFact.ADDED, 7), ADDED_30("added30", PlanFact.ADDED, 30),
    CHANGED_7("changed7", PlanFact.CHANGED, 7), CHANGED_30("changed30", PlanFact.CHANGED, 30);

    override val label: String get() = when (fact) {
        PlanFact.ADDED -> I18n.message("roadmap.date_added", days)
        PlanFact.CHANGED -> I18n.message("roadmap.date_changed", days)
        else -> I18n.message("roadmap.date_any")
    }

    /** No upper border: the server can be a time zone ahead of the user, where the next day has begun. */
    fun fits(i: RoadmapItem, today: LocalDate): Boolean {
        if (fact == null) return true
        if (fact == PlanFact.ADDED && !i.addedExact) return false
        val day = (if (fact == PlanFact.ADDED) i.added else i.changed) ?: return false
        return day > today.minusDays(days.toLong())
    }

    companion object {
        fun of(id: String?): PlanPeriod = entries.firstOrNull { it.id == id } ?: ANY
    }
}

/** Pure: how a line says a fact; an unknown one is said too, so that it is not read as zero. */
object PlanFacts {
    fun text(i: RoadmapItem, fact: PlanFact): String = when (fact) {
        PlanFact.BENEFIT -> benefit(i)
        PlanFact.SCORE -> when {
            i.score != null -> I18n.message("roadmap.score_is", BigDecimal.valueOf(i.score).stripTrailingZeros().toPlainString())
            i.benefit != null -> benefit(i) + ", " + I18n.message("roadmap.no_effort")
            else -> benefit(i)
        }
        PlanFact.ADDED -> when {
            i.added == null -> I18n.message("roadmap.added_unknown")
            i.addedExact -> I18n.message("roadmap.added_is", i.added)
            else -> I18n.message("roadmap.added_by", i.added)
        }
        PlanFact.CHANGED -> i.changed?.let { I18n.message("roadmap.changed_is", it) } ?: I18n.message("roadmap.unchanged")
    }

    private fun benefit(i: RoadmapItem): String = i.benefit?.let { I18n.message("roadmap.benefit_is", it) } ?: I18n.message("roadmap.unscored")
}
