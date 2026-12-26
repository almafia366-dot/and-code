package com.yugahashimoto.andcode.runtime.bridge

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import com.yugahashimoto.andcode.AndCodeApplication
import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.PromptRequest
import com.yugahashimoto.andcode.core.api.sessionIdOrNull
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.PermissionResponse
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Private-by-default app bridge for CodeAssist.
 *
 * The service uses Android Binder/Messenger IPC rather than opening a TCP port. Every request is
 * checked against the caller UID and the CodeAssist package name before it reaches the runtime.
 * AndCode remains the owner of providers, sessions, tools, permissions and runtime lifecycle.
 */
@Suppress("TooManyFunctions")
class CodeAssistBridgeService : Service() {
    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var messenger: Messenger
    private lateinit var app: AndCodeApplication
    private val workspaceSync by lazy { CodeAssistWorkspaceSync(this) }

    override fun onCreate() {
        super.onCreate()
        app = application as AndCodeApplication
        messenger = Messenger(IncomingHandler())
    }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private inner class IncomingHandler : Handler(Looper.getMainLooper()) {
        override fun handleMessage(message: Message) {
            if (message.what != MSG_REQUEST) return
            val replyTo = message.replyTo
            val requestId = message.data.getString(KEY_REQUEST_ID).orEmpty()
            if (replyTo == null) return
            if (!isAuthorizedCaller(message.sendingUid)) {
                sendResponse(replyTo, requestId, ok = false, error = "Caller is not an authorized CodeAssist installation.")
                return
            }

            val operation = message.data.getString(KEY_OPERATION).orEmpty()
            val payload = message.data.getString(KEY_PAYLOAD).orEmpty()
            scope.launch {
                try {
                    execute(operation, payload, replyTo, requestId)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Throwable) {
                    sendResponse(
                        replyTo,
                        requestId,
                        ok = false,
                        error = error.message?.takeIf(String::isNotBlank) ?: error.javaClass.simpleName,
                    )
                }
            }
        }
    }

    private fun isAuthorizedCaller(uid: Int): Boolean {
        if (uid == Process.myUid() || uid < 0) return false
        return packageManager.getPackagesForUid(uid).orEmpty().contains(AUTHORIZED_PACKAGE)
    }

    private suspend fun execute(
        operation: String,
        payload: String,
        replyTo: Messenger,
        requestId: String,
    ) {
        val target =
            app.runtimeRegistry.targetFor(LocalAgent.OPEN_CODE)
                ?: error("AndiCode has no available OpenCode runtime.")
        val body = if (payload.isBlank()) null else json.parseToJsonElement(payload).jsonObject

        when (operation) {
            OP_HEALTH -> sendPayload(replyTo, requestId, target.health())
            OP_MODELS -> sendPayload(replyTo, requestId, target.listProviders())
            OP_AGENTS -> sendPayload(replyTo, requestId, target.listAgents())
            OP_SESSIONS -> sendPayload(replyTo, requestId, target.listSessions(body?.get("directory")?.jsonPrimitive?.contentOrNull))
            OP_CREATE_SESSION -> {
                val sourceDirectory = body.requiredString("directory")
                val guestDirectory =
                    withContext(Dispatchers.IO) {
                        workspaceSync.workspaceDirectoryFor(sourceDirectory, target)
                    }
                val session =
                    target.createSession(
                        title = body?.get("title")?.jsonPrimitive?.contentOrNull,
                        directory = guestDirectory,
                    )
                sendPayload(replyTo, requestId, session)
            }
            OP_MESSAGES -> {
                val sessionId = body.requiredString("sessionId")
                sendPayload(replyTo, requestId, target.listMessages(sessionId))
            }
            OP_PROMPT -> {
                val request = json.decodeFromString<BridgePromptRequest>(payload)
                runPrompt(target, request, replyTo, requestId)
            }
            OP_ABORT -> {
                val sessionId = body.requiredString("sessionId")
                sendPayload(replyTo, requestId, mapOf("aborted" to target.abortSession(sessionId)))
            }
            OP_RESPOND_PERMISSION -> {
                val request = json.decodeFromString<BridgePermissionResponse>(payload)
                val response =
                    PermissionResponse.entries.firstOrNull { it.apiValue == request.response }
                        ?: error("Unsupported permission response.")
                sendPayload(
                    replyTo,
                    requestId,
                    mapOf("accepted" to target.respondToPermission(request.sessionId, request.permissionId, response, request.remember)),
                )
            }
            OP_ANSWER_QUESTION -> {
                val request = json.decodeFromString<BridgeQuestionResponse>(payload)
                sendPayload(
                    replyTo,
                    requestId,
                    mapOf("accepted" to target.answerQuestion(request.requestId, request.answers, request.directory)),
                )
            }
            OP_REJECT_QUESTION -> {
                val request = json.decodeFromString<BridgeRejectQuestion>(payload)
                sendPayload(
                    replyTo,
                    requestId,
                    mapOf("accepted" to target.rejectQuestion(request.requestId, request.directory)),
                )
            }
            else -> error("Unknown bridge operation: $operation")
        }
    }

    private suspend fun runPrompt(
        target: RuntimeTarget,
        request: BridgePromptRequest,
        replyTo: Messenger,
        requestId: String,
    ) {
        require(request.text.isNotBlank()) { "Message cannot be empty." }
        val snapshot = withContext(Dispatchers.IO) { workspaceSync.syncFromCodeAssist(request.directory, target) }
        val runtimeSession = target.session(request.sessionId)
        require(runtimeSession.directory == snapshot.guestDirectory) {
            "AndiCode session is not mapped to the current CodeAssist project workspace."
        }
        val idle = CompletableDeferred<Unit>()
        val eventJob =
            scope.launch(context = Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                var sawThisTurnStart = false
                target.events().collect { event ->
                    if (event.sessionIdOrNull() == request.sessionId) {
                        if (event is OpenCodeEvent.SessionStatusChanged && event.status == "busy") {
                            sawThisTurnStart = true
                        }
                        sendEvent(replyTo, requestId, event)
                        if (isTurnIdleEvent(event, sawThisTurnStart)) idle.complete(Unit)
                    }
                }
            }
        try {
            target.sendMessage(
                request.sessionId,
                PromptRequest(
                    text = request.text,
                    providerId = request.providerId,
                    modelId = request.modelId,
                    agent = request.agent,
                    variant = request.variant,
                ),
            )
            withTimeout(PROMPT_TIMEOUT_MILLIS) { idle.await() }
            val latestAssistant =
                target.listMessages(request.sessionId).lastOrNull { it.info.role == "assistant" }
                    ?: error("AndiCode completed the turn without an assistant message.")
            withContext(Dispatchers.IO) { workspaceSync.syncToCodeAssist(snapshot) }
            sendPayload(replyTo, requestId, latestAssistant)
        } finally {
            eventJob.cancel()
        }
    }

    private fun isTurnIdleEvent(
        event: OpenCodeEvent,
        sawThisTurnStart: Boolean,
    ): Boolean =
        sawThisTurnStart &&
            (
                event is OpenCodeEvent.SessionIdle ||
                    (event is OpenCodeEvent.SessionStatusChanged && event.status == "idle")
            )

    private fun sendEvent(
        replyTo: Messenger,
        requestId: String,
        event: OpenCodeEvent,
    ) {
        val message =
            Message.obtain(null, MSG_EVENT).apply {
                data =
                    Bundle().apply {
                        putString(KEY_REQUEST_ID, requestId)
                        putString(KEY_PAYLOAD, json.encodeToString(eventEnvelope(event)))
                    }
            }
        runCatching { replyTo.send(message) }
    }

    private fun eventEnvelope(event: OpenCodeEvent): BridgeEvent =
        when (event) {
            is OpenCodeEvent.MessageUpdated ->
                BridgeEvent("message_updated", event.info.sessionId, json.encodeToJsonElement(event.info))
            is OpenCodeEvent.MessagePartUpdated ->
                BridgeEvent(
                    "message_part_updated",
                    event.part.sessionId,
                    buildJsonObject {
                        put("part", json.encodeToJsonElement(event.part))
                        put("settled", event.settled)
                    },
                )
            is OpenCodeEvent.MessagePartDelta ->
                BridgeEvent(
                    "message_part_delta",
                    event.sessionId,
                    buildJsonObject {
                        put("messageId", event.messageId)
                        put("partId", event.partId)
                        put("field", event.field)
                        put("delta", event.delta)
                        event.snapshot?.let { put("snapshot", it) }
                    },
                )
            is OpenCodeEvent.PermissionAsked ->
                BridgeEvent("permission_asked", event.request.sessionId, json.encodeToJsonElement(event.request))
            is OpenCodeEvent.PermissionReplied ->
                BridgeEvent(
                    "permission_replied",
                    event.sessionId,
                    buildJsonObject { put("requestId", event.requestId) },
                )
            is OpenCodeEvent.QuestionAsked ->
                BridgeEvent("question_asked", event.request.sessionId, json.encodeToJsonElement(event.request))
            is OpenCodeEvent.QuestionReplied ->
                BridgeEvent(
                    "question_replied",
                    event.sessionId,
                    buildJsonObject { put("requestId", event.requestId) },
                )
            is OpenCodeEvent.SessionIdle ->
                BridgeEvent("session_idle", event.sessionId)
            is OpenCodeEvent.SessionCreated ->
                BridgeEvent("session_created", event.session.id, json.encodeToJsonElement(event.session))
            is OpenCodeEvent.SessionUpdated ->
                BridgeEvent("session_updated", event.session.id, json.encodeToJsonElement(event.session))
            is OpenCodeEvent.SessionStatusChanged ->
                BridgeEvent(
                    "session_status_changed",
                    event.sessionId,
                    buildJsonObject { put("status", event.status) },
                )
            is OpenCodeEvent.SessionError ->
                BridgeEvent(
                    "session_error",
                    event.sessionId,
                    buildJsonObject {
                        event.message?.let { put("message", it) }
                        event.name?.let { put("name", it) }
                    },
                )
            is OpenCodeEvent.ServerConnected -> BridgeEvent("server_connected")
            is OpenCodeEvent.Unknown ->
                BridgeEvent("unknown", payload = runCatching { json.parseToJsonElement(event.rawJson) }.getOrNull())
        }

    private inline fun <reified T> sendPayload(
        replyTo: Messenger,
        requestId: String,
        value: T,
    ) {
        sendResponse(replyTo, requestId, ok = true, payload = json.encodeToString(value))
    }

    private fun sendResponse(
        replyTo: Messenger,
        requestId: String,
        ok: Boolean,
        payload: String? = null,
        error: String? = null,
    ) {
        val message =
            Message.obtain(null, MSG_RESPONSE).apply {
                data =
                    Bundle().apply {
                        putString(KEY_REQUEST_ID, requestId)
                        putBoolean(KEY_OK, ok)
                        payload?.let { putString(KEY_PAYLOAD, it) }
                        error?.let { putString(KEY_ERROR, it) }
                    }
            }
        runCatching { replyTo.send(message) }
    }

    private fun kotlinx.serialization.json.JsonObject?.requiredString(name: String): String =
        this?.get(name)?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
            ?: error("Missing required field: $name")

    companion object {
        const val ACTION_BIND = "com.yugahashimoto.andcode.action.BIND_CODEASSIST_BRIDGE"
        const val MSG_REQUEST = 1
        const val MSG_RESPONSE = 2
        const val MSG_EVENT = 3

        const val KEY_REQUEST_ID = "request_id"
        const val KEY_OPERATION = "operation"
        const val KEY_PAYLOAD = "payload"
        const val KEY_OK = "ok"
        const val KEY_ERROR = "error"

        const val OP_HEALTH = "health"
        const val OP_MODELS = "models"
        const val OP_AGENTS = "agents"
        const val OP_SESSIONS = "sessions"
        const val OP_CREATE_SESSION = "create_session"
        const val OP_MESSAGES = "messages"
        const val OP_PROMPT = "prompt"
        const val OP_ABORT = "abort"
        const val OP_RESPOND_PERMISSION = "respond_permission"
        const val OP_ANSWER_QUESTION = "answer_question"
        const val OP_REJECT_QUESTION = "reject_question"

        private const val AUTHORIZED_PACKAGE = "com.tyron.code"
        private const val PROMPT_TIMEOUT_MILLIS = 10 * 60 * 1000L
    }
}

@Serializable
private data class BridgePromptRequest(
    val sessionId: String,
    val directory: String,
    val text: String,
    val providerId: String? = null,
    val modelId: String? = null,
    val agent: String? = null,
    val variant: String? = null,
)

@Serializable
private data class BridgePermissionResponse(
    val sessionId: String,
    val permissionId: String,
    val response: String,
    val remember: Boolean = false,
)

@Serializable
private data class BridgeQuestionResponse(
    val requestId: String,
    val answers: List<List<String>>,
    val directory: String? = null,
)

@Serializable
private data class BridgeRejectQuestion(
    val requestId: String,
    val directory: String? = null,
)

@Serializable
private data class BridgeEvent(
    val type: String,
    val sessionId: String? = null,
    val payload: JsonElement? = null,
)
