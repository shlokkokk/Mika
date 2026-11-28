package com.wangzan101.mika.core.model.decision

import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelError
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

class ChatModelDecisionModelTest {
    private class StubChatModel(
        override val name: String,
        private val reply: suspend () -> ModelReply,
    ) : ChatModel {
        override val capabilities = Capabilities(toolCalls = false, vision = false, contextTokens = 8192, reasoning = false)
        var calls = 0
        override suspend fun complete(
            system: String,
            messages: List<Message>,
            tools: List<ToolSpec>,
        ): ModelReply {
            calls++
            return reply()
        }
    }

    private fun textReply(text: String) = ModelReply(listOf(Part.Text(text)), StopReason.EndTurn, usage = null)

    @Test fun parsesJsonAndFencedJsonWithOptionalApplicability() = runTest {
        val model = ChatModelDecisionModel(listOf(StubChatModel("primary") {
            textReply("```json\n{\"choice\":\"greeting\",\"probability\":0.92,\"applicable\":0.95}\n```")
        }))
        val result = model.choose(
            state = JsonPrimitive("Hello!"),
            instructions = "Classify",
            options = mapOf("greeting" to "Greeting", "other" to "Other"),
            applicability = "Is it a greeting?",
        )
        assertEquals("greeting", result.choice)
        assertEquals(0.92, result.probability, 1e-6)
        assertEquals(0.95, result.applicable!!, 1e-6)

        val noApp = ChatModelDecisionModel(listOf(StubChatModel("primary") {
            textReply("{\"choice\":\"other\"}")
        })).choose(
            state = JsonPrimitive("Bye"),
            instructions = "Classify",
            options = mapOf("greeting" to "Greeting", "other" to "Other"),
            applicability = null,
        )
        assertEquals("other", noApp.choice)
        assertEquals(1.0, noApp.probability, 1e-6)
        assertNull(noApp.applicable)
    }

    @Test fun fallsBackThroughChainWhenPrimaryFailsOrReturnsInvalidJson() = runTest {
        val primary = StubChatModel("primary") { throw ModelError.QuotaExceeded() }
        val secondary = StubChatModel("secondary") { textReply("not json") }
        val tertiary = StubChatModel("tertiary") {
            textReply("{\"choice\":\"greeting\",\"probability\":0.8}")
        }
        val decision = ChatModelDecisionModel(listOf(primary, secondary, tertiary))
        val choice = decision.choose(
            state = JsonPrimitive("Hi"),
            instructions = "Classify",
            options = mapOf("greeting" to "Greeting", "other" to "Other"),
            applicability = null,
        )
        assertEquals("greeting", choice.choice)
        assertEquals(1, primary.calls)
        assertEquals(1, secondary.calls)
        assertEquals(1, tertiary.calls)
    }

    @Test fun rejectsInvalidChoiceOrEmptyModelsAndSurfacesFinalError() = runTest {
        try {
            ChatModelDecisionModel(emptyList())
            fail("Expected InvalidRequest for empty models")
        } catch (_: DecisionError.InvalidRequest) { }

        val badChoice = ChatModelDecisionModel(listOf(StubChatModel("m") {
            textReply("{\"choice\":\"unknown\",\"probability\":0.9}")
        }))
        try {
            badChoice.choose(JsonPrimitive("Hi"), "Classify", mapOf("greeting" to "G", "other" to "O"), null)
            fail("Expected InvalidResponse for unknown choice")
        } catch (_: DecisionError.InvalidResponse) { }
    }
}
