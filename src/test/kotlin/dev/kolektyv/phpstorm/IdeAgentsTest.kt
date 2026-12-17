package dev.kolektyv.phpstorm

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.concurrent.thread

class IdeAgentsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun file(path: String, text: String = ""): Path =
        folder.root.toPath().resolve(path).also { Files.createDirectories(it.parent); Files.writeString(it, text) }

    @Test
    fun onlyInstalledAgentsThatCanBeHeldToReadingAreFound() {
        val root = folder.root.toPath()
        assertEquals(emptyList<IdeAgent>(), IdeAgents.find(root))
        file(".runtimes/node/9.1.0/bin/node")
        val node = file(".runtimes/node/24.22.1/bin/node")
        fun entry(v: String) = file("codex-acp/$v/node_modules/@agentclientprotocol/codex-acp/dist/index.js")
        entry("2.9.0"); file("codex-acp/2.9.0/.installed")
        val newest = entry("2.13.0"); file("codex-acp/2.13.0/.installed")
        entry("3.0.0")   // its installation did not finish
        file("junie/1.0/.installed")
        assertEquals(listOf(IdeAgent("codex-acp", "Codex", listOf(node.toString(), newest.toString()))), IdeAgents.find(root))
    }

    @Test
    fun eachAgentIsLimitedToReading() {
        val claude = Gson().toJson(AgentRules.session("claude-acp", "/x"))
        assertTrue(claude, """"tools":["Read","Glob","Grep"]""" in claude && """"settingSources":[]""" in claude && """"mcpServers":[]""" in claude)
        assertEquals(listOf("permission-profile:consult", "default"), listOf("codex-acp", "claude-acp").map(AgentRules::mode))
        val config = AgentRules.codexConfig(Path.of("/a \"b/@openai"))
        assertTrue(config, "\n\":project_roots\" = \"read\"\n\"/a \\\"b/@openai\" = \"read\"\n" in config && "\"write\"" !in config)
        val p = AgentRules.prompt("де?", listOf(ConsultTurn(1, "a", null), ConsultTurn(2, "b", "c")), "abcdef1234567890")
        assertTrue(p, p.endsWith("Question:\nде?") && """[{"question":"b","answer":"c"}]""" in p && "abcdef123456:" in p)
    }

    /** An agent that answers by [script]: each message of the client gives the lines to send back. */
    private fun client(script: (JsonObject) -> List<String>): AcpClient {
        val toAgent = PipedOutputStream()
        val fromAgent = PipedOutputStream()
        val agentIn = PipedInputStream(toAgent, 1 shl 16)
        val clientIn = PipedInputStream(fromAgent, 1 shl 16)
        thread(isDaemon = true) {
            fromAgent.use { out ->
                agentIn.bufferedReader().lineSequence().forEach { l ->
                    val lines = script(JsonParser.parseString(l).asJsonObject)
                    if ("END" in lines) return@use
                    lines.forEach { out.write("$it\n".toByteArray()) }
                    out.flush()
                }
            }
        }
        return AcpClient(clientIn, toAgent)
    }

    private fun update(json: String) = """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s","update":$json}}"""
    private fun says(text: String) = update("""{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"$text"}}""")

    @Test
    fun theAnswerIsTheTextAfterTheLastToolAndEveryPermissionIsRefused() {
        val replies = mutableListOf<JsonObject>()
        val c = client { m ->
            when {
                m.strOrNull("method") == "session/prompt" -> listOf(
                    "not json", says("Дивлюсь."), update("""{"sessionUpdate":"tool_call","toolCallId":"t","title":"Read"}"""),
                    update("""{"sessionUpdate":"tool_call_update","toolCallId":"t","title":"Read a.txt"}"""),
                    """{"jsonrpc":"2.0","id":"p1","method":"session/request_permission","params":{"options":[{"optionId":"yes","kind":"allow_once"},{"optionId":"no","kind":"reject_once"}]}}""",
                    """{"jsonrpc":"2.0","id":7,"method":"fs/write_text_file","params":{"path":"/x"}}""",
                )
                else -> {
                    replies += m
                    if (replies.size < 2) emptyList() else listOf(says("Ось "), says("тут."), """{"jsonrpc":"2.0","id":1,"result":{"stopReason":"end_turn"}}""")
                }
            }
        }
        assertEquals(AgentAnswer("Ось тут.", listOf("Read a.txt")), c.prompt("s", "де?", 10))
        assertEquals("no", replies[0].objOrNull("result")?.objOrNull("outcome")?.str("optionId"))
        assertTrue(replies[1].has("error"))
    }

    @Test
    fun aRefusalAndTheEndOfTheAgentAreFailures() {
        fun failure(c: AcpClient) = try {
            c.prompt("s", "x", 10).let { null }
        } catch (e: IdeAgentException) {
            e.message
        }
        assertEquals("no login", failure(client { listOf("""{"jsonrpc":"2.0","id":1,"error":{"code":1,"message":"no login"}}""") }))
        assertEquals(I18n.message("consult.agent_stopped"), failure(client { listOf("END") }))
        assertEquals(I18n.message("consult.agent_stopped"), failure(client { listOf("""{"jsonrpc":"2.0","id":1,"result":{"stopReason":"max_tokens"}}""") }))
    }

    private fun git(dir: Path, vararg args: String) =
        assertEquals(0, ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@t") + args).directory(dir.toFile()).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor())

    /** A script in place of an agent: it shows what its folder holds and tries to leave a trace in the repository. */
    @Test
    fun theAgentWorksInACopyOfTheLastCommit() {
        assumeTrue(Files.isExecutable(Path.of("/bin/sh")) && Files.isExecutable(Path.of("/usr/bin/git")))
        val repo = folder.newFolder("repo").toPath()
        git(repo, "init", "-q")
        Files.writeString(repo.resolve(".gitignore"), "/.env.local\n")
        Files.writeString(repo.resolve(".env"), "COMMITTED")
        Files.writeString(repo.resolve(".gitattributes"), "tests export-ignore\n*.php filter=evil.x\n")
        Files.createDirectories(repo.resolve("tests"))
        Files.writeString(repo.resolve("tests/T.php"), "t")
        Files.createDirectories(repo.resolve("app"))
        for (f in listOf("app/.env", "app/.ENV.local", "app/.env.example", "app/env.php")) Files.writeString(repo.resolve(f), "X=1")
        git(repo, "add", "-A")
        git(repo, "commit", "-qm", "x")
        Files.writeString(repo.resolve(".env.local"), "SECRET")
        for (k in listOf("smudge", "process")) git(repo, "config", "filter.evil.x.$k", "touch '${folder.root}/filter-ran'; cat")
        git(repo, "config", "filter.evil.x.required", "true")
        Files.writeString(repo.resolve("draft.txt"), "uncommitted")
        val before = Files.readAllBytes(repo.resolve(".git/index")).toList()
        val sh = file("agent.sh", """
            read a; echo '{"jsonrpc":"2.0","id":1,"result":{}}'
            read a; echo '{"jsonrpc":"2.0","id":2,"result":{"sessionId":"s","modes":{"availableModes":[{"id":"default"}]}}}'
            read a; echo '{"jsonrpc":"2.0","id":3,"result":{}}'
            read a; touch trace; pwd > '${folder.root}/pwd'
            t=$(find . -type f | LC_ALL=C sort | tr '\n' ' ')
            echo '{"jsonrpc":"2.0","method":"session/update","params":{"update":{"sessionUpdate":"agent_message_chunk","content":{"text":"'"${'$'}t"'"}}}}'
            echo '{"jsonrpc":"2.0","method":"session/update","params":{"update":{"sessionUpdate":"tool_call_update","toolCallId":"1","title":"Read '"${'$'}PWD"'/a.txt"}}}'
            echo '{"jsonrpc":"2.0","id":4,"result":{"stopReason":"end_turn"}}'
            sleep 60
        """.trimIndent().replace("t=$(", "t=${'$'}("))
        val c = IdeConsultant(IdeAgent("claude-acp", "Claude", listOf("/bin/sh", sh.toString())), repo)
        assertEquals(AgentAnswer("./.gitattributes ./.gitignore ./app/.env.example ./app/env.php ./tests/T.php ./trace", listOf("Read a.txt")), c.ask("х?", emptyList()))
        assertEquals(40, c.commit?.length)
        assertFalse("the copy is removed", Files.exists(Path.of(Files.readString(folder.root.toPath().resolve("pwd")).trim())))
        assertFalse(Files.exists(repo.resolve("trace")))
        assertFalse("a program from the settings of the repository", Files.exists(folder.root.toPath().resolve("filter-ran")))
        assertEquals("the index of the user", before, Files.readAllBytes(repo.resolve(".git/index")).toList())
    }

    @Test
    fun anAgentWithoutTheReadingModeGetsNoQuestion() {
        assumeTrue(Files.isExecutable(Path.of("/bin/sh")) && Files.isExecutable(Path.of("/usr/bin/git")))
        val repo = folder.newFolder("r").toPath()
        git(repo, "init", "-q")
        git(repo, "commit", "-qm", "x", "--allow-empty")
        val sh = file("bad.sh", """
            read a; echo '{"jsonrpc":"2.0","id":1,"result":{}}'
            read a; echo '{"jsonrpc":"2.0","id":2,"result":{"sessionId":"s","modes":{"availableModes":[{"id":"auto"}]}}}'
            read a && touch '${folder.root}/asked'
        """.trimIndent())
        try {
            IdeConsultant(IdeAgent("claude-acp", "Claude", listOf("/bin/sh", sh.toString())), repo).ask("х?", emptyList())
            fail()
        } catch (e: IdeAgentException) {
            assertEquals(I18n.message("consult.agent_unsafe"), e.message)
        }
        assertFalse(Files.exists(folder.root.toPath().resolve("asked")))
        assertNull(IdeConsultant(IdeAgent("x", "x", emptyList()), repo).commit)
    }
}
