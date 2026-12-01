package com.wangzan101.mika.slack

import android.util.Log
import com.wangzan101.mika.core.agent.AttachmentLines
import com.wangzan101.mika.core.cap.slack.SlackApi
import com.wangzan101.mika.core.cap.slack.SlackMessage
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

class SlackChannel(
    private val api: SlackApi,
    private val store: SlackStore,
    private val images: SlackImages,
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
                val threadTs = store.lastThread(peer)
                when (delivery) {
                    is Delivery.Image -> {
                        if (!images.verify(peer, delivery)) {
                            Log.w(TAG, "Skipping unverified outbound Slack image: ${delivery.uri}")
                            return@withContext SendOutcome.Failed
                        }
                        val bytes = images.read(peer, delivery)
                        val fileName = delivery.name.ifBlank { delivery.uri.substringAfterLast('/') }.ifBlank { "image.jpg" }
                        api.uploadImage(account.botToken, peer.threadId, bytes, fileName)
                        SendOutcome.Delivered
                    }

                    is Delivery.Result -> {
                        val body = delivery.text.trim()
                        if (body.isNotEmpty()) api.postMessage(account.botToken, peer.threadId, body, threadTs)
                        SendOutcome.Delivered
                    }

                    is Delivery.Ask -> {
                        val body = delivery.text.trim()
                        if (body.isNotEmpty()) api.postMessage(account.botToken, peer.threadId, body, threadTs)
                        SendOutcome.Delivered
                    }

                    is Delivery.Progress -> {
                        val body = delivery.text.trim()
                        if (body.isNotEmpty()) api.postMessage(account.botToken, peer.threadId, body, threadTs)
                        SendOutcome.Delivered
                    }

                    is Delivery.Notice -> {
                        val body = delivery.text.trim()
                        if (body.isNotEmpty()) api.postMessage(account.botToken, peer.threadId, body, threadTs)
                        SendOutcome.Delivered
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Failed to send Slack delivery", e)
                SendOutcome.Failed
            }
        }
    }

    suspend fun handleIncoming(message: SlackMessage, sink: ChannelInputSink) {
        val account = store.current() ?: return
        if (!account.enabled) return
        if (message.channelType != "im") return
        if (message.userId == account.botUserId) return
        if (!store.isOwner(message.userId, message.channelId)) return
        if (store.isProcessed(message.eventId)) return
        store.markProcessed(message.eventId)

        val peer = ChannelPeer(ID, message.userId, message.channelId)
        val rawBody = message.text.trim()

        if (isPairingCommand(rawBody)) return

        if (ChannelCommands.isStop(rawBody)) {
            sink.receive(ChannelInput.Text(peer, message.eventId, rawBody))
            return
        }

        val hasImages = message.files.any { it.isImage() }
        if (rawBody.isBlank() && !hasImages) return

        store.rememberThread(peer, message.threadTs)

        val finalPrompt = if (hasImages) {
            try {
                val saved = images.saveIncoming(account.botToken, message, peer, imageDownloadLimit())
                if (saved.isEmpty()) {
                    rawBody.ifBlank { imageFailureText() }
                } else {
                    val pairs = saved.map { it.workspacePath to it.bytes }
                    AttachmentLines.composeBytes(rawBody, pairs)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Failed to download inbound Slack image", e)
                val fallback = if (rawBody.isBlank()) imageFailureText() else "$rawBody\n\n${imageFailureText()}"
                store.journal(message.eventId, peer, fallback, imageFailure = true, expectedAccount = account)
                sink.receive(ChannelInput.Text(peer, message.eventId, fallback))
                return
            }
        } else {
            rawBody
        }

        store.journal(message.eventId, peer, finalPrompt, expectedAccount = account)
        sink.receive(ChannelInput.Text(peer, message.eventId, finalPrompt))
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

    private fun isPairingCommand(text: String): Boolean {
        val lower = text.trim().lowercase()
        return lower.startsWith("!pair ") || lower.startsWith("/pair ")
    }

    companion object {
        const val ID = "slack"
        private const val TAG = "SlackChannel"
    }
}
