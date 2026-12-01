package com.wangzan101.mika.slack

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.core.action.ConfirmChoice
import com.wangzan101.mika.core.cap.slack.SlackApi
import com.wangzan101.mika.core.cap.slack.SlackAuthException
import com.wangzan101.mika.core.cap.slack.SlackBotIdentity
import com.wangzan101.mika.core.cap.slack.SlackSocket
import com.wangzan101.mika.core.cap.slack.SlackSocketDisabledException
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

sealed interface SlackConnectionState {
    data object Unbound : SlackConnectionState
    data object Starting : SlackConnectionState
    data object Connected : SlackConnectionState
    data object Reconnecting : SlackConnectionState
    data object Paused : SlackConnectionState
    data object Stopped : SlackConnectionState
    data object AuthFailed : SlackConnectionState
    data object SocketDisabled : SlackConnectionState
    data object NetworkError : SlackConnectionState
    data class Error(val detail: String) : SlackConnectionState
}

data class SlackPairingSession(
    val code: String,
    val dmUrl: String,
)

class SlackRuntime(
    private val context: Context,
    val api: SlackApi = SlackApi(),
    val socket: SlackSocket = SlackSocket(),
    val store: SlackStore = SlackStore(context),
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val owners = MemoryOwnerIdentity()
    private val app get() = context.applicationContext as MikaApp

    private val _state = MutableStateFlow<SlackConnectionState>(
        when (val acc = store.current()) {
            null -> SlackConnectionState.Unbound
            else -> if (acc.enabled) SlackConnectionState.Stopped else SlackConnectionState.Paused
        },
    )
    val state: StateFlow<SlackConnectionState> = _state.asStateFlow()

    val account: StateFlow<SlackAccount?> = store.account
    val unlockAllowed: StateFlow<Boolean> = store.unlockAllowed

    @Volatile
    private var sink: ChannelInputSink? = null

    @Volatile
    private var registration: AutoCloseable? = null

    @Volatile
    private var runnerJob: Job? = null

    val channel: SlackChannel = SlackChannel(
        api = api,
        store = store,
        images = androidSlackImages(context, api) { FeatureFlags.get(context).attachmentMaxBytes() },
        imageDownloadLimit = { FeatureFlags.get(context).attachmentMaxBytes() },
        imageFailureText = { tr(R.string.slack_image_download_failed) },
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

    fun channelFor(id: String): Channel? = if (id == SlackChannel.ID) channel else null

    @Synchronized
    fun ensureRunning() {
        if (FeatureFlags.get(context).quitRequested()) return
        val acc = store.current()
        if (acc == null) {
            _state.value = SlackConnectionState.Unbound
            stopGatewayAndRunner()
            SlackService.stop(context)
            return
        }
        if (!acc.enabled) {
            _state.value = SlackConnectionState.Paused
            stopGatewayAndRunner()
            SlackService.stop(context)
            return
        }
        if (registration == null) {
            owners.bind(ChannelPeer(SlackChannel.ID, acc.ownerUserId, acc.dmChannelId))
            registration = channelGateway.start(channel)
        }
        if (runnerJob?.isActive == true) return
        SlackService.start(context)
        startRunner()
    }

    fun setEnabled(enabled: Boolean) {
        val updated = store.setEnabled(enabled) ?: return
        if (updated.enabled) {
            ensureRunning()
        } else {
            stopGatewayAndRunner()
            _state.value = SlackConnectionState.Paused
            SlackService.stop(context)
        }
    }

    fun setUnlockAllowed(allowed: Boolean) {
        store.setUnlockAllowed(allowed)
    }

    fun unbind() {
        val prev = store.current()
        stopGatewayAndRunner()
        prev?.let { owners.unbind(ChannelPeer(SlackChannel.ID, it.ownerUserId, it.dmChannelId)) }
        store.clear()
        _state.value = SlackConnectionState.Unbound
        SlackService.stop(context)
    }

    suspend fun verifyTokens(rawBotToken: String, rawAppToken: String): SlackBotIdentity = withContext(Dispatchers.IO) {
        val botToken = SlackApi.sanitizeToken(rawBotToken)
        val appToken = SlackApi.sanitizeToken(rawAppToken)
        val identity = api.authTest(botToken)
        api.openSocketConnection(appToken)
        identity
    }

    fun generatePairingSession(identity: SlackBotIdentity): SlackPairingSession {
        val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        val rnd = SecureRandom()
        val code = buildString(6) {
            repeat(6) { append(alphabet[rnd.nextInt(alphabet.length)]) }
        }
        return SlackPairingSession(
            code = code,
            dmUrl = SlackApi.dmDeepLink(identity.teamId, identity.userId),
        )
    }

    suspend fun awaitPairing(
        rawBotToken: String,
        rawAppToken: String,
        identity: SlackBotIdentity,
        code: String,
        confirmationText: String,
    ): SlackAccount = withContext(Dispatchers.IO) {
        val botToken = SlackApi.sanitizeToken(rawBotToken)
        val appToken = SlackApi.sanitizeToken(rawAppToken)
        val socketUrl = api.openSocketConnection(appToken)
        val paired = CompletableDeferred<SlackAccount>()
        val job = launch {
            socket.runSession(socketUrl) { event ->
                if (event is SlackSocket.Event.Message) {
                    val msg = event.message
                    if (msg.userId != identity.userId && SlackApi.extractPairCode(msg.text, code)) {
                        val acc = SlackAccount(
                            botToken = botToken,
                            appToken = appToken,
                            botUserId = identity.userId,
                            botName = identity.user.ifBlank { "Mika" },
                            teamId = identity.teamId.ifBlank { msg.teamId },
                            teamName = identity.team,
                            ownerUserId = msg.userId,
                            dmChannelId = msg.channelId,
                            enabled = true,
                        )
                        store.markProcessed(msg.eventId)
                        runCatching { api.postMessage(botToken, msg.channelId, confirmationText, msg.threadTs) }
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
        val acc = store.current() ?: throw IllegalStateException("Slack account not bound")
        api.postMessage(acc.botToken, acc.dmChannelId, text)
    }

    private fun startRunner() {
        runnerJob?.cancel()
        runnerJob = scope.launch {
            _state.value = SlackConnectionState.Starting
            var attempt = 0
            while (currentCoroutineContext().isActive) {
                val acc = store.current()
                if (acc == null) {
                    _state.value = SlackConnectionState.Unbound
                    break
                }
                if (!acc.enabled) {
                    _state.value = SlackConnectionState.Paused
                    break
                }
                try {
                    val socketUrl = api.openSocketConnection(acc.appToken)
                    socket.runSession(socketUrl) { event ->
                        when (event) {
                            is SlackSocket.Event.Connected -> {
                                attempt = 0
                                _state.value = SlackConnectionState.Connected
                                val s = sink
                                if (s != null) channel.replayPending(s)
                            }

                            is SlackSocket.Event.Message -> {
                                val s = sink ?: return@runSession
                                channel.handleIncoming(event.message, s)
                            }
                        }
                    }
                    if (!currentCoroutineContext().isActive) break
                    _state.value = SlackConnectionState.Reconnecting
                } catch (e: CancellationException) {
                    throw e
                } catch (_: SlackAuthException) {
                    _state.value = SlackConnectionState.AuthFailed
                    break
                } catch (_: SlackSocketDisabledException) {
                    _state.value = SlackConnectionState.SocketDisabled
                    break
                } catch (e: IOException) {
                    Log.w(TAG, "Slack socket I/O error", e)
                    _state.value = if (hasNetwork()) SlackConnectionState.Reconnecting else SlackConnectionState.NetworkError
                } catch (e: Exception) {
                    Log.w(TAG, "Slack socket unexpected error", e)
                    _state.value = SlackConnectionState.Error(e.message ?: "Error")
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
        private const val TAG = "SlackRuntime"
    }
}
