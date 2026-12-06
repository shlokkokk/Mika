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
        val plainTag = "<@$id>"
        val nickTag = "<@!$id>"
        if (!text.contains(plainTag) && !text.contains(nickTag)) return null
        return collapseWhitespace(text.replace(plainTag, " ").replace(nickTag, " "))
            .takeIf { it.isNotEmpty() }
    }

    /**
     * Extracts text addressed to a Telegram bot in a group via `@botUsername` or a reply to the bot.
     * Returns `null` if neither applies or no prompt text remains.
     */
    fun extractTelegramGroupText(text: String, botUsername: String?, isReplyToBot: Boolean): String? {
        val username = botUsername?.trim()?.removePrefix("@")?.takeIf { it.isNotEmpty() }
        if (username != null) {
            val target = "@$username"
            var pos = 0
            var matched = false
            val out = StringBuilder(text.length)
            while (pos < text.length) {
                val idx = text.indexOf(target, startIndex = pos, ignoreCase = true)
                if (idx < 0) {
                    out.append(text, pos, text.length)
                    break
                }
                val end = idx + target.length
                val beforeOk = idx == 0 || !isIdentChar(text[idx - 1])
                val afterOk = end == text.length || !isIdentChar(text[end])
                if (beforeOk && afterOk) {
                    matched = true
                    out.append(text, pos, idx)
                    out.append(' ')
                    pos = end
                } else {
                    out.append(text, pos, idx + 1)
                    pos = idx + 1
                }
            }
            if (matched) {
                return collapseWhitespace(out.toString()).takeIf { it.isNotEmpty() }
            }
        }
        if (isReplyToBot) {
            return text.trim().takeIf { it.isNotEmpty() }
        }
        return null
    }

    private fun isIdentChar(c: Char): Boolean =
        c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '_'

    private fun collapseWhitespace(raw: String): String = buildString(raw.length) {
        var inSpace = false
        for (c in raw.trim()) {
            if (c.isWhitespace()) {
                if (!inSpace) {
                    append(' ')
                    inSpace = true
                }
            } else {
                append(c)
                inSpace = false
            }
        }
    }
}
