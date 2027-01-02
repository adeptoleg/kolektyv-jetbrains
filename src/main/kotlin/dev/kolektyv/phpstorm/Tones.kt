package dev.kolektyv.phpstorm

import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.JBColor
import com.intellij.ui.SimpleTextAttributes
import java.awt.Color
import javax.swing.JList
import javax.swing.ListCellRenderer

/** One color for one meaning in the whole plugin: what moves, what is finished, what waits for the user, what failed. */
enum class Tone(val id: String, val color: JBColor) {
    BUSY("busy", JBColor(Color(0x2E62C9), Color(0x6BA4FF))),
    DONE("done", JBColor(Color(0x2B7A3D), Color(0x6CBF7B))),
    WAIT("wait", JBColor(Color(0x96610A), Color(0xE0A94B))),
    FAIL("fail", JBColor(Color(0xC4313B), Color(0xF2777F)));

    companion object {
        /** A status of a task, a step or an item of the plan; null — nothing to notice yet, or an unknown one: it stays gray. */
        fun of(status: String): Tone? = when (status) {
            "active", TaskStatuses.RUNNING, TaskStatuses.PLANNING, "working", "verifying", "reviewing", "replanning" -> BUSY
            TaskStatuses.DONE -> DONE
            TaskStatuses.PLAN_REVIEW, TaskStatuses.PAUSED, "waiting" -> WAIT
            TaskStatuses.FAILED, NODE_BLOCKED -> FAIL
            else -> null
        }

        /**
         * A task in a list: its status in the color, then the title. append() shows plain text, never HTML.
         * Not listCellRenderer { } of the UI DSL: its rows (LcrRow, LcrTextInitParams) are experimental API.
         */
        fun tasks(none: String): ListCellRenderer<TaskSummary?> = object : ColoredListCellRenderer<TaskSummary?>() {
            override fun customizeCellRenderer(l: JList<out TaskSummary?>, v: TaskSummary?, i: Int, selected: Boolean, focus: Boolean) {
                if (v == null) {
                    append(none)
                    return
                }
                append(StatusText.of(v.status), of(v.status)?.let { SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, it.color) } ?: SimpleTextAttributes.GRAYED_ATTRIBUTES)
                append("  " + v.title + (v.project?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""))
            }
        }
    }
}
