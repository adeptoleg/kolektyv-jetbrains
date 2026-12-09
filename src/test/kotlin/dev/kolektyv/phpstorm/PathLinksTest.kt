package dev.kolektyv.phpstorm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PathLinksTest {
    private fun paths(text: String) = PathLinks.find(text).map { it.path to it.line }

    @Test
    fun relativePath() {
        assertEquals(listOf("app/Services/Foo.php" to null), paths("Змінив app/Services/Foo.php і все."))
    }

    @Test
    fun relativePathWithLine() {
        val refs = PathLinks.find("See `app/Services/Foo.php:42`, then docs/samples/task.json.")
        assertEquals(listOf("app/Services/Foo.php" to 42, "docs/samples/task.json" to null), refs.map { it.path to it.line })
        assertEquals("app/Services/Foo.php:42", "See `app/Services/Foo.php:42`, then".substring(refs[0].start, refs[0].end))
    }

    @Test
    fun absoluteWorktreePathUsesRelativePart() {
        val text = "Read /home/user/.local/share/collective/worktrees/01m8j058btp4/01m8j096v86n/resources/js/ai/action-executor.js:623 now"
        val refs = PathLinks.find(text)
        assertEquals(listOf("resources/js/ai/action-executor.js" to 623), refs.map { it.path to it.line })
        assertTrue(text.substring(refs[0].start, refs[0].end).startsWith("/home/user/"))
    }

    @Test
    fun absoluteWorktreePathOfTaskBranch() {
        assertEquals(
            listOf("resources/js/components/AI/AssistantWidget.svelte" to null),
            paths("Grep .../worktrees/01m8j058btp4ak2pteja6z0yp0/_task/resources/js/components/AI/AssistantWidget.svelte"),
        )
    }

    @Test
    fun noFalsePositivesOnUrlsAndWords() {
        assertEquals(emptyList<Pair<String, Int?>>(), paths("Див. https://example.com/app/Services/Foo.php та http://127.0.0.1:18200/api/v1/status"))
        assertEquals(emptyList<Pair<String, Int?>>(), paths("www.example.com/docs/readme.md"))
        assertEquals(emptyList<Pair<String, Int?>>(), paths("example.com/app/main.js"))
        assertEquals(emptyList<Pair<String, Int?>>(), paths("plain words, node.js, e.g. and/or TCP/IP km/h 1.5/2.5 README.md"))
        assertEquals(emptyList<Pair<String, Int?>>(), paths("system path /etc/nginx/nginx.conf"))
    }

    @Test
    fun urlAndPathInOneText() {
        assertEquals(listOf("app/Foo.php" to 7), paths("https://gitlab.local/mr/28 changed app/Foo.php:7"))
    }

    @Test
    fun rootLevelFileLinkedOnlyWhenItExists() {
        val exists = { p: String -> p == "README.md" || p == "example.com" }
        val refs = PathLinks.find("Див. README.md:42 і node.js, також https://x.org/README.md та README.md", exists)
        assertEquals(listOf("README.md" to 42, "README.md" to null), refs.map { it.path to it.line })
        assertEquals(emptyList<Pair<String, Int?>>(), PathLinks.find("go to example.com/app/main.js now", exists).map { it.path to it.line })
        assertEquals(
            "<a href=\"kolektyv-open:README.md:42\">README.md:42</a> app",
            PathLinks.toHtml("README.md:42 app", exists),
        )
    }

    @Test(timeout = 2000)
    fun longTokensScanInLinearTime() {
        val long = "a".repeat(200_000)
        assertEquals(emptyList<Pair<String, Int?>>(), paths("$long $long"))
        assertEquals(emptyList<Pair<String, Int?>>(), paths("a.".repeat(100_000)))
        assertEquals(emptyList<Pair<String, Int?>>(), paths("x/worktrees/".repeat(20_000)))
        assertEquals(emptyList<Pair<String, Int?>>(), paths("a/".repeat(50_000) + "b.php"))
        val wt = "/w/worktrees/t/n/app/Foo.php:3"
        assertEquals(listOf("app/Foo.php" to 3), paths("$long$wt"))
    }

    /** Regression: the overlap check was quadratic in the number of mentions (each match scanned every earlier one). */
    @Test(timeout = 2000)
    fun manyMentionsInOneInputScanInLinearTime() {
        val n = 5000
        val text = buildString {
            for (i in 0 until n) {
                append("https://h.org/x/u$i.php ")
                append("/w/worktrees/t/n/app/W$i.php:$i ")
                append("app/R$i.php ")
                append("F$i.md ")
            }
        }
        val refs = PathLinks.find(text) { it.endsWith(".md") }
        assertEquals(3 * n, refs.size)
        assertEquals(listOf("app/W0.php" to 0, "app/R0.php" to null, "F0.md" to null), refs.take(3).map { it.path to it.line })
        assertEquals("F${n - 1}.md", refs.last().path)
        assertTrue(refs.zipWithNext().all { (a, b) -> a.end <= b.start })
    }

    @Test
    fun overlapPriorityKeepsUrlThenWorktreeThenRelative() {
        val text = "x /w/worktrees/t/n/app/A.php y https://a.b/app/B.php app/C.php"
        assertEquals(listOf("app/A.php" to null, "app/C.php" to null), paths(text))
    }

    @Test
    fun htmlLinksAndHrefRoundTrip() {
        val html = PathLinks.toHtml("a <b> app/Foo.php:3\nnext")
        assertEquals("a &lt;b&gt; <a href=\"kolektyv-open:app/Foo.php:3\">app/Foo.php:3</a><br>next", html)
        assertEquals("app/Foo.php" to 3, PathLinks.parseHref("kolektyv-open:app/Foo.php:3"))
        assertEquals("app/Foo.php" to null, PathLinks.parseHref("kolektyv-open:app/Foo.php"))
        assertNull(PathLinks.parseHref("https://example.com"))
    }
}
