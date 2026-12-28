package com.yugahashimoto.andcode.runtime.bridge

import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.util.Log
import com.yugahashimoto.andcode.AndCodeApplication
import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.PromptRequest
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.PermissionResponse
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.security.MessageDigest

/**
 * Authenticated cross-app Messenger facade over AndiCode's existing RuntimeRegistry.
 * This service never creates or starts another agent runtime.
 */
class CodeAssistBridgeService : Service() {
    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val workspaceMirror by lazy { CodeAssistWorkspaceMirror(contentResolver) }
    private val messenger by lazy {
        Messenger(
            Handler(Looper.getMainLooper()) { message ->
                if (message.what != MSG_REQUEST) return@Handler true
                val reply = message.replyTo
                val data = message.data ?: Bundle.EMPTY
                val requestId = data.getString(KEY_REQUEST_ID).orEmpty()
                val operation = data.getString(KEY_OPERATION).orEmpty()
                val rawPayload = data.getString(KEY_PAYLOAD).orEmpty()
                if (!isAuthorizedUid(message.sendingUid)) {
                    Log.w(TAG, "Rejected Messenger request from uid=${message.sendingUid}")
                    reply?.let { sendResponse(it, requestId, false, error = "Caller is not the trusted CodeAssist installation.") }
                    return@Handler true
                }
                if (requestId.isBlank() || rawPayload.length > MAX_PAYLOAD_CHARS || reply == null) {
                    reply?.let { sendResponse(it, requestId, false, error = "Invalid or oversized request.") }
                    return@Handler true
                }
                scope.launch {
                    try {
                        val payload =
                            if (rawPayload.isBlank()) {
                                JsonObject(emptyMap())
                            } else {
                                json.parseToJsonElement(rawPayload) as? JsonObject
                                    ?: error("Payload must be a JSON object.")
                            }
                        val result = dispatch(operation, payload, requestId, reply)
                        sendResponse(reply, requestId, true, result)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        Log.w(TAG, "Bridge request failed: $operation", error)
                        sendResponse(reply, requestId, false, error = error.message ?: "Bridge request failed.")
                    }
                }
                true
            },
        )
    }

    override fun onBind(intent: Intent?): IBinder? {
        if (intent?.action != ACTION_BIND) return null
        return messenger.binder
    }

    /**
     * Messenger stamps the originating Binder UID onto each Message before posting it to the
     * Handler. Authenticate there, not in onBind/on the Handler thread where Binder identity may
     * already have been cleared by the framework.
     */
    private fun isAuthorizedUid(uid: Int): Boolean {
        if (uid <= 0) return false
        val packages = packageManager.getPackagesForUid(uid).orEmpty()
        if (CODEASSIST_PACKAGE !in packages) return false
        val certificateDigests = runCatching { signingCertificateDigests(CODEASSIST_PACKAGE) }.getOrDefault(emptySet())
        return isTrustedCodeAssistCaller(packages.toSet(), certificateDigests)
    }

    @Suppress("DEPRECATION")
    private fun signingCertificateDigests(packageToCheck: String): Set<String> {
        val packageInfo =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                packageManager.getPackageInfo(packageToCheck, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                packageManager.getPackageInfo(packageToCheck, PackageManager.GET_SIGNATURES)
            }
        val signatures =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                packageInfo.signingInfo?.apkContentsSigners.orEmpty()
            } else {
                packageInfo.signatures.orEmpty()
            }
        return signatures.map { signature ->
            MessageDigest.getInstance("SHA-256").digest(signature.toByteArray())
                .joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    private fun target(): RuntimeTarget {
        val app = application as AndCodeApplication
        return app.runtimeRegistry.targetFor(LocalAgent.OPEN_CODE)
            ?: error("AndiCode OpenCode runtime is not available.")
    }

    private suspend fun dispatch(
        operation: String,
        payload: JsonObject,
        requestId: String,
        reply: Messenger,
    ): String =
        when (operation) {
            "health" -> buildJsonObject { put("healthy", target().health().healthy) }.toString()
            "models" -> json.encodeToString(target().listProviders())
            "create_session" -> {
                val runtime = target()
                val externalRoot = payload.requiredString("directory")
                val prepared = workspaceMirror.prepare(runtime, externalRoot)
                val session = runtime.createSession(payload.optionalString("title"), prepared.runtimeRoot)
                buildJsonObject { put("id", session.id) }.toString()
            }
            "abort" -> {
                val aborted = target().abortSession(payload.requiredString("sessionId"))
                buildJsonObject { put("aborted", aborted) }.toString()
            }
            "prompt" -> prompt(payload, requestId, reply)
            "permission", "answer_question", "reject_question" -> dispatchInteraction(operation, payload)
            "list_workspaces", "list_files", "read_file", "write_file", "delete_file" ->
                dispatchFiles(operation, payload)
            else -> error("Unsupported bridge operation: $operation")
        }

    private suspend fun dispatchInteraction(
        operation: String,
        payload: JsonObject,
    ): String =
        when (operation) {
            "permission" -> {
                val response =
                    when (payload.requiredString("response")) {
                        "once" -> PermissionResponse.ONCE
                        "always" -> PermissionResponse.ALWAYS
                        "reject" -> PermissionResponse.REJECT
                        else -> error("Unknown permission response.")
                    }
                val accepted =
                    target().respondToPermission(
                        payload.requiredString("sessionId"),
                        payload.requiredString("permissionId"),
                        response,
                        payload["remember"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false,
                    )
                buildJsonObject { put("accepted", accepted) }.toString()
            }
            "answer_question" -> {
                val answers =
                    payload["answers"]?.jsonArray?.map { row ->
                        row.jsonArray.map { it.jsonPrimitive.content }
                    } ?: error("answers is required.")
                val accepted =
                    target().answerQuestion(
                        payload.requiredString("questionId"),
                        answers,
                        payload.optionalString("directory")?.let(workspaceMirror::runtimeDirectory),
                    )
                buildJsonObject { put("accepted", accepted) }.toString()
            }
            "reject_question" -> {
                val accepted =
                    target().rejectQuestion(
                        payload.requiredString("questionId"),
                        payload.optionalString("directory")?.let(workspaceMirror::runtimeDirectory),
                    )
                buildJsonObject { put("accepted", accepted) }.toString()
            }
            else -> error("Unsupported interaction operation: $operation")
        }

    private suspend fun dispatchFiles(
        operation: String,
        payload: JsonObject,
    ): String =
        when (operation) {
            "list_workspaces" ->
                JsonArray(
                    target().listWorkspaces().map { workspace ->
                        buildJsonObject {
                            put("id", workspace.id)
                            put("name", workspace.name)
                            put("path", workspace.path)
                            workspace.projectId?.let { put("projectId", it) }
                        }
                    },
                ).toString()
            "list_files" ->
                json.encodeToString(
                    target().listFiles(
                        workspaceMirror.runtimeDirectory(payload.requiredString("directory")),
                        payload.optionalString("path") ?: ".",
                    ),
                )
            "read_file" ->
                json.encodeToString(
                    target().readFile(
                        workspaceMirror.runtimeDirectory(payload.requiredString("directory")),
                        payload.requiredString("path"),
                    ),
                )
            "write_file" -> {
                target().writeFile(
                    workspaceMirror.runtimeDirectory(payload.requiredString("directory")),
                    payload.requiredString("path"),
                    payload.requiredString("content"),
                    payload.optionalString("expectedContent"),
                )
                buildJsonObject { put("written", true) }.toString()
            }
            "delete_file" -> {
                target().deleteFile(
                    workspaceMirror.runtimeDirectory(payload.requiredString("directory")),
                    payload.requiredString("path"),
                )
                buildJsonObject { put("deleted", true) }.toString()
            }
            else -> error("Unsupported file operation: $operation")
        }

    private suspend fun prompt(
        payload: JsonObject,
        requestId: String,
        reply: Messenger,
    ): String {
        val runtime = target()
        val sessionId = payload.requiredString("sessionId")
        val text = payload.requiredString("text")
        val externalRoot = payload.requiredString("directory")
        require(text.isNotBlank()) { "Message cannot be empty." }
        val prepared = workspaceMirror.prepare(runtime, externalRoot)
        val finished = kotlinx.coroutines.CompletableDeferred<Unit>()
        val events =
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                runtime.events().collect { event ->
                    val eventJson = eventPayload(event, sessionId) ?: return@collect
                    sendEvent(reply, requestId, eventJson)
                    when (event) {
                        is OpenCodeEvent.SessionIdle ->
                            if (event.sessionId == sessionId) finished.complete(Unit)
                        is OpenCodeEvent.SessionStatusChanged ->
                            if (event.sessionId == sessionId && event.status == "idle") finished.complete(Unit)
                        is OpenCodeEvent.SessionError ->
                            if (event.sessionId == sessionId) {
                                if (event.isAbort) {
                                    finished.complete(Unit)
                                } else {
                                    finished.completeExceptionally(
                                        IllegalStateException(event.message ?: "AndiCode session failed."),
                                    )
                                }
                            }
                        else -> Unit
                    }
                }
            }
        var syncWarnings: List<String> = emptyList()
        try {
            runtime.sendMessage(
                sessionId,
                PromptRequest(
                    text = text,
                    providerId = payload.optionalString("providerId"),
                    modelId = payload.optionalString("modelId"),
                    agent = payload.optionalString("agent"),
                ),
            )
            withTimeout(PROMPT_TIMEOUT_MS) { finished.await() }
        } finally {
            events.cancel()
            withContext(NonCancellable) {
                syncWarnings = runCatching { workspaceMirror.syncBack(prepared) }
                    .getOrElse { listOf("Workspace sync failed: ${it.message ?: "unknown error"}") }
            }
        }
        val assistant = runtime.listMessages(sessionId).lastOrNull { it.info.role == "assistant" }
        val parts = assistant?.parts.orEmpty().filter { it.type == "text" }.map { part ->
            buildJsonObject {
                put("type", "text")
                put("text", part.text.orEmpty())
            }
        }.toMutableList()
        if (syncWarnings.isNotEmpty()) {
            parts += buildJsonObject {
                put("type", "text")
                put("text", "\n\nWorkspace sync warnings:\n" + syncWarnings.joinToString("\n"))
            }
        }
        return buildJsonObject { put("parts", JsonArray(parts)) }.toString()
    }

    private fun eventPayload(
        event: OpenCodeEvent,
        sessionId: String,
    ): String? =
        when (event) {
            is OpenCodeEvent.MessagePartDelta ->
                if (event.sessionId == sessionId) {
                    buildJsonObject {
                        put("type", "message.part.delta")
                        put("sessionId", event.sessionId)
                        put("messageId", event.messageId)
                        put("partId", event.partId)
                        put("field", event.field)
                        put("delta", event.delta)
                        event.snapshot?.let { put("snapshot", it) }
                    }.toString()
                } else {
                    null
                }
            is OpenCodeEvent.MessagePartUpdated ->
                if (event.part.sessionId == sessionId) {
                    buildJsonObject {
                        put("type", "message.part.updated")
                        put("part", json.parseToJsonElement(json.encodeToString(event.part)))
                        put("settled", event.settled)
                    }.toString()
                } else {
                    null
                }
            is OpenCodeEvent.SessionIdle ->
                if (event.sessionId == sessionId) {
                    buildJsonObject {
                        put("type", "session.idle")
                        put("sessionId", event.sessionId)
                    }.toString()
                } else {
                    null
                }
            is OpenCodeEvent.SessionStatusChanged ->
                if (event.sessionId == sessionId) {
                    buildJsonObject {
                        put("type", "session.status")
                        put("sessionId", event.sessionId)
                        put("status", event.status)
                        event.retry?.let { retry ->
                            put("retry", buildJsonObject {
                                put("attempt", retry.attempt)
                                retry.message?.let { put("message", it) }
                            })
                        }
                    }.toString()
                } else {
                    null
                }
            is OpenCodeEvent.SessionError ->
                if (event.sessionId == sessionId) {
                    buildJsonObject {
                        put("type", "session.error")
                        put("sessionId", sessionId)
                        event.message?.let { put("message", it) }
                        event.name?.let { put("name", it) }
                        put("isAbort", event.isAbort)
                    }.toString()
                } else {
                    null
                }
            is OpenCodeEvent.PermissionAsked ->
                if (event.request.sessionId == sessionId) {
                    buildJsonObject {
                        put("type", "permission.asked")
                        put("request", json.parseToJsonElement(json.encodeToString(event.request)))
                    }.toString()
                } else {
                    null
                }
            is OpenCodeEvent.QuestionAsked ->
                if (event.request.sessionId == sessionId) {
                    buildJsonObject {
                        put("type", "question.asked")
                        put("request", json.parseToJsonElement(json.encodeToString(event.request)))
                    }.toString()
                } else {
                    null
                }
            is OpenCodeEvent.MessageUpdated ->
                if (event.info.sessionId == sessionId) {
                    buildJsonObject {
                        put("type", "message.updated")
                        put("messageId", event.info.id)
                        put("role", event.info.role)
                    }.toString()
                } else {
                    null
                }
            else -> null
        }

    private fun sendResponse(
        reply: Messenger,
        requestId: String,
        ok: Boolean,
        payload: String = "{}",
        error: String? = null,
    ) {
        runCatching {
            val message = Message.obtain(null, MSG_RESPONSE)
            message.data =
                Bundle().apply {
                    putString(KEY_REQUEST_ID, requestId)
                    putBoolean(KEY_OK, ok)
                    putString(KEY_PAYLOAD, payload)
                    error?.let { putString(KEY_ERROR, it.take(2048)) }
                }
            reply.send(message)
        }.onFailure { Log.d(TAG, "Bridge reply recipient disconnected", it) }
    }

    private fun sendEvent(
        reply: Messenger,
        requestId: String,
        payload: String,
    ) {
        runCatching {
            val message = Message.obtain(null, MSG_EVENT)
            message.data =
                Bundle().apply {
                    putString(KEY_REQUEST_ID, requestId)
                    putString(KEY_PAYLOAD, payload.take(MAX_PAYLOAD_CHARS))
                }
            reply.send(message)
        }.onFailure { Log.d(TAG, "Bridge event recipient disconnected", it) }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun JsonObject.requiredString(key: String): String =
        optionalString(key)?.takeIf(String::isNotBlank) ?: error("$key is required.")

    private fun JsonObject.optionalString(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull

    private companion object {
        const val TAG = "CodeAssistBridge"
        const val CODEASSIST_PACKAGE = "com.tyron.code"
        const val ACTION_BIND = "com.yugahashimoto.andcode.action.BIND_CODEASSIST_BRIDGE"
        const val MSG_REQUEST = 1
        const val MSG_RESPONSE = 2
        const val MSG_EVENT = 3
        const val KEY_REQUEST_ID = "request_id"
        const val KEY_OPERATION = "operation"
        const val KEY_PAYLOAD = "payload"
        const val KEY_OK = "ok"
        const val KEY_ERROR = "error"
        const val MAX_PAYLOAD_CHARS = 256 * 1024
        const val PROMPT_TIMEOUT_MS = 10 * 60 * 1000L
    }
}

/** The bridge trusts only the pinned CodeAssist debug and release certificates, not a shared app-signing key. */
internal val TRUSTED_CODEASSIST_CERTIFICATES = setOf(
    "dd2928cff368e4ff2d61368095bb5cf3174449fdb20df67d5196d12edf1731de",
    "bcd2872af7a0c8e886ef12a8a15ccb3177b447ddf9cf4c7023fee771a5358721",
)

internal fun isTrustedCodeAssistCaller(
    uidPackages: Set<String>,
    certificateSha256: Set<String>,
): Boolean =
    "com.tyron.code" in uidPackages &&
        certificateSha256.any(TRUSTED_CODEASSIST_CERTIFICATES::contains)
