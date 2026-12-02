package com.wangzan101.mika.discord

import android.util.Log
import com.wangzan101.mika.core.agent.AttachmentLines
import com.wangzan101.mika.core.cap.discord.DiscordApi
import com.wangzan101.mika.core.cap.discord.DiscordMessage
import com.wangzan101.mika.core.run.Channel
import com.wangzan101.mika.core.run.ChannelCommands
import com.wangzan101.mika.core.run.ChannelInput
import com.wangzan101.mika.core.run.ChannelInputSink
import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.core.run.Delivery
import com.wangzan101.mika.core.run.SendOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class DiscordChannel(
    private val api: DiscordApi,
    private val store: DiscordStore,
    private val images: DiscordImages,
    private val imageDownloadLimit: () -> Long,
    private val imageFailureText: () -> String,
    private val onStart: (ChannelInputSink) -> AutoCloseable = { AutoCloseable { } },
) : Channel {

    override val id: String = ID
    override val supportsImages: Boolean = true
    override val confirms: Boolean = false

    override fun start(sink: ChannelInputSink): AutoCloseable = onStart(sink)

    override fun acknowledge(messageId: String) {
        store.acknowledge(messageId)
    }

    override suspend fun send(peer: ChannelPeer, delivery: Delivery): SendOutcome {
        val account = store.current() ?: return SendOutcome.Failed
        if (!account.enabled) return SendOutcome.Failed
        if (!store.isOwner(peer.peerId, peer.threadId)) return SendOutcome.Failed

        return withContext(Dispatchers.IO) {
            try {
                val replyTo = store.lastSource(peer)
                when (delivery) {
                    is Delivery.Image -> {
                        if (!images.verify(peer, delivery)) {
                            Log.w(TAG, "Skipping unverified outbound Discord image: ${delivery.uri}")
                            return@withContext SendOutcome.Failed
                        }
                        val bytes = images.read(peer, delivery)
                        val fileName = delivery.name.ifBlank { delivery.uri.substringAfterLast('/') }.ifBlank { "image.jpg" }
                        api.sendPhoto(account.botToken, peer.threadId, bytes, fileName)
                        SendOutcome.Delivered
                    }

                    is Delivery.Result -> {
                        val body = delivery.text.trim()
                        if (body.isNotEmpty()) {
                            api.sendMessage(account.botToken, peer.threadId, body, replyTo)
                        }
                        SendOutcome.Delivered
                    }

                    is Delivery.Ask -> {
                        val body = delivery.text.trim()
                        if (body.isNotEmpty()) {
                            api.sendMessage(account.botToken, peer.threadId, body, replyTo)
                        }
                        SendOutcome.Delivered
                    }

                    is Delivery.Progress -> {
                        runCatching { api.sendTyping(account.botToken, peer.threadId) }
                        val body = delivery.text.trim()
                        if (body.isNotEmpty()) {
                            api.sendMessage(account.botToken, peer.threadId, body, replyTo)
                        }
                        SendOutcome.Delivered
                    }

                    is Delivery.Notice -> {
                        val body = delivery.text.trim()
                        if (body.isNotEmpty()) {
                            api.sendMessage(account.botToken, peer.threadId, body, replyTo)
                        }
                        SendOutcome.Delivered
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Failed to send Discord delivery", e)
                SendOutcome.Failed
            }
        }
    }

    suspend fun handleIncoming(message: DiscordMessage, sink: ChannelInputSink) {
        val account = store.current() ?: return
        if (!account.enabled) return
        if (message.author.bot) return
        if (message.guildId != null) return
        if (!store.isOwner(message.author.id, message.channelId)) return
        if (store.isProcessed(message.id)) return
        store.markProcessed(message.id)

        val peer = ChannelPeer(ID, message.author.id, message.channelId)
        val rawBody = message.content.trim()

        if (isPairingCommand(rawBody)) return

        if (ChannelCommands.isStop(rawBody)) {
            sink.receive(ChannelInput.Text(peer, message.id, rawBody))
            return
        }

        val promptText = composePromptText(message)
        val hasImages = message.attachments.any { it.isImage() }
        if (promptText.isBlank() && !hasImages) return

        store.rememberSource(peer, message.id)

        val finalPrompt = if (hasImages) {
            try {
                val saved = images.saveIncoming(message, peer, imageDownloadLimit())
                if (saved.isEmpty()) {
                    promptText.ifBlank { imageFailureText() }
                } else {
                    val pairs = saved.map { it.workspacePath to it.bytes }
                    AttachmentLines.composeBytes(promptText, pairs)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Failed to download inbound Discord image", e)
                val fallback = if (promptText.isBlank()) imageFailureText() else "$promptText\n\n${imageFailureText()}"
                store.journal(message.id, peer, fallback, imageFailure = true, expectedAccount = account)
                sink.receive(ChannelInput.Text(peer, message.id, fallback))
                return
            }
        } else {
            promptText
        }

        store.journal(message.id, peer, finalPrompt, expectedAccount = account)
        sink.receive(ChannelInput.Text(peer, message.id, finalPrompt))
    }

    suspend fun replayPending(sink: ChannelInputSink) {
        val pending = store.pendingMessages()
        for (item in pending) {
            if (!store.isOwner(item.peer.peerId, item.peer.threadId)) {
                store.acknowledge(item.messageId)
                continue
            }
            sink.receive(ChannelInput.Text(item.peer, item.messageId, item.text))
        }
    }

    private fun composePromptText(message: DiscordMessage): String {
        val body = message.content.trim()
        val quoted = message.referencedMessage?.content?.trim()?.takeIf { it.isNotEmpty() } ?: return body
        return if (body.isEmpty()) quoted else "> $quoted\n\n$body"
    }

    private fun isPairingCommand(text: String): Boolean {
        val lower = text.trim().lowercase()
        return lower.startsWith("!pair ") || lower.startsWith("/pair ")
    }

    companion object {
        const val ID = "discord"
        private const val TAG = "DiscordChannel"
    }
}
