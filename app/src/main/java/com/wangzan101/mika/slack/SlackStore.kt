package com.wangzan101.mika.slack

import android.content.Context
import android.util.Log
import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.core.workspace.AtomicFiles
import com.wangzan101.mika.settings.KeystoreKeyCipher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
data class SlackAccount(
    val botToken: String,
    val appToken: String,
    val botUserId: String,
    val botName: String,
    val teamId: String,
    val teamName: String = "",
    val ownerUserId: String,
    val dmChannelId: String,
    val enabled: Boolean = true,
)

@Serializable
data class SlackJournaledMessage(
    val messageId: String,
    val peer: ChannelPeer,
    val text: String,
    val imageFailure: Boolean = false,
    val recordedAt: Long = System.currentTimeMillis(),
)

@Serializable
private data class SlackState(
    val recentThreads: Map<String, String> = emptyMap(),
    val pending: List<SlackJournaledMessage> = emptyList(),
    val acknowledgedMessages: List<String> = emptyList(),
    val processedEventIds: List<String> = emptyList(),
)

@Serializable
private data class SlackUnlockGrant(
    val allowed: Boolean = false,
    val ownerUserId: String = "",
    val dmChannelId: String = "",
)

class SlackStore internal constructor(
    private val dir: File,
    private val cipher: Cipher,
) {
    interface Cipher {
        fun encrypt(plain: ByteArray): ByteArray
        fun decrypt(data: ByteArray): ByteArray
    }

    constructor(context: Context) : this(
        File(context.filesDir, "slack"),
        object : Cipher {
            private val kc = KeystoreKeyCipher("mika-slack-account")
            override fun encrypt(plain: ByteArray) = kc.encrypt(plain)
            override fun decrypt(data: ByteArray) = kc.decrypt(data)
        },
    )

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val accountFile get() = File(dir, "account.enc")
    private val stateFile get() = File(dir, "state.json")
    private val unlockFile get() = File(dir, "unlock.json")

    private val _account = MutableStateFlow<SlackAccount?>(null)
    val account: StateFlow<SlackAccount?> = _account.asStateFlow()

    private val _unlockAllowed = MutableStateFlow(false)
    val unlockAllowed: StateFlow<Boolean> = _unlockAllowed.asStateFlow()

    @Volatile
    private var stateCache: SlackState? = null

    init {
        _account.value = readAccountLocked()
        _unlockAllowed.value = readUnlockLocked()?.allowed == true
    }

    @Synchronized
    fun current(): SlackAccount? = _account.value

    @Synchronized
    fun saveAccount(account: SlackAccount) {
        dir.mkdirs()
        val raw = json.encodeToString(SlackAccount.serializer(), account).encodeToByteArray()
        AtomicFiles.write(accountFile, cipher.encrypt(raw), durable = true)
        _account.value = account
    }

    @Synchronized
    fun setEnabled(enabled: Boolean): SlackAccount? {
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
            SlackUnlockGrant(allowed = true, ownerUserId = acc.ownerUserId, dmChannelId = acc.dmChannelId)
        } else {
            SlackUnlockGrant(allowed = false)
        }
        AtomicFiles.write(unlockFile, json.encodeToString(SlackUnlockGrant.serializer(), grant), durable = true)
        _unlockAllowed.value = grant.allowed
    }

    @Synchronized
    fun canUnlock(peer: ChannelPeer?): Boolean {
        if (peer == null || peer.channelId != SlackChannel.ID) return false
        val grant = readUnlockLocked() ?: return false
        if (!grant.allowed) return false
        val acc = _account.value ?: return false
        return acc.ownerUserId == grant.ownerUserId &&
            acc.dmChannelId == grant.dmChannelId &&
            peer.peerId == grant.ownerUserId &&
            peer.threadId == grant.dmChannelId
    }

    @Synchronized
    fun isProcessed(eventId: String): Boolean {
        if (eventId.isBlank()) return true
        return eventId in readStateLocked().processedEventIds
    }

    @Synchronized
    fun markProcessed(eventId: String) {
        if (eventId.isBlank()) return
        val s = readStateLocked()
        if (eventId in s.processedEventIds) return
        val next = (s.processedEventIds + eventId).takeLast(MAX_PROCESSED_IDS)
        writeStateLocked(s.copy(processedEventIds = next))
    }

    @Synchronized
    fun rememberThread(peer: ChannelPeer, threadTs: String?) {
        val s = readStateLocked()
        val map = if (threadTs.isNullOrBlank()) s.recentThreads - peerKey(peer)
        else s.recentThreads + (peerKey(peer) to threadTs)
        writeStateLocked(s.copy(recentThreads = map))
    }

    @Synchronized
    fun lastThread(peer: ChannelPeer): String? = readStateLocked().recentThreads[peerKey(peer)]

    @Synchronized
    fun journal(
        messageId: String,
        peer: ChannelPeer,
        text: String,
        imageFailure: Boolean = false,
        expectedAccount: SlackAccount? = null,
    ): Boolean {
        val current = _account.value ?: return false
        if (expectedAccount != null && current.ownerUserId != expectedAccount.ownerUserId) return false
        val s = readStateLocked()
        if (s.pending.any { it.messageId == messageId } || messageId in s.acknowledgedMessages) return true
        val entry = SlackJournaledMessage(messageId, peer, text, imageFailure)
        writeStateLocked(s.copy(pending = s.pending + entry))
        return true
    }

    @Synchronized
    fun pendingMessages(): List<SlackJournaledMessage> = readStateLocked().pending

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

    private fun readAccountLocked(): SlackAccount? = runCatching {
        if (!accountFile.isFile) return@runCatching null
        val plain = cipher.decrypt(accountFile.readBytes()).decodeToString()
        json.decodeFromString(SlackAccount.serializer(), plain)
    }.onFailure { Log.w(TAG, "Failed to read slack account", it) }.getOrNull()

    private fun readStateLocked(): SlackState {
        stateCache?.let { return it }
        val loaded = runCatching {
            if (!stateFile.isFile) SlackState()
            else json.decodeFromString(SlackState.serializer(), stateFile.readText())
        }.getOrElse { SlackState() }
        stateCache = loaded
        return loaded
    }

    private fun writeStateLocked(state: SlackState) {
        dir.mkdirs()
        stateCache = state
        AtomicFiles.write(stateFile, json.encodeToString(SlackState.serializer(), state), durable = false)
    }

    private fun readUnlockLocked(): SlackUnlockGrant? = runCatching {
        if (!unlockFile.isFile) return@runCatching null
        json.decodeFromString(SlackUnlockGrant.serializer(), unlockFile.readText())
    }.getOrNull()

    private fun peerKey(peer: ChannelPeer) = "${peer.peerId}:${peer.threadId}"

    companion object {
        private const val TAG = "SlackStore"
        private const val MAX_ACK_IDS = 128
        private const val MAX_PROCESSED_IDS = 256
    }
}
