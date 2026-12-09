package dev.kolektyv.phpstorm

import com.google.gson.JsonParser
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.TimeUnit

/** Address and token of the running Kolektyv desktop app, read from its connect file. */
data class AppConnection(val url: String, val token: String, val source: String)

/**
 * One-click link to the Kolektyv desktop app. On every start the app writes `editor-connect.json` (mode 0600) into
 * its data folder: the core URL of this run (the port changes) and a token issued only for editor plugins; it removes
 * the file when the core stops. The plugin finds the file on Linux, macOS and Windows, and from Windows also inside
 * WSL (the app runs in WSL there, PhpStorm in Windows; WSL 2 forwards 127.0.0.1).
 */
object DesktopLink {
    const val FILE = "editor-connect.json"
    private const val APP_ID = "dev.kolektyv.app"
    private const val REFRESH_MS = 20_000L

    @Volatile private var lastRefresh = 0L

    /**
     * Following the app and its connect file is gone (the core stopped): send no token until it appears again — the
     * old port may belong to another local process by then.
     */
    @Volatile var appDown = false
        private set

    /** Pure: the connect file → connection; only `http://127.0.0.1` / `localhost` with a port, and a non-empty token. */
    fun parse(json: String, source: String): AppConnection? = try {
        val o = JsonParser.parseString(json).asJsonObject
        val url = o.get("url")?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.trimEnd('/').orEmpty()
        val token = o.get("token")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
        val uri = URI(url)
        if (uri.scheme == "http" && uri.host in setOf("127.0.0.1", "localhost") && uri.port in 1..65535 &&
            (uri.path.isNullOrEmpty()) && token.isNotEmpty() && token.none { it.isWhitespace() }
        ) AppConnection(url, token, source) else null
    } catch (_: Exception) {
        null
    }

    /** Pure: where the app writes the file (Tauri app_data_dir) for this OS. */
    fun candidates(os: String, env: Map<String, String>, home: String): List<Path> {
        val o = os.lowercase()
        val dirs = when {
            o.contains("win") -> listOfNotNull(env["APPDATA"]?.let { Paths.get(it, APP_ID) })
            o.contains("mac") || o.contains("darwin") -> listOf(Paths.get(home, "Library", "Application Support", APP_ID))
            else -> listOf(Paths.get(env["XDG_DATA_HOME"]?.takeIf { it.isNotBlank() } ?: Paths.get(home, ".local", "share").toString(), APP_ID))
        }
        return dirs.map { it.resolve(FILE) }
    }

    /** Finds the running app: local files first, then (on Windows) the default WSL distribution. Off the EDT. */
    fun discover(): AppConnection? {
        val os = System.getProperty("os.name").orEmpty()
        for (f in candidates(os, System.getenv(), System.getProperty("user.home").orEmpty())) {
            val text = try {
                if (Files.isRegularFile(f)) Files.readString(f) else null
            } catch (_: Exception) {
                null
            }
            text?.let { parse(it, f.toString()) }?.let { return it }
        }
        return if (os.lowercase().contains("win")) fromWsl() else null
    }

    private fun fromWsl(): AppConnection? = try {
        val p = ProcessBuilder(
            "wsl.exe", "-e", "sh", "-c",
            "cat \"\${XDG_DATA_HOME:-\$HOME/.local/share}/$APP_ID/$FILE\"",
        ).redirectErrorStream(false).start()
        val out = p.inputStream.bufferedReader().use { it.readText() }
        if (p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0) parse(out, "WSL") else null.also { p.destroy() }
    } catch (_: Exception) {
        null
    }

    /** Saves the connection as the plugin's server and token and follows the app from now on. Off the EDT. */
    fun connect(c: AppConnection) {
        appDown = false
        CollectiveToken.set(c.url, c.token)
        CollectiveSettings.getInstance().followApp = true
        CollectiveConnection.applied(c.url, tokenChanged = true)
    }

    /**
     * While the plugin follows the app: at most every [REFRESH_MS] re-reads the connect file and takes the new port /
     * token of a restarted app. Off the EDT (file read, WSL, PasswordSafe).
     */
    fun refreshIfDue() {
        val settings = CollectiveSettings.getInstance()
        if (!settings.followApp) return
        val now = System.currentTimeMillis()
        if (now - lastRefresh < REFRESH_MS) return
        lastRefresh = now
        val c = discover()
        appDown = c == null
        if (c != null && (c.url != settings.serverUrl || CollectiveToken.get(c.url) != c.token)) connect(c)
    }
}
