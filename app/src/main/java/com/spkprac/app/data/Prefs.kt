package com.spkprac.app.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.util.Locale

private val Context.dataStore by preferencesDataStore(name = "settings")

/** Encodes the cloned-voice cache into a single DataStore string (spec §4). */
private val voiceJson = Json { ignoreUnknownKeys = true }

enum class VadMode { AUTO, PTT }
enum class ProtocolFlavor { QWEN, OPENAI }
enum class CorrectionPolicy { NEVER, SOMETIMES, ALWAYS }
enum class ThemeMode { SYSTEM, LIGHT, DARK }

/**
 * Which audio output the assistant's voice should go to.
 *
 * [AUTO] deliberately does NOT pin a device: it lets the platform pick the correct communication
 * device, which is what makes wired / Bluetooth headsets work (the old build always forced the
 * loudspeaker through setCommunicationDevice, so headphones were ignored).
 */
enum class AudioRoute { AUTO, SPEAKER, EARPIECE, WIRED_HEADSET, BLUETOOTH, USB }
enum class CaptionSize { SMALL, MEDIUM, LARGE }

/**
 * Allowed values of [AppSettings.pronProvider] (v1.4.0 spec §2/§5).
 *
 * Deliberately plain `String` values instead of an enum: the field is persisted as a string and the
 * spec fixes the exact wire values ("off"/"azure"/"aliyun"); [AppSettings.pronProvider] stays a
 * String so unknown values written by a future version degrade instead of crashing.
 */
object PronProviders {
    const val OFF = "off"
    const val AZURE = "azure"
    const val ALIYUN = "aliyun"

    val values = listOf(OFF, AZURE, ALIYUN)

    /** Normalises anything unknown to [OFF] so the orchestration never sees a phantom provider. */
    fun normalize(raw: String?): String {
        val value = raw?.trim()?.lowercase(Locale.US).orEmpty()
        return if (value in values) value else OFF
    }
}

data class AppSettings(
    val apiKey: String = "",
    val rtEndpoint: String = DEFAULT_RT_ENDPOINT,
    val rtModel: String = DEFAULT_RT_MODEL,
    val flavor: ProtocolFlavor = ProtocolFlavor.QWEN,
    val textEndpoint: String = DEFAULT_TEXT_ENDPOINT,
    val textModel: String = DEFAULT_TEXT_MODEL,
    val voice: String = "Tina",
    /** Voice-enrollment HTTP endpoint (spec §2.1); configurable for other workspaces/regions. */
    val cloneEndpoint: String = DEFAULT_CLONE_ENDPOINT,
    /** Locally cached cloned voices: list_voice never returns target_model (spec §4). */
    val clonedVoices: List<ClonedVoice> = emptyList(),
    val vadMode: VadMode = VadMode.AUTO,
    val vadThreshold: Float = 0.5f,
    val silenceMs: Int = 600,
    val subtitleAi: Boolean = true,
    val subtitleUser: Boolean = true,
    val translateEnabled: Boolean = false,
    val translateLang: String = "zh",
    val asrLang: String = "",
    val audioRoute: AudioRoute = AudioRoute.AUTO,
    val keepScreenOn: Boolean = true,
    val chatPrompt: String = DEFAULT_CHAT_PROMPT,
    /** Language the assistant answers in during chat mode; "auto" mirrors the user. */
    val chatSpeakLang: String = "auto",
    val pracLang: String = "en",
    val pracLevel: String = "B1-B2",
    val pracTopic: String = "",
    val pracCorrection: CorrectionPolicy = CorrectionPolicy.SOMETIMES,
    val pracReport: Boolean = true,
    // ---- appearance / feel ----
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val captionSize: CaptionSize = CaptionSize.MEDIUM,
    val animations: Boolean = true,
    val haptics: Boolean = true,
    val showWaveform: Boolean = true,
    // ---- audio / connection ----
    val micGain: Float = 1.0f,
    val autoReconnect: Boolean = true,
    val bargeIn: Boolean = true,
    // ---- updates ----
    val autoCheckUpdate: Boolean = true,
    val updateProxy: Boolean = true,
    val lastUpdateCheckAt: Long = 0L,
    // ---- v1.4.0 voice analysis (spec §2; field names are the contract shared with PC) ----
    val asrEnabled: Boolean = false,
    /** `https://host/v1/audio/transcriptions` or just the base URL (suffix is appended). */
    val asrEndpoint: String = "",
    val asrModel: String = "whisper-1",
    /** Empty → fall back to [apiKey]. */
    val asrKey: String = "",
    val grammarEnabled: Boolean = false,
    /** off / azure / aliyun (spec §2/§5). */
    val pronProvider: String = "off",
    val azureKey: String = "",
    val azureRegion: String = "eastasia",
    val aliyunAppKey: String = "",
    val aliyunAccessKeyId: String = "",
    val aliyunAccessKeySecret: String = "",
    val aliyunRegion: String = "cn-shanghai"
) {
    companion object {
        const val DEFAULT_RT_ENDPOINT =
            "wss://cn-beijing.maas.qianwenaiapi.com/api-ws/v1/realtime"
        const val DEFAULT_RT_MODEL = "qwen3.8-omni-flash-realtime"
        const val DEFAULT_TEXT_ENDPOINT =
            "https://maas.qianwenaiapi.com/compatible-mode/v1/chat/completions"
        const val DEFAULT_TEXT_MODEL = "qwen3.8-flash"
        /** Voice-enrollment endpoint; identical on Android and PC (spec §2.1). */
        const val DEFAULT_CLONE_ENDPOINT =
            "https://cn-beijing.maas.qianwenaiapi.com/api/v1/services/audio/tts/customization"
        const val DEFAULT_CHAT_PROMPT =
            "You are a friendly, knowledgeable voice assistant. Keep answers concise and natural " +
                "for speech (usually 1-3 short paragraphs unless asked for more). Avoid markdown " +
                "formatting since everything you say is spoken aloud."

        /**
         * Single source of truth for the preset dropdown (spec §5.1): the official Qwen3.8-Omni
         * voice list, in the exact order given by the contract. `Tina` is the default.
         * Free text is still allowed and never validated against this list.
         */
        val VOICE_PRESETS = listOf(
            "Tina", "Cindy", "Liora Mira", "Raymond", "Zane", "Katerina", "Ryan", "Mia", "Cici",
            "Theo Calm", "Serena", "Maia", "Evan", "Qiao", "Momo", "Wil", "Angel", "Li Cassian",
            "Joyner", "Gold", "Jennifer", "Aiden", "Mione", "Sunny", "Dylan", "Eric", "Peter",
            "Joseph Chen", "Marcus", "Li", "Rocky", "Kiki", "Sohee"
        )
    }
}

/**
 * True when at least one v1.4.0 analysis stage is configured. When false the engine must not make
 * any extra network request and must not even record a report (spec §0/§9).
 */
val AppSettings.analysisEnabled: Boolean
    get() = asrEnabled || grammarEnabled || PronProviders.normalize(pronProvider) != PronProviders.OFF

class SettingsRepository(private val context: Context) {

    private object K {
        val apiKey = stringPreferencesKey("api_key")
        val rtEndpoint = stringPreferencesKey("rt_endpoint")
        val rtModel = stringPreferencesKey("rt_model")
        val flavor = stringPreferencesKey("flavor")
        val textEndpoint = stringPreferencesKey("text_endpoint")
        val textModel = stringPreferencesKey("text_model")
        val voice = stringPreferencesKey("voice")
        val cloneEndpoint = stringPreferencesKey("clone_endpoint")
        val clonedVoices = stringPreferencesKey("cloned_voices")
        val vadMode = stringPreferencesKey("vad_mode")
        val vadThreshold = floatPreferencesKey("vad_threshold")
        val silenceMs = intPreferencesKey("silence_ms")
        val subtitleAi = booleanPreferencesKey("subtitle_ai")
        val subtitleUser = booleanPreferencesKey("subtitle_user")
        val translateEnabled = booleanPreferencesKey("translate_enabled")
        val translateLang = stringPreferencesKey("translate_lang")
        val asrLang = stringPreferencesKey("asr_lang")
        val audioRoute = stringPreferencesKey("audio_route")
        val keepScreenOn = booleanPreferencesKey("keep_screen_on")
        val chatPrompt = stringPreferencesKey("chat_prompt")
        val chatSpeakLang = stringPreferencesKey("chat_speak_lang")
        val pracLang = stringPreferencesKey("prac_lang")
        val pracLevel = stringPreferencesKey("prac_level")
        val pracTopic = stringPreferencesKey("prac_topic")
        val pracCorrection = stringPreferencesKey("prac_correction")
        val pracReport = booleanPreferencesKey("prac_report")
        val themeMode = stringPreferencesKey("theme_mode")
        val captionSize = stringPreferencesKey("caption_size")
        val animations = booleanPreferencesKey("animations")
        val haptics = booleanPreferencesKey("haptics")
        val showWaveform = booleanPreferencesKey("show_waveform")
        val micGain = floatPreferencesKey("mic_gain")
        val autoReconnect = booleanPreferencesKey("auto_reconnect")
        val bargeIn = booleanPreferencesKey("barge_in")
        val autoCheckUpdate = booleanPreferencesKey("auto_check_update")
        val updateProxy = booleanPreferencesKey("update_proxy")
        val lastUpdateCheckAt = longPreferencesKey("last_update_check_at")
        // v1.4.0 voice analysis (spec §2)
        val asrEnabled = booleanPreferencesKey("asr_enabled")
        val asrEndpoint = stringPreferencesKey("asr_endpoint")
        val asrModel = stringPreferencesKey("asr_model")
        val asrKey = stringPreferencesKey("asr_key")
        val grammarEnabled = booleanPreferencesKey("grammar_enabled")
        val pronProvider = stringPreferencesKey("pron_provider")
        val azureKey = stringPreferencesKey("azure_key")
        val azureRegion = stringPreferencesKey("azure_region")
        val aliyunAppKey = stringPreferencesKey("aliyun_app_key")
        val aliyunAccessKeyId = stringPreferencesKey("aliyun_access_key_id")
        val aliyunAccessKeySecret = stringPreferencesKey("aliyun_access_key_secret")
        val aliyunRegion = stringPreferencesKey("aliyun_region")
    }

    val settings: Flow<AppSettings> = context.dataStore.data.map { p ->
        AppSettings(
            apiKey = p[K.apiKey] ?: "",
            rtEndpoint = p[K.rtEndpoint] ?: AppSettings.DEFAULT_RT_ENDPOINT,
            rtModel = p[K.rtModel] ?: AppSettings.DEFAULT_RT_MODEL,
            flavor = enumOr(p[K.flavor], ProtocolFlavor.QWEN),
            textEndpoint = p[K.textEndpoint] ?: AppSettings.DEFAULT_TEXT_ENDPOINT,
            textModel = p[K.textModel] ?: AppSettings.DEFAULT_TEXT_MODEL,
            voice = p[K.voice] ?: "Tina",
            cloneEndpoint = p[K.cloneEndpoint] ?: AppSettings.DEFAULT_CLONE_ENDPOINT,
            clonedVoices = decodeVoices(p[K.clonedVoices]),
            vadMode = enumOr(p[K.vadMode], VadMode.AUTO),
            vadThreshold = p[K.vadThreshold] ?: 0.5f,
            silenceMs = p[K.silenceMs] ?: 600,
            subtitleAi = p[K.subtitleAi] ?: true,
            subtitleUser = p[K.subtitleUser] ?: true,
            translateEnabled = p[K.translateEnabled] ?: false,
            translateLang = p[K.translateLang] ?: "zh",
            asrLang = p[K.asrLang] ?: "",
            audioRoute = enumOr(p[K.audioRoute], AudioRoute.AUTO),
            keepScreenOn = p[K.keepScreenOn] ?: true,
            chatPrompt = p[K.chatPrompt] ?: AppSettings.DEFAULT_CHAT_PROMPT,
            chatSpeakLang = p[K.chatSpeakLang] ?: "auto",
            pracLang = p[K.pracLang] ?: "en",
            pracLevel = p[K.pracLevel] ?: "B1-B2",
            pracTopic = p[K.pracTopic] ?: "",
            pracCorrection = enumOr(p[K.pracCorrection], CorrectionPolicy.SOMETIMES),
            pracReport = p[K.pracReport] ?: true,
            themeMode = enumOr(p[K.themeMode], ThemeMode.SYSTEM),
            captionSize = enumOr(p[K.captionSize], CaptionSize.MEDIUM),
            animations = p[K.animations] ?: true,
            haptics = p[K.haptics] ?: true,
            showWaveform = p[K.showWaveform] ?: true,
            micGain = p[K.micGain] ?: 1.0f,
            autoReconnect = p[K.autoReconnect] ?: true,
            bargeIn = p[K.bargeIn] ?: true,
            autoCheckUpdate = p[K.autoCheckUpdate] ?: true,
            updateProxy = p[K.updateProxy] ?: true,
            lastUpdateCheckAt = p[K.lastUpdateCheckAt] ?: 0L,
            asrEnabled = p[K.asrEnabled] ?: false,
            asrEndpoint = p[K.asrEndpoint] ?: "",
            asrModel = p[K.asrModel] ?: "whisper-1",
            asrKey = p[K.asrKey] ?: "",
            grammarEnabled = p[K.grammarEnabled] ?: false,
            pronProvider = p[K.pronProvider] ?: "off",
            azureKey = p[K.azureKey] ?: "",
            azureRegion = p[K.azureRegion] ?: "eastasia",
            aliyunAppKey = p[K.aliyunAppKey] ?: "",
            aliyunAccessKeyId = p[K.aliyunAccessKeyId] ?: "",
            aliyunAccessKeySecret = p[K.aliyunAccessKeySecret] ?: "",
            aliyunRegion = p[K.aliyunRegion] ?: "cn-shanghai"
        )
    }

    private inline fun <reified T : Enum<T>> enumOr(raw: String?, fallback: T): T =
        if (raw == null) fallback
        else runCatching { enumValueOf<T>(raw) }.getOrDefault(fallback)

    /** Corrupt or future-version cache content must never crash the app; treat it as empty. */
    private fun decodeVoices(raw: String?): List<ClonedVoice> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            voiceJson.decodeFromString(ListSerializer(ClonedVoice.serializer()), raw)
        }.getOrDefault(emptyList())
    }

    private fun encodeVoices(voices: List<ClonedVoice>): String =
        runCatching {
            voiceJson.encodeToString(ListSerializer(ClonedVoice.serializer()), voices)
        }.getOrDefault("[]")

    suspend fun setApiKey(v: String) = set(K.apiKey, v)
    suspend fun setRtEndpoint(v: String) = set(K.rtEndpoint, v)
    suspend fun setRtModel(v: String) = set(K.rtModel, v)
    suspend fun setFlavor(v: ProtocolFlavor) = set(K.flavor, v.name)
    suspend fun setTextEndpoint(v: String) = set(K.textEndpoint, v)
    suspend fun setTextModel(v: String) = set(K.textModel, v)
    suspend fun setVoice(v: String) = set(K.voice, v)
    suspend fun setCloneEndpoint(v: String) = set(K.cloneEndpoint, v)
    suspend fun setClonedVoices(v: List<ClonedVoice>) = set(K.clonedVoices, encodeVoices(v))
    suspend fun setVadMode(v: VadMode) = set(K.vadMode, v.name)
    suspend fun setVadThreshold(v: Float) = set(K.vadThreshold, v)
    suspend fun setSilenceMs(v: Int) = set(K.silenceMs, v)
    suspend fun setSubtitleAi(v: Boolean) = set(K.subtitleAi, v)
    suspend fun setSubtitleUser(v: Boolean) = set(K.subtitleUser, v)
    suspend fun setTranslateEnabled(v: Boolean) = set(K.translateEnabled, v)
    suspend fun setTranslateLang(v: String) = set(K.translateLang, v)
    suspend fun setAsrLang(v: String) = set(K.asrLang, v)
    suspend fun setAudioRoute(v: AudioRoute) = set(K.audioRoute, v.name)
    suspend fun setKeepScreenOn(v: Boolean) = set(K.keepScreenOn, v)
    suspend fun setChatPrompt(v: String) = set(K.chatPrompt, v)
    suspend fun setChatSpeakLang(v: String) = set(K.chatSpeakLang, v)
    suspend fun setPracLang(v: String) = set(K.pracLang, v)
    suspend fun setPracLevel(v: String) = set(K.pracLevel, v)
    suspend fun setPracTopic(v: String) = set(K.pracTopic, v)
    suspend fun setPracCorrection(v: CorrectionPolicy) = set(K.pracCorrection, v.name)
    suspend fun setPracReport(v: Boolean) = set(K.pracReport, v)
    suspend fun setThemeMode(v: ThemeMode) = set(K.themeMode, v.name)
    suspend fun setCaptionSize(v: CaptionSize) = set(K.captionSize, v.name)
    suspend fun setAnimations(v: Boolean) = set(K.animations, v)
    suspend fun setHaptics(v: Boolean) = set(K.haptics, v)
    suspend fun setShowWaveform(v: Boolean) = set(K.showWaveform, v)
    suspend fun setMicGain(v: Float) = set(K.micGain, v)
    suspend fun setAutoReconnect(v: Boolean) = set(K.autoReconnect, v)
    suspend fun setBargeIn(v: Boolean) = set(K.bargeIn, v)
    suspend fun setAutoCheckUpdate(v: Boolean) = set(K.autoCheckUpdate, v)
    suspend fun setUpdateProxy(v: Boolean) = set(K.updateProxy, v)
    suspend fun setLastUpdateCheckAt(v: Long) = set(K.lastUpdateCheckAt, v)
    // ---- v1.4.0 voice analysis (spec §2) ----
    suspend fun setAsrEnabled(v: Boolean) = set(K.asrEnabled, v)
    suspend fun setAsrEndpoint(v: String) = set(K.asrEndpoint, v)
    suspend fun setAsrModel(v: String) = set(K.asrModel, v)
    suspend fun setAsrKey(v: String) = set(K.asrKey, v)
    suspend fun setGrammarEnabled(v: Boolean) = set(K.grammarEnabled, v)
    suspend fun setPronProvider(v: String) = set(K.pronProvider, v)
    suspend fun setAzureKey(v: String) = set(K.azureKey, v)
    suspend fun setAzureRegion(v: String) = set(K.azureRegion, v)
    suspend fun setAliyunAppKey(v: String) = set(K.aliyunAppKey, v)
    suspend fun setAliyunAccessKeyId(v: String) = set(K.aliyunAccessKeyId, v)
    suspend fun setAliyunAccessKeySecret(v: String) = set(K.aliyunAccessKeySecret, v)
    suspend fun setAliyunRegion(v: String) = set(K.aliyunRegion, v)

    /** Wipe every stored preference (settings only; session history lives elsewhere). */
    suspend fun clearAll() {
        context.dataStore.edit { it.clear() }
    }

    private suspend fun <T> set(key: androidx.datastore.preferences.core.Preferences.Key<T>, value: T) {
        context.dataStore.edit { it[key] = value }
    }
}
