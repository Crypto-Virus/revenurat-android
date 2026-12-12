package com.revenurat.kit

import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

internal data class HttpRequest(val method: String, val url: String, val headers: Map<String, String>, val body: String?)

internal data class HttpResponse(val status: Int, val body: String)

/** Throws [IOException] when there is no answer (network, timeout). */
internal fun interface HttpTransport {
    suspend fun send(request: HttpRequest): HttpResponse
}

/** 10 s for the whole call; OkHttp keeps no cookies by default. */
internal class OkHttpTransport : HttpTransport {
    private val client = OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS).build()

    override suspend fun send(request: HttpRequest): HttpResponse {
        val body = request.body?.toRequestBody(JSON_TYPE)
        val call = client.newCall(
            Request.Builder().url(request.url).method(request.method, body)
                .apply { request.headers.forEach { (k, v) -> header(k, v) } }.build(),
        )
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = cont.resumeWithException(e)
                override fun onResponse(call: Call, response: Response) {
                    val answer = response.use { runCatching { HttpResponse(it.code, it.body.string()) } }
                    answer.fold(cont::resume, cont::resumeWithException)
                }
            })
        }
    }

    private companion object {
        val JSON_TYPE = "application/json".toMediaType()
    }
}

/** Every answer body the kit reads (receipt, restore, subscriber); other fields are ignored. */
@Serializable
internal class Answer(
    val entitlements: Map<String, Entitlement> = emptyMap(),
    val environment: String? = null,
    val purchase: OneTimePurchase? = null,
    val results: List<WireResult> = emptyList(),
    val status: String? = null,
)

@Serializable
internal class WireResult(
    val outcome: String,
    @SerialName("cooldown_until") val cooldownUntil: String? = null,
)

@Serializable
private class ErrorBody(val code: String? = null)

/** What a `POST /v1/receipts` answer means for the purchase (§4 table). */
internal sealed interface Submission {
    data class Recorded(val answer: Answer) : Submission
    data object Pending : Submission
    data class Refused(val status: Int, val code: String) : Submission
    /** Kept and retried: `timeout`, `network` or `http_<status>`. */
    data class Retry(val reason: String) : Submission
}

/** The only answers that finish a purchase RevenuRat didn't record (§9); every other non-2xx keeps it. */
private val DEFINITIVE_REFUSALS = setOf(
    400 to "invalid_signed_transaction",
    400 to "invalid_purchase_token",
    403 to "app_account_token_mismatch",
    409 to "owned_by_other_user",
)

internal class RevenuRatApi(baseUrl: String, private val apiKey: String, private val http: HttpTransport) {
    private val base = baseUrl.trimEnd('/')

    suspend fun receipt(account: String, productId: String, token: String): Submission {
        val body = JsonObject(
            mapOf(
                "app_user_id" to JsonPrimitive(account),
                "store" to JsonPrimitive("play_store"),
                "product_id" to JsonPrimitive(productId),
                "purchase_token" to JsonPrimitive(token),
            ),
        )
        val response = try {
            send("POST", "/v1/receipts", body)
        } catch (e: IOException) {
            return Submission.Retry(if (e is InterruptedIOException) "timeout" else "network")
        }
        val code = runCatching { WIRE.decodeFromString<ErrorBody>(response.body).code }.getOrNull()
        return when {
            response.status == 202 -> Submission.Pending
            response.status == 200 -> decode(response)?.let(Submission::Recorded) ?: Submission.Retry("http_200")
            code != null && (response.status to code) in DEFINITIVE_REFUSALS -> Submission.Refused(response.status, code)
            else -> Submission.Retry("http_${response.status}")
        }
    }

    /** Null = RevenuRat gave no usable answer. */
    suspend fun restore(account: String, mode: RestoreMode, proofs: List<StorePurchase>): Answer? {
        val body = JsonObject(
            mapOf(
                "mode" to JsonPrimitive(mode.name.lowercase()),
                "signed_transactions" to JsonArray(emptyList()),
                "play_purchases" to JsonArray(
                    proofs.map {
                        JsonObject(mapOf("product_id" to JsonPrimitive(it.productId), "purchase_token" to JsonPrimitive(it.token)))
                    },
                ),
            ),
        )
        return answer("POST", "/v1/subscribers/$account/restore", body)
    }

    suspend fun subscriber(account: String): Answer? = answer("GET", "/v1/subscribers/$account", null)

    private suspend fun answer(method: String, path: String, body: JsonObject?): Answer? =
        try {
            send(method, path, body).takeIf { it.status == 200 }?.let(::decode)
        } catch (_: IOException) {
            null
        }

    private suspend fun send(method: String, path: String, body: JsonObject?) = http.send(
        HttpRequest(
            method,
            base + path,
            mapOf("Authorization" to "Bearer $apiKey", "Content-Type" to "application/json"),
            body?.toString(),
        ),
    )

    private fun decode(response: HttpResponse): Answer? = runCatching { WIRE.decodeFromString<Answer>(response.body) }.getOrNull()
}

internal val WIRE = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
}
