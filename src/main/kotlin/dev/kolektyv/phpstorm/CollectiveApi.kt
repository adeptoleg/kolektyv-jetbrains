package dev.kolektyv.phpstorm

import com.google.gson.Gson
import com.google.gson.JsonParser
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration

/** API error with the user-facing `message` of the JSON body `{error, message}`. */
class CollectiveApiException(
    val status: Int,
    val error: String?,
    override val message: String,
) : RuntimeException(message)

/** Pure mapping of an HTTP error response to [CollectiveApiException]. */
object ApiErrors {
    fun fromResponse(status: Int, body: String?): CollectiveApiException {
        val obj = try {
            body?.takeIf { it.isNotBlank() }?.let { JsonParser.parseString(it) }?.takeIf { it.isJsonObject }?.asJsonObject
        } catch (_: RuntimeException) {
            null
        }
        val message = obj?.strOrNull("message")?.takeIf { it.isNotBlank() }
        val error = obj?.strOrNull("error")
        return CollectiveApiException(status, error, message ?: I18n.message("api.http", status))
    }

    /**
     * Returns [body] when [status] is one of the [expected] success codes of the call.
     * A 3xx (redirects are not followed) or any other unexpected status throws [CollectiveApiException].
     */
    fun check(status: Int, body: String?, expected: Set<Int>): String {
        if (status in expected) return body ?: ""
        if (status in 300..399) {
            throw CollectiveApiException(
                status,
                "redirect",
                I18n.message("api.redirect", status),
            )
        }
        if (status >= 400) throw fromResponse(status, body)
        throw CollectiveApiException(status, "unexpected_status", I18n.message("api.unexpected", status))
    }
}

/** Origin (`scheme://host:port`) of a server URL. A saved token belongs to exactly one origin. */
object ServerOrigin {
    /** Returns the normalized origin, or null when [url] is not an absolute http(s) URL. */
    fun of(url: String): String? {
        val uri = try {
            URI(url.trim())
        } catch (_: Exception) {
            return null
        }
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        val port = if (uri.port >= 0) uri.port else if (scheme == "https") 443 else 80
        return "$scheme://$host:$port"
    }
}

/**
 * HTTP client of the Collective API (`/api/v1/...`). Blocking: call it only off the EDT.
 * The token goes only into the `Authorization` header; it is never part of a message or a log line.
 */
class CollectiveApi(
    baseUrl: String,
    private val token: String?,
    private val client: HttpClient = sharedClient,
) {
    private val base = baseUrl.trim().trimEnd('/')

    fun status(): StatusInfo = CollectiveJson.parseStatus(get("/api/v1/status"))

    fun listTasks(status: String?): List<TaskSummary> =
        CollectiveJson.parseTaskList(get("/api/v1/tasks", mapOf("status" to status)))

    /** Page [page] (from 1) of `GET /api/v1/tasks?status=<status>&project=<slug>`; a null [project] — every project. */
    fun listTasksPage(status: String?, page: Int, project: String? = null): TaskPage = CollectiveJson.parseTaskPage(
        get("/api/v1/tasks", mapOf("status" to status, "page" to page.toString(), "project" to project)),
    )

    /** Every page of `GET /api/v1/tasks?status=<status>&project=<slug>`; [beforeEach] runs before each request. */
    fun listAllTasks(status: String?, beforeEach: () -> Unit = {}, project: String? = null): List<TaskSummary> =
        TaskPages.all(beforeEach) { listTasksPage(status, it, project) }

    /** `GET /api/v1/projects`: the projects the token may see. */
    fun projects(): List<KolektyvProject> = ProjectJson.parse(get("/api/v1/projects"))

    /** `POST /api/v1/projects`: a new project of the folder [repoPath]; the server checks the folder. */
    fun createProject(name: String, repoPath: String): KolektyvProject {
        val body = post("/api/v1/projects", mapOf("name" to name, "repo_path" to repoPath), CREATED)
        return ProjectJson.parse("[" + (com.google.gson.JsonParser.parseString(body).asJsonObject.objOrNull("data") ?: "{}") + "]")
            .firstOrNull() ?: throw CollectiveApiException(201, "bad_response", I18n.message("error.unexpected"))
    }

    /** `GET /api/v1/projects/{id}/knowledge`: what the Collective knows about the project. */
    fun knowledge(projectId: String): Knowledge =
        KnowledgeJson.parse(projectId, get("/api/v1/projects/${seg(projectId)}/knowledge"))

    /** `GET /api/v1/projects/{id}/structure`: modules, links and data models from the code; 404 — an older server. */
    fun structure(projectId: String): Structure = StructureJson.parse(get("/api/v1/projects/${seg(projectId)}/structure"))

    /** `GET /api/v1/planning?project=<id>`: what waits for the user; a null [projectId] — every project; 404 — an older server. */
    fun planning(projectId: String?): Planning = PlanningJson.parse(get("/api/v1/planning", mapOf("project" to projectId)))

    /** `GET /api/v1/projects/{id}/roadmap`: the development plan, its draft and the collection; 404 — an older server. */
    fun roadmap(projectId: String): Roadmap = RoadmapJson.parse(get("/api/v1/projects/${seg(projectId)}/roadmap"))

    /** `GET …/roadmap/search`: the keys of the items that the words, the key or the number of a PR in [query] find; 404 — an older server. */
    fun searchRoadmap(projectId: String, query: String): Set<String> =
        RoadmapJson.found(get("/api/v1/projects/${seg(projectId)}/roadmap/search", mapOf("q" to query)))

    /** `POST /api/v1/projects/{id}/roadmap`: a model reads the sources ([mode] — partial | older | full); 409 — a rule. */
    fun collectRoadmap(projectId: String, mode: String) {
        post("/api/v1/projects/${seg(projectId)}/roadmap", mapOf("mode" to mode), ACCEPTED)
    }

    /** `POST …/roadmap/changes`: [version] — the plan that the user saw (0 — there was none); another one is in force — 409. */
    fun editRoadmap(projectId: String, version: Int, changes: List<Map<String, Any>>) {
        post("/api/v1/projects/${seg(projectId)}/roadmap/changes", mapOf("version" to version, "changes" to changes), OK)
    }

    /** `POST …/roadmap/{roadmap}/decision`: promote | reject the draft [roadmapId]. */
    fun decideRoadmap(projectId: String, roadmapId: String, decision: String) {
        post("/api/v1/projects/${seg(projectId)}/roadmap/${seg(roadmapId)}/decision", mapOf("decision" to decision), OK)
    }

    /** `POST …/roadmap/proposals/{proposal}/decision`: approve | reject; [version] — the plan next to which the user saw the proposal, another one is in force — 409. */
    fun decideProposal(projectId: String, proposalId: String, decision: String, version: Int, note: String) {
        post("/api/v1/projects/${seg(projectId)}/roadmap/proposals/${seg(proposalId)}/decision", mapOf("decision" to decision, "version" to version, "note" to note), OK)
    }

    /** `POST …/roadmap/items/{key}/task`: a draft task under an item of the plan. */
    fun createRoadmapTask(projectId: String, key: String): TaskRef {
        val t = CollectiveJson.parseTaskCard(post("/api/v1/projects/${seg(projectId)}/roadmap/items/${seg(key)}/task", emptyMap(), CREATED))
        return TaskRef(t.id, t.title, t.status)
    }

    /** `POST /api/v1/projects/{id}/knowledge`: starts the documenter role (a model session); 409 — already collecting. */
    fun collectKnowledge(projectId: String) {
        post("/api/v1/projects/${seg(projectId)}/knowledge", emptyMap(), ACCEPTED)
    }

    /** `POST /api/v1/projects/{id}/knowledge/{doc}/decision`: promote | reject a draft. */
    fun decideKnowledge(projectId: String, docId: Long, decision: String) {
        post("/api/v1/projects/${seg(projectId)}/knowledge/$docId/decision", mapOf("decision" to decision), OK)
    }

    /** `GET /api/v1/projects/{id}/consult`: the last questions to the consultant; 404 — an older server. */
    fun consult(projectId: String): Consultation = ConsultJson.parse(get("/api/v1/projects/${seg(projectId)}/consult"))

    /** `POST /api/v1/projects/{id}/consult`: one model session answers [question]; 409 — a rule (it still answers, the daily limit). */
    fun askConsult(projectId: String, question: String, agent: String? = null): Consultation = ConsultJson.parse(
        post("/api/v1/projects/${seg(projectId)}/consult", mapOf("question" to question) + (agent?.let { mapOf("agent" to it) } ?: emptyMap()), ACCEPTED),
    )

    /** `POST …/consult/{question}/answer`: what the agent of this IDE answered to [question], or why it did not ([error]). */
    fun answerConsult(projectId: String, question: Long, answer: String?, error: String?, steps: List<String>, commit: String?) {
        val body = buildMap<String, Any> {
            answer?.let { put("answer", it.take(20_000)) }
            error?.let { put("error", it.take(500).ifBlank { "?" }) }
            put("steps", steps.takeLast(50).map { it.take(200) })
            commit?.let { put("commit", it) }
        }
        post("/api/v1/projects/${seg(projectId)}/consult/$question/answer", body, OK)
    }

    /** `GET /api/v1/tasks/{id}/roles`: who occupies each role of the task and from where. */
    fun roles(taskId: String): TaskRoles = RolesJson.parse(get("/api/v1/tasks/${seg(taskId)}/roles"))

    /** `POST /api/v1/tasks/{id}/roles`: a new occupant of [role] (for the task, or for its project); 409 — a rule. */
    fun assignRole(taskId: String, role: String, occupant: String, wholeProject: Boolean): TaskRoles = RolesJson.parse(
        post("/api/v1/tasks/${seg(taskId)}/roles", mapOf("role" to role, "occupant" to occupant, "project" to if (wholeProject) "1" else "0"), OK),
    )

    /**
     * `GET /api/v1/skills?awaiting=human`: lesson drafts waiting for the user, picked before the server's limit of 200
     * (kolektyv#112; issue #12 — a draft passed to the user was lost behind 200 newer ones of the curator); [projectId] —
     * only that project's and those of no project. A server before kolektyv#112 ignores `awaiting` and sends the 200
     * newest drafts: the caller still filters with [LessonRules.forHuman] and warns with [LessonRules.mayMissLessons].
     */
    fun lessons(projectId: String? = null): List<Lesson> =
        LessonJson.parse(get("/api/v1/skills", mapOf("project" to projectId, "awaiting" to "human")))

    /** `POST /api/v1/skill-versions/{id}/decision`: promote | reject a lesson draft. */
    fun decideLesson(versionId: Long, decision: String) {
        post("/api/v1/skill-versions/$versionId/decision", mapOf("decision" to decision), OK)
    }

    /** `GET /api/v1/schemes`: the schemes to choose for a task and the models of their roles; 404 — an older server. */
    fun schemes(): WorkSchemes = SchemesJson.parse(get("/api/v1/schemes"))

    /** `POST /api/v1/schemes/{id}/roles`: only the changed roles; «» gives a role back to the default; 409 — a rule. */
    fun assignSchemeRoles(id: Long, roles: Map<String, String>) {
        post("/api/v1/schemes/$id/roles", mapOf("roles" to roles), OK)
    }

    /** `POST /api/v1/tasks`: a draft task in the project [project] (slug). */
    fun createTask(project: String, task: NewTask): TaskCard =
        CollectiveJson.parseTaskCard(post("/api/v1/tasks", NewTaskRules.body(project, task), CREATED))

    fun task(id: String): TaskCard = CollectiveJson.parseTaskCard(get("/api/v1/tasks/${seg(id)}"))

    fun events(taskId: String, after: Long?, limit: Int = FEED_PAGE_LIMIT): FeedPage = CollectiveJson.parseFeedPage(
        get("/api/v1/events", mapOf("task" to taskId, "after" to after?.toString(), "limit" to limit.toString())),
    )

    /** The step [stepId] of a task with its last events; null — the task has no such step any more. */
    fun step(taskId: String, stepId: String): StepDetails? {
        val task = get("/api/v1/tasks/${seg(taskId)}")
        // «before» the largest id: the newest events, not the first ones
        val events = get("/api/v1/events", mapOf("task" to taskId, "node" to stepId, "before" to Long.MAX_VALUE.toString(), "limit" to "50"))
        return StepPage.parse(task, stepId, CollectiveJson.parseFeedPage(events).events)
    }

    /** [shownPlanRev] — the revision of the plan on the card that the user decided on, not of a card read after the click. */
    fun decideTask(taskId: String, decision: String, reason: String = DEFAULT_REASON, shownPlanRev: Int? = null) {
        post("/api/v1/tasks/${seg(taskId)}/decision", Decisions.taskBody(decision, reason, shownPlanRev), OK)
    }

    /** [shown] — the node on the card that the user decided on, not one read after the click. */
    fun decideNode(shown: NodeInfo, decision: String, reason: String = DEFAULT_REASON) {
        post("/api/v1/nodes/${seg(shown.id)}/decision", Decisions.nodeBody(decision, reason, shown), OK)
    }

    fun answer(questionId: String, answer: String) {
        post("/api/v1/questions/${seg(questionId)}/answer", mapOf("answer" to answer), OK)
    }

    /** Sends a message to the task room. The body is only `{"body": text}`: no addressee (`node_id`). */
    fun sendMessage(taskId: String, body: String) {
        post("/api/v1/tasks/${seg(taskId)}/messages", mapOf("body" to body), CREATED)
    }

    fun uri(path: String, query: Map<String, String?> = emptyMap()): URI = URI.create(buildUrl(base, path, query))

    private fun get(path: String, query: Map<String, String?> = emptyMap()): String =
        send(request(uri(path, query)).GET().build(), OK)

    private fun post(path: String, body: Map<String, Any>, expected: Set<Int>): String = send(
        request(uri(path))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(Gson().toJson(body), StandardCharsets.UTF_8))
            .build(),
        expected,
    )

    private fun request(uri: URI): HttpRequest.Builder {
        val b = HttpRequest.newBuilder(uri).timeout(REQUEST_TIMEOUT).header("Accept", "application/json")
        if (!token.isNullOrBlank()) b.header("Authorization", "Bearer $token")
        return b
    }

    private fun send(request: HttpRequest, expected: Set<Int>): String {
        val response = try {
            client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
        } catch (e: IOException) {
            throw CollectiveApiException(0, "connection", I18n.message("api.connection", base, e.javaClass.simpleName))
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CollectiveApiException(0, "interrupted", I18n.message("api.interrupted"))
        } catch (e: IllegalArgumentException) {
            throw CollectiveApiException(0, "bad_url", I18n.message("api.bad_url", base))
        }
        return ApiErrors.check(response.statusCode(), response.body(), expected)
    }

    companion object {
        val DEFAULT_REASON: String get() = I18n.message("reason.default")
        const val FEED_PAGE_LIMIT = 200
        val CONNECT_TIMEOUT: Duration = Duration.ofSeconds(5)
        val REQUEST_TIMEOUT: Duration = Duration.ofSeconds(15)

        /** Documented success statuses (docs/collective-api.json): GET and decisions/answer 200, message 201. */
        val OK: Set<Int> = setOf(200)
        val CREATED: Set<Int> = setOf(201)
        val ACCEPTED: Set<Int> = setOf(202)

        /** Redirects are never followed: a redirect must not carry the bearer token or fake a success. */
        val REDIRECT_POLICY: HttpClient.Redirect = HttpClient.Redirect.NEVER

        private val sharedClient: HttpClient by lazy {
            HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).followRedirects(REDIRECT_POLICY).build()
        }

        /** Builds `base + path + ?query`; drops the query keys with a null or blank value. */
        fun buildUrl(base: String, path: String, query: Map<String, String?>): String {
            val q = query.filterValues { !it.isNullOrBlank() }
                .map { (k, v) -> enc(k) + "=" + enc(v!!) }
                .joinToString("&")
            return base.trimEnd('/') + path + (if (q.isEmpty()) "" else "?$q")
        }

        private fun enc(s: String): String = URLEncoder.encode(s, StandardCharsets.UTF_8)
        private fun seg(s: String): String = enc(s).replace("+", "%20")
    }
}
