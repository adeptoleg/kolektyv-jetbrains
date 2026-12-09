package dev.kolektyv.phpstorm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.file.Paths

class DesktopLinkTest {
    @Test
    fun parsesOnlyLoopbackHttpWithPortAndToken() {
        val ok = DesktopLink.parse("""{"app":"kolektyv","url":"http://127.0.0.1:18300/","token":"5|abc"}""", "f")
        assertEquals(AppConnection("http://127.0.0.1:18300", "5|abc", "f"), ok)
        assertEquals("http://localhost:18301", DesktopLink.parse("""{"url":"http://localhost:18301","token":"t"}""", "f")?.url)

        // the token must never go to another host, over https to a remote, without a port or as a path
        assertNull(DesktopLink.parse("""{"url":"http://evil.example:18300","token":"t"}""", "f"))
        assertNull(DesktopLink.parse("""{"url":"https://127.0.0.1:18300","token":"t"}""", "f"))
        assertNull(DesktopLink.parse("""{"url":"http://127.0.0.1","token":"t"}""", "f"))
        assertNull(DesktopLink.parse("""{"url":"http://127.0.0.1:18300/x","token":"t"}""", "f"))
        assertNull(DesktopLink.parse("""{"url":"http://127.0.0.1:18300","token":""}""", "f"))
        assertNull(DesktopLink.parse("""{"url":"http://127.0.0.1:18300","token":"a b"}""", "f"))
        assertNull(DesktopLink.parse("not json", "f"))
        assertNull(DesktopLink.parse("""{"url":["x"],"token":"t"}""", "f"))
    }

    @Test
    fun findsTheAppDataFolderOfEachOs() {
        assertEquals(listOf(Paths.get("/home/u/.local/share/dev.kolektyv.app/editor-connect.json")),
            DesktopLink.candidates("Linux", emptyMap(), "/home/u"))
        assertEquals(listOf(Paths.get("/x/data/dev.kolektyv.app/editor-connect.json")),
            DesktopLink.candidates("Linux", mapOf("XDG_DATA_HOME" to "/x/data"), "/home/u"))
        assertEquals(listOf(Paths.get("/Users/u/Library/Application Support/dev.kolektyv.app/editor-connect.json")),
            DesktopLink.candidates("Mac OS X", emptyMap(), "/Users/u"))
        assertEquals(listOf(Paths.get("C:/Users/u/AppData/Roaming", "dev.kolektyv.app", "editor-connect.json")),
            DesktopLink.candidates("Windows 11", mapOf("APPDATA" to "C:/Users/u/AppData/Roaming"), "C:/Users/u"))
    }
}
