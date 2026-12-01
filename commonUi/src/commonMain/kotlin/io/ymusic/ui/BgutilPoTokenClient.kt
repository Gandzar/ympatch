package io.ymusic.ui

import io.ymusic.settings.AppSettings
import io.ymusic.settings.SettingsStore
import io.ymusic.settings.flow
import kmpcommon.log.Logger
import kmphttp.KmpHttpClient
import kmphttp.MediaTypeX.toMediaType
import kmphttp.RequestBodyX.toRequestBody
import kmphttp.RequestBuilder
import kmphttp.utf8String
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import okio.use
import projectcommon.json.stringOrNull
import kotlin.time.Duration.Companion.seconds

/** Where a download takes its content PO token from, ahead of the built-in BotGuard minter. */
fun interface PoTokenOverride {
    /** The base64 token for [videoId], or null to let the built-in minter provide it. */
    suspend fun token(videoId: String, bypassCache: Boolean): String?
}

/**
 * The bgutil-ytdlp-pot-provider HTTP server (`POST /get_pot`), e.g. one run in Termux on the same
 * phone. Active only while [AppSettings.bgutilPoTokenEnabled] is on; any failure is logged and
 * answered with null, so the built-in minter takes over.
 */
class BgutilPoTokenClient(
    private val client: KmpHttpClient,
    private val settings: SettingsStore,
    private val logger: Logger,
) : PoTokenOverride {

    override suspend fun token(videoId: String, bypassCache: Boolean): String? {
        if (!settings.flow(AppSettings.bgutilPoTokenEnabled).value) return null
        val base = settings.flow(AppSettings.bgutilBaseUrl).value.trim().trimEnd('/')
        val log = logger.fork("bgutil", mapOf("videoId" to videoId, "base" to base))
        return try {
            withContext(Dispatchers.IO) { fetch(base, videoId, bypassCache) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.log(Logger.Level.WARN, "bgutil PO token unavailable, using the built-in minter", e)
            null
        }
    }

    private suspend fun fetch(base: String, videoId: String, bypassCache: Boolean): String {
        val body = buildJsonObject {
            put("content_binding", JsonPrimitive(videoId))
            put("bypass_cache", JsonPrimitive(bypassCache))
        }.toString()
        val request = RequestBuilder()
            .url("$base/get_pot")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        val raw = client.execute(request, timeout = REQUEST_TIMEOUT).use { response ->
            if (!response.isSuccessful) error("bgutil server answered HTTP ${response.code}")
            response.body.utf8String()
        }
        return parseToken(raw)
    }

    companion object {
        private val REQUEST_TIMEOUT = 30.seconds

        internal fun parseToken(raw: String): String {
            val json: JsonObject = Json.parseToJsonElement(raw).jsonObject
            json.stringOrNull("error")?.let { error("bgutil server error: $it") }
            val token = json.stringOrNull("poToken").orEmpty()
            if (token.length < 20) error("bgutil server returned no poToken")
            return token
        }
    }
}
