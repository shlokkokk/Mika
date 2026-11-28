package com.wangzan101.mika.core.model

import com.wangzan101.mika.core.agent.FailoverPolicy
import kotlinx.coroutines.CancellationException

/**
 * Wraps an ordered list of [ChatModel]s (primary first, followed by backups) and fails over
 * cleanly across them on recoverable errors for both [complete] and [completeStreaming].
 */
class FallbackChatModel(
    private val models: List<ChatModel>,
) : StreamingChatModel {
    init {
        require(models.isNotEmpty()) { "FallbackChatModel requires at least one model" }
    }

    override val capabilities: Capabilities
        get() = models.first().capabilities

    override val name: String
        get() = models.first().name

    override suspend fun complete(
        system: String,
        messages: List<Message>,
        tools: List<ToolSpec>,
    ): ModelReply {
        var lastError: Throwable? = null
        for ((index, model) in models.withIndex()) {
            try {
                return model.complete(system, messages, tools)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                lastError = e
                val hasNext = index < models.lastIndex
                if (!hasNext || !canFailover(e)) throw e
            }
        }
        throw lastError!!
    }

    override suspend fun completeStreaming(
        system: String,
        messages: List<Message>,
        tools: List<ToolSpec>,
        onText: (String) -> Unit,
    ): ModelReply {
        var lastError: Throwable? = null
        for ((index, model) in models.withIndex()) {
            try {
                if (model is StreamingChatModel) {
                    return model.completeStreaming(system, messages, tools, onText)
                }
                val reply = model.complete(system, messages, tools)
                val full = reply.parts.filterIsInstance<Part.Text>().joinToString("") { it.text }
                if (full.isNotEmpty()) onText(full)
                return reply
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                lastError = e
                val hasNext = index < models.lastIndex
                if (!hasNext || !canFailover(e)) throw e
            }
        }
        throw lastError!!
    }

    private fun canFailover(e: Throwable): Boolean =
        FailoverPolicy.canFailover(e) ||
            e is ModelError.GroupExhausted ||
            e is ModelError.GroupUnavailable
}
