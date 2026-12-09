package dev.kolektyv.phpstorm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PanelPollingTest {
    @Test
    fun statusGateFirstRequestOfConnectionDoesNotWait() {
        assertEquals(0L, StatusGate.waitMs(null, 1_000L))
    }

    @Test
    fun statusGateWaitsUntilSixtySeconds() {
        // The scheduler tolerance makes the list due at 59.5 s: the gate waits the rest.
        assertEquals(500L, StatusGate.waitMs(10_000L, 10_000L + 59_500L))
        assertEquals(1L, StatusGate.waitMs(10_000L, 10_000L + 59_999L))
        assertEquals(5_000L, StatusGate.waitMs(10_000L, 10_000L + 55_000L))
        assertEquals(0L, StatusGate.waitMs(10_000L, 10_000L + 60_000L))
        assertEquals(0L, StatusGate.waitMs(10_000L, 10_000L + 61_000L))
    }

    @Test
    fun statusGateClockBackGivesNoWait() {
        assertEquals(0L, StatusGate.waitMs(10_000L, 5_000L))
    }

    @Test
    fun firstVisibleTickReservesTheListAfterTheConnectionReset() {
        // The panel syncs the connection (reset) before it plans: the next tick 5 s later has no list request.
        val s = PollScheduler()
        s.reset()
        assertTrue(s.due(0L, PollMode.WINDOW, null, true, false).taskList)
        assertFalse(s.due(5_000L, PollMode.WINDOW, null, true, false).taskList)
        assertFalse(s.due(55_000L, PollMode.WINDOW, null, true, false).taskList)
    }

    private val a = TaskSummary("a", "Old A", "planning")
    private val b = TaskSummary("b", "Old B", "running")

    @Test
    fun pickerOverridesApplyTheAcceptedCardToTheSameSnapshot() {
        val snapshot = Any()
        val o = PickerOverrides()
        o.record(snapshot, "a", "New A", "plan_review")
        val shown = o.apply(snapshot, listOf(a, b))
        assertEquals(TaskSummary("a", "New A", "plan_review"), shown[0])
        // The other entry is not changed.
        assertEquals(b, shown[1])
    }

    @Test
    fun pickerOverridesAreDroppedByANewerSnapshot() {
        val old = Any()
        val newer = Any()
        val o = PickerOverrides()
        o.record(old, "a", "New A", "plan_review")
        assertEquals(listOf(a, b), o.apply(newer, listOf(a, b)))
        // The old snapshot does not bring the dropped summary back.
        assertEquals(listOf(a, b), o.apply(old, listOf(a, b)))
    }

    @Test
    fun pickerOverridesKeepTheLatestSummaryOfATask() {
        val snapshot = Any()
        val o = PickerOverrides()
        o.record(snapshot, "a", "New A", "plan_review")
        o.record(snapshot, "a", "Newer A", "running")
        assertEquals(TaskSummary("a", "Newer A", "running"), o.apply(snapshot, listOf(a, b))[0])
    }
}
