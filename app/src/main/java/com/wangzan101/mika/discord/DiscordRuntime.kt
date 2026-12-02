package com.wangzan101.mika.discord

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.core.action.ConfirmChoice
import com.wangzan101.mika.core.cap.discord.DiscordApi
import com.wangzan101.mika.core.cap.discord.DiscordAuthException
import com.wangzan101.mika.core.cap.discord.DiscordBotIdentity
import com.wangzan101.mika.core.cap.discord.DiscordDisallowedIntentException
import com.wangzan101.mika.core.cap.discord.DiscordGateway
import com.wangzan101.mika.core.run.Channel
import com.wangzan101.mika.core.run.ChannelGateway
import com.wangzan101.mika.core.run.ChannelInputSink
import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.core.run.MemoryOwnerIdentity
import com.wangzan101.mika.core.run.RunId
import com.wangzan101.mika.i18n.tr
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.settings.MikaPause
import com.wangzan101.mika.task.TaskService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.security.SecureRandom

sealed interface DiscordConnectionState {
    data object Unbound : DiscordConnectionState
    data object Starting : DiscordConnectionState
    data object Connected : DiscordConnectionState
    data object Reconnecting : DiscordConnectionState
    data object Paused : DiscordConnectionState
    data object Stopped : DiscordConnectionState
    data object AuthFailed : DiscordConnectionState
    data object MissingIntent : DiscordConnectionState
    data object NetworkError : DiscordConnectionState
    data class Error(val detail: String) : DiscordConnectionState
}

data class DiscordPairingSession(
    val code: String,
    val inviteUrl: String,
    val dmUrl: String,
)

class DiscordRuntime(
    private val context: Context,
    val api: DiscordApi = DiscordApi(),
    val gateway: DiscordGateway = DiscordGateway(),
    val store: DiscordStore = DiscordStore(context),
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val owners = MemoryOwnerIdentity()
    private val app get() = context.applicationContext as MikaApp

    private val _state = MutableStateFlow<DiscordConnectionState>(
        when (val acc = store.current()) {
            null -> DiscordConnectionState.Unbound
            else -> if (acc.enabled) DiscordConnectionState.Stopped else DiscordConnectionState.Paused
        },
    )
    val state: StateFlow<DiscordConnectionState> = _state.asStateFlow()

    val account: StateFlow<DiscordAccount?> = store.account
    val unlockAllowed: StateFlow<Boolean> = store.unlockAllowed

    @Volatile
    private var sink: ChannelInputSink? = null

    @Volatile
    private var registration: AutoCloseable? = null

    @Volatile
    private var runnerJob: Job? = null

    val channel: DiscordChannel = DiscordChannel(
        api = api,
        store = store,
        images = androidDiscordImages(context, api) { FeatureFlags.get(context).attachmentMaxBytes() },
        imageDownloadLimit = { FeatureFlags.get(context).attachmentMaxBytes() },
        imageFailureText = { tr(R.string.discord_image_download_failed) },
        onStart = { incomingSink ->
            sink = incomingSink
            AutoCloseable { sink = null }
        },
    )

    private val channelGateway = ChannelGateway(
        owners,
        { threadId -> app.taskState.run(threadId)?.activeAsk },
        object : ChannelGateway.Route {
            override suspend fun newTask(peer: ChannelPeer, messageId: String, text: String) =
                TaskService.startChannel(context, peer, messageId, text)

            override suspend fun paused(peer: ChannelPeer, messageId: String) =
                com.wangzan101.mika.task.replyPaused(app.outbox, channel, peer, messageId)

            override suspend fun answer(threadId: String, askId: String, text: String): Boolean =
                app.taskState.run(threadId)?.answerFromChannel(text, askId) == true

            override suspend fun confirm(threadId: String, askId: String, choice: ConfirmChoice) = false
            override suspend fun stop(runId: RunId) = TaskService.cancel(context, runId.value)
            override suspend fun stopThread(peer: ChannelPeer, messageId: String, text: String) =
                com.wangzan101.mika.task.replyStopped(
                    app.outbox,
                    channel,
                    peer,
                    messageId,
                    TaskService.stopChannelThread(context, peer),
                )

            override suspend fun cancelAsk(threadId: String) {
                val run = app.taskState.run(threadId) ?: return
                run.activeAsk?.askId?.let(run::cancelAsk)
            }
        },
        MikaPause.get(context),
    )

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val acc = store.current() ?: return
            if (acc.enabled && registration != null && runnerJob?.isActive != true) {
                ensureRunning()
            }
        }
    }

    init {
        registerNetworkCallback()
    }

    fun channelFor(id: String): Channel? = if (id == DiscordChannel.ID) channel else null

    @Synchronized
    fun ensureRunning() {
        if (FeatureFlags.get(context).quitRequested()) return
        val acc = store.current()
        if (acc == null) {
            _state.value = DiscordConnectionState.Unbound
            stopGatewayAndRunner()
            DiscordService.stop(context)
            return
        }
        if (!acc.enabled) {
            _state.value = DiscordConnectionState.Paused
            stopGatewayAndRunner()
            DiscordService.stop(context)
            return
        }
        if (registration == null) {
            owners.bind(ChannelPeer(DiscordChannel.ID, acc.ownerUserId, acc.dmChannelId))
            registration = channelGateway.start(channel)
        }
        if (runnerJob?.isActive == true) return
        DiscordService.start(context)
        startRunner()
    }

    fun setEnabled(enabled: Boolean) {
        val updated = store.setEnabled(enabled) ?: return
        if (updated.enabled) {
            ensureRunning()
        } else {
            stopGatewayAndRunner()
            _state.value = DiscordConnectionState.Paused
            DiscordService.stop(context)
        }
    }

    fun setUnlockAllowed(allowed: Boolean) {
        store.setUnlockAllowed(allowed)
    }

    fun unbind() {
        val prev = store.current()
        stopGatewayAndRunner()
        prev?.let { owners.unbind(ChannelPeer(DiscordChannel.ID, it.ownerUserId, it.dmChannelId)) }
        store.clear()
        _state.value = DiscordConnectionState.Unbound
        DiscordService.stop(context)
    }

    suspend fun verifyBotToken(rawToken: String): DiscordBotIdentity = withContext(Dispatchers.IO) {
        api.verifyBot(rawToken)
    }

    fun generatePairingSession(identity: DiscordBotIdentity): DiscordPairingSession {
        val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        val rnd = SecureRandom()
        val code = buildString(6) {
            repeat(6) { append(alphabet[rnd.nextInt(alphabet.length)]) }
        }
        return DiscordPairingSession(
            code = code,
            inviteUrl = DiscordApi.botInviteUrl(identity.application.id),
            dmUrl = DiscordApi.dmProfileUrl(identity.user.id),
        )
    }

    suspend fun awaitPairing(
        rawToken: String,
        identity: DiscordBotIdentity,
        code: String,
        confirmationText: String,
    ): DiscordAccount = withContext(Dispatchers.IO) {
        val token = DiscordApi.sanitizeToken(rawToken)
        val gatewayUrl = api.getGatewayUrl(token)
        val paired = CompletableDeferred<DiscordAccount>()
        val job = launch {
            gateway.runSession(gatewayUrl, token) { event ->
                if (event is DiscordGateway.Event.Message) {
                    val msg = event.message
                    if (DiscordApi.extractPairCode(msg.content, code)) {
                        val acc = DiscordAccount(
                            botToken = token,
                            botUserId = identity.user.id,
                            botUsername = identity.user.username,
                            botDisplayName = identity.user.displayLabel(),
                            applicationId = identity.application.id,
                            ownerUserId = msg.author.id,
                            ownerUsername = msg.author.displayLabel(),
                            dmChannelId = msg.channelId,
                            enabled = true,
                        )
                        store.markProcessed(msg.id)
                        runCatching { api.sendMessage(token, msg.channelId, confirmationText, msg.id) }
                        paired.complete(acc)
                    }
                }
            }
        }
        try {
            val result = paired.await()
            store.saveAccount(result)
            ensureRunning()
            result
        } finally {
            job.cancel()
        }
    }

    suspend fun sendTestMessage(text: String) = withContext(Dispatchers.IO) {
        val acc = store.current() ?: throw IllegalStateException("Discord account not bound")
        api.sendMessage(acc.botToken, acc.dmChannelId, text)
    }

    private fun startRunner() {
        runnerJob?.cancel()
        runnerJob = scope.launch {
            _state.value = DiscordConnectionState.Starting
            var resume = DiscordGateway.ResumeState()
            var attempt = 0
            while (currentCoroutineContext().isActive) {
                val acc = store.current()
                if (acc == null) {
                    _state.value = DiscordConnectionState.Unbound
                    break
                }
                if (!acc.enabled) {
                    _state.value = DiscordConnectionState.Paused
                    break
                }
                try {
                    val gatewayUrl = api.getGatewayUrl(acc.botToken)
                    resume = gateway.runSession(gatewayUrl, acc.botToken, resume) { event ->
                        when (event) {
                            is DiscordGateway.Event.Connected -> {
                                attempt = 0
                                _state.value = DiscordConnectionState.Connected
                                val s = sink
                                if (s != null) channel.replayPending(s)
                            }

                            is DiscordGateway.Event.Message -> {
                                val s = sink ?: return@runSession
                                channel.handleIncoming(event.message, s)
                            }
                        }
                    }
                    if (!currentCoroutineContext().isActive) break
                    _state.value = DiscordConnectionState.Reconnecting
                } catch (e: CancellationException) {
                    throw e
                } catch (_: DiscordAuthException) {
                    _state.value = DiscordConnectionState.AuthFailed
                    break
                } catch (_: DiscordDisallowedIntentException) {
                    _state.value = DiscordConnectionState.MissingIntent
                    break
                } catch (e: IOException) {
                    Log.w(TAG, "Discord gateway I/O error", e)
                    _state.value = if (hasNetwork()) DiscordConnectionState.Reconnecting else DiscordConnectionState.NetworkError
                } catch (e: Exception) {
                    Log.w(TAG, "Discord gateway unexpected error", e)
                    _state.value = DiscordConnectionState.Error(e.message ?: "Error")
                }
                attempt++
                val backoffMs = (2_000L shl attempt.coerceAtMost(5)).coerceAtMost(60_000L)
                delay(backoffMs)
            }
        }
    }

    private fun stopGatewayAndRunner() {
        runnerJob?.cancel()
        runnerJob = null
        registration?.close()
        registration = null
    }

    private fun registerNetworkCallback() {
        runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            cm?.registerDefaultNetworkCallback(networkCallback)
        }
    }

    private fun hasNetwork(): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val active = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(active) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    companion object {
        private const val TAG = "DiscordRuntime"
    }
}
