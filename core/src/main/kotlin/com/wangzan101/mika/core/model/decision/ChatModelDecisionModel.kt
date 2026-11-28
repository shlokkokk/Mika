package com.wangzan101.mika.core.model.decision

import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelError
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Adapts one or more [ChatModel] instances (primary model plus optional failover chain)
 * to the [DecisionModel] contract.
 */
class ChatModelDecisionModel(
    private val models: List<ChatModel>,
) : DecisionModel {
    init {
        if (models.isEmpty()) throw DecisionError.InvalidRequest()
    }

    override suspend fun choose(
        state: JsonElement,
        instructions: String,
        options: Map<String, String>,
        applicability: String?,
    ): DecisionChoice {
        if (instructions.isBlank() ||
            options.isEmpty() ||
            options.any { it.key.isBlank() || it.value.isBlank() } ||
            applicability?.isBlank() == true
        ) {
            throw DecisionError.InvalidRequest()
        }
        val system = buildSystemPrompt(includeApplicability = applicability != null)
        val userText = buildUserPayload(state, instructions, options, applicability)
        val messages = listOf(Message(Role.User, listOf(Part.Text(userText)), Author.Mika))
        var lastError: Throwable? = null
        val context = currentCoroutineContext()
        for (model in models) {
            context.ensureActive()
            try {
                val reply = model.complete(system, messages, emptyList())
                val raw = reply.parts.filterIsInstance<Part.Text>().joinToString("") { it.text }
                return parseChoice(raw, options.keys, expectApplicability = applicability != null)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                lastError = error
            }
        }
        throw when (val err = lastError) {
            is DecisionError -> err
            is ModelError.Auth -> err
            is ModelError.QuotaExceeded -> err
            is ModelError.Proxy -> err
            else -> DecisionError.Network()
        }
    }

    private fun buildSystemPrompt(includeApplicability: Boolean): String = buildString {
        append("You are a strict JSON classifier. Select exactly one option key from the provided options. ")
        append("Respond ONLY with a single JSON object (no markdown, no explanation) with keys: ")
        append("\"choice\" (string, exact option key), \"probability\" (number between 0.0 and 1.0)")
        if (includeApplicability) {
            append(", and \"applicable\" (number between 0.0 and 1.0)")
        }
        append(".")
    }

    private fun buildUserPayload(
        state: JsonElement,
        instructions: String,
        options: Map<String, String>,
        applicability: String?,
    ): String = buildJsonObject {
        put("input", state)
        put("instructions", instructions)
        putJsonObject("options") {
            options.forEach { (key, description) -> put(key, description) }
        }
        if (applicability != null) {
            put("applicability", applicability)
        }
    }.toString()

    private fun parseChoice(
        raw: String,
        validKeys: Set<String>,
        expectApplicability: Boolean,
    ): DecisionChoice {
        val obj = extractJsonObject(raw) ?: throw DecisionError.InvalidResponse()
        val choice = (obj["choice"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.takeIf { it in validKeys }
            ?: throw DecisionError.InvalidResponse()
        val probPrimitive = obj["probability"] as? JsonPrimitive
        val probability = if (probPrimitive != null) {
            probPrimitive.doubleOrNull?.takeIf { it.isFinite() && it in 0.0..1.0 }
                ?: throw DecisionError.InvalidResponse()
        } else {
            1.0
        }
        val applicable = if (expectApplicability) {
            val appPrim = obj["applicable"] as? JsonPrimitive ?: throw DecisionError.InvalidResponse()
            when {
                appPrim.doubleOrNull != null -> appPrim.doubleOrNull?.takeIf { it.isFinite() && it in 0.0..1.0 }
                    ?: throw DecisionError.InvalidResponse()
                appPrim.isString -> when (appPrim.content.trim().lowercase()) {
                    "yes", "true" -> 1.0
                    "no", "false" -> 0.0
                    else -> throw DecisionError.InvalidResponse()
                }
                else -> when (appPrim.booleanOrNull) {
                    true -> 1.0
                    false -> 0.0
                    null -> throw DecisionError.InvalidResponse()
                }
            }
        } else {
            null
        }
        return DecisionChoice(choice, probability, applicable)
    }

    private fun extractJsonObject(raw: String): JsonObject? {
        val trimmed = raw.trim()
        val candidates = buildList {
            add(trimmed)
            if (trimmed.startsWith("```")) {
                val stripped = trimmed
                    .removePrefix("```json")
                    .removePrefix("```JSON")
                    .removePrefix("```")
                    .removeSuffix("```")
                    .trim()
                add(stripped)
            }
            val start = trimmed.indexOf('{')
            val end = trimmed.lastIndexOf('}')
            if (start >= 0 && end > start) {
                add(trimmed.substring(start, end + 1))
            }
        }
        for (candidate in candidates) {
            val parsed = runCatching { Json.parseToJsonElement(candidate) as? JsonObject }.getOrNull()
            if (parsed != null) return parsed
        }
        return null
    }
}
