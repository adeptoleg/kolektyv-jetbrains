package dev.kolektyv.phpstorm

import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress

/** «Нова задача» and the models of a scheme: what is read from the server and what is sent to it. */
class NewTaskTest {
    private lateinit var server: HttpServer
    private val posts = mutableListOf<Pair<String, String>>()
    private val schemes = """{"data":[
        {"id":1,"name":"code","description":"Код","task_types":["code"],"instance":true,"editable":true,
         "roles":[{"role":"worker","occupant":"cli:claude@*","default":"model:glm"},{"role":"critic","occupant":null,"default":"cli:codex@*"}]},
        {"id":2,"name":"solo","description":"","task_types":[],"editable":false,"roles":[]}],
        "suggestions":["cli:claude@*","none"]}"""

    @Before
    fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v1/") { ex ->
            val body = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            if (ex.requestMethod == "POST") synchronized(posts) { posts += ex.requestURI.path to body }
            val (status, out) = when {
                ex.requestMethod == "GET" -> 200 to schemes
                ex.requestURI.path == "/api/v1/tasks" -> 201 to """{"data":{"id":"01new","title":"T","status":"draft"}}"""
                else -> 200 to """{"data":{}}"""
            }
            val bytes = out.toByteArray()
            ex.sendResponseHeaders(status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    @After
    fun stop() = server.stop(0)

    private fun api() = CollectiveApi("http://127.0.0.1:${server.address.port}", "t")

    @Test
    fun schemesComeWithRolesAndTheSchemeOfATypeIsKnown() {
        val all = api().schemes()
        assertEquals(listOf("code", "solo"), all.schemes.map { it.name })
        assertNull("not set by the scheme", all.schemes[0].roles[1].occupant)
        assertEquals("cli:codex@*", all.schemes[0].roles[1].default)
        assertEquals("code", NewTaskRules.automatic(all.schemes, "code")?.name)
        assertNull(NewTaskRules.automatic(all.schemes, "docs"))
        assertFalse(all.schemes[1].editable)
        // the own scheme comes first: it hides the instance scheme of the same name, as on the server
        val own = all.schemes[0].copy(id = 9)
        assertEquals(listOf(9L, 2L), NewTaskRules.choices(listOf(own) + all.schemes).map { it.id })
        assertTrue(SchemesJson.parse("{}").schemes.isEmpty())
    }

    @Test
    fun theTaskIsCreatedWithTheChosenSchemeAndBudget() {
        val card = api().createTask("calculacore", NewTask(" T ", " G ", "docs", "solo", 2.5, true))
        assertEquals("01new", card.id)
        assertEquals("draft", card.status)
        val (path, body) = posts.single()
        assertEquals("/api/v1/tasks", path)
        assertEquals(
            JsonParser.parseString("""{"project":"calculacore","title":"T","goal":"G","type":"docs","scheme":"solo","limits":{"budget_usd":2.5}}"""),
            JsonParser.parseString(body),
        )
        // nothing chosen: the server picks the scheme of the type and its budget
        assertEquals(setOf("project", "title", "goal", "type"), NewTaskRules.body("p", NewTask("T", "G", "code", null, null, false)).keys)
    }

    @Test
    fun onlyChangedRolesOfASchemeAreSent() {
        val s = api().schemes().schemes[0]
        assertTrue(NewTaskRules.roleChanges(s.roles, mapOf("worker" to "cli:claude@*", "critic" to "")).isEmpty())
        val changes = NewTaskRules.roleChanges(s.roles, mapOf("worker" to " ", "critic" to "cli:claude@*/haiku"))
        assertEquals("a cleared field goes back to the default", mapOf("worker" to "", "critic" to "cli:claude@*/haiku"), changes)
        api().assignSchemeRoles(s.id, changes)
        assertEquals("/api/v1/schemes/1/roles", posts.single().first)
        assertEquals(JsonParser.parseString("""{"roles":{"worker":"","critic":"cli:claude@*/haiku"}}"""), JsonParser.parseString(posts.single().second))
    }

    @Test
    fun theFormNeedsATitleAGoalAndASaneBudget() {
        assertTrue(NewTaskRules.valid("T", "G", ""))
        assertTrue(NewTaskRules.valid("T", "G", "$ 2,5"))
        assertEquals(2.5, NewTaskRules.budget("2,5").getOrNull()!!, 0.0)
        for (b in listOf("0", "-1", "abc", "NaN", "Infinity", "1001")) assertFalse(b, NewTaskRules.valid("T", "G", b))
        assertFalse(NewTaskRules.valid(" ", "G", ""))
        assertFalse(NewTaskRules.valid("T", " ", ""))
        assertFalse(NewTaskRules.valid("x".repeat(201), "G", ""))
    }
}
