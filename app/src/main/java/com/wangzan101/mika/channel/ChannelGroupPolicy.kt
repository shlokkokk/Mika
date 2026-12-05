package com.wangzan101.mika.channel

import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.core.run.OwnerIdentity
import com.wangzan101.mika.core.workspace.AtomicFiles
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Per-channel settings for receiving `@mention` messages in servers or group chats.
 * Defaults to all `false` (DMs only, fail-closed).
 */
@Serializable
data class ChannelGroupPolicy(
    val allowGroupMentions: Boolean = false,
    val allowAnyone: Boolean = false,
    val allowNonOwnerPhoneTasks: Boolean = false,
) {
    /** Whether an inbound `@mention` from a server or group chat may be processed. */
    fun allowsGroupMessage(isOwner: Boolean): Boolean =
        allowGroupMentions && (isOwner || allowAnyone)

    /** Whether phone automation and local tools may run for this sender in a group/server. */
    fun allowsPhoneTasks(isOwner: Boolean): Boolean =
        isOwner || (allowGroupMentions && allowAnyone && allowNonOwnerPhoneTasks)
}

/** Atomic on-disk store for [ChannelGroupPolicy], defaulting to fail-closed when missing or unreadable. */
class ChannelGroupPolicyStore(private val file: File) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Synchronized
    fun read(): ChannelGroupPolicy {
        if (!file.exists()) return ChannelGroupPolicy()
        return runCatching { json.decodeFromString(ChannelGroupPolicy.serializer(), file.readText()) }
            .getOrDefault(ChannelGroupPolicy())
    }

    @Synchronized
    fun write(policy: ChannelGroupPolicy) {
        val normalized = when {
            !policy.allowGroupMentions -> ChannelGroupPolicy()
            !policy.allowAnyone -> policy.copy(allowNonOwnerPhoneTasks = false)
            else -> policy
        }
        AtomicFiles.write(file, json.encodeToString(ChannelGroupPolicy.serializer(), normalized), durable = true)
    }

    @Synchronized
    fun clear() {
        runCatching { file.delete() }
    }
}

const val GROUP_PEER_PREFIX = "group:"

fun ChannelPeer.isGroupPeer(): Boolean = peerId.startsWith(GROUP_PEER_PREFIX)

fun ChannelPeer.groupSenderId(): String = peerId.removePrefix(GROUP_PEER_PREFIX)

/**
 * Wraps a DM [OwnerIdentity] so group/server `@mention` peers are authorized according to [policy].
 */
fun groupAwareOwnerIdentity(
    dmOwners: OwnerIdentity,
    policy: () -> ChannelGroupPolicy,
    ownerUserId: () -> String?,
): OwnerIdentity = object : OwnerIdentity {
    override fun isOwner(peer: ChannelPeer): Boolean =
        if (peer.isGroupPeer()) policy().allowsGroupMessage(peer.groupSenderId() == ownerUserId())
        else dmOwners.isOwner(peer)
}

/** Shared helpers for detecting and stripping bot `@mention` prefixes in server/group messages. */
object ChannelGroupMentions {
    /**
     * Extracts text addressed to a Discord or Slack bot via `<@botUserId>` (or `<@!botUserId>`).
     * Returns `null` if the bot was not mentioned or no prompt text remains after stripping.
     */
    fun extractUserIdMention(text: String, botUserId: String?): String? {
        val id = botUserId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val regex = Regex("<@!?${Regex.escape(id)}>")
        if (!regex.containsMatchIn(text)) return null
        return regex.replace(text, " ").replace(Regex("\\s+"), " ").trim().takeIf { it.isNotEmpty() }
    }

    /**
     * Extracts text addressed to a Telegram bot in a group via `@botUsername` or a reply to the bot.
     * Returns `null` if neither applies or no prompt text remains.
     */
    fun extractTelegramGroupText(text: String, botUsername: String?, isReplyToBot: Boolean): String? {
        val username = botUsername?.trim()?.removePrefix("@")?.takeIf { it.isNotEmpty() }
        if (username != null) {
            val regex = Regex("(?<![A-Za-z0-9_])@${Regex.escape(username)}(?![A-Za-z0-9_])", RegexOption.IGNORE_CASE)
            if (regex.containsMatchIn(text)) {
                return regex.replace(text, " ").replace(Regex("\\s+"), " ").trim().takeIf { it.isNotEmpty() }
            }
        }
        if (isReplyToBot) {
            return text.trim().takeIf { it.isNotEmpty() }
        }
        return null
    }
}
