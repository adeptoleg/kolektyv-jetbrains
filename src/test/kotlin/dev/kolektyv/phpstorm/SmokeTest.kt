package dev.kolektyv.phpstorm

import org.junit.Assert.assertEquals
import org.junit.Test

class SmokeTest {
    @Test
    fun toolWindowIdIsStable() {
        assertEquals("Kolektyv", CollectiveToolWindowFactory.ID)
    }
}
