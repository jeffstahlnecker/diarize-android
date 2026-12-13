package dev.stahlnecker.diarize.core.http

import dev.stahlnecker.diarize.core.model.DeletedResponse
import dev.stahlnecker.diarize.core.model.ErrorBody
import dev.stahlnecker.diarize.core.model.ErrorEnvelope
import dev.stahlnecker.diarize.core.model.MergeSpeakerRequest
import dev.stahlnecker.diarize.core.model.PairRequest
import dev.stahlnecker.diarize.core.model.PairResponse
import dev.stahlnecker.diarize.core.model.RevokeResponse
import dev.stahlnecker.diarize.core.model.SpeakersListResponse
import dev.stahlnecker.diarize.core.model.StartRecordingRequest
import dev.stahlnecker.diarize.core.model.WireJson
import dev.stahlnecker.diarize.core.security.AuthResult
import dev.stahlnecker.diarize.core.security.PairAttemptResult
import dev.stahlnecker.diarize.core.security.SecurityManager
import dev.stahlnecker.diarize.core.service.ApiException
import dev.stahlnecker.diarize.core.service.DiarizeCoordinator
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.response.respondTextWriter
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.util.AttributeKey
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.io.readByteArray
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.UUID

const val DEFAULT_PORT = 47653
private const val MAX_JSON_BODY_BYTES = 65_536

private val RequestIdKey = AttributeKey<String>("diarize.requestId")
private val AuthTokenIdKey = AttributeKey<String>("diarize.tokenId")

class DiarizeHttpServer(
    private val coordinator: DiarizeCoordinator,
    private val security: SecurityManager,
    val port: Int = DEFAULT_PORT,
) {
    private var server: EmbeddedServer<*, *>? = null

    fun start(wait: Boolean = false) {
        if (server != null) return
        val s = embeddedServer(CIO, host = "127.0.0.1", port = port) {
            installDiarizeApi(coordinator, security, port)
        }
        s.start(wait = wait)
        server = s
    }

    fun stop() {
        server?.stop(gracePeriodMillis = 300, timeoutMillis = 1500)
        server = null
    }

    fun isRunning(): Boolean = server != null
}

fun Application.installDiarizeApi(
    coordinator: DiarizeCoordinator,
    security: SecurityManager,
    expectedPort: Int = DEFAULT_PORT,
) {
    intercept(ApplicationCallPipeline.Plugins) {
        val reqId = call.request.header("X-Request-Id")?.trim()?.take(64)?.takeIf { it.isNotEmpty() }
            ?: UUID.randomUUID().toString().substring(0, 8)
        call.attributes.put(RequestIdKey, reqId)
        call.response.header("X-Request-Id", reqId)

        // 1. Host header loopback validation (AD-2)
        val hostHeader = call.request.header(HttpHeaders.Host)
        if (!security.isValidLoopbackHost(hostHeader, expectedPort)) {
            call.respondApiError(403, "invalid_host", "Host header must be loopback (127.0.0.1 or localhost).")
            finish()
            return@intercept
        }

        // 2. Origin allowlist & CORS / PNA preflight (AD-2)
        val origin = call.request.header(HttpHeaders.Origin)
        if (origin != null) {
            if (!security.isOriginAllowed(origin)) {
                // Intentionally NO CORS headers so disallowed pages cannot read the answer
                call.respondApiError(403, "forbidden_origin", "Origin is not allowed.")
                finish()
                return@intercept
            }
            call.response.header(HttpHeaders.AccessControlAllowOrigin, origin.trim())
            if (call.request.httpMethod == HttpMethod.Options) {
                call.response.header(HttpHeaders.AccessControlAllowMethods, "GET, POST, PATCH, DELETE, OPTIONS")
                call.response.header(HttpHeaders.AccessControlAllowHeaders, "Authorization, Content-Type, X-Request-Id")
                call.response.header(HttpHeaders.AccessControlMaxAge, "600")
                val pna = call.request.header("Access-Control-Request-Private-Network")
                if (pna.equals("true", ignoreCase = true)) {
                    call.response.header("Access-Control-Allow-Private-Network", "true")
                    call.response.header(HttpHeaders.Vary, "Origin, Access-Control-Request-Private-Network")
                } else {
                    call.response.header(HttpHeaders.Vary, "Origin")
                }
                call.respondText("", status = HttpStatusCode.NoContent)
                finish()
                return@intercept
            } else {
                call.response.header(HttpHeaders.Vary, "Origin")
                call.response.header(HttpHeaders.AccessControlExposeHeaders, "X-Request-Id, Retry-After")
            }
        } else if (call.request.httpMethod == HttpMethod.Options) {
            call.respondText("", status = HttpStatusCode.NoContent)
            finish()
            return@intercept
        }

        // 3. Bearer auth for non-public endpoints
        val path = call.request.path()
        val method = call.request.httpMethod
        val isPublic = (method == HttpMethod.Get && path == "/v1/health") ||
            (method == HttpMethod.Post && path == "/v1/pair")
        if (!isPublic) {
            when (val auth = security.authenticate(call.request.header(HttpHeaders.Authorization), origin)) {
                is AuthResult.Authorized -> call.attributes.put(AuthTokenIdKey, auth.token.tokenId)
                AuthResult.MissingOrUnknown -> {
                    call.response.header(HttpHeaders.WWWAuthenticate, "Bearer")
                    call.respondApiError(401, "unauthorized", "Missing, unknown, or revoked bearer token.")
                    finish()
                    return@intercept
                }
                AuthResult.OriginMismatch -> {
                    // CORS header was already attached above for this allowed origin so the page can offer re-pair
                    call.respondApiError(403, "forbidden_origin", "Token belongs to a different origin.")
                    finish()
                    return@intercept
                }
            }
        }
    }

    routing {
        route("/v1") {
            get("/health") {
                call.respondJson(200, WireJson.encodeToString(coordinator.health()))
            }

            post("/pair") {
                call.withApiHandling {
                    val req = call.readJsonBody<PairRequest>()
                    val origin = call.request.header(HttpHeaders.Origin)
                    when (val res = security.attemptPair(req.code, req.clientName, origin)) {
                        is PairAttemptResult.Success -> {
                            call.respondJson(
                                200,
                                WireJson.encodeToString(
                                    PairResponse(
                                        token = res.token,
                                        tokenId = res.tokenId,
                                        instanceId = res.instanceId,
                                        apiVersion = 1,
                                    ),
                                ),
                            )
                        }
                        is PairAttemptResult.InvalidCode -> {
                            throw ApiException(403, "pairing_code_invalid", "Pairing code is wrong, expired, or already used.")
                        }
                        is PairAttemptResult.RateLimited -> {
                            throw ApiException(
                                statusCode = 429,
                                code = "pairing_rate_limited",
                                message = "Too many wrong pairing attempts.",
                                retryAfterSec = res.retryAfterSec,
                            )
                        }
                        is PairAttemptResult.ValidationFailed -> {
                            throw ApiException(
                                statusCode = 422,
                                code = "validation_failed",
                                message = res.message,
                                details = buildJsonObject {
                                    put(
                                        "fields",
                                        JsonArray(
                                            listOf(
                                                buildJsonObject {
                                                    put("field", JsonPrimitive(res.field))
                                                    put("message", JsonPrimitive(res.message))
                                                },
                                            ),
                                        ),
                                    )
                                },
                            )
                        }
                    }
                }
            }

            delete("/pair") {
                call.withApiHandling {
                    val tokenId = call.attributes[AuthTokenIdKey]
                    security.revokeToken(tokenId)
                    call.respondJson(200, WireJson.encodeToString(RevokeResponse(revoked = true)))
                }
            }

            get("/capabilities") {
                call.withApiHandling {
                    call.respondJson(200, WireJson.encodeToString(coordinator.capabilities()))
                }
            }

            post("/recordings") {
                call.withApiHandling {
                    val req = call.readJsonBody<StartRecordingRequest>(allowEmpty = true)
                    val rec = coordinator.startRecording(req)
                    call.respondJson(201, WireJson.encodeToString(rec))
                }
            }

            get("/recordings") {
                call.withApiHandling {
                    val clientRef = call.request.queryParameters["clientRef"]
                    val state = call.request.queryParameters["state"]
                    val limit = call.request.queryParameters["limit"]?.toIntOrNull()
                    val before = call.request.queryParameters["before"]
                    val list = coordinator.listRecordings(clientRef, state, limit, before)
                    call.respondJson(200, WireJson.encodeToString(list))
                }
            }

            get("/recordings/{id}") {
                call.withApiHandling {
                    val id = call.parameters["id"] ?: throw ApiException(404, "not_found", "Recording not found.")
                    call.respondJson(200, WireJson.encodeToString(coordinator.getRecording(id)))
                }
            }

            patch("/recordings/{id}") {
                call.withApiHandling {
                    val id = call.parameters["id"] ?: throw ApiException(404, "not_found", "Recording not found.")
                    val obj = call.readJsonObject()
                    val hasTitle = obj.containsKey("title")
                    val title = obj["title"]?.let { if (it is JsonNull) null else it.jsonPrimitive.contentOrNull }
                    val hasClientMeta = obj.containsKey("clientMeta")
                    val clientMeta = obj["clientMeta"]
                    val updated = coordinator.patchRecording(id, hasTitle, title, hasClientMeta, clientMeta)
                    call.respondJson(200, WireJson.encodeToString(updated))
                }
            }

            post("/recordings/{id}/stop") {
                call.withApiHandling {
                    val id = call.parameters["id"] ?: throw ApiException(404, "not_found", "Recording not found.")
                    val rec = coordinator.stopRecording(id)
                    call.respondJson(202, WireJson.encodeToString(rec))
                }
            }

            post("/recordings/{id}/transcribe") {
                call.withApiHandling {
                    val id = call.parameters["id"] ?: throw ApiException(404, "not_found", "Recording not found.")
                    val rec = coordinator.triggerTranscribe(id)
                    call.respondJson(202, WireJson.encodeToString(rec))
                }
            }

            get("/recordings/{id}/transcript") {
                call.withApiHandling {
                    val id = call.parameters["id"] ?: throw ApiException(404, "not_found", "Recording not found.")
                    call.respondJson(200, WireJson.encodeToString(coordinator.getTranscript(id)))
                }
            }

            delete("/recordings/{id}/audio") {
                call.withApiHandling {
                    val id = call.parameters["id"] ?: throw ApiException(404, "not_found", "Recording not found.")
                    val rec = coordinator.deleteAudio(id)
                    call.respondJson(200, WireJson.encodeToString(rec))
                }
            }

            delete("/recordings/{id}") {
                call.withApiHandling {
                    val id = call.parameters["id"] ?: throw ApiException(404, "not_found", "Recording not found.")
                    val confirm = call.request.queryParameters["confirm"].equals("true", ignoreCase = true)
                    coordinator.deleteRecording(id, confirm)
                    call.respondJson(200, WireJson.encodeToString(DeletedResponse(deleted = true)))
                }
            }

            get("/speakers") {
                call.withApiHandling {
                    call.respondJson(200, WireJson.encodeToString(SpeakersListResponse(coordinator.listSpeakers())))
                }
            }

            patch("/speakers/{id}") {
                call.withApiHandling {
                    val id = call.parameters["id"] ?: throw ApiException(404, "not_found", "Speaker not found.")
                    val obj = call.readJsonObject()
                    val hasLabel = obj.containsKey("label")
                    val label = obj["label"]?.let { if (it is JsonNull) null else it.jsonPrimitive.contentOrNull }
                    val hasNotes = obj.containsKey("notes")
                    val notes = obj["notes"]?.let { if (it is JsonNull) null else it.jsonPrimitive.contentOrNull }
                    val updated = coordinator.patchSpeaker(id, hasLabel, label, hasNotes, notes)
                    call.respondJson(200, WireJson.encodeToString(updated))
                }
            }

            post("/speakers/{id}/merge") {
                call.withApiHandling {
                    val id = call.parameters["id"] ?: throw ApiException(404, "not_found", "Speaker not found.")
                    val req = call.readJsonBody<MergeSpeakerRequest>()
                    val merged = coordinator.mergeSpeaker(id, req.into)
                    call.respondJson(200, WireJson.encodeToString(merged))
                }
            }

            get("/events") {
                call.response.header(HttpHeaders.CacheControl, "no-cache")
                call.response.header(HttpHeaders.Connection, "keep-alive")
                val snapJson = WireJson.encodeToString(coordinator.snapshot())
                call.respondTextWriter(contentType = ContentType.Text.EventStream) {
                    write("event: snapshot\ndata: $snapJson\n\n")
                    flush()
                    coroutineScope {
                        val pingJob = launch {
                            while (isActive) {
                                delay(15_000L)
                                synchronized(this@respondTextWriter) {
                                    write(": ping\n\n")
                                    flush()
                                }
                            }
                        }
                        try {
                            coordinator.events.events.collect { frame ->
                                synchronized(this@respondTextWriter) {
                                    write(frame.wireFormat())
                                    flush()
                                }
                            }
                        } finally {
                            pingJob.cancel()
                        }
                    }
                }
            }
        }
    }
}

private suspend inline fun ApplicationCall.withApiHandling(block: () -> Unit) {
    try {
        block()
    } catch (e: ApiException) {
        if (e.retryAfterSec != null) {
            response.header(HttpHeaders.RetryAfter, e.retryAfterSec.toString())
        }
        respondApiError(e.statusCode, e.code, e.message, e.details)
    } catch (e: Throwable) {
        respondApiError(500, "internal", e.message ?: "Internal server error.")
    }
}

private suspend fun ApplicationCall.respondJson(status: Int, json: String) {
    respondText(json, ContentType.Application.Json, HttpStatusCode.fromValue(status))
}

private suspend fun ApplicationCall.respondApiError(
    status: Int,
    code: String,
    message: String,
    details: JsonObject? = null,
) {
    val reqId = attributes.getOrNull(RequestIdKey) ?: "unknown"
    val env = ErrorEnvelope(ErrorBody(code = code, message = message, details = details, requestId = reqId))
    respondJson(status, WireJson.encodeToString(env))
}

private suspend fun ApplicationCall.readLimitedBody(): String {
    val packet = receiveChannel().readRemaining((MAX_JSON_BODY_BYTES + 1).toLong())
    val bytes = packet.readByteArray()
    if (bytes.size > MAX_JSON_BODY_BYTES) {
        throw ApiException(413, "payload_too_large", "JSON request body exceeds 64 KiB limit.")
    }
    return bytes.toString(Charsets.UTF_8)
}

private suspend inline fun <reified T> ApplicationCall.readJsonBody(allowEmpty: Boolean = false): T {
    val raw = readLimitedBody().trim()
    if (raw.isEmpty() && allowEmpty) {
        return WireJson.decodeFromString("{}")
    }
    return try {
        WireJson.decodeFromString(raw)
    } catch (e: Exception) {
        throw ApiException(400, "bad_request", "Malformed JSON body: ${e.message}")
    }
}

private suspend fun ApplicationCall.readJsonObject(): JsonObject {
    val raw = readLimitedBody().trim()
    if (raw.isEmpty()) return buildJsonObject {}
    val elem = try {
        WireJson.parseToJsonElement(raw)
    } catch (e: Exception) {
        throw ApiException(400, "bad_request", "Malformed JSON body: ${e.message}")
    }
    return elem as? JsonObject ?: throw ApiException(400, "bad_request", "Expected a JSON object.")
}
