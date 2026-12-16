package dev.kolektyv.phpstorm

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

class TaskTabsTest {
    @After
    fun reset() {
        I18n.override = null
    }

    private val id = "01m8j058btp4ak2pteja6z0yp0"

    // ---- addresses of the tabs ----

    @Test
    fun taskPathsAcceptOnlyAnUlidOfTheCollective() {
        assertEquals("kolektyv://task/$id", TaskPaths.url(id))
        assertEquals(id, TaskPaths.taskId("task/$id"))
        assertEquals(id, TaskPaths.taskId("/task/$id"))
        assertNull(TaskPaths.taskId("task/../../etc/passwd"))
        assertNull(TaskPaths.taskId("task/" + id.uppercase()))
        assertNull(TaskPaths.taskId("task/${id}x"))
        assertNull(TaskPaths.taskId("task/$id/extra"))
        assertNull(TaskPaths.taskId("node/$id"))
        // Crockford alphabet: no i, l, o, u
        assertNull(TaskPaths.taskId("task/" + id.dropLast(1) + "u"))
    }

    @Test
    fun tabTitleIsShortAndHasTheIdTag() {
        assertEquals("#" + id.takeLast(6), TaskTitles.tab(id, null))
        assertEquals("#" + id.takeLast(6) + " Fix the login", TaskTitles.tab(id, "  Fix   the\nlogin "))
        val long = TaskTitles.tab(id, "x".repeat(200))
        assertTrue(long.endsWith("…"))
        assertEquals(1 + 6 + 1 + TaskTitles.MAX, long.length)
    }

    // ---- project scope ----

    private fun p(slug: String, path: String) = KolektyvProject("id-$slug", slug, slug.uppercase(), path)

    private val noGit: (Path) -> String? = { null }
    private val same: (Path) -> Path = { it.toAbsolutePath().normalize() }

    @Test
    fun folderMatchTakesTheDeepestProjectThatContainsTheFolder() {
        val projects = listOf(p("mono", "/w/mono"), p("api", "/w/mono/api"), p("web", "/w/web"))
        assertEquals("api", ProjectMatch.match("/w/mono/api", projects, same, noGit)?.slug)
        assertEquals("api", ProjectMatch.match("/w/mono/api/src", projects, same, noGit)?.slug)
        assertEquals("mono", ProjectMatch.match("/w/mono/lib", projects, same, noGit)?.slug)
        // a folder that only starts with the same characters is another folder
        assertNull(ProjectMatch.match("/w/web2", projects, same, noGit))
        // a parent of several projects is none of them
        assertNull(ProjectMatch.match("/w", projects, same, noGit))
    }

    /** The Collective works in a clone, the user has the live folder open (`sync_from`). */
    @Test
    fun theLiveFolderOfACloneMatchesItsProject() {
        val clone = p("kolektyv", "/w/collective-self").copy(syncFrom = "/w/collective")
        assertEquals("kolektyv", ProjectMatch.match("/w/collective/app", listOf(clone), same, noGit)?.slug)
        assertEquals("kolektyv", ProjectMatch.match("/w/collective-self", listOf(clone), same, noGit)?.slug)
        assertEquals("the folder where the Collective works wins", "own", ProjectMatch.match("/w/collective", listOf(clone, p("own", "/w/collective")), same, noGit)?.slug)
        assertEquals("the deeper folder wins", "kolektyv", ProjectMatch.match("/w/collective", listOf(p("all", "/w"), clone), same, noGit)?.slug)
        assertNull("two clones of one folder: the user chooses", ProjectMatch.match("/w/collective", listOf(clone, clone.copy(slug = "copy")), same, noGit))
        assertNull("and a wider project does not answer for them",
            ProjectMatch.match("/w/collective/app", listOf(p("all", "/w"), clone, clone.copy(slug = "copy")), same, noGit))
        val json = """{"data":[{"id":"1","slug":"a","name":"A","repo_path":"/w/a","sync_from":"/w/live"},{"id":"2","slug":"b","name":"B","repo_path":"/w/b","sync_from":null}]}"""
        assertEquals(listOf("/w/live", null), ProjectJson.parse(json).map { it.syncFrom })
    }

    @Test
    fun linkedWorktreeMatchesTheProjectOfItsMainRepository() {
        val projects = listOf(p("kolektyv", "/home/u/Projects/collective"))
        val git: (Path) -> String? = { f ->
            if (f == Path.of("/home/u/Projects/collective-tabs/.git")) "gitdir: /home/u/Projects/collective/.git/worktrees/tabs\n" else null
        }
        assertEquals("kolektyv", ProjectMatch.match("/home/u/Projects/collective-tabs", projects, same, git)?.slug)
        // a subfolder of the worktree: the git root is found above it (review of PR #6)
        assertEquals("kolektyv", ProjectMatch.match("/home/u/Projects/collective-tabs/app/Http", projects, same, git)?.slug)
        val nested = listOf(p("mono", "/w/repo"), p("backend", "/w/repo/backend"))
        val wt: (Path) -> String? = { f -> if (f == Path.of("/w/repo-feature/.git")) "gitdir: /w/repo/.git/worktrees/feature" else null }
        assertEquals("backend", ProjectMatch.match("/w/repo-feature/backend/src", nested, same, wt)?.slug)
        // a .git folder nearer than the worktree file ends the search (a nested repository)
        val inner: (Path) -> String? = { f ->
            when (f) {
                Path.of("/home/u/Projects/collective-tabs/vendor/pkg/.git") -> ""
                Path.of("/home/u/Projects/collective-tabs/.git") -> "gitdir: /home/u/Projects/collective/.git/worktrees/tabs"
                else -> null
            }
        }
        assertNull(ProjectMatch.match("/home/u/Projects/collective-tabs/vendor/pkg", projects, same, inner))
        // a gitdir that is no worktree of a main repository gives nothing
        val odd: (Path) -> String? = { "gitdir: /somewhere/else/modules/x" }
        assertNull(ProjectMatch.match("/home/u/other", projects, same, odd))
    }

    @Test
    fun realPathsAreComparedSoASymbolicLinkMatchesToo() {
        val dir = Files.createTempDirectory("kolektyv-scope")
        try {
            val repo = Files.createDirectory(dir.resolve("repo"))
            val link = Files.createSymbolicLink(dir.resolve("link"), repo)
            val projects = listOf(p("repo", repo.toString()))
            assertEquals("repo", ProjectMatch.match(link.toString(), projects)?.slug)
            assertEquals("repo", ProjectMatch.match(link.resolve("sub").toString(), projects)?.slug)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun savedChoiceWinsThenTheFolderThenNothing() {
        val projects = listOf(p("a", "/w/a"), p("b", "/w/b"))
        assertEquals(Scope.All, ScopeRules.decide(ScopeRules.ALL, projects, "/w/a"))
        assertEquals(Scope.Bound(projects[1], chosen = true), ScopeRules.decide("b", projects, "/w/a"))
        // a saved project that is gone falls back to the folder
        assertEquals(Scope.Bound(projects[0], chosen = false), ScopeRules.decide("gone", projects, "/w/a/x"))
        assertEquals(Scope.Unbound, ScopeRules.decide("", projects, "/elsewhere"))
        assertEquals(Scope.Unbound, ScopeRules.decide("", projects, null))
    }

    @Test
    fun scopeAdmitsOnlyItsProjectAndGivesTheQuery() {
        val bound = Scope.Bound(p("a", "/w/a"), chosen = false)
        assertTrue(bound.admits("a"))
        assertFalse(bound.admits("b"))
        assertFalse(bound.admits(null))
        assertEquals("a", bound.query)
        assertTrue(Scope.All.admits("anything"))
        assertNull(Scope.All.query)
        assertFalse(Scope.Unbound.admits("a"))
    }

    @Test
    fun setupAsksToConnectFirstThenToAddTheFolder() {
        val bound = Scope.Bound(p("a", "/w/a"), chosen = false)
        // no token: the running app first, else the settings (also when a scope of an old connection is known)
        assertEquals(SetupStep.CONNECT_APP, Setup.step(Link.NO_TOKEN, appFound = true, scope = bound))
        assertEquals(SetupStep.OPEN_SETTINGS, Setup.step(Link.NO_TOKEN, appFound = false, scope = null))
        // connected, folder unknown to the Collective: add it
        assertEquals(SetupStep.ADD_FOLDER, Setup.step(Link.OK, appFound = false, scope = Scope.Unbound))
        assertEquals(SetupStep.NONE, Setup.step(Link.OK, appFound = true, scope = bound))
        assertEquals(SetupStep.NONE, Setup.step(Link.OK, appFound = false, scope = Scope.All))
        // not known yet (a token, no answer yet): nothing to ask
        assertEquals(SetupStep.NONE, Setup.step(Link.UNKNOWN, appFound = true, scope = null))
        assertFalse(Setup.canChooseScope(Link.UNKNOWN, null))
        // the roster poll resolved the scope before the first task list: «Додати» at once (human check of 0.5.25)
        assertEquals(SetupStep.ADD_FOLDER, Setup.step(Link.UNKNOWN, appFound = false, scope = Scope.Unbound))
        assertTrue(Setup.canChooseScope(Link.UNKNOWN, Scope.Unbound))
        // a refused token wins over a scope of the same connection
        assertEquals(SetupStep.OPEN_SETTINGS, Setup.step(Link.REJECTED, appFound = false, scope = Scope.Unbound))
        assertFalse(Setup.canChooseScope(Link.REJECTED, Scope.Unbound))
    }

    @Test
    fun setupButtonsThatWrapKeepTheirHeight() {
        // review of PR #7: in a narrow window FlowLayout wrapped the second button but reported one row
        System.setProperty("java.awt.headless", "true")
        val a = javax.swing.JButton("Add this folder as a project")
        val b = javax.swing.JButton("Change…")
        val row = SetupRow.buttons(a, b)
        val one = row.preferredSize.height
        row.setSize(a.preferredSize.width + 10, one)
        row.doLayout()
        assertTrue("wrapped row height ${row.preferredSize.height} > $one", row.preferredSize.height >= one + b.preferredSize.height)
    }

    @Test
    fun anAnswerOfAnotherPollProvesTheLink() {
        // calculacore 2026-12-16: the background poll had loaded the list 21 s before the window opened, so the window
        // loaded none, the link stayed unknown and the tabs «Knowledge» and «Planning» were empty
        assertEquals(Link.OK, Setup.afterAnswer(Link.UNKNOWN))
        assertEquals(Link.OK, Setup.afterAnswer(Link.OK))
        // a failure stays visible until the next task list
        listOf(Link.REJECTED, Link.UNREACHABLE, Link.NO_TOKEN).forEach { assertEquals(it, Setup.afterAnswer(it)) }
    }

    @Test
    fun aTokenTheServerRefusesIsNoConnection() {
        // review of PR #6: a token alone is not a connection — a refused one or no answer keeps the way to fix it
        val bound = Scope.Bound(p("a", "/w/a"), chosen = false)
        assertEquals(Link.REJECTED, Setup.afterFailure(401, Link.OK))
        assertEquals(Link.REJECTED, Setup.afterFailure(403, Link.UNKNOWN))
        assertEquals(Link.UNREACHABLE, Setup.afterFailure(0, Link.OK))
        // 5xx says nothing about the token: the link stays as it was, never OK before a list (review of PR #6)
        assertEquals(Link.UNKNOWN, Setup.afterFailure(500, Link.UNKNOWN))
        assertEquals(Link.OK, Setup.afterFailure(503, Link.OK))
        assertEquals(Link.REJECTED, Setup.afterFailure(500, Link.REJECTED))
        assertEquals(SetupStep.OPEN_SETTINGS, Setup.step(Setup.afterFailure(401, Link.OK), appFound = false, scope = bound))
        assertEquals(SetupStep.CONNECT_APP, Setup.step(Setup.afterFailure(401, Link.OK), appFound = true, scope = bound))
        assertEquals(SetupStep.OPEN_SETTINGS, Setup.step(Setup.afterFailure(0, Link.OK), appFound = true, scope = bound))
        // fixed: the next task list the server answers hides the button
        assertEquals(SetupStep.NONE, Setup.step(Link.OK, appFound = true, scope = bound))
    }

    @Test
    fun parsesProjects() {
        val json = """{"data":[{"id":"p1","slug":"kredenc","name":"Kredenc","repo_path":"/home/u/kredenc"},
            {"id":"p2","slug":"","name":"broken","repo_path":"/x"}]}"""
        assertEquals(listOf(KolektyvProject("p1", "kredenc", "Kredenc", "/home/u/kredenc")), ProjectJson.parse(json))
    }

    // ---- room page model ----

    @Test
    fun segmentsKeepServerTextAsTextAndLinkPathsAndImages() {
        I18n.override = "en"
        val exists = { p: String -> p == "docs/shot.png" }
        val segs = RoomModel.segments("<b>see</b> app/Foo.php:12 and docs/shot.png or docs/missing.png", exists)
        assertEquals(mapOf("t" to "text", "v" to "<b>see</b> "), segs[0])
        assertEquals("path", segs[1]["t"])
        assertEquals("app/Foo.php", segs[1]["path"])
        assertEquals(12, segs[1]["line"])
        assertEquals("image", segs[3]["t"])
        assertEquals("docs/shot.png", segs[3]["path"])
        // an image the project does not have is only a path link
        assertEquals("path", segs[5]["t"])
        // the JSON for the page escapes the HTML characters, so no text can close a tag of the page
        val json = RoomModel.json(segs)
        assertFalse(json.contains("<b>"))
        assertTrue(json.contains("\\u003cb\\u003e"))
    }

    @Test
    fun pageRequestsAreCheckedField_by_field() {
        assertEquals(RoomRequest.Ready, RoomRequests.parse("""{"op":"ready"}"""))
        assertEquals(RoomRequest.Send("hi"), RoomRequests.parse("""{"op":"send","text":"  hi "}"""))
        assertNull(RoomRequests.parse("""{"op":"send","text":"   "}"""))
        assertNull(RoomRequests.parse("""{"op":"send","text":"${"x".repeat(RoomRequests.MAX_TEXT + 1)}"}"""))
        assertEquals(RoomRequest.Answer("q1", "yes"), RoomRequests.parse("""{"op":"answer","id":"q1","text":"yes"}"""))
        assertEquals(RoomRequest.Decide("node:$id", "accept"), RoomRequests.parse("""{"op":"decide","key":"node:$id","decision":"accept"}"""))
        assertNull(RoomRequests.parse("""{"op":"decide","key":"node:$id","decision":"merge"}"""))
        assertNull(RoomRequests.parse("""{"op":"decide","key":"task:../x","decision":"approve"}"""))
        assertEquals(RoomRequest.Open("app/A.php", 3), RoomRequests.parse("""{"op":"open","path":"app/A.php","line":3}"""))
        assertEquals(RoomRequest.Open("app/A.php", null), RoomRequests.parse("""{"op":"open","path":"app/A.php","line":-1}"""))
        assertEquals(RoomRequest.Url("https://example.com/a"), RoomRequests.parse("""{"op":"url","url":"https://example.com/a"}"""))
        assertNull(RoomRequests.parse("""{"op":"url","url":"javascript:alert(1)"}"""))
        assertNull(RoomRequests.parse("""{"op":"url","url":"file:///etc/passwd"}"""))
        assertNull(RoomRequests.parse("""{"op":"eval","code":"x"}"""))
        assertNull(RoomRequests.parse("""["ready"]"""))
        assertNull(RoomRequests.parse("not json"))
        assertNull(RoomRequests.parse(null))
    }

    @Test
    fun imagesAreReadOnlyFromTheProjectFolder() {
        val dir = Files.createTempDirectory("kolektyv-img")
        val outside = Files.createTempDirectory("kolektyv-out")
        try {
            val base = Files.createDirectory(dir.resolve("project"))
            Files.createDirectories(base.resolve("docs"))
            Files.write(base.resolve("docs/a.png"), byteArrayOf(1, 2, 3))
            Files.write(base.resolve("docs/notes.txt"), byteArrayOf(1))
            Files.write(outside.resolve("secret.png"), byteArrayOf(9))
            Files.createSymbolicLink(base.resolve("docs/link.png"), outside.resolve("secret.png"))
            Files.createSymbolicLink(base.resolve("out"), outside)

            assertEquals("data:image/png;base64,AQID", RoomImages.dataUri(base, "docs/a.png"))
            assertNull(RoomImages.dataUri(base, "docs/notes.txt"))
            assertNull(RoomImages.dataUri(base, "../" + outside.fileName + "/secret.png"))
            assertNull(RoomImages.dataUri(base, outside.resolve("secret.png").toString()))
            assertNull(RoomImages.dataUri(base, "docs/link.png"))
            assertNull(RoomImages.dataUri(base, "out/secret.png"))
            assertNull(RoomImages.dataUri(base, "docs/none.png"))

            val big = base.resolve("docs/big.png")
            Files.write(big, ByteArray((RoomImages.MAX_BYTES + 1).toInt()))
            assertNull(RoomImages.dataUri(base, "docs/big.png"))
        } finally {
            dir.toFile().deleteRecursively()
            outside.toFile().deleteRecursively()
        }
    }

    @Test
    fun roomNavigatesOnlyToItsOwnPage() {
        val page = "data:text/html;charset=utf-8;base64,AAAA"
        assertTrue(RoomNavigation.allowed(page, page, userGesture = false, isRedirect = false))
        assertFalse(RoomNavigation.allowed(page, page, userGesture = true, isRedirect = false))
        assertFalse(RoomNavigation.allowed(page, page, userGesture = false, isRedirect = true))
        assertFalse(RoomNavigation.allowed("https://example.com", page, userGesture = false, isRedirect = false))
        assertFalse(RoomNavigation.allowed("data:text/html,<script>x</script>", page, userGesture = false, isRedirect = false))
        assertFalse(RoomNavigation.allowed(null, page, userGesture = false, isRedirect = false))
    }

    @Test
    fun pageAllowsOnlyItsOwnInlineScriptAndStyle() {
        val html = RoomPage.build(nonce = "N0NCE")
        val csp = Regex("""Content-Security-Policy"\s+content="([^"]+)"""").find(html)?.groupValues?.get(1)
        assertNotNull(csp)
        assertTrue(csp!!.contains("default-src 'none'"))
        assertTrue(csp.contains("script-src 'nonce-N0NCE'"))
        assertTrue(csp.contains("img-src data:"))
        assertFalse(csp.contains("unsafe-inline"))
        assertFalse(csp.contains("unsafe-eval"))
        assertFalse(html.contains("%NONCE%"))
        assertFalse(html.contains("/*ROOM_JS*/"))
        assertTrue(html.contains("<script nonce=\"N0NCE\">"))
    }

    @Test
    fun pageScriptNeverTurnsTextIntoMarkupOrCode() {
        val js = File("src/main/resources/kolektyv/room.js").readText()
        for (bad in listOf("innerHTML", "outerHTML", "insertAdjacentHTML", "document.write", "eval(", "new Function", "setAttribute('on", "srcdoc")) {
            assertFalse("room.js uses $bad", js.contains(bad))
        }
        // no network from the page
        for (bad in listOf("fetch(", "XMLHttpRequest", "WebSocket", "sendBeacon", "import(")) {
            assertFalse("room.js uses $bad", js.contains(bad))
        }
    }

    @Test
    fun everyTextOfThePageExistsInTheBundles() {
        I18n.override = "uk"
        for (key in RoomModel.TEXT_KEYS) assertFalse("missing $key", I18n.message(key) == key)
    }

    @Test
    fun updateWithoutRestartNeverMixesTwoClassLoaders() {
        // 0.5.42: the IDE updated the plugin in place; tabs of the old class loader stayed in recent files and the hard
        // cast `as TaskFileSystem` threw ClassCastException (TaskFileSystem cannot be cast to TaskFileSystem)
        val xml = File("src/main/resources/META-INF/plugin.xml").readText()
        assertTrue("an update asks for an IDE restart", Regex("<idea-plugin[^>]*require-restart=\"true\"").containsMatchIn(xml))
        val kt = File("src/main/kotlin/dev/kolektyv/phpstorm/TaskFiles.kt").readText()
        assertFalse("no hard cast of the registered file system", Regex("""\bas TaskFileSystem\b""").containsMatchIn(kt))
        assertTrue(kt.contains("as? TaskFileSystem"))
    }
}
