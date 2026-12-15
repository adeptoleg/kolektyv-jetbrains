package dev.kolektyv.phpstorm

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.jetbrains.php.lang.inspections.PhpUndefinedMethodInspection
import com.jetbrains.php.lang.inspections.PhpUndefinedVariableInspection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/** The real PHP support of the IDE on a small project: what the change adds, and who uses a symbol. */
class IdeToolsTest : BasePlatformTestCase() {
    private val before = "<?php\nclass Price {\n    public function of(int \$a): int { return \$a + \$old; }\n}\n"

    override fun setUp() {
        super.setUp()
        myFixture.enableInspections(PhpUndefinedVariableInspection(), PhpUndefinedMethodInspection())
        myFixture.addFileToProject("app/Price.php", before)
        myFixture.addFileToProject("app/Cart.php", "<?php\nclass Cart {\n    public function total(Price \$p): int { return \$p->of(1); }\n    public function of(): int { return 2; }\n}\n")
    }

    private fun <T> background(block: suspend () -> T): T {
        var out: Result<T>? = null
        val t = Thread { out = runCatching { runBlocking { withContext(Dispatchers.Default) { block() } } } }
        t.start()
        while (t.isAlive) {
            com.intellij.util.ui.UIUtil.dispatchAllInvocationEvents()
            Thread.sleep(10)
        }
        return out!!.getOrThrow()
    }

    private fun inspect(vararg f: ChangedFile) = background { IdeTools.inspect(project, f.toList()) }

    fun testOnlyTheProblemsTheChangeAddsAreReported() {
        val after = "<?php\n// moved\nclass Price {\n    public function of(int \$a): int { return \$a + \$old; }\n    public function bad(): int { return \$nope; }\n}\n"
        val r = inspect(ChangedFile("app/Price.php", before, after))
        assertEquals(1, r.inspected)
        assertEquals("the old problem moved by a line, it is not new", listOf("PhpUndefinedVariableInspection" to 5), r.problems.map { it.inspection to it.line })
        assertTrue(r.problems.single().message, r.problems.single().message.contains("nope"))
        assertEquals("the file of the user is untouched", before, myFixture.findFileInTempDir("app/Price.php").inputStream.reader().readText())
    }

    fun testAMethodTheChangeItselfAddsIsNotUndefined() {
        val price = before.replace("\n}\n", "\n    public function fresh(): int { return 1; }\n}\n")
        val use = "<?php\nfunction t(Price \$p) { return \$p->fresh() + \$p->missing(); }\n"
        val r = inspect(ChangedFile("app/Price.php", before, price), ChangedFile("app/use.php", "", use))
        assertEquals(listOf("app/use.php"), r.problems.map { it.file })
        assertTrue(r.problems.single().message, r.problems.single().message.contains("missing"))
    }

    fun testWithoutThePackagesUnknownNamesAreNotReported() {
        myFixture.addFileToProject("composer.json", "{}")
        val r = inspect(ChangedFile("app/Price.php", before, before.replace("\$old", "\$a->gone()")), ChangedFile("app/x.php", "", "<?php\nfunction t(Price \$p) { return \$p->missing(); }\n"))
        assertEquals(emptyList<IdeProblem>(), r.problems)
        assertEquals(ChangeRules.NO_VENDOR, r.partial)
    }

    fun testPathsOutsideAndUnknownFilesAreSkippedWithAReason() {
        val r = inspect(ChangedFile("../x.php", "", "<?php"), ChangedFile("a.unknownext", "", "x"))
        assertEquals(setOf("../x.php", "a.unknownext"), r.skipped.keys)
        assertEquals(0, r.inspected)
    }

    fun testUsagesAreReferencesNotTheSameWord() {
        val r = background { IdeTools.usages(project, "app/Price.php", "of", 0) }
        assertNull(r.error)
        assertEquals("Cart::of is another method", listOf("app/Cart.php" to 3), r.usages.map { it.file to it.line })
        assertEquals(3, r.declared.single().line)
        assertNotNull(background { IdeTools.usages(project, "app/Price.php", "none", 0) }.error)
        assertNotNull(background { IdeTools.usages(project, "../../etc/passwd", "of", 0) }.error)
    }

    fun testDeclaredNamesAreDeclarationsNotEveryVariable() {
        val names = ChangeRules.declared(listOf("<?php\nclass A { private ?int \$rate = 1; const int MAX = 2; function go(\$arg) { \$local = 1; } }"))
        assertEquals(setOf("a", "rate", "max", "go"), names - "int")
    }

    fun testATextOfAModelCanNotHangTheRules() {
        val started = System.nanoTime()
        val types = "private " + "a ".repeat(ChangeRules.MAX_CHARS / 2 - 10)
        val mods = "static ".repeat(ChangeRules.MAX_CHARS / 7)
        assertTrue(ChangeRules.declared(listOf(types, mods)).isEmpty())
        assertTrue("linear time", System.nanoTime() - started < 5_000_000_000)
        val skipped = mutableMapOf<String, String>()
        val big = ChangedFile("big.php", "", "x".repeat(ChangeRules.MAX_CHARS + 1))
        assertEquals(listOf("a.php"), ChangeRules.accepted(listOf(big, ChangedFile("a.php", "", "x")), skipped).map { it.path })
        assertEquals(mapOf("big.php" to "too large"), skipped)
    }

    fun testTheMcpServerOfTheIdeOffersBothTools() {
        val tools = com.intellij.mcpserver.McpToolsProvider.EP.extensionList.flatMap { it.getTools() }.map { it.descriptor }
            .filter { it.name.startsWith("kolektyv_") }.associateBy { it.name }
        assertEquals(setOf("kolektyv_inspect", "kolektyv_usages"), tools.keys)
        assertEquals(setOf("path", "name"), tools.getValue("kolektyv_usages").inputSchema.requiredProperties - "projectPath")
        assertEquals(setOf("paths", "before", "after"), tools.getValue("kolektyv_inspect").inputSchema.requiredProperties - "projectPath")
    }

    fun testTaskFoldersAreFoundInTheRecentProjects() {
        assertTrue(ChangeRules.taskFolder("/home/u/.local/share/collective/worktrees/01m8/_task"))
        assertFalse(ChangeRules.taskFolder("/home/u/Projects/collective"))
        assertFalse(ChangeRules.taskFolder("/home/u/Projects/collective-phpstorm"))
    }
}
