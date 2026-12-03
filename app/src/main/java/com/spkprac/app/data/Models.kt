package com.spkprac.app.data

import kotlinx.serialization.Serializable

enum class Mode { CHAT, PRACTICE }

enum class Role { USER, ASSISTANT, SYSTEM }

@Serializable
data class ChatMessage(
    val id: String,
    val role: Role,
    val text: String,
    val ts: Long,
    val translation: String? = null,
    val kind: String = "normal" // normal | system
)

@Serializable
data class SessionMeta(
    val id: String,
    val mode: Mode,
    val title: String,
    val language: String = "",
    val createdAt: Long,
    val durationMs: Long = 0,
    val messageCount: Int = 0
)

@Serializable
data class PracticeReport(
    val content: String,
    val generatedAt: Long
)

@Serializable
data class StoredSession(
    val meta: SessionMeta,
    val messages: List<ChatMessage> = emptyList(),
    val report: PracticeReport? = null,
    /**
     * v1.4.0 voice-analysis result (spec §7). Older session files do not have this key: it decodes
     * as null, which is exactly the "not analysed / old version" state.
     */
    val analysis: AnalysisReport? = null
)

// ---------------------------------------------------------------------------------------------
// v1.4.0 voice analysis (spec §7). Field names/types are the cross-platform contract: keep them
// in sync with PC.
// ---------------------------------------------------------------------------------------------

@Serializable
data class AnalysisIssue(
    /** 1-based index of the user turn the issue belongs to. */
    val turn: Int,
    val original: String,
    val corrected: String,
    /** tense | article | preposition | word_choice | agreement | spelling | other */
    val type: String,
    val explanation: String,
    /** 1 = minor suggestion, 2 = clear mistake, 3 = blocks understanding. */
    val severity: Int
)

@Serializable
data class WordScore(
    val word: String,
    val score: Double,
    /** None | Mispronunciation | Omission | Insertion (provider-specific string kept verbatim). */
    val errorType: String
)

@Serializable
data class PronScore(
    /** "azure" | "aliyun" */
    val provider: String,
    val overall: Double,
    val accuracy: Double,
    val fluency: Double,
    val completeness: Double,
    val words: List<WordScore> = emptyList()
)

@Serializable
data class TurnAnalysis(
    /** 1-based user-turn index, same numbering as the grammar prompt (`[1] ...`). */
    val turn: Int,
    /** Final text used for this turn (asrText when available, else the realtime transcript). */
    val text: String,
    val asrText: String? = null,
    val grammar: List<AnalysisIssue> = emptyList(),
    val pron: PronScore? = null,
    val durationMs: Long,
    val wpm: Int,
    /** "words" for alphabetic languages, "chars" for CJK. */
    val unit: String,
    val pauseCount: Int,
    val pauseMs: Long,
    val fillerCount: Int,
    val asrError: String? = null,
    val pronError: String? = null,
    /**
     * Spec §4 asks the grammar stage to mark a failed chunk; the §7 model has no field for it, so
     * this additive nullable field (default null) carries it. Old/new JSON stays compatible.
     */
    val grammarError: String? = null
)

@Serializable
data class AnalysisReport(
    /** "done" | "partial" | "off" */
    val status: String,
    val createdAt: Long,
    val turns: List<TurnAnalysis> = emptyList(),
    /** Optional one-line summary (local or LLM generated). */
    val summary: String? = null
)

/**
 * A voice cloned through the voice-enrollment API and cached locally (spec §4).
 *
 * [voiceId] is the server primary key; [name] is the user's local display name and never leaves
 * the device. [targetModel] is empty when the server has not told us which model the voice binds
 * to (`list_voice` does not return it — see spec §4).
 */
@Serializable
data class ClonedVoice(
    val voiceId: String,
    val name: String,
    val targetModel: String = "",
    /** DEPLOYING / OK / UNDEPLOYED, see spec §2.4. */
    val status: String = "DEPLOYING",
    val createdAt: Long = 0L,
    /** Epoch ms of the last successful local↔server sync. */
    val updatedAt: Long = 0L,
    /** Original file name; display only. */
    val audioName: String? = null
) {
    companion object {
        const val DEPLOYING = "DEPLOYING"
        const val OK = "OK"
        const val UNDEPLOYED = "UNDEPLOYED"
    }
}

/** Aggregate numbers shown on the home screen. */
data class HistoryStats(
    val sessions: Int = 0,
    val totalMs: Long = 0L,
    val streakDays: Int = 0,
    val practiceSessions: Int = 0
)

object Languages {
    val list = listOf(
        "zh" to "中文（简体）",
        "en" to "English",
        "ja" to "日本語",
        "ko" to "한국어",
        "fr" to "Français",
        "de" to "Deutsch",
        "es" to "Español",
        "ru" to "Русский",
        "pt" to "Português",
        "it" to "Italiano",
        "th" to "ไทย",
        "vi" to "Tiếng Việt",
        "id" to "Bahasa Indonesia",
        "ar" to "العربية",
        "hi" to "हिन्दी"
    )

    fun name(code: String): String = list.firstOrNull { it.first == code }?.second ?: code

    /** Options for "reply in which language" — auto detection plus every supported language. */
    val speakOptions: List<Pair<String, String>> get() = list

    /** ASR language codes supported by the realtime input_audio_transcription.language field. */
    val asrCodes = listOf(
        "zh", "en", "ja", "ko", "vi", "th", "id", "ms", "tl", "hi", "ar",
        "fr", "de", "es", "pt", "ru", "it", "nl", "sv", "da", "fi", "no",
        "el", "pl", "cs", "hu", "ro", "bg", "hr", "sk"
    )
}
