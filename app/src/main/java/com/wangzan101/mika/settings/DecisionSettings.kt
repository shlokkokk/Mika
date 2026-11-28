package com.wangzan101.mika.settings

import android.content.Context
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.ModelRole
import com.wangzan101.mika.core.model.decision.ChatModelDecisionModel
import com.wangzan101.mika.core.model.decision.DecisionConfig
import com.wangzan101.mika.core.model.decision.DecisionModel
import com.wangzan101.mika.core.model.decision.DecisionProtocol
import com.wangzan101.mika.core.model.decision.DecisionSource
import com.wangzan101.mika.core.model.decision.GoogleDecisionModel
import com.wangzan101.mika.core.model.decision.SystemOneDecisionModel
import com.wangzan101.mika.core.model.usage.UsagePurpose
import com.wangzan101.mika.core.model.usage.UsageSink
import com.wangzan101.mika.core.model.usage.UsageSource
import com.wangzan101.mika.core.workspace.AtomicFiles
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

/** Independent, opt-in decision service. Its key never enters the public state or the provider store. */
class DecisionSettings(
    private val dir: File,
    private val cipher: KeyCipher,
    private val usage: UsageSink = UsageSink { _, _ -> },
    private val roleModelProvider: (DecisionSource, Boolean) -> List<ChatModel> = { _, _ -> emptyList() },
    private val geminiKeyProvider: () -> String? = { null },
) {
    private val file = File(dir, "decision-model.bin")
    private val mutable = MutableStateFlow(runCatching { read()?.first }.getOrNull() ?: DecisionConfig())
    val state: StateFlow<DecisionConfig> = mutable.asStateFlow()

    @Synchronized fun apiKey(): String = runCatching {
        read()?.takeIf { it.first == state.value }?.second.orEmpty()
    }.getOrDefault("")

    fun storedGeminiApiKey(): String = runCatching { geminiKeyProvider()?.trim().orEmpty() }.getOrDefault("")

    private fun effectiveApiKey(config: DecisionConfig, explicitKey: String): String {
        val trimmed = explicitKey.trim()
        if (trimmed.isNotEmpty()) return trimmed
        return if (config.protocol == DecisionProtocol.Google) storedGeminiApiKey() else ""
    }

    fun hasRoleModel(source: DecisionSource, useFallbackChain: Boolean = false): Boolean =
        source != DecisionSource.Own && roleModelProvider(source, useFallbackChain).isNotEmpty()

    fun canSave(config: DecisionConfig, apiKey: String): Boolean = when (config.source) {
        DecisionSource.Own -> valid(config, effectiveApiKey(config, apiKey))
        DecisionSource.Main, DecisionSource.Light ->
            valid(config, apiKey) && (!config.enabled || hasRoleModel(config.source, config.useFallbackChain))
    }

    fun canTest(config: DecisionConfig, apiKey: String): Boolean = when (config.source) {
        DecisionSource.Own -> valid(config.copy(enabled = true), effectiveApiKey(config, apiKey))
        DecisionSource.Main, DecisionSource.Light -> hasRoleModel(config.source, config.useFallbackChain)
    }

    /** Write the complete encrypted record before publishing it to new tasks. No network request is made. */
    @Synchronized fun save(config: DecisionConfig, apiKey: String) {
        val next = config.copy(endpoint = config.endpoint.trim(), model = config.model.trim())
        val key = apiKey.trim()
        require(canSave(next, key)) { "Invalid decision model configuration" }
        val bytes = buildJsonObject {
            put("enabled", next.enabled)
            put("source", next.source.name)
            put("useFallbackChain", next.useFallbackChain)
            put("endpoint", next.endpoint)
            put("model", next.model)
            put("protocol", next.protocol.name)
            put("apiKey", key)
        }.toString().toByteArray(Charsets.UTF_8)
        dir.mkdirs()
        val tmp = File(dir, file.name + ".tmp")
        try {
            AtomicFiles.write(file, cipher.encrypt(bytes), durable = false, temp = tmp)
            mutable.value = next
        } finally { bytes.fill(0); tmp.delete() }
    }

    /** Disabled, corrupt, unreadable or incomplete settings fall back to the existing models. */
    @Synchronized fun createModel(): DecisionModel? {
        val config = state.value
        if (!config.enabled) return null
        val key = apiKey()
        if (!canSave(config, key)) return null
        return runCatching { testModel(config, key) }.getOrNull()
    }

    /** Unsaved synthetic probes use the same client and accounting, without enabling the service. */
    internal fun testModel(config: DecisionConfig, apiKey: String): DecisionModel {
        if (config.source != DecisionSource.Own) {
            val models = roleModelProvider(config.source, config.useFallbackChain)
            require(models.isNotEmpty()) { "No ${config.source.name} model configured" }
            return ChatModelDecisionModel(models)
        }
        val resolvedKey = effectiveApiKey(config, apiKey)
        val protocol = if (config.protocol == DecisionProtocol.Google) {
            DecisionProtocol.Google
        } else {
            DecisionConfig.inferredProtocol(config.endpoint, config.model)
        }
        val normalized = config.copy(enabled = true, protocol = protocol)
        require(valid(normalized, resolvedKey)) { "Invalid decision model configuration" }
        val endpoint = normalized.endpoint.trim()
        val model = normalized.model.trim()
        return when (protocol) {
            DecisionProtocol.Google -> {
                val source = UsageSource("google-decision", "Google", model, UsagePurpose.Other)
                GoogleDecisionModel(endpoint, resolvedKey, model,
                    onUsage = { tokens, attempts -> usage.record(source, tokens, attempts) })
            }
            DecisionProtocol.SystemOne -> {
                val source = UsageSource("jev-decision", "Jev", model, UsagePurpose.Other)
                SystemOneDecisionModel(endpoint, resolvedKey, model,
                    onUsage = { tokens, attempts -> usage.record(source, tokens, attempts) })
            }
        }
    }

    private fun read(): Pair<DecisionConfig, String>? {
        if (!file.isFile) return null
        val bytes = cipher.decrypt(file.readBytes())
        try {
            val o = Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)) as JsonObject
            fun string(name: String) = (o.getValue(name) as JsonPrimitive).content
            val enabled = (o.getValue("enabled") as JsonPrimitive).booleanOrNull ?: error("Invalid enabled state")
            val source = (o["source"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { raw ->
                DecisionSource.entries.firstOrNull { it.name == raw }
            } ?: DecisionSource.Own
            val useFallbackChain = (o["useFallbackChain"] as? JsonPrimitive)?.booleanOrNull ?: false
            val endpoint = string("endpoint")
            val model = string("model")
            val protocol = (o["protocol"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { raw ->
                DecisionProtocol.entries.firstOrNull { it.name == raw }
            } ?: DecisionConfig.inferredProtocol(endpoint, model)
            val config = DecisionConfig(enabled, source, useFallbackChain, endpoint, model, protocol)
            val key = string("apiKey")
            check(valid(config, effectiveApiKey(config, key))) { "Invalid decision model configuration" }
            return config to key
        } finally { bytes.fill(0) }
    }

    companion object {
        @Volatile private var instance: DecisionSettings? = null

        fun get(context: Context): DecisionSettings = instance ?: synchronized(this) {
            val app = context.applicationContext
            instance ?: DecisionSettings(
                File(app.filesDir, "settings"),
                KeystoreKeyCipher("mika-decision-key"),
                (app as? MikaApp)?.usage ?: UsageSink { _, _ -> },
                geminiKeyProvider = { ProviderStore.get(app).geminiDeveloperApiKey() },
                roleModelProvider = { source, useFallback ->
                    val store = ProviderStore.get(app)
                    val role = when (source) {
                        DecisionSource.Main -> ModelRole.Main
                        DecisionSource.Light -> ModelRole.Light
                        DecisionSource.Own -> null
                    }
                    if (role == null) emptyList()
                    else buildList {
                        store.modelFor(role)?.let(::add)
                        if (useFallback && isNotEmpty()) {
                            addAll(store.fallbackChain(role).first)
                        }
                    }
                },
            ).also { instance = it }
        }

        fun valid(config: DecisionConfig, apiKey: String): Boolean = when (config.source) {
            DecisionSource.Own ->
                DecisionConfig.isValidEndpoint(config.endpoint.trim()) &&
                    !(config.protocol == DecisionProtocol.Google && DecisionConfig.isAiPlatformEndpoint(config.endpoint)) &&
                    config.model.isNotBlank() &&
                    config.model.none(Char::isISOControl) &&
                    apiKey.trim().all { it.code in 33..126 } &&
                    (!config.enabled || apiKey.isNotBlank())
            DecisionSource.Main, DecisionSource.Light ->
                apiKey.trim().all { it.code in 33..126 }
        }
    }
}
