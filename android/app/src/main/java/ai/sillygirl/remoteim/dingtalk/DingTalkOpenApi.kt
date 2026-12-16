package ai.sillygirl.remoteim.dingtalk

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Single-use Stream Mode WebSocket connection ticket. */
data class DingTalkStreamTicket(
    val endpoint: String,
    val ticket: String
)

/** Result of a DingTalk outbound send call. */
data class DingTalkSendResult(
    val ok: Boolean,
    val httpCode: Int = 0,
    val errorCode: String = "",
    val errorMessage: String = ""
) {
    fun describe(): String = buildString {
        if (httpCode > 0) append("HTTP $httpCode")
        if (errorCode.isNotBlank()) {
            if (isNotEmpty()) append(' ')
            append("code=$errorCode")
        }
        if (errorMessage.isNotBlank()) {
            if (isNotEmpty()) append(": ")
            append(errorMessage)
        }
        if (isEmpty()) append("unknown DingTalk API error")
    }

    companion object {
        val OK = DingTalkSendResult(ok = true, httpCode = 200)
    }
}

/** Internal abstraction over [DingTalkOpenApi] for unit testing [DingTalkChannel]. */
internal interface DingTalkApiClient {
    suspend fun sendOtoText(userId: String, text: String, robotCodeOverride: String? = null): DingTalkSendResult
    suspend fun sendSessionWebhookText(webhookUrl: String, text: String): DingTalkSendResult
    suspend fun uploadImage(imageBytes: ByteArray): String?
    suspend fun sendOtoImage(userId: String, mediaId: String, robotCodeOverride: String? = null): DingTalkSendResult
}

/**
 * Minimal DingTalk Open Platform HTTP client for enterprise internal bots.
 *
 * - Token: `POST https://api.dingtalk.com/v1.0/oauth2/accessToken`
 * - Stream ticket: `POST https://api.dingtalk.com/v1.0/gateway/connections/open`
 * - 1:1 send: `POST https://api.dingtalk.com/v1.0/robot/oToMessages/batchSend`
 * - Image upload: `POST https://oapi.dingtalk.com/media/upload?access_token=...&type=image`
 */
class DingTalkOpenApi(
    private val clientId: String,
    private val clientSecret: String,
    apiBase: String = DEFAULT_API_BASE,
    oapiBase: String = DEFAULT_OAPI_BASE
) : DingTalkApiClient {

    companion object {
        private const val TAG = "DingTalkOpenApi"
        const val DEFAULT_API_BASE = "https://api.dingtalk.com"
        const val DEFAULT_OAPI_BASE = "https://oapi.dingtalk.com"
        private const val TOKEN_REFRESH_MARGIN_MS = 5 * 60 * 1000L
        private const val MAX_UPLOAD_BYTES = 10 * 1024 * 1024

        private val JSON = "application/json; charset=utf-8".toMediaType()
    }

    private val base = apiBase.trimEnd('/')
    private val legacyBase = oapiBase.trimEnd('/')

    private val client = ai.sillygirl.network.HttpClientProvider.newBuilder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    private val gatewayClient = client.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()

    private val tokenMutex = Mutex()

    @Volatile
    private var accessToken: String? = null

    @Volatile
    private var tokenExpiresAt: Long = 0L

    /** Get (and cache) an enterprise internal app accessToken. */
    suspend fun getAccessToken(forceRefresh: Boolean = false): String = tokenMutex.withLock {
        val cached = accessToken
        if (!forceRefresh && cached != null &&
            System.currentTimeMillis() < tokenExpiresAt - TOKEN_REFRESH_MARGIN_MS
        ) {
            return@withLock cached
        }

        withContext(Dispatchers.IO) {
            val payload = JSONObject().apply {
                put("appKey", clientId)
                put("appSecret", clientSecret)
            }
            val req = Request.Builder()
                .url("$base/v1.0/oauth2/accessToken")
                .post(payload.toString().toRequestBody(JSON))
                .build()

            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string() ?: throw RuntimeException("Empty token response")
                if (!resp.isSuccessful) {
                    throw RuntimeException("DingTalk accessToken failed: HTTP ${resp.code} $raw")
                }
                val obj = JSONObject(raw)
                val token = obj.optString("accessToken", "")
                if (token.isBlank()) {
                    throw RuntimeException("DingTalk accessToken missing in response: $raw")
                }
                val ttlSeconds = obj.optLong("expireIn", 7200L).coerceAtLeast(60L)
                accessToken = token
                tokenExpiresAt = System.currentTimeMillis() + ttlSeconds * 1000L
                Log.i(TAG, "Access token refreshed (ttl=${ttlSeconds}s)")
                token
            }
        }
    }

    /** Request a fresh single-use Stream Mode WebSocket endpoint + ticket. */
    suspend fun openStreamConnection(): DingTalkStreamTicket = suspendCancellableCoroutine { cont ->
        val body = DingTalkProtocol.buildOpenConnectionBody(clientId, clientSecret)
        val req = Request.Builder()
            .url("$base/v1.0/gateway/connections/open")
            .post(body.toString().toRequestBody(JSON))
            .build()

        val call = gatewayClient.newCall(req)
        cont.invokeOnCancellation { call.cancel() }

        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) {
                    cont.resumeWithException(e)
                }
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    response.use { resp ->
                        val raw = resp.body?.string() ?: throw RuntimeException("Empty gateway response")
                        if (!resp.isSuccessful) {
                            throw RuntimeException("DingTalk openStreamConnection failed: HTTP ${resp.code} $raw")
                        }
                        val obj = JSONObject(raw)
                        val endpoint = obj.optString("endpoint", "").trim()
                        val ticket = obj.optString("ticket", "").trim()
                        if (endpoint.isBlank() || ticket.isBlank()) {
                            throw RuntimeException("DingTalk openStreamConnection invalid payload: $raw")
                        }
                        if (cont.isActive) {
                            cont.resume(DingTalkStreamTicket(endpoint = endpoint, ticket = ticket))
                        }
                    }
                } catch (e: Exception) {
                    if (cont.isActive) {
                        cont.resumeWithException(e)
                    }
                }
            }
        })
    }

    override suspend fun sendOtoText(
        userId: String,
        text: String,
        robotCodeOverride: String?
    ): DingTalkSendResult {
        val robotCode = robotCodeOverride?.takeIf { it.isNotBlank() } ?: clientId
        val body = DingTalkProtocol.oToTextBody(robotCode, userId, text)
        return postAuthedJson("/v1.0/robot/oToMessages/batchSend", body, "sendOtoText")
    }

    override suspend fun sendOtoImage(
        userId: String,
        mediaId: String,
        robotCodeOverride: String?
    ): DingTalkSendResult {
        val robotCode = robotCodeOverride?.takeIf { it.isNotBlank() } ?: clientId
        val body = DingTalkProtocol.oToImageBody(robotCode, userId, mediaId)
        return postAuthedJson("/v1.0/robot/oToMessages/batchSend", body, "sendOtoImage")
    }

    override suspend fun sendSessionWebhookText(
        webhookUrl: String,
        text: String
    ): DingTalkSendResult = withContext(Dispatchers.IO) {
        val body = DingTalkProtocol.sessionWebhookTextBody(text)
        val req = Request.Builder()
            .url(webhookUrl)
            .post(body.toString().toRequestBody(JSON))
            .build()

        try {
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                val json = parseJsonOrNull(raw)
                val errCode = json?.optInt("errcode", 0) ?: 0
                val errMsg = json?.optString("errmsg", "").orEmpty().ifBlank { raw.take(200) }
                if (!resp.isSuccessful || errCode != 0) {
                    Log.e(TAG, "sendSessionWebhookText failed: HTTP ${resp.code} errcode=$errCode $errMsg")
                    DingTalkSendResult(
                        ok = false,
                        httpCode = resp.code,
                        errorCode = if (errCode != 0) errCode.toString() else "",
                        errorMessage = errMsg
                    )
                } else {
                    DingTalkSendResult(ok = true, httpCode = resp.code)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "sendSessionWebhookText error", e)
            DingTalkSendResult(ok = false, errorMessage = e.message ?: e.javaClass.simpleName)
        }
    }

    /** Upload an image via `oapi.dingtalk.com/media/upload` and return its `media_id`. */
    override suspend fun uploadImage(imageBytes: ByteArray): String? = withContext(Dispatchers.IO) {
        if (imageBytes.isEmpty() || imageBytes.size > MAX_UPLOAD_BYTES) {
            Log.w(TAG, "Invalid image size for DingTalk upload: ${imageBytes.size} bytes")
            return@withContext null
        }

        val isPng = imageBytes.size >= 4 &&
            imageBytes[0] == 0x89.toByte() &&
            imageBytes[1] == 0x50.toByte() &&
            imageBytes[2] == 0x4E.toByte() &&
            imageBytes[3] == 0x47.toByte()
        val fileName = if (isPng) "screenshot.png" else "screenshot.jpg"
        val mediaType = (if (isPng) "image/png" else "image/jpeg").toMediaType()

        var forceRefresh = false
        for (attempt in 0..1) {
            val token = try {
                getAccessToken(forceRefresh)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to obtain token for uploadImage", e)
                return@withContext null
            }

            val multipart = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("media", fileName, imageBytes.toRequestBody(mediaType))
                .build()
            val encodedToken = URLEncoder.encode(token, "UTF-8")
            val req = Request.Builder()
                .url("$legacyBase/media/upload?access_token=$encodedToken&type=image")
                .post(multipart)
                .build()

            try {
                client.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    val json = parseJsonOrNull(raw)
                    val errCode = json?.optInt("errcode", 0) ?: -1
                    // 40014 / 42001 = invalid or expired access_token on legacy oapi
                    if ((resp.code == 401 || errCode == 40014 || errCode == 42001) && attempt == 0) {
                        Log.w(TAG, "uploadImage token rejected (errcode=$errCode), refreshing")
                        forceRefresh = true
                    } else if (!resp.isSuccessful || errCode != 0) {
                        Log.e(TAG, "uploadImage failed: HTTP ${resp.code} $raw")
                        return@withContext null
                    } else {
                        val mediaId = json?.optString("media_id", "").orEmpty().trim()
                        if (mediaId.isBlank()) {
                            Log.e(TAG, "uploadImage response missing media_id: $raw")
                            return@withContext null
                        }
                        return@withContext mediaId
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "uploadImage error", e)
                return@withContext null
            }
        }
        null
    }

    private suspend fun postAuthedJson(
        path: String,
        body: JSONObject,
        operation: String
    ): DingTalkSendResult = withContext(Dispatchers.IO) {
        var forceRefresh = false
        for (attempt in 0..1) {
            val token = try {
                getAccessToken(forceRefresh)
            } catch (e: Exception) {
                Log.e(TAG, "$operation: failed to obtain access token", e)
                return@withContext DingTalkSendResult(
                    ok = false,
                    errorMessage = "token error: ${e.message}"
                )
            }

            val req = Request.Builder()
                .url("$base$path")
                .header("x-acs-dingtalk-access-token", token)
                .post(body.toString().toRequestBody(JSON))
                .build()

            try {
                client.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    val json = parseJsonOrNull(raw)
                    val errCode = json?.optString("code", "").orEmpty()
                    if ((resp.code == 401 || errCode == "InvalidAuthentication") && attempt == 0) {
                        Log.w(TAG, "$operation returned 401/InvalidAuthentication, refreshing token")
                        forceRefresh = true
                    } else if (!resp.isSuccessful) {
                        val msg = json?.optString("message", "").orEmpty().ifBlank { raw.take(200) }
                        Log.e(TAG, "$operation failed: HTTP ${resp.code} code=$errCode message=$msg")
                        return@withContext DingTalkSendResult(
                            ok = false,
                            httpCode = resp.code,
                            errorCode = errCode,
                            errorMessage = msg
                        )
                    } else {
                        return@withContext DingTalkSendResult(ok = true, httpCode = resp.code)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "$operation error", e)
                return@withContext DingTalkSendResult(
                    ok = false,
                    errorMessage = e.message ?: e.javaClass.simpleName
                )
            }
        }
        DingTalkSendResult(ok = false, httpCode = 401, errorMessage = "Unauthorized")
    }

    private fun parseJsonOrNull(raw: String): JSONObject? =
        raw.takeIf { it.isNotBlank() }?.let {
            try {
                JSONObject(it)
            } catch (_: Exception) {
                null
            }
        }
}
