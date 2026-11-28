package com.wangzan101.mika.core.model

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FallbackChatModelTest {
    private val caps = Capabilities(toolCalls = true, vision = false, contextTokens = 8192, reasoning = false)

    private class FakeChatModel(
        override val name: String,
        private val onComplete: suspend () -> ModelReply,
        private val onStream: (suspend ((String) -> Unit) -> ModelReply)? = null,
    ) : StreamingChatModel {
        var calls = 0
        override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 8192, reasoning = false)

        override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
            calls++
            return onComplete()
        }

        override suspend fun completeStreaming(
            system: String,
            messages: List<Message>,
            tools: List<ToolSpec>,
            onText: (String) -> Unit,
        ): ModelReply {
            calls++
            return onStream?.invoke(onText) ?: onComplete().also { reply ->
                val text = reply.parts.filterIsInstance<Part.Text>().joinToString("") { it.text }
                if (text.isNotEmpty()) onText(text)
            }
        }
    }

    private fun textReply(text: String) = ModelReply(listOf(Part.Text(text)), StopReason.EndTurn, usage = null)

    @Test
    fun primarySuccessSkipsFallbacks() = runBlocking {
        val primary = FakeChatModel("primary", onComplete = { textReply("from-primary") })
        val backup = FakeChatModel("backup", onComplete = { textReply("from-backup") })
        val model = FallbackChatModel(listOf(primary, backup))

        val reply = model.complete("sys", emptyList(), emptyList())
        assertEquals("from-primary", (reply.parts.first() as Part.Text).text)
        assertEquals(1, primary.calls)
        assertEquals(0, backup.calls)
    }

    @Test
    fun failsOverOnRecoverableErrorInCompleteAndStreaming() = runBlocking {
        val primary = FakeChatModel("primary", onComplete = { throw ModelError.Server(503, "down") })
        val second = FakeChatModel("second", onComplete = { throw ModelError.RateLimited(null) })
        val third = FakeChatModel(
            "third",
            onComplete = { textReply("from-third") },
            onStream = { onText ->
                onText("from-third")
                textReply("from-third")
            },
        )
        val model = FallbackChatModel(listOf(primary, second, third))

        val reply = model.complete("sys", emptyList(), emptyList())
        assertEquals("from-third", (reply.parts.first() as Part.Text).text)

        val chunks = mutableListOf<String>()
        val streamReply = model.completeStreaming("sys", emptyList(), emptyList()) { chunks += it }
        assertEquals("from-third", (streamReply.parts.first() as Part.Text).text)
        assertEquals(listOf("from-third"), chunks)
        assertEquals(2, primary.calls)
        assertEquals(2, second.calls)
        assertEquals(2, third.calls)
    }

    @Test
    fun cancellationIsNeverSwallowedOrRetriedOnBackup() = runBlocking {
        val primary = FakeChatModel("primary", onComplete = { throw CancellationException("stopped") })
        val backup = FakeChatModel("backup", onComplete = { textReply("should-not-run") })
        val model = FallbackChatModel(listOf(primary, backup))

        var caught: Throwable? = null
        try {
            model.completeStreaming("sys", emptyList(), emptyList()) {}
        } catch (e: CancellationException) {
            caught = e
        }
        assertTrue(caught is CancellationException)
        assertEquals(0, backup.calls)
    }

    @Test
    fun nonFailoverErrorStopsImmediately() = runBlocking {
        val primary = FakeChatModel("primary", onComplete = { throw ModelError.ContentRefused() })
        val backup = FakeChatModel("backup", onComplete = { textReply("should-not-run") })
        val model = FallbackChatModel(listOf(primary, backup))

        var caught: Throwable? = null
        try {
            model.complete("sys", emptyList(), emptyList())
        } catch (e: Throwable) {
            caught = e
        }
        assertTrue(caught is ModelError.ContentRefused)
        assertEquals(0, backup.calls)
    }
}
