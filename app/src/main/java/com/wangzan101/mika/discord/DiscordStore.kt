package com.wangzan101.mika.discord

import android.content.Context
import android.util.Log
import com.wangzan101.mika.core.workspace.AtomicFiles
import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.settings.KeystoreKeyCipher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
data class DiscordAccount(
    val botToken: String,
    val botUserId: String,
    val botUsername: String,
    val botDisplayName: String = "",
    val applicationId: String,
    val ownerUserId: String,
    val ownerUsername: String = "",
    val dmChannelId: String,
    val enabled: Boolean = true,
)

@Serializable
data class DiscordJournaledMessage(
    val messageId: String,
    val peer: ChannelPeer,
    val text: String,
    val imageFailure: Boolean = false,
    val recordedAt: Long = System.currentTimeMillis(),
)

@Serializable
private data class DiscordState(
    val recentSources: Map<String, String> = emptyMap(),
    val pending: List<DiscordJournaledMessage> = emptyList(),
    val acknowledgedMessages: List<String> = emptyList(),
    val processedMessageIds: List<String> = emptyList(),
)

@Serializable
private data class DiscordUnlockGrant(
    val allowed: Boolean = false,
    val ownerUserId: String = "",
    val dmChannelId: String = "",
)

class DiscordStore internal constructor(
    private val dir: File,
    private val cipher: Cipher,
) {
    interface Cipher {
        fun encrypt(plain: ByteArray): ByteArray
        fun decrypt(data: ByteArray): ByteArray
    }

    constructor(context: Context) : this(
        File(context.filesDir, "discord"),
        object : Cipher {
            private val kc = KeystoreKeyCipher("mika-discord-account")
            override fun encrypt(plain: ByteArray) = kc.encrypt(plain)
            override fun decrypt(data: ByteArray) = kc.decrypt(data)
        },
    )

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val accountFile get() = File(dir, "account.enc")
    private val stateFile get() = File(dir, "state.json")
    private val unlockFile get() = File(dir, "unlock.json")

    private val _account = MutableStateFlow<DiscordAccount?>(null)
    val account: StateFlow<DiscordAccount?> = _account.asStateFlow()

    private val _unlockAllowed = MutableStateFlow(false)
    val unlockAllowed: StateFlow<Boolean> = _unlockAllowed.asStateFlow()

    @Volatile
    private var stateCache: DiscordState? = null

    init {
        _account.value = readAccountLocked()
        _unlockAllowed.value = readUnlockLocked()?.allowed == true
    }

    @Synchronized
    fun current(): DiscordAccount? = _account.value

    @Synchronized
    fun saveAccount(account: DiscordAccount) {
        dir.mkdirs()
        val raw = json.encodeToString(DiscordAccount.serializer(), account).encodeToByteArray()
        AtomicFiles.write(accountFile, cipher.encrypt(raw), durable = true)
        _account.value = account
    }

    @Synchronized
    fun setEnabled(enabled: Boolean): DiscordAccount? {
        val current = _account.value ?: return null
        if (current.enabled == enabled) return current
        val updated = current.copy(enabled = enabled)
        saveAccount(updated)
        return updated
    }

    @Synchronized
    fun isOwner(userId: String, channelId: String): Boolean {
        val acc = _account.value ?: return false
        return acc.ownerUserId == userId && acc.dmChannelId == channelId
    }

    @Synchronized
    fun setUnlockAllowed(allowed: Boolean) {
        dir.mkdirs()
        val acc = _account.value
        val grant = if (allowed && acc != null) {
            DiscordUnlockGrant(allowed = true, ownerUserId = acc.ownerUserId, dmChannelId = acc.dmChannelId)
        } else {
            DiscordUnlockGrant(allowed = false)
        }
        AtomicFiles.write(unlockFile, json.encodeToString(DiscordUnlockGrant.serializer(), grant), durable = true)
        _unlockAllowed.value = grant.allowed
    }

    @Synchronized
    fun canUnlock(peer: ChannelPeer?): Boolean {
        if (peer == null || peer.channelId != DiscordChannel.ID) return false
        val grant = readUnlockLocked() ?: return false
        if (!grant.allowed) return false
        val acc = _account.value ?: return false
        return acc.ownerUserId == grant.ownerUserId &&
            acc.dmChannelId == grant.dmChannelId &&
            peer.peerId == grant.ownerUserId &&
            peer.threadId == grant.dmChannelId
    }

    @Synchronized
    fun isProcessed(messageId: String): Boolean {
        if (messageId.isBlank()) return true
        return messageId in readStateLocked().processedMessageIds
    }

    @Synchronized
    fun markProcessed(messageId: String) {
        if (messageId.isBlank()) return
        val s = readStateLocked()
        if (messageId in s.processedMessageIds) return
        val next = (s.processedMessageIds + messageId).takeLast(MAX_PROCESSED_IDS)
        writeStateLocked(s.copy(processedMessageIds = next))
    }

    @Synchronized
    fun rememberSource(peer: ChannelPeer, messageId: String) {
        val s = readStateLocked()
        writeStateLocked(s.copy(recentSources = s.recentSources + (peerKey(peer) to messageId)))
    }

    @Synchronized
    fun lastSource(peer: ChannelPeer): String? = readStateLocked().recentSources[peerKey(peer)]

    @Synchronized
    fun journal(
        messageId: String,
        peer: ChannelPeer,
        text: String,
        imageFailure: Boolean = false,
        expectedAccount: DiscordAccount? = null,
    ): Boolean {
        val current = _account.value ?: return false
        if (expectedAccount != null && current.ownerUserId != expectedAccount.ownerUserId) return false
        val s = readStateLocked()
        if (s.pending.any { it.messageId == messageId } || messageId in s.acknowledgedMessages) return true
        val entry = DiscordJournaledMessage(messageId, peer, text, imageFailure)
        writeStateLocked(s.copy(pending = s.pending + entry))
        return true
    }

    @Synchronized
    fun pendingMessages(): List<DiscordJournaledMessage> = readStateLocked().pending

    @Synchronized
    fun acknowledge(messageId: String) {
        val s = readStateLocked()
        val ack = (s.acknowledgedMessages + messageId).takeLast(MAX_ACK_IDS)
        writeStateLocked(s.copy(pending = s.pending.filterNot { it.messageId == messageId }, acknowledgedMessages = ack))
    }

    @Synchronized
    fun clear() {
        accountFile.delete()
        stateFile.delete()
        unlockFile.delete()
        stateCache = null
        _account.value = null
        _unlockAllowed.value = false
    }

    private fun readAccountLocked(): DiscordAccount? = runCatching {
        if (!accountFile.isFile) return@runCatching null
        val plain = cipher.decrypt(accountFile.readBytes()).decodeToString()
        json.decodeFromString(DiscordAccount.serializer(), plain)
    }.onFailure { Log.w(TAG, "Failed to read discord account", it) }.getOrNull()

    private fun readStateLocked(): DiscordState {
        stateCache?.let { return it }
        val loaded = runCatching {
            if (!stateFile.isFile) DiscordState()
            else json.decodeFromString(DiscordState.serializer(), stateFile.readText())
        }.getOrElse { DiscordState() }
        stateCache = loaded
        return loaded
    }

    private fun writeStateLocked(state: DiscordState) {
        dir.mkdirs()
        stateCache = state
        AtomicFiles.write(stateFile, json.encodeToString(DiscordState.serializer(), state), durable = false)
    }

    private fun readUnlockLocked(): DiscordUnlockGrant? = runCatching {
        if (!unlockFile.isFile) return@runCatching null
        json.decodeFromString(DiscordUnlockGrant.serializer(), unlockFile.readText())
    }.getOrNull()

    private fun peerKey(peer: ChannelPeer) = "${peer.peerId}:${peer.threadId}"

    companion object {
        private const val TAG = "DiscordStore"
        private const val MAX_ACK_IDS = 128
        private const val MAX_PROCESSED_IDS = 256
    }
}
