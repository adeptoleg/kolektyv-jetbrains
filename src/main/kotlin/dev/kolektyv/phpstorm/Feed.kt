package dev.kolektyv.phpstorm

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Feed cursor of one task. Starts at `after = 0`; each page moves it to `cursor.last_id`.
 * Not thread-safe: use it from one thread (the poll executor).
 */
class FeedCursor(after: Long = 0L) {
    var after: Long = after
        private set

    /** Returns the events of [page] that are newer than the cursor, oldest first, and moves the cursor. */
    fun accept(page: FeedPage): List<FeedEvent> {
        val fresh = page.events.filter { it.id > after }.sortedBy { it.id }
        val newest = maxOf(page.lastId ?: after, fresh.lastOrNull()?.id ?: after)
        if (newest > after) after = newest
        return fresh
    }
}

/** Task picker order: active tasks first, then the recent done tasks. */
object TaskPicker {
    const val RECENT_DONE = 5

    fun entries(active: List<TaskSummary>, done: List<TaskSummary>, recentDone: Int = RECENT_DONE): List<TaskSummary> {
        val activeIds = active.map { it.id }.toSet()
        return active + done.filter { it.id !in activeIds }.take(recentDone)
    }

    /**
     * Every task of the task list response, not trimmed: the task statuses and the balloons use it, so a tracked
     * task that finished is seen also when more than [RECENT_DONE] tasks finished between two task lists.
     */
    fun all(active: List<TaskSummary>, done: List<TaskSummary>): List<TaskSummary> =
        entries(active, done, Int.MAX_VALUE)
}

/** Text of one feed line: time, kind, actor role, summary. */
object FeedFormat {
    private val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")

    fun time(createdAt: String?, zone: ZoneId = ZoneId.systemDefault()): String {
        if (createdAt.isNullOrBlank()) return "--:--:--"
        return try {
            TIME.format(Instant.parse(createdAt).atZone(zone))
        } catch (_: RuntimeException) {
            createdAt
        }
    }

    /** One HTML line; file paths in the summary become links (see [PathLinks]). */
    fun lineHtml(e: FeedEvent, zone: ZoneId = ZoneId.systemDefault(), exists: ((String) -> Boolean)? = null): String =
        "<span style='color:gray'>" + PathLinks.escape(time(e.createdAt, zone)) + "</span> " +
            "<b>" + PathLinks.escape(e.kind) + "</b> · " + PathLinks.escape(e.actorRole) + " — " +
            PathLinks.toHtml(e.summary, exists)
}
