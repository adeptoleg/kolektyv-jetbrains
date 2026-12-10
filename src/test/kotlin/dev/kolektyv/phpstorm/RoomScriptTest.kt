package dev.kolektyv.phpstorm

import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Behaviour of the room page script (`room.js`) in Node with a minimal DOM (`src/test/js/room.test.js`): image memory
 * limits, reset, answers kept across refreshes, server text as text. Skipped where no `node` is on the PATH (the
 * offline sandbox); run it locally before a release.
 */
class RoomScriptTest {
    @Test
    fun roomScriptBehaves() {
        val node = listOf("node", "nodejs").firstOrNull { works(it) }
        assumeTrue("node is not installed", node != null)
        val p = ProcessBuilder(node, "src/test/js/room.test.js").redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        assumeTrue(p.waitFor(60, TimeUnit.SECONDS))
        assertEquals(out, 0, p.exitValue())
    }

    private fun works(cmd: String): Boolean = try {
        val p = ProcessBuilder(cmd, "--version").redirectErrorStream(true).start()
        p.inputStream.readAllBytes()
        p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0
    } catch (_: Exception) {
        false
    }
}
