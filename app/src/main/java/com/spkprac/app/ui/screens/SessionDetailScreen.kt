package com.spkprac.app.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.HourglassEmpty
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.SaveAlt
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import com.spkprac.app.R
import com.spkprac.app.data.AnalysisIssue
import com.spkprac.app.data.AnalysisReport
import com.spkprac.app.data.ChatMessage
import com.spkprac.app.data.Languages
import com.spkprac.app.data.Mode
import com.spkprac.app.data.PronScore
import com.spkprac.app.data.Role
import com.spkprac.app.data.SessionRepo
import com.spkprac.app.data.SettingsRepository
import com.spkprac.app.data.StoredSession
import com.spkprac.app.data.TurnAnalysis
import com.spkprac.app.data.WordScore
import com.spkprac.app.data.analysisEnabled
import com.spkprac.app.ui.components.AuroraBackground
import com.spkprac.app.ui.components.EmptyState
import com.spkprac.app.ui.components.MarkdownText
import com.spkprac.app.ui.components.PillLabel
import com.spkprac.app.ui.components.SelectableText
import com.spkprac.app.ui.components.SelectionActions
import com.spkprac.app.ui.components.SelectionDialogHost
import com.spkprac.app.ui.components.rememberSelectionActions
import com.spkprac.app.ui.theme.Brand
import com.spkprac.app.ui.theme.captionTextStyle
import com.spkprac.app.ui.theme.isDarkScheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SessionDetailScreen(
    id: String,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val repo = remember { SessionRepo(context) }
    val selectionActions = rememberSelectionActions()

    var session by remember { mutableStateOf<StoredSession?>(null) }
    var loading by remember { mutableStateOf(true) }
    var confirmDelete by remember { mutableStateOf(false) }
    // Only tells us whether "analysing…" is a plausible explanation for a missing report; the
    // persisted AnalysisReport itself is the source of truth once it exists.
    var analysisEnabled by remember { mutableStateOf(false) }

    LaunchedEffect(id) {
        session = runCatching { repo.load(id) }.getOrNull()
        loading = false
    }

    LaunchedEffect(Unit) {
        analysisEnabled = runCatching {
            SettingsRepository(context).settings.first().analysisEnabled
        }.getOrDefault(false)
    }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/markdown")
    ) { uri ->
        val s = session ?: return@rememberLauncherForActivityResult
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            runCatching {
                context.contentResolver.openOutputStream(uri)?.use {
                    it.write(SessionRepo.exportMarkdown(s).toByteArray(Charsets.UTF_8))
                }
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        session?.meta?.title ?: stringResource(R.string.recent_sessions),
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        modifier = Modifier.semantics { heading() }
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
                    }
                },
                actions = {
                    val s = session
                    if (s != null) {
                        IconButton(onClick = {
                            val send = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_TEXT, SessionRepo.exportText(s))
                            }
                            context.startActivity(Intent.createChooser(send, null))
                        }) {
                            Icon(Icons.Default.Share, contentDescription = stringResource(R.string.share))
                        }
                        IconButton(onClick = { exportLauncher.launch("${s.meta.id}.md") }) {
                            Icon(Icons.Default.SaveAlt, contentDescription = stringResource(R.string.detail_export))
                        }
                        IconButton(onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText(s.meta.title, SessionRepo.exportText(s)))
                            Toast.makeText(context, R.string.detail_copied, Toast.LENGTH_SHORT).show()
                        }) {
                            Icon(Icons.Default.ContentCopy, contentDescription = stringResource(R.string.detail_copy))
                        }
                        IconButton(onClick = { confirmDelete = true }) {
                            Icon(Icons.Default.Delete, contentDescription = stringResource(R.string.delete))
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent)
            )
        },
        containerColor = Color.Transparent
    ) { padding ->
        AuroraBackground(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize().padding(padding)) {
                when {
                    loading -> CircularProgressIndicator(Modifier.align(Alignment.Center))

                    session == null -> EmptyState(
                        icon = Icons.Default.HourglassEmpty,
                        title = stringResource(R.string.detail_missing),
                        subtitle = null,
                        modifier = Modifier.align(Alignment.Center)
                    )

                    else -> DetailContent(session!!, selectionActions, analysisEnabled)
                }
            }
        }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(R.string.delete_session_title)) },
            text = { Text(stringResource(R.string.delete_session_confirm)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    scope.launch {
                        repo.delete(id)
                        onBack()
                    }
                }) { Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) { Text(stringResource(R.string.cancel)) }
            }
        )
    }

    SelectionDialogHost(selectionActions)
}

@Composable
private fun DetailContent(
    s: StoredSession,
    selectionActions: SelectionActions,
    analysisEnabled: Boolean
) {
    val practice = s.meta.mode == Mode.PRACTICE
    val accent = if (practice) Brand.warm(isDarkScheme()).first() else Brand.accent(isDarkScheme()).first()

    LazyColumn(
        Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 28.dp)
    ) {
        item("meta") {
            Row(
                Modifier.fillMaxWidth().padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    shape = RoundedCornerShape(50),
                    color = accent.copy(alpha = 0.16f)
                ) {
                    Row(
                        Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            if (practice) Icons.Default.RecordVoiceOver else Icons.AutoMirrored.Filled.Chat,
                            contentDescription = null,
                            tint = accent,
                            modifier = Modifier.size(13.dp)
                        )
                        Spacer(Modifier.width(5.dp))
                        Text(
                            if (practice) stringResource(R.string.mode_practice)
                            else stringResource(R.string.mode_chat),
                            style = MaterialTheme.typography.labelSmall,
                            color = accent,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
                PillLabel(
                    text = SessionRepo.formatDuration(s.meta.durationMs),
                    container = MaterialTheme.colorScheme.surface.copy(alpha = 0.8f),
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                )
                PillLabel(
                    text = stringResource(R.string.msg_count, s.meta.messageCount),
                    container = MaterialTheme.colorScheme.surface.copy(alpha = 0.8f),
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        item("date") {
            Text(
                buildString {
                    if (s.meta.language.isNotBlank()) {
                        append(stringResource(R.string.detail_language_fmt, Languages.name(s.meta.language)))
                        append("  ·  ")
                    }
                    append(SessionRepo.formatDate(s.meta.createdAt))
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        s.report?.let { rep ->
            item("report") {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f)
                    ),
                    shape = RoundedCornerShape(22.dp),
                    elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
                ) {
                    Column(Modifier.padding(18.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                stringResource(R.string.practice_report),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier
                                    .weight(1f)
                                    .semantics { heading() }
                            )
                            Icon(
                                Icons.Default.RecordVoiceOver,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        Spacer(Modifier.height(10.dp))
                        MarkdownText(rep.content)
                    }
                }
            }
        }

        when {
            s.analysis != null -> item("analysis") { AnalysisCard(s.analysis) }
            // Nothing stored: either the analysis is still running in the background or it failed
            // (spec §8.3). Only promise "analysing" when the user actually enabled a stage.
            analysisEnabled -> item("analysis") { AnalysisPendingCard() }
            // Spec §8.2 also asks for an explicit "not enabled" state instead of silently hiding
            // the block — otherwise a user cannot tell analysis exists at all.
            else -> item("analysis") { AnalysisOffCard() }
        }

        item("divider") {
            Text(
                stringResource(R.string.recent_sessions),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .padding(top = 6.dp, bottom = 2.dp)
                    .semantics { heading() }
            )
        }

        items(s.messages, key = { it.id }) { m ->
            DetailBubble(m, selectionActions)
        }
    }
}

/* ------------------------------------------------------------ analysis card */

/**
 * The v1.4.0「语音分析」block (spec §8.2): overall status, a one-line summary, then one row per user
 * turn showing grammar corrections and the pronunciation score with per-word colouring.
 *
 * The whole card is rendered from the persisted [AnalysisReport]; nothing here starts work.
 */
@Composable
private fun AnalysisCard(report: AnalysisReport) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f)
        ),
        shape = RoundedCornerShape(22.dp),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(Modifier.padding(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.ana_card_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .weight(1f)
                        .semantics { heading() }
                )
                Icon(
                    Icons.Default.RecordVoiceOver,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp)
                )
            }
            Spacer(Modifier.height(8.dp))
            AnalysisStatusPill(report.status)

            report.summary?.takeIf { it.isNotBlank() }?.let { summary ->
                Spacer(Modifier.height(10.dp))
                Text(summary, style = MaterialTheme.typography.bodyMedium)
            }

            AnalysisSummaryRow(report.turns)

            if (report.turns.isEmpty()) {
                Spacer(Modifier.height(10.dp))
                Text(
                    stringResource(R.string.ana_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                report.turns.forEach { turn ->
                    Spacer(Modifier.height(14.dp))
                    TurnAnalysisBlock(turn)
                }
            }
        }
    }
}

/**
 * Shown when the user has analysis configured but this session has no stored report: either the job
 * is still running in the background or it failed. Deliberately worded so it never claims a live job
 * (spec §8.3) — it is also what an older, pre-v1.4.0 session shows.
 */
@Composable
private fun AnalysisPendingCard() {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f)
        ),
        shape = RoundedCornerShape(22.dp),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(Modifier.padding(18.dp)) {
            Text(
                stringResource(R.string.ana_card_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.semantics { heading() }
            )
            Spacer(Modifier.height(8.dp))
            Text(
                stringResource(R.string.ana_status_pending),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(Modifier.height(4.dp))
            Text(
                stringResource(R.string.ana_status_pending_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/**「已完成 / 部分完成」badge, colour-coded. */
@Composable
private fun AnalysisStatusPill(status: String) {
    val done = status == "done"
    val label = stringResource(
        if (done) R.string.ana_status_done else R.string.ana_status_partial
    )
    val container = if (done) MaterialTheme.colorScheme.primaryContainer
    else MaterialTheme.colorScheme.tertiaryContainer
    val content = if (done) MaterialTheme.colorScheme.onPrimaryContainer
    else MaterialTheme.colorScheme.onTertiaryContainer
    PillLabel(text = label, container = container, contentColor = content)
}

/**「平均发音 / 平均语速 / 总停顿」computed from the per-turn data. */
@Composable
private fun AnalysisSummaryRow(turns: List<TurnAnalysis>) {
    val scored = turns.mapNotNull { it.pron?.overall }
    val avgScore = if (scored.isEmpty()) null else scored.average().roundToInt()

    // Speed only averages turns measured in the same unit; mixing words and chars is meaningless.
    val englishTurns = turns.filter { it.unit == "words" && it.wpm > 0 }
    val cjkTurns = turns.filter { it.unit == "chars" && it.wpm > 0 }
    val speed = when {
        englishTurns.isNotEmpty() -> englishTurns.map { it.wpm }.average().roundToInt() to R.string.ana_summary_wpm_words
        cjkTurns.isNotEmpty() -> cjkTurns.map { it.wpm }.average().roundToInt() to R.string.ana_summary_wpm_chars
        else -> null
    }
    val pauses = turns.sumOf { it.pauseCount }

    if (avgScore == null && speed == null && pauses == 0) return

    Row(
        Modifier
            .fillMaxWidth()
            .padding(top = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        avgScore?.let {
            PillLabel(
                text = stringResource(R.string.ana_summary_avg_score, it),
                container = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer
            )
        }
        speed?.let { (wpm, res) ->
            PillLabel(
                text = stringResource(res, wpm),
                container = MaterialTheme.colorScheme.surfaceVariant,
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (pauses > 0) {
            PillLabel(
                text = stringResource(R.string.ana_summary_pauses, pauses),
                container = MaterialTheme.colorScheme.surfaceVariant,
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/**
 * Shown when the user has no analysis stage configured (spec §8.2「未启用」). Without it a session
 * would silently have no analysis block and nobody would learn the feature exists.
 */
@Composable
private fun AnalysisOffCard() {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f)
        ),
        shape = RoundedCornerShape(22.dp),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(Modifier.padding(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.ana_card_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .weight(1f)
                        .semantics { heading() }
                )
                PillLabel(
                    text = stringResource(R.string.ana_status_off),
                    container = MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(
                stringResource(R.string.ana_off_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** One analysed user turn: original sentence, grammar corrections, pronunciation score. */
@Composable
private fun TurnAnalysisBlock(turn: TurnAnalysis) {
    val turnLabel = stringResource(R.string.ana_turn_fmt, turn.turn)
    val a11yLabel = stringResource(R.string.ana_a11y_turn_fmt, turn.turn)
    Column(
        Modifier
            .fillMaxWidth()
            .semantics {
                heading()
                contentDescription = a11yLabel
            }
    ) {
        Text(
            turnLabel,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.SemiBold
        )
        Spacer(Modifier.height(3.dp))
        if (turn.text.isBlank()) {
            Text(
                stringResource(R.string.ana_turn_no_text),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            Text(turn.text, style = MaterialTheme.typography.bodyMedium)
        }

        // ---- grammar ----
        if (turn.grammar.isNotEmpty() || turn.grammarError != null) {
            Spacer(Modifier.height(8.dp))
            Text(
                stringResource(R.string.ana_grammar_heading),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (turn.grammar.isEmpty()) {
                // grammarError != null but no issues parsed: state that explicitly rather than
                // leaving a bare heading with nothing under it.
                Spacer(Modifier.height(4.dp))
                Text(
                    stringResource(R.string.ana_no_grammar_issues),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            turn.grammar.forEach { issue ->
                Spacer(Modifier.height(6.dp))
                GrammarIssueRow(issue)
            }
            turn.grammarError?.let { error ->
                Spacer(Modifier.height(6.dp))
                Text(
                    error,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
        }

        // ---- pronunciation ----
        turn.pron?.let { pron ->
            Spacer(Modifier.height(8.dp))
            PronunciationBlock(pron)
        }

        // Per-turn failures are shown as a readable reason, never as a silent gap (spec §8.2).
        turn.asrError?.let { error ->
            Spacer(Modifier.height(6.dp))
            Text(
                stringResource(R.string.ana_asr_error_fmt, error),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        turn.pronError?.let { error ->
            Spacer(Modifier.height(6.dp))
            Text(
                text = if (error == "audio_too_long") {
                    stringResource(R.string.ana_pron_error_too_long)
                } else {
                    stringResource(R.string.ana_pron_error_fmt, error)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }

        // ---- fluency (local, always available) ----
        Spacer(Modifier.height(6.dp))
        Text(
            buildString {
                if (turn.fillerCount > 0) {
                    append(stringResource(R.string.ana_filler_fmt, turn.fillerCount))
                }
                if (turn.pauseCount > 0) {
                    if (isNotEmpty()) append("  ·  ")
                    append(
                        stringResource(
                            R.string.ana_pause_fmt,
                            turn.pauseCount,
                            SessionRepo.formatDurationShort(turn.pauseMs)
                        )
                    )
                }
            },
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/** 原文 → 纠正 + 解释, with the severity as a compact colour-coded tag. */
@Composable
private fun GrammarIssueRow(issue: AnalysisIssue) {
    val severityLabel = when (issue.severity) {
        3 -> stringResource(R.string.ana_severity_3)
        2 -> stringResource(R.string.ana_severity_2)
        else -> stringResource(R.string.ana_severity_1)
    }
    val severityColor = when (issue.severity) {
        3 -> MaterialTheme.colorScheme.error
        2 -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    // One merged node per issue: the strike-through arrow makes no sense when read node by node.
    val spoken = stringResource(
        R.string.ana_a11y_issue_fmt,
        issue.original,
        issue.corrected,
        issue.explanation
    )
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .semantics { contentDescription = spoken }
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 9.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                Text(
                    issue.original,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    textDecoration = TextDecoration.LineThrough,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    "→",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    issue.corrected,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
            }
            if (issue.explanation.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    issue.explanation,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                severityLabel,
                style = MaterialTheme.typography.labelSmall,
                color = severityColor
            )
        }
    }
}

/** Overall score plus per-word colouring: green ≥ 80, amber ≥ 60, red below. */
@Composable
private fun PronunciationBlock(pron: PronScore) {
    val overall = pron.overall.roundToInt()
    val a11yScore = stringResource(R.string.ana_a11y_score_fmt, overall)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            stringResource(R.string.ana_pron_heading),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.width(8.dp))
        Text(
            stringResource(R.string.ana_pron_score_fmt, overall),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold,
            color = scoreColor(pron.overall),
            modifier = Modifier.clearAndSetSemantics { contentDescription = a11yScore }
        )
    }
    Spacer(Modifier.height(3.dp))
    Text(
        stringResource(
            R.string.ana_pron_detail_fmt,
            pron.accuracy.roundToInt(),
            pron.fluency.roundToInt(),
            pron.completeness.roundToInt()
        ),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    if (pron.words.isNotEmpty()) {
        Spacer(Modifier.height(6.dp))
        WordChips(pron.words)
    }
}

/** Per-word score chips that wrap; built from Rows because FlowRow is still experimental. */
@Composable
private fun WordChips(words: List<WordScore>) {
    // Simple greedy line breaking keeps us off the experimental layout API.
    val rows = remember(words) {
        val result = mutableListOf<MutableList<WordScore>>()
        var current = mutableListOf<WordScore>()
        var width = 0
        words.forEach { word ->
            val w = word.word.length * 2 + 4
            if (width + w > 34 && current.isNotEmpty()) {
                result += current
                current = mutableListOf()
                width = 0
            }
            current += word
            width += w
        }
        if (current.isNotEmpty()) result += current
        result
    }
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        rows.forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                row.forEach { word -> WordChip(word) }
            }
        }
    }
}

@Composable
private fun WordChip(word: WordScore) {
    val error = isWordError(word.errorType)
    val container = when {
        error -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.7f)
        word.score >= 80 -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f)
        word.score >= 60 -> MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.6f)
        else -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f)
    }
    val content = when {
        error -> MaterialTheme.colorScheme.onErrorContainer
        word.score >= 80 -> MaterialTheme.colorScheme.onPrimaryContainer
        word.score >= 60 -> MaterialTheme.colorScheme.onTertiaryContainer
        else -> MaterialTheme.colorScheme.onErrorContainer
    }
    // Resolved here: stringResource is @Composable and cannot run inside the semantics lambda.
    val spoken = if (error) {
        stringResource(R.string.ana_a11y_word_error_fmt, word.word)
    } else {
        stringResource(R.string.ana_a11y_word_fmt, word.word, word.score.roundToInt())
    }
    Surface(
        color = container,
        contentColor = content,
        shape = RoundedCornerShape(8.dp),
        modifier = Modifier.clearAndSetSemantics { contentDescription = spoken }
    ) {
        Text(
            word.word,
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
        )
    }
}

private fun isWordError(errorType: String): Boolean =
    errorType.equals("Mispronunciation", ignoreCase = true) ||
        errorType.equals("Omission", ignoreCase = true) ||
        errorType.equals("Insertion", ignoreCase = true)

@Composable
private fun scoreColor(score: Double): Color = when {
    score >= 80 -> MaterialTheme.colorScheme.primary
    score >= 60 -> MaterialTheme.colorScheme.tertiary
    else -> MaterialTheme.colorScheme.error
}

@Composable
private fun DetailBubble(m: ChatMessage, selectionActions: SelectionActions) {
    val isUser = m.role == Role.USER
    val accent = Brand.accent(isDarkScheme())
    Column(
        Modifier.fillMaxWidth(),
        horizontalAlignment = if (isUser) Alignment.End else Alignment.Start
    ) {
        Text(
            stringResource(if (isUser) R.string.role_me else R.string.role_ai),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(3.dp))
        Surface(
            color = if (isUser) Color.Transparent else MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
            shape = RoundedCornerShape(
                topStart = 18.dp,
                topEnd = 18.dp,
                bottomEnd = if (isUser) 6.dp else 18.dp,
                bottomStart = if (isUser) 18.dp else 6.dp
            ),
            tonalElevation = if (isUser) 0.dp else 1.dp
        ) {
            Box(
                Modifier
                    .then(
                        if (isUser) Modifier.background(
                            androidx.compose.ui.graphics.Brush.linearGradient(accent),
                            RoundedCornerShape(
                                topStart = 18.dp,
                                topEnd = 18.dp,
                                bottomEnd = 6.dp,
                                bottomStart = 18.dp
                            )
                        ) else Modifier
                    )
                    .padding(horizontal = 14.dp, vertical = 10.dp)
                    .widthIn(max = 320.dp)
            ) {
                SelectableText(
                    text = m.text,
                    style = captionTextStyle(),
                    color = if (isUser) Color.White else MaterialTheme.colorScheme.onSurface,
                    highlightColor = if (isUser) Color.White.copy(alpha = 0.35f)
                    else MaterialTheme.colorScheme.primary.copy(alpha = 0.28f),
                    onTranslate = selectionActions::translate,
                    onAskAi = selectionActions::askAi
                )
            }
        }
        m.translation?.let {
            Spacer(Modifier.height(3.dp))
            Text(
                it,
                Modifier.widthIn(max = 300.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(Modifier.height(6.dp))
    }
}
