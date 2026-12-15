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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** «Нова задача» and the models of a scheme: what is read from the server and what is sent to it. */
class NewTaskTest {
    private lateinit var server: HttpServer
    private val postGate = CountDownLatch(1)
    private var delayRoles = false
    private var refuseRoles = false
    private var failList = false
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
            if (delayRoles && ex.requestURI.path.endsWith("/roles")) postGate.await(10, TimeUnit.SECONDS)
            val (status, out) = when {
                refuseRoles && ex.requestURI.path.endsWith("/roles") -> 409 to """{"message":"rule"}"""
                failList && ex.requestMethod == "GET" -> 500 to "{}"
                ex.requestMethod == "GET" -> 200 to schemes
                ex.requestURI.path == "/api/v1/tasks" -> 201 to """{"data":{"id":"01new","title":"T","status":"draft"}}"""
                else -> 200 to """{"data":{}}"""
            }
            val bytes = out.toByteArray()
            ex.sendResponseHeaders(status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.executor = Executors.newCachedThreadPool()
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
    fun noTaskIsCreatedWhileTheModelsAreBeingSaved() {
        delayRoles = true
        val all = api().schemes()
        val done = CountDownLatch(1)
        var outcome: ModelsOutcome? = null
        val save = ModelsSave({ Thread(it).start() }, { it() }, {})
        val create = { api().createTask("p", NewTask("T", "G", "code", null, null, true)); Unit }
        assertTrue(save.start({ ModelsSave.send(api(), all, all.schemes[0], mapOf("worker" to "none")) }) { outcome = it; done.countDown() })
        assertFalse("the POST of the roles is on its way", save.create(create))
        assertFalse("one edit at a time", save.start({ error("a second save") }) {})
        assertTrue(synchronized(posts) { posts.none { it.first == "/api/v1/tasks" } })
        postGate.countDown()
        assertTrue(done.await(10, TimeUnit.SECONDS))
        assertTrue(outcome is ModelsOutcome.Saved)
        assertTrue(save.create(create))
        assertEquals(listOf("/api/v1/schemes/1/roles", "/api/v1/tasks"), posts.map { it.first })
    }

    @Test
    fun aRefusedSaveAndAFailedRefreshAreDifferent() {
        val all = api().schemes()
        val roles = mapOf("worker" to "", "critic" to "none")
        failList = true
        val saved = ModelsSave.send(api(), all, all.schemes[0], roles) as ModelsOutcome.Saved
        assertEquals(I18n.message("schemes.not_refreshed"), saved.warning)
        assertEquals("the form shows what the server has now", listOf(null, "none"), saved.next.schemes[0].roles.map { it.occupant })
        refuseRoles = true
        assertTrue(ModelsSave.send(api(), all, all.schemes[0], roles) is ModelsOutcome.Failed)
        // a crash of the save gives the form back too
        val save = ModelsSave({ it() }, { it() }, {})
        var out: ModelsOutcome? = null
        save.start({ error("x") }) { out = it }
        assertTrue(out is ModelsOutcome.Failed)
        assertFalse(save.saving)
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
