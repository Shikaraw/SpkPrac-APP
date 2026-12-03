package com.spkprac.app.net

import com.spkprac.app.data.AnalysisIssue
import com.spkprac.app.data.AppSettings
import com.spkprac.app.data.Languages
import com.spkprac.app.data.PronProviders
import com.spkprac.app.data.PronScore
import com.spkprac.app.data.WordScore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** A readable, already-localised (or protocol-token) analysis failure; shown verbatim in the UI. */
class AnalysisException(message: String) : Exception(message)

/**
 * All network-facing parts of the v1.4.0 analysis engine (spec §3–§5):
 *
 * - [transcribe] — OpenAI-compatible multipart ASR (`/audio/transcriptions`).
 * - [checkGrammar] — one chat-completion request for the whole session, JSON only.
 * - [assessPronunciation] — Azure pronunciation assessment (real implementation) or Aliyun
 *   (experimental; see [aliyunAssess]).
 *
 * Local stages (WAV packing + fluency) live in [AudioWav] / [Fluency] so they are testable without a
 * network and never throw to the caller.
 *
 * Timeouts follow spec §5.3: connect 10 s, read 30 s.
 */
class AnalysisApi(private val settings: AppSettings) {

    companion object {
        const val SAMPLE_RATE = 16_000

        /** Pron error marker for a clip longer than the Azure 30 s limit (spec §5.1). */
        const val AUDIO_TOO_LONG = "audio_too_long"

        private const val AZURE_MAX_MS = 30_000L

        private val JSON_MEDIA = "application/json".toMediaType()
        private val WAV_MEDIA = "audio/wav".toMediaType()

        private val client: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .build()
        }
    }

    private val json = Json { ignoreUnknownKeys = true }

    val asrConfigured: Boolean
        get() = settings.asrEnabled && asrUrl().isNotBlank()

    val grammarConfigured: Boolean
        get() = settings.grammarEnabled && settings.textEndpoint.isNotBlank() &&
            settings.apiKey.isNotBlank()

    val pronConfigured: Boolean
        get() = PronProviders.normalize(settings.pronProvider) != PronProviders.OFF

    /* ------------------------------------------------------------------ ASR */

    /**
     * Transcribes one turn (16 kHz mono PCM16) with the OpenAI-compatible multipart endpoint.
     * Returns the recognised text, or throws [AnalysisException] with a readable reason.
     */
    suspend fun transcribe(pcm: ByteArray, langCode: String): String = withContext(Dispatchers.IO) {
        if (pcm.isEmpty()) throw AnalysisException(errorNoAudio())
        val url = asrUrl()
        if (url.isBlank()) throw AnalysisException(errorAsrEndpointMissing())
        val key = settings.asrKey.ifBlank { settings.apiKey }
        if (key.isBlank()) throw AnalysisException(errorAsrKeyMissing())

        val wav = AudioWav.wrapPcm16(pcm, SAMPLE_RATE)
        val builder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart(
                "file",
                "speech.wav",
                wav.toRequestBody(WAV_MEDIA)
            )
            .addFormDataPart("model", settings.asrModel.ifBlank { "whisper-1" })
            .addFormDataPart("response_format", "json")
        asrLanguage(langCode)?.let { language -> builder.addFormDataPart("language", language) }

        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $key")
            .post(builder.build())
            .build()
        val text = execute(request, what = "ASR")
        val root = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
            ?: throw AnalysisException(serverMessage(text, "ASR response is not JSON"))
        root.stringOrNull("text")?.takeIf { it.isNotBlank() }
            ?: throw AnalysisException(
                serverMessage(text, "ASR response has no text field")
            )
    }

    /** Endpoint accepts either the full `.../audio/transcriptions` URL or just the base URL. */
    fun asrUrl(): String {
        val raw = settings.asrEndpoint.trim().trimEnd('/')
        if (raw.isEmpty()) return ""
        return if (raw.endsWith("/audio/transcriptions")) raw else "$raw/audio/transcriptions"
    }

    /**
     * Maps a session language code to the OpenAI `language` field: two-letter ISO codes only;
     * unknown/auto returns null so the parameter is omitted (spec §3).
     */
    fun asrLanguage(code: String): String? {
        val value = code.trim().lowercase(Locale.US)
        if (value.isEmpty() || value == "auto") return null
        val primary = value.substringBefore('-')
        return if (Languages.asrCodes.contains(primary)) primary else null
    }

    /* -------------------------------------------------------------- grammar */

    /**
     * One chat-completion request for **all** user turns (spec §4). Returns the parsed issues; a
     * JSON-parse failure throws [AnalysisException] so the caller can mark `grammarError`.
     */
    suspend fun checkGrammar(
        turns: List<Pair<Int, String>>,
        langCode: String
    ): List<AnalysisIssue> {
        if (turns.isEmpty()) return emptyList()
        if (settings.textEndpoint.isBlank() || settings.apiKey.isBlank()) {
            throw AnalysisException(errorGrammarUnavailable())
        }
        val numbered = turns.joinToString("\n") { (turn, text) -> "[$turn] $text" }
        val user = "Language: ${Languages.name(langCode)}\n" +
            "Sentences, one per line, prefixed with the 1-based turn number:\n$numbered\n" +
            "Return the JSON object only."
        val raw = TextApi(settings.textEndpoint, settings.apiKey, timeoutSec = 60).complete(
            model = settings.textModel,
            messages = listOf("system" to GRAMMAR_SYSTEM_PROMPT, "user" to user),
            temperature = 0.1,
            maxTokens = 3000
        )
        return parseGrammar(raw, turns.map { it.first }.toSet())
    }

    private fun parseGrammar(raw: String, validTurns: Set<Int>): List<AnalysisIssue> {
        val candidate = extractJsonObject(raw)
            ?: throw AnalysisException(errorGrammarParseFailed(raw.take(120)))
        val root = runCatching { json.parseToJsonElement(candidate).jsonObject }.getOrNull()
            ?: throw AnalysisException(errorGrammarParseFailed(candidate.take(120)))
        val array = root["issues"] as? JsonArray ?: return emptyList()
        return array.mapNotNull { element ->
            runCatching {
                val item = element.jsonObject
                val turn = item.intOrNull("turn") ?: return@runCatching null
                val original = item.stringOrNull("original").orEmpty()
                val corrected = item.stringOrNull("corrected").orEmpty()
                if (original.isBlank() && corrected.isBlank()) return@runCatching null
                if (validTurns.isNotEmpty() && turn !in validTurns) return@runCatching null
                AnalysisIssue(
                    turn = turn,
                    original = original,
                    corrected = corrected,
                    type = normalizeIssueType(item.stringOrNull("type")),
                    explanation = item.stringOrNull("explanation").orEmpty(),
                    severity = (item.intOrNull("severity") ?: 1).coerceIn(1, 3)
                )
            }.getOrNull()
        }
    }

    private fun normalizeIssueType(raw: String?): String {
        val value = raw?.trim()?.lowercase(Locale.US).orEmpty()
        return if (value in ISSUE_TYPES) value else "other"
    }

    /* ------------------------------------------------------------ pronunciation */

    /** Assesses one turn with the configured provider (spec §5). */
    suspend fun assessPronunciation(
        pcm: ByteArray,
        reference: String,
        langCode: String,
        provider: String
    ): PronScore = when (PronProviders.normalize(provider)) {
        PronProviders.AZURE -> azureAssess(pcm, reference, langCode)
        PronProviders.ALIYUN -> aliyunAssess(pcm, reference)
        else -> throw AnalysisException(errorPronUnavailable())
    }

    /** Azure Pronunciation Assessment (spec §5.1). */
    private suspend fun azureAssess(
        pcm: ByteArray,
        reference: String,
        langCode: String
    ): PronScore = withContext(Dispatchers.IO) {
        if (pcm.isEmpty()) throw AnalysisException(errorNoAudio())
        val durationMs = AudioWav.durationMs(pcm.size, SAMPLE_RATE)
        if (durationMs > AZURE_MAX_MS) throw AnalysisException(AUDIO_TOO_LONG)
        val key = settings.azureKey.trim()
        if (key.isEmpty()) throw AnalysisException(errorAzureKeyMissing())
        val region = settings.azureRegion.trim().ifBlank { "eastasia" }
        val locale = azureLocale(langCode)
        val url = "https://$region.stt.speech.microsoft.com/speech/recognition/conversation/" +
            "cognitiveservices/v1?language=$locale&format=detailed"

        val assessment = buildJsonObject {
            put("ReferenceText", reference)
            put("GradingSystem", "HundredMark")
            put("Granularity", "Word")
            put("Dimension", "Comprehensive")
            put("EnableMiscue", false)
        }
        val encoded = Base64.getEncoder()
            .encodeToString(assessment.toString().toByteArray(Charsets.UTF_8))
        val wav = AudioWav.wrapPcm16(pcm, SAMPLE_RATE)
        val request = Request.Builder()
            .url(url)
            .header("Ocp-Apim-Subscription-Key", key)
            .header("Content-Type", "audio/wav; codecs=audio/pcm; samplerate=16000")
            .header("Pronunciation-Assessment", encoded)
            .post(wav.toRequestBody(WAV_MEDIA))
            .build()

        val text = execute(request, what = "Azure pronunciation")
        val root = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
            ?: throw AnalysisException(serverMessage(text, "Azure response is not JSON"))
        val status = root.stringOrNull("RecognitionStatus").orEmpty()
        if (!status.equals("Success", ignoreCase = true)) {
            throw AnalysisException(errorPronProvider(status.ifBlank { text.take(120) }))
        }
        val best = root["NBest"]?.jsonArray?.firstOrNull()?.jsonObject
            ?: throw AnalysisException(errorPronProvider("empty NBest"))
        val pa = best["PronunciationAssessment"]?.jsonObject
            ?: throw AnalysisException(errorPronProvider("missing PronunciationAssessment"))
        val words = mutableListOf<WordScore>()
        (best["Words"] as? JsonArray)?.forEach { element ->
            runCatching {
                val word = element.jsonObject
                val detail = word["PronunciationAssessment"]?.jsonObject ?: return@runCatching
                words += WordScore(
                    word = word.stringOrNull("Word").orEmpty(),
                    score = detail.doubleOrNull("AccuracyScore") ?: 0.0,
                    errorType = detail.stringOrNull("ErrorType") ?: "None"
                )
            }
        }
        PronScore(
            provider = PronProviders.AZURE,
            overall = pa.doubleOrNull("PronScore") ?: 0.0,
            accuracy = pa.doubleOrNull("AccuracyScore") ?: 0.0,
            fluency = pa.doubleOrNull("FluencyScore") ?: 0.0,
            completeness = pa.doubleOrNull("CompletenessScore") ?: 0.0,
            words = words
        )
    }

    /** Session language → Azure locale (spec §5.1). */
    fun azureLocale(code: String): String {
        val primary = code.trim().lowercase(Locale.US).substringBefore('-')
        return when (primary) {
            "en" -> "en-US"
            "zh" -> "zh-CN"
            "ja" -> "ja-JP"
            "ko" -> "ko-KR"
            "de" -> "de-DE"
            "fr" -> "fr-FR"
            "es" -> "es-ES"
            "" -> "en-US"
            else -> "$primary-${primary.uppercase(Locale.US)}"
        }
    }

    /**
     * Aliyun speech evaluation over the NLS WebSocket channel (experimental, spec §5.2).
     *
     * Mirrors the PC client (`PC/src/analysis.rs`): the AccessKey `CreateToken` call (cached until
     * 5 minutes before expiry) is followed by a `wss://nls-gateway.<region>.aliyuncs.com/ws/v1`
     * session that sends a `SpeechAssess`/`assess` start frame, the WAV in 3200-byte binary frames,
     * a `stop` frame, and then reads text frames until a result or the 30 s read deadline.
     *
     * This is a best-effort protocol (documented per SDK only, not published as REST): every
     * failure becomes a readable [AnalysisException] so the turn gets a `pronError` instead of
     * silently producing nothing. It never throws past the analysis stage.
     */
    private suspend fun aliyunAssess(pcm: ByteArray, reference: String): PronScore =
        withContext(Dispatchers.IO) {
            if (pcm.isEmpty()) throw AnalysisException(errorNoAudio())
            val appKey = settings.aliyunAppKey.trim()
            val id = settings.aliyunAccessKeyId.trim()
            val secret = settings.aliyunAccessKeySecret.trim()
            if (appKey.isEmpty() || id.isEmpty() || secret.isEmpty()) {
                throw AnalysisException(errorAliyunConfigMissing())
            }
            val region = settings.aliyunRegion.trim().ifBlank { "cn-shanghai" }
            val token = try {
                AliyunTokenCache.get(id, secret, region)
            } catch (e: AnalysisException) {
                throw AnalysisException(errorAliyunAuth(e.message.orEmpty()))
            } catch (e: Exception) {
                throw AnalysisException(errorAliyunAuth(e.message ?: e.javaClass.simpleName))
            }
            val wav = AudioWav.wrapPcm16(pcm, SAMPLE_RATE)
            aliyunWs(region, token, appKey, wav, reference)
        }

    /** Result of one NLS text frame: either a score, a readable error, or nothing to do yet. */
    private class AliyunFrame(val score: PronScore?, val error: String?)

    /**
     * Runs one assessment on a dedicated WebSocket. Blocks the IO dispatcher until the result or the
     * 30 s read deadline (same strategy as the PC implementation).
     */
    private fun aliyunWs(
        region: String,
        token: String,
        appKey: String,
        wav: ByteArray,
        reference: String
    ): PronScore {
        val url = "wss://nls-gateway.$region.aliyuncs.com/ws/v1?token=$token"
        val wsClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            // The read deadline is enforced by the latch below (like the PC client); OkHttp's own
            // read timeout would abort long assessments mid-stream.
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
        val latch = CountDownLatch(1)
        val finished = AtomicBoolean(false)
        val result = AtomicReference<PronScore?>(null)
        val failure = AtomicReference<String?>(null)

        fun complete(score: PronScore?, error: String?) {
            if (!finished.compareAndSet(false, true)) return
            result.set(score)
            failure.set(error)
            latch.countDown()
        }

        val socket = wsClient.newWebSocket(
            Request.Builder().url(url).build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    try {
                        val messageId = "${System.currentTimeMillis()}-assess"
                        val start = buildJsonObject {
                            put("header", buildJsonObject {
                                put("appkey", appKey)
                                put("message_id", messageId)
                                put("task", "assess")
                                put("namespace", "SpeechAssess")
                            })
                            put("payload", buildJsonObject {
                                put("audio", buildJsonObject {
                                    put("format", "wav")
                                    put("sample_rate", SAMPLE_RATE)
                                })
                                put("text", reference)
                            })
                        }
                        if (!webSocket.send(start.toString())) {
                            throw IllegalStateException("send queue rejected the start frame")
                        }
                        var offset = 0
                        while (offset < wav.size) {
                            val count = minOf(3200, wav.size - offset)
                            // `ByteString.of(byte[], offset, count)` is deprecated in okio 3.x; the
                            // vararg overload is the supported way to wrap an audio chunk.
                            val chunk = wav.copyOfRange(offset, offset + count)
                            if (!webSocket.send(ByteString.of(*chunk))) {
                                throw IllegalStateException("send queue rejected an audio frame")
                            }
                            offset += count
                        }
                        val stop = buildJsonObject {
                            put("header", buildJsonObject {
                                put("appkey", appKey)
                                put("message_id", "$messageId-stop")
                                put("task", "stop")
                                put("namespace", "SpeechAssess")
                            })
                        }
                        if (!webSocket.send(stop.toString())) {
                            throw IllegalStateException("send queue rejected the stop frame")
                        }
                    } catch (e: Exception) {
                        complete(null, "start: ${e.message ?: e.javaClass.simpleName}")
                    }
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (finished.get()) return
                    val frame = parseAliyunFrame(text) ?: return
                    if (frame.score != null) complete(frame.score, null) else complete(null, frame.error)
                    runCatching { webSocket.close(1000, null) }
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) = Unit

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    complete(null, "connection closed without a result (experimental protocol)")
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    complete(null, "connection closed without a result (experimental protocol)")
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val detail = buildString {
                        append(t.message ?: t.javaClass.simpleName)
                        response?.let { append(" (HTTP ${it.code})") }
                    }
                    complete(null, "ws: $detail")
                }
            }
        )

        val completed = latch.await(30, TimeUnit.SECONDS)
        runCatching { socket.cancel() }
        if (!completed) throw AnalysisException(errorAliyunAssessment("timed out after 30 s"))
        return result.get() ?: throw AnalysisException(
            errorAliyunAssessment(failure.get() ?: "unknown error (experimental protocol)")
        )
    }

    /**
     * Parses one NLS `SpeechAssess` text frame. Mirrors the PC parser: error names surface
     * `status_text`/`payload.message`; a score may live under `payload.result` or `payload`; the
     * payload shape varies between SDK versions so the common field names are probed in order.
     */
    private fun parseAliyunFrame(text: String): AliyunFrame? {
        val root = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return null
        val header = root["header"] as? JsonObject
        val name = header?.stringOrNull("name").orEmpty().lowercase(Locale.US)
        if (name.contains("failed") || name.contains("error")) {
            val detail = header?.stringOrNull("status_text")
                ?: (root["payload"] as? JsonObject)?.stringOrNull("message")
                ?: "unknown error"
            return AliyunFrame(null, detail)
        }
        val payload = root["payload"] as? JsonObject ?: return null
        val scores = payload["result"] as? JsonObject ?: payload
        val overall = pickNumber(scores, listOf("score", "overall", "total_score", "sentence_score"))
        if (overall != null) {
            val words = mutableListOf<WordScore>()
            (scores["words"] as? JsonArray)?.forEach { element ->
                runCatching {
                    val word = element.jsonObject
                    words += WordScore(
                        word = word.stringOrNull("word") ?: word.stringOrNull("text").orEmpty(),
                        score = pickNumber(word, listOf("score", "accuracy")) ?: 0.0,
                        errorType = word.stringOrNull("error_type")
                            ?: word.stringOrNull("errorType") ?: "None"
                    )
                }
            }
            return AliyunFrame(
                PronScore(
                    provider = PronProviders.ALIYUN,
                    overall = overall,
                    accuracy = pickNumber(scores, listOf("accuracy", "accuracy_score")) ?: 0.0,
                    fluency = pickNumber(scores, listOf("fluency", "fluency_score")) ?: 0.0,
                    completeness = pickNumber(
                        scores,
                        listOf("completeness", "completeness_score")
                    ) ?: 0.0,
                    words = words
                ),
                null
            )
        }
        if (name.contains("completed")) {
            return AliyunFrame(
                null,
                "assessment completed without score fields (experimental protocol)"
            )
        }
        return null
    }

    private fun pickNumber(element: JsonObject, keys: List<String>): Double? =
        keys.firstNotNullOfOrNull { key ->
            element.doubleOrNull(key) ?: element.stringOrNull(key)?.toDoubleOrNull()
        }

    /* ---------------------------------------------------------------- helpers */

    private fun execute(request: Request, what: String): String {
        val response = try {
            client.newCall(request).execute()
        } catch (e: Exception) {
            throw AnalysisException(errorNetwork(e.message ?: e.javaClass.simpleName))
        }
        response.use {
            val body = it.body?.string().orEmpty()
            if (!it.isSuccessful) {
                throw AnalysisException(errorProvider(what, "HTTP ${it.code}: ${body.take(200)}"))
            }
            return body
        }
    }

    // The analysis layer must not depend on Android resources (it is also easy to unit-test), so the
    // few user-facing strings are passed through these small localisers; the caller substitutes
    // resource strings where it matters. Keep them short and provider-neutral.
    private fun errorNoAudio() = "audio_missing"
    private fun errorAsrEndpointMissing() = "asr_endpoint_missing"
    private fun errorAsrKeyMissing() = "asr_key_missing"
    private fun errorGrammarUnavailable() = "grammar_unavailable"
    private fun errorGrammarParseFailed(raw: String) = "grammar_parse_failed: $raw"
    private fun errorPronUnavailable() = "pron_provider_off"
    private fun errorAzureKeyMissing() = "azure_key_missing"
    private fun errorAliyunConfigMissing() = "aliyun_config_missing"
    private fun errorAliyunAuth(detail: String) = "aliyun_auth_failed: $detail"

    /**
     * Human-readable NLS assessment failure. The ` failed: ` marker matches the caller's generic
     * provider-error localisation, so the UI shows a localised prefix plus this detail instead of an
     * English log dump.
     */
    private fun errorAliyunAssessment(detail: String) = "aliyun assessment failed: $detail"
    private fun errorNetwork(detail: String) = "network: $detail"
    private fun errorProvider(what: String, detail: String) = "$what failed: $detail"
    private fun errorPronProvider(detail: String) = "pron_failed: $detail"

    private fun serverMessage(body: String, fallback: String): String {
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
        val message = root?.get("error")?.let { element ->
            runCatching {
                val obj = element.jsonObject
                obj.stringOrNull("message")
            }.getOrNull()
        } ?: root?.stringOrNull("message")
        return message?.takeIf { it.isNotBlank() } ?: fallback
    }
}

/* ------------------------------------------------------------- JSON helpers */

/** Shared lenient parser for the small helper functions below (avoids per-call format creation). */
private val analysisJson = Json { ignoreUnknownKeys = true }

private fun JsonObject.stringOrNull(key: String): String? =
    this[key]?.let { runCatching { it.jsonPrimitive.content }.getOrNull() }

private fun JsonObject.intOrNull(key: String): Int? =
    this[key]?.let { runCatching { it.jsonPrimitive.content.toIntOrNull() }.getOrNull() }

private fun JsonObject.doubleOrNull(key: String): Double? =
    this[key]?.let { runCatching { it.jsonPrimitive.content.toDoubleOrNull() }.getOrNull() }

/* --------------------------------------------------------------- audio WAV */

/** Packing 16 kHz mono PCM16 into a WAV container (spec §3/§5) and tiny duration math. */
object AudioWav {

    /** Wraps raw little-endian PCM16 mono data in a canonical 44-byte WAV header. */
    fun wrapPcm16(pcm: ByteArray, sampleRate: Int = 16_000): ByteArray {
        val channels = 1
        val bitsPerSample = 16
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = channels * bitsPerSample / 8
        val dataSize = pcm.size
        val out = ByteArray(44 + dataSize)
        writeAscii(out, 0, "RIFF")
        writeIntLe(out, 4, 36 + dataSize)
        writeAscii(out, 8, "WAVE")
        writeAscii(out, 12, "fmt ")
        writeIntLe(out, 16, 16)          // PCM chunk size
        writeShortLe(out, 20, 1)         // PCM format
        writeShortLe(out, 22, channels)
        writeIntLe(out, 24, sampleRate)
        writeIntLe(out, 28, byteRate)
        writeShortLe(out, 32, blockAlign)
        writeShortLe(out, 34, bitsPerSample)
        writeAscii(out, 36, "data")
        writeIntLe(out, 40, dataSize)
        System.arraycopy(pcm, 0, out, 44, dataSize)
        return out
    }

    /** Duration of mono PCM16 audio in milliseconds. */
    fun durationMs(byteCount: Int, sampleRate: Int = 16_000): Long =
        if (sampleRate <= 0) 0L else byteCount.toLong() * 1000L / (sampleRate.toLong() * 2L)

    private fun writeAscii(target: ByteArray, offset: Int, value: String) {
        for (i in value.indices) target[offset + i] = value[i].code.toByte()
    }

    private fun writeIntLe(target: ByteArray, offset: Int, value: Int) {
        target[offset] = (value and 0xFF).toByte()
        target[offset + 1] = ((value shr 8) and 0xFF).toByte()
        target[offset + 2] = ((value shr 16) and 0xFF).toByte()
        target[offset + 3] = ((value shr 24) and 0xFF).toByte()
    }

    private fun writeShortLe(target: ByteArray, offset: Int, value: Int) {
        target[offset] = (value and 0xFF).toByte()
        target[offset + 1] = ((value shr 8) and 0xFF).toByte()
    }
}

/* ---------------------------------------------------------------- fluency */

/** Purely local fluency metrics for one turn (spec §6); never throws. */
object Fluency {

    data class Result(
        val durationMs: Long,
        val wpm: Int,
        val unit: String,
        val pauseCount: Int,
        val pauseMs: Long,
        val fillerCount: Int
    )

    private const val FRAME_MS = 100
    private const val MIN_PAUSE_MS = 400L
    private const val ABSOLUTE_RMS_FLOOR = 260.0
    private const val RELATIVE_RMS_RATIO = 0.10

    private val ENGLISH_FILLERS = Regex("(?i)\\b(um|uh|er|ah)\\b")
    private val CJK_FILLERS = listOf("嗯", "啊", "额", "那个", "就是")
    private val WORD_TOKEN = Regex("[\\p{L}\\p{N}']+")

    /** True for languages whose fluency unit is characters (CJK / no spaces between words). */
    fun usesCharacters(langCode: String, text: String): Boolean {
        val primary = langCode.trim().lowercase(Locale.US).substringBefore('-')
        if (primary in setOf("zh", "ja", "ko")) return true
        if (primary.isNotEmpty()) return false
        // Unknown language: decide from the text (CJK codepoints dominate).
        if (text.isEmpty()) return false
        val cjk = text.count { it.code in 0x3040..0x9FFF || it.code in 0xAC00..0xD7AF }
        return cjk * 5 >= text.length
    }

    /** Computes all local metrics. [pcm] empty is legal (typed turn) and yields zeroed audio stats. */
    fun analyze(
        pcm: ByteArray,
        sampleRate: Int,
        text: String,
        langCode: String
    ): Result {
        val durationMs = AudioWav.durationMs(pcm.size, sampleRate)
        val unit = if (usesCharacters(langCode, text)) "chars" else "words"
        val count = if (unit == "chars") {
            text.count { !it.isWhitespace() && !isPunctuation(it) }
        } else {
            WORD_TOKEN.findAll(text).count()
        }
        val wpm = if (durationMs <= 0L) 0 else {
            (count * 60_000.0 / durationMs).toInt().coerceAtLeast(0)
        }
        val pauses = if (pcm.isEmpty()) 0 to 0L else detectPauses(pcm, sampleRate)
        return Result(
            durationMs = durationMs,
            wpm = wpm,
            unit = unit,
            pauseCount = pauses.first,
            pauseMs = pauses.second,
            fillerCount = countFillers(text)
        )
    }

    /** Counts `um|uh|er|ah` on word boundaries and the Chinese fillers (spec §6). */
    fun countFillers(text: String): Int {
        if (text.isBlank()) return 0
        var count = ENGLISH_FILLERS.findAll(text).count()
        for (filler in CJK_FILLERS) {
            var index = text.indexOf(filler)
            while (index >= 0) {
                count++
                index = text.indexOf(filler, index + filler.length)
            }
        }
        return count
    }

    /**
     * Splits the clip into 100 ms frames, computes RMS and counts runs below
     * `max(10% of mean RMS, absolute floor)` that last ≥ 400 ms. Leading/trailing silence is not a
     * pause; only gaps between speech are counted.
     */
    private fun detectPauses(pcm: ByteArray, sampleRate: Int): Pair<Int, Long> {
        val frameSamples = sampleRate * FRAME_MS / 1000
        val frameBytes = frameSamples * 2
        val frameCount = pcm.size / frameBytes
        if (frameCount < 2) return 0 to 0L

        val rms = DoubleArray(frameCount)
        for (frame in 0 until frameCount) {
            var sum = 0.0
            val start = frame * frameBytes
            var index = start
            while (index + 1 < start + frameBytes) {
                val sample = ((pcm[index + 1].toInt() shl 8) or (pcm[index].toInt() and 0xFF)).toShort()
                val value = sample.toDouble()
                sum += value * value
                index += 2
            }
            rms[frame] = kotlin.math.sqrt(sum / frameSamples)
        }
        val mean = rms.average()
        val threshold = maxOf(mean * RELATIVE_RMS_RATIO, ABSOLUTE_RMS_FLOOR)
        val voiced = rms.map { it >= threshold }
        val firstVoiced = voiced.indexOfFirst { it }
        val lastVoiced = voiced.indexOfLast { it }
        if (firstVoiced < 0 || lastVoiced <= firstVoiced) return 0 to 0L

        var pauses = 0
        var pauseMs = 0L
        var current = 0
        for (frame in firstVoiced..lastVoiced) {
            if (!voiced[frame]) {
                current++
            } else {
                if (current > 0) {
                    val length = current.toLong() * FRAME_MS
                    if (length >= MIN_PAUSE_MS) {
                        pauses++
                        pauseMs += length
                    }
                    current = 0
                }
            }
        }
        if (current > 0) {
            val length = current.toLong() * FRAME_MS
            if (length >= MIN_PAUSE_MS) {
                pauses++
                pauseMs += length
            }
        }
        return pauses to pauseMs
    }

    private fun isPunctuation(ch: Char): Boolean {
        val type = Character.getType(ch)
        return type == Character.CONNECTOR_PUNCTUATION.toInt() ||
            type == Character.DASH_PUNCTUATION.toInt() ||
            type == Character.START_PUNCTUATION.toInt() ||
            type == Character.END_PUNCTUATION.toInt() ||
            type == Character.INITIAL_QUOTE_PUNCTUATION.toInt() ||
            type == Character.FINAL_QUOTE_PUNCTUATION.toInt() ||
            type == Character.OTHER_PUNCTUATION.toInt()
    }
}

/* --------------------------------------------------------- Aliyun token */

/**
 * NLS `CreateToken` (RPC style, v2019-02-28, HMAC-SHA1). Tokens are cached until 5 minutes before
 * their expiry, as required by spec §5.2.
 */
private object AliyunTokenCache {

    private data class Cached(val key: String, val token: String, val expiresAtMs: Long)

    @Volatile
    private var cached: Cached? = null

    fun get(accessKeyId: String, accessKeySecret: String, region: String): String {
        val cacheKey = "$accessKeyId|$region"
        cached?.let { holder ->
            if (holder.key == cacheKey && System.currentTimeMillis() < holder.expiresAtMs) {
                return holder.token
            }
        }
        val response = createToken(accessKeyId, accessKeySecret, region)
        val root = analysisJson
            .parseToJsonElement(response).jsonObject
        val token = root["Token"]?.jsonObject ?: throw AnalysisException("missing Token")
        val id = token.stringOrNull("Id")?.takeIf { it.isNotBlank() }
            ?: throw AnalysisException("empty token")
        val expireSeconds = token["ExpireTime"]?.let {
            runCatching { it.jsonPrimitive.content.toLong() }.getOrNull()
        } ?: 0L
        // The documented field is epoch seconds; tolerate millisecond payloads defensively.
        val expireMs = when {
            expireSeconds <= 0L -> 0L
            expireSeconds > 100_000_000_000L -> expireSeconds
            else -> expireSeconds * 1000L
        }
        val expiresAtMs = if (expireMs > 0L) expireMs - 5 * 60 * 1000L else 0L
        cached = Cached(cacheKey, id, expiresAtMs)
        return id
    }

    private fun createToken(accessKeyId: String, accessKeySecret: String, region: String): String {
        val host = if (region.startsWith("cn-")) "nls-meta.$region.aliyuncs.com"
        else "nls-meta.cn-shanghai.aliyuncs.com"
        val timestamp = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date())
        val params = sortedMapOf(
            "AccessKeyId" to accessKeyId,
            "Action" to "CreateToken",
            "Format" to "JSON",
            "RegionId" to region,
            "SignatureMethod" to "HMAC-SHA1",
            "SignatureNonce" to UUID.randomUUID().toString(),
            "SignatureVersion" to "1.0",
            "Timestamp" to timestamp,
            "Version" to "2019-02-28"
        )
        val canonical = params.entries.joinToString("&") { (key, value) ->
            percentEncode(key) + "=" + percentEncode(value)
        }
        val stringToSign = "GET&" + percentEncode("/") + "&" + percentEncode(canonical)
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec((accessKeySecret + "&").toByteArray(Charsets.UTF_8), "HmacSHA1"))
        val signature = Base64.getEncoder()
            .encodeToString(mac.doFinal(stringToSign.toByteArray(Charsets.UTF_8)))
        val query = canonical + "&Signature=" + percentEncode(signature)
        val url = "https://$host/?$query"
        val client = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
        try {
            client.newCall(Request.Builder().url(url).get().build()).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw AnalysisException("HTTP ${response.code}: ${body.take(200)}")
                }
                return body
            }
        } catch (e: AnalysisException) {
            throw e
        } catch (e: Exception) {
            throw AnalysisException(e.message ?: e.javaClass.simpleName)
        }
    }

    /** RFC 3986 percent-encoding as required by the Aliyun RPC signature. */
    private fun percentEncode(value: String): String = URLEncoder
        .encode(value, "UTF-8")
        .replace("+", "%20")
        .replace("*", "%2A")
        .replace("%7E", "~")
}

/* ------------------------------------------------------------ grammar prompt */

private val ISSUE_TYPES = setOf(
    "tense", "article", "preposition", "word_choice", "agreement", "spelling", "other"
)

private const val GRAMMAR_SYSTEM_PROMPT =
    "You are a precise grammar checker for spoken language transcripts. " +
        "Reply with ONLY one JSON object, no markdown fences and no commentary. " +
        "Schema: {\"issues\":[{\"turn\":1,\"original\":\"...\",\"corrected\":\"...\"," +
        "\"type\":\"tense|article|preposition|word_choice|agreement|spelling|other\"," +
        "\"explanation\":\"short reason in the user's language\",\"severity\":1}]}. " +
        "severity: 1 = minor suggestion, 2 = clear mistake, 3 = meaning affected. " +
        "Use the exact [turn] numbers from the input, quote original/corrected text verbatim, " +
        "and omit sentences that have no issue. If nothing is wrong, return {\"issues\":[]}."

/** First `{...}` block from a possibly fenced/noisy LLM reply, or null. */
private fun extractJsonObject(raw: String): String? {
    val trimmed = raw.trim()
        .removePrefix("```json")
        .removePrefix("```JSON")
        .removePrefix("```")
        .trim()
        .trimEnd('`')
        .trim()
    if (trimmed.isEmpty()) return null
    runCatching { analysisJson.parseToJsonElement(trimmed).jsonObject }
        .onSuccess { return trimmed }
    val start = trimmed.indexOf('{')
    if (start < 0) return null
    var end = trimmed.lastIndexOf('}')
    while (end > start) {
        val candidate = trimmed.substring(start, end + 1)
        if (runCatching {
                analysisJson.parseToJsonElement(candidate).jsonObject
            }.isSuccess
        ) {
            return candidate
        }
        end = trimmed.lastIndexOf('}', end - 1)
    }
    return null
}
