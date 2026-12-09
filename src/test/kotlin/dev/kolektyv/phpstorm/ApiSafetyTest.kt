package dev.kolektyv.phpstorm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.http.HttpClient

class ApiStatusCheckTest {
    private fun expectError(status: Int, body: String?, expected: Set<Int>): CollectiveApiException {
        try {
            ApiErrors.check(status, body, expected)
        } catch (e: CollectiveApiException) {
            return e
        }
        fail("HTTP $status must not pass for expected $expected")
        throw AssertionError()
    }

    @Test
    fun documentedSuccessStatusReturnsBody() {
        assertEquals("{\"ok\":true}", ApiErrors.check(200, "{\"ok\":true}", CollectiveApi.OK))
        assertEquals("", ApiErrors.check(201, null, CollectiveApi.CREATED))
    }

    @Test
    fun redirectIsAnErrorNotASuccess() {
        for (status in listOf(301, 302, 303, 307, 308)) {
            val e = expectError(status, "<html>login</html>", CollectiveApi.OK)
            assertEquals(status, e.status)
            assertEquals("redirect", e.error)
            assertTrue(e.message.contains("HTTP $status"))
        }
    }

    @Test
    fun otherSuccessStatusThanDocumentedIsAnError() {
        // A message must answer 201; a 200 (for example a login page) is not an accepted message.
        val e = expectError(200, "<html>login</html>", CollectiveApi.CREATED)
        assertEquals("unexpected_status", e.error)
        assertEquals(204, expectError(204, "", CollectiveApi.OK).status)
    }

    @Test
    fun errorStatusKeepsServerMessage() {
        val e = expectError(422, """{"error":"invalid_decision","message":"Рішення недоступне"}""", CollectiveApi.OK)
        assertEquals("Рішення недоступне", e.message)
        assertEquals("invalid_decision", e.error)
    }

    @Test
    fun clientNeverFollowsRedirects() {
        assertEquals(HttpClient.Redirect.NEVER, CollectiveApi.REDIRECT_POLICY)
    }
}

class ServerOriginTest {
    @Test
    fun normalizesSchemeHostAndDefaultPort() {
        assertEquals("http://127.0.0.1:18200", ServerOrigin.of("http://127.0.0.1:18200/"))
        assertEquals("http://example.org:80", ServerOrigin.of("HTTP://Example.ORG/api"))
        assertEquals("https://example.org:443", ServerOrigin.of(" https://example.org "))
        assertEquals(ServerOrigin.of("http://h:80"), ServerOrigin.of("http://h"))
    }

    @Test
    fun differentServersHaveDifferentOrigins() {
        assertNotEquals(ServerOrigin.of("http://a.test:18200"), ServerOrigin.of("http://b.test:18200"))
        assertNotEquals(ServerOrigin.of("http://a.test:18200"), ServerOrigin.of("http://a.test:18201"))
        assertNotEquals(ServerOrigin.of("http://a.test"), ServerOrigin.of("https://a.test"))
    }

    @Test
    fun invalidUrlHasNoOrigin() {
        assertNull(ServerOrigin.of(""))
        assertNull(ServerOrigin.of("127.0.0.1:18200"))
        assertNull(ServerOrigin.of("ftp://h/"))
        assertNull(ServerOrigin.of("http://"))
        assertNull(ServerOrigin.of("http://a b"))
    }
}
