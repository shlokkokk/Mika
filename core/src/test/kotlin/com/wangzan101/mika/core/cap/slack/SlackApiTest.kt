package com.wangzan101.mika.core.cap.slack

import kotlinx.coroutines.test.runTest
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SlackApiTest {

    @Test fun tokenValidationAndManifest() {
        val bot = "xoxb-1234567890-1234567890-abcdefghij"
        val app = "xapp-1-A0123456789-1234567890-abcdefghij"
        assertEquals(bot, SlackApi.sanitizeToken("  \"Bearer $bot\" "))
        assertTrue(SlackApi.isValidBotTokenFormat(bot))
        assertFalse(SlackApi.isValidBotTokenFormat(app))
        assertTrue(SlackApi.isValidAppTokenFormat(app))
        assertFalse(SlackApi.isValidAppTokenFormat(bot))
        assertTrue(SlackApi.appManifestJson().contains("\"socket_mode_enabled\": true"))
        assertTrue(SlackApi.appManifestJson().contains("\"message.im\""))
    }

    @Test fun pairCodeAndTextSplit() {
        assertTrue(SlackApi.extractPairCode("!pair ab23cd", "AB23CD"))
        assertTrue(SlackApi.extractPairCode("/pair AB23CD", "AB23CD"))
        assertFalse(SlackApi.extractPairCode("!pair WRONG", "AB23CD"))

        val p1 = "a".repeat(2500)
        val p2 = "b".repeat(2500)
        val chunks = SlackApi.splitSlackText("$p1\n\n$p2", maxLen = 3900)
        assertEquals(2, chunks.size)
        assertEquals(p1, chunks[0])
        assertEquals(p2, chunks[1])
    }

    @Test fun authTestAndPostMessageWithRetry() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setBody("""{"ok":true,"team":"Acme","user":"mika","team_id":"T1","user_id":"U_BOT"}"""))
            server.enqueue(MockResponse().setResponseCode(429).addHeader("Retry-After", "1"))
            server.enqueue(MockResponse().setBody("""{"ok":true,"ts":"123.456"}"""))

            val api = SlackApi(baseUrl = server.url("/api").toString().trimEnd('/'))
            val id = api.authTest("xoxb-1234567890-1234567890-abcdefghij")
            assertEquals("U_BOT", id.userId)
            assertEquals("T1", id.teamId)

            api.postMessage("xoxb-1234567890-1234567890-abcdefghij", "D1", "hello", threadTs = "111.222")
            assertEquals(3, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test fun socketModeAcknowledgesEnvelopeAndFiltersDmOnly() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val acks = mutableListOf<String>()
            server.enqueue(
                MockResponse().withWebSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            webSocket.send("""{"type":"hello"}""")
                            // Channel message should be ignored
                            webSocket.send("""{"envelope_id":"env-1","type":"events_api","payload":{"team_id":"T1","event_id":"Ev1","event":{"type":"message","channel_type":"channel","channel":"C1","user":"U1","text":"hi"}}}""")
                            // Valid DM message
                            webSocket.send("""{"envelope_id":"env-2","type":"events_api","payload":{"team_id":"T1","event_id":"Ev2","event":{"type":"message","channel_type":"im","channel":"D1","user":"U1","text":"hello mika","ts":"100.2"}}}""")
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            acks += text
                            if (acks.size >= 2) webSocket.close(1000, "done")
                        }
                    },
                ),
            )
            val socket = SlackSocket()
            val events = mutableListOf<SlackSocket.Event>()
            val wsUrl = server.url("/").toString().replace("http://", "ws://")
            socket.runSession(wsUrl) { events += it }

            assertEquals(2, acks.size)
            assertTrue(acks[0].contains("env-1"))
            assertTrue(acks[1].contains("env-2"))
            val msgs = events.filterIsInstance<SlackSocket.Event.Message>()
            assertEquals(1, msgs.size)
            assertEquals("Ev2", msgs.single().message.eventId)
            assertEquals("hello mika", msgs.single().message.text)
        } finally {
            server.shutdown()
        }
    }
}
