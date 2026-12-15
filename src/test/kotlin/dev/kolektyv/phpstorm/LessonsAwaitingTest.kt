package dev.kolektyv.phpstorm

import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * Issue #12: a draft the curator passed to the user, behind 200 newer drafts still with the curator, was lost — the
 * plugin asked only `?project=` and the server cut the list at 200 before the plugin picked `awaiting=human`.
 */
class LessonsAwaitingTest {
    private lateinit var server: HttpServer
    private val queries = mutableListOf<Map<String, String>>()

    /** true — a server with kolektyv#112 (`awaiting=human` before the limit); false — an older one that ignores it. */
    @Volatile private var filters = true

    private fun lesson(id: Int, awaiting: String) =
        """{"version_id":$id,"name":"l$id","version":1,"status":"draft","scope":"project","title":"T$id","body":"b","reason":"",""" +
            """"awaiting":"$awaiting","curator_reason":${if (awaiting == "human") "\"thin evidence\"" else "null"},"project":{"id":"01calc","name":"calculacore"}}"""

    /** One project: draft 1 passed to the user (defer), then 200 newer drafts still with the curator; newest first. */
    private val drafts = (201 downTo 2).map { lesson(it, "curator") } + lesson(1, "human")

    @Before
    fun start() {
        I18n.override = "en"
        // та сама адреса, до якої підключається api(): getLoopbackAddress() може дати IPv6 ::1
        server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/api/v1/skills") { ex ->
            val q = (ex.requestURI.rawQuery ?: "").split("&").filter { it.isNotEmpty() }.associate {
                URLDecoder.decode(it.substringBefore("="), StandardCharsets.UTF_8) to URLDecoder.decode(it.substringAfter("=", ""), StandardCharsets.UTF_8)
            }
            synchronized(queries) { queries += q }
            val picked = if (filters && q["awaiting"] == "human") drafts.filter { it.contains("\"awaiting\":\"human\"") } else drafts
            val body = """{"data":[${picked.take(LessonRules.SERVER_LIMIT).joinToString(",")}]}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
    }

    @After
    fun stop() {
        server.stop(0)
        I18n.override = null
    }

    private fun api() = CollectiveApi("http://127.0.0.1:${server.address.port}", "t")

    @Test
    fun theDraftPassedToTheUserIsNotLostBehindTwoHundredNewerOnes() {
        val (mine, status) = LessonRules.shown(api().lessons("01calc"), "01calc")
        assertEquals(listOf(1L), mine.map { it.versionId })
        assertEquals(mapOf("project" to "01calc", "awaiting" to "human"), queries.single())
        assertEquals("thin evidence", mine.single().curatorReason)
        assertNull("nothing missed — no warning", status)
        // the tab «Lessons» lists it and shows the count (SideTabs)
        assertEquals("Lessons (1)", SideRules.title(I18n.message("tab.lessons"), mine.size))
        assertEquals(listOf(1L), SideRules.lessons(mine).map { it.open?.versionId })
    }

    @Test
    fun anOldServerThatIgnoresTheFilterIsToldToBeUpdated() {
        filters = false
        val all = api().lessons("01calc")
        assertEquals(LessonRules.SERVER_LIMIT, all.size)
        assertTrue(LessonRules.mayMissLessons(all))
        val (mine, status) = LessonRules.shown(all, "01calc")
        assertEquals("the local check still keeps the curator's drafts out", emptyList<Long>(), mine.map { it.versionId })
        assertEquals(I18n.message("lessons.maybe_incomplete", 200), status)
        assertTrue(status!!.contains("200") && status.contains("Update Kolektyv"))
    }

    @Test
    fun onlyAFullUnfilteredAnswerWarns() {
        val human = LessonJson.parse("""{"data":[${(1..200).joinToString(",") { lesson(it, "human") }}]}""")
        assertFalse("filtered by the server (every draft is the user's)", LessonRules.mayMissLessons(human))
        val short = LessonJson.parse("""{"data":[${lesson(2, "curator")},${lesson(1, "human")}]}""")
        assertFalse("under the limit — the whole list came", LessonRules.mayMissLessons(short))
        assertEquals(listOf(1L), LessonRules.shown(short, "01calc").first.map { it.versionId })
        assertNull(LessonRules.shown(short, "01calc").second)
    }
}
