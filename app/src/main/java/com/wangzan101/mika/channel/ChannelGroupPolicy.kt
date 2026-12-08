package com.wangzan101.mika.channel

import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.core.workspace.AtomicFiles
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 群聊、服务器频道里 @Mika 的三个开关,默认全关(只收主人私信)。
 * - [allowGroupMentions]:群里 @Mika 时回复(只认主人);
 * - [allowAnyone]:群里别人 @Mika 也回复;
 * - [allowNonOwnerPhoneTasks]:别人也能让 Mika 用手机办事。关着时别人只能聊天,碰不到主人的手机和资料。
 */
@Serializable
data class ChannelGroupPolicy(
    val allowGroupMentions: Boolean = false,
    val allowAnyone: Boolean = false,
    val allowNonOwnerPhoneTasks: Boolean = false,
) {
    /** 群里这条 @Mika 的消息收不收。 */
    fun allowsGroupMessage(isOwner: Boolean): Boolean =
        allowGroupMentions && (isOwner || allowAnyone)

    /** 群里这个人能不能让 Mika 用手机和主人的资料办事;不能时只聊天。 */
    fun allowsPhoneTasks(isOwner: Boolean): Boolean =
        isOwner || (allowGroupMentions && allowAnyone && allowNonOwnerPhoneTasks)

    /** 上层开关关了,下层跟着关。 */
    fun normalized(): ChannelGroupPolicy = when {
        !allowGroupMentions -> ChannelGroupPolicy()
        !allowAnyone -> copy(allowNonOwnerPhoneTasks = false)
        else -> this
    }
}

/**
 * 一个渠道的群聊开关和群里的身份判定,Telegram、Discord、Slack 共用。开关存在渠道目录下的 [file],
 * 读不出来按全关算。[ownerId] 是已绑定主人在这个平台上的用户 id。
 */
class ChannelGroups(private val file: File, private val ownerId: () -> String?) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val _policy = MutableStateFlow(read())
    val policy: StateFlow<ChannelGroupPolicy> = _policy.asStateFlow()

    @Synchronized fun set(next: ChannelGroupPolicy) {
        val value = next.normalized()
        file.parentFile?.mkdirs()
        AtomicFiles.write(file, json.encodeToString(ChannelGroupPolicy.serializer(), value), durable = true)
        _policy.value = value
    }

    @Synchronized fun clear() {
        file.delete()
        _policy.value = ChannelGroupPolicy()
    }

    /** 这一方是不是主人:私聊一律算(私聊的主人由各渠道自己核对),群里看发言人是不是绑定的那个人。 */
    fun isOwner(peer: ChannelPeer): Boolean = peer.group == null || peer.peerId == ownerId()

    /** 群里的这一方现在还收不收(开关随时可能被关掉)。私聊不归这里管,返回 false。 */
    fun accepts(peer: ChannelPeer): Boolean = peer.group != null && _policy.value.allowsGroupMessage(isOwner(peer))

    /** 能不能用手机和主人的资料办事;私聊(主人)一律能。 */
    fun allowsPhoneTasks(peer: ChannelPeer): Boolean = peer.group == null || _policy.value.allowsPhoneTasks(isOwner(peer))

    /** 群里 [senderId] 在 [groupId] 里 @Mika 的那一方;开关不让收时为 null。 */
    fun peer(channelId: String, senderId: String, groupId: String): ChannelPeer? =
        groupPeer(channelId, senderId, groupId).takeIf(::accepts)

    private fun read(): ChannelGroupPolicy = runCatching {
        if (!file.isFile) ChannelGroupPolicy()
        else json.decodeFromString(ChannelGroupPolicy.serializer(), file.readText()).normalized()
    }.getOrDefault(ChannelGroupPolicy())
}

/** 群里一个人 @Mika 的那一方:回复发到群里,对话按「群 + 发言人」分开(见 [ChannelPeer])。 */
fun groupPeer(channelId: String, senderId: String, groupId: String): ChannelPeer =
    ChannelPeer(channelId, senderId, "$channelId-group_${groupId}_$senderId", group = groupId)

/** 认出群里叫 Mika 的消息,去掉 @ 标记后剩下的才是要办的事。 */
object ChannelGroupMentions {
    /**
     * Discord、Slack 的 `<@机器人id>`(Discord 还有 `<@!id>`):没 @ 到时为 null;
     * @ 到了就去掉标记返回其余文字,只 @ 了一下、只带了图时为空串。
     */
    fun extractUserIdMention(text: String, botUserId: String?): String? {
        val id = botUserId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val plainTag = "<@$id>"
        val nickTag = "<@!$id>"
        if (!text.contains(plainTag) && !text.contains(nickTag)) return null
        return collapseWhitespace(text.replace(plainTag, " ").replace(nickTag, " "))
    }

    /**
     * Telegram 群里的 `@机器人用户名`,或者是在回复机器人的消息:都不是时为 null;
     * 是的话返回去掉 @ 之后的文字(可能为空串)。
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
            if (matched) return collapseWhitespace(out.toString())
        }
        return if (isReplyToBot) text.trim() else null
    }

    private fun isIdentChar(c: Char): Boolean =
        c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '_'

    private val extraSpaces = Regex("[ \\t]{2,}")

    /** 去掉标记后留下的多余空格并起来;换行照留,分行写的要求不被压成一行。 */
    private fun collapseWhitespace(raw: String): String = raw.replace(extraSpaces, " ").trim()
}
