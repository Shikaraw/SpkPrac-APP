/* Session detail: metadata, the practice report, the speech analysis and the transcript, with
   export/copy/delete. Analysis results are rendered from the persisted session JSON (spec v1.4.0 §8). */
(function () {
  const { icon, el, esc, fmtDuration, fmtDate, fmtTime, toast } = SP.ui;
  const t = (k, v) => SP.i18n.t(k, v);

  function bubble(m) {
    const isUser = m.role === "USER";
    if (m.role === "SYSTEM") {
      return `<div class="msg system"><div class="msg-body"><div class="msg-text">${esc(
        m.text
      )}</div></div></div>`;
    }
    return `<div class="msg ${isUser ? "user" : "agent"}">
      <div class="msg-avatar">${icon(isUser ? "user" : "bot", 15)}</div>
      <div class="msg-body">
        <div class="msg-text">${esc(m.text)}</div>
        ${m.translation ? `<div class="msg-translation">${esc(m.translation)}</div>` : ""}
        <div class="msg-time">${esc(fmtTime(m.ts))}</div>
      </div>
    </div>`;
  }

  // ------------------------------------------------------------------ analysis rendering

  function score(value) {
    const number = Math.round(Number(value) || 0);
    return Math.max(0, Math.min(100, number));
  }

  function scoreClass(value) {
    const number = score(value);
    if (number >= 80) return "good";
    if (number >= 60) return "ok";
    return "bad";
  }

  function errorText(raw) {
    const text = String(raw || "").trim();
    if (!text) return "";
    const known = {
      audio_too_long: "analysis.err_audio_too_long",
      no_reference_text: "analysis.err_no_reference_text",
      no_audio: "analysis.err_no_audio",
      empty_transcript: "analysis.err_empty_transcript",
    };
    if (known[text]) return t(known[text]);
    return text.slice(0, 220);
  }

  function statusLabel(status) {
    const map = {
      done: "analysis.status_done",
      partial: "analysis.status_partial",
      off: "analysis.status_off",
    };
    return t(map[status] || "analysis.status_partial");
  }

  function statusPill(status) {
    const cls = status === "done" ? "neutral" : status === "partial" ? "warm" : "coral";
    return `<span class="pill ${cls}">${esc(statusLabel(status))}</span>`;
  }

  function scoreBox(labelKey, value) {
    return `<div class="score-box ${scoreClass(value)}">
      <div class="score-value">${score(value)}</div>
      <div class="score-label">${esc(t(labelKey))}</div>
    </div>`;
  }

  function wordsLine(pron) {
    if (!pron || !pron.words || !pron.words.length) return "";
    const words = pron.words
      .map((word) => {
        const raw = String(word.word || "");
        const display = raw || "·";
        return `<span class="aw ${scoreClass(word.score)}" title="${esc(
          score(word.score) + (word.errorType && word.errorType !== "None" ? " · " + word.errorType : "")
        )}">${esc(display)}</span>`;
      })
      .join(" ");
    return `<div class="analysis-words">${words}</div>`;
  }

  function grammarList(issues) {
    if (!issues || !issues.length) return "";
    return `<div class="analysis-grammar">${issues
      .map(
        (issue) => `<div class="ag-item sev-${Math.max(
          1,
          Math.min(3, Number(issue.severity) || 1)
        )}">
          <div class="ag-line">
            <span class="ag-original">${esc(issue.original)}</span>
            <span class="ag-arrow">→</span>
            <span class="ag-corrected">${esc(issue.corrected)}</span>
          </div>
          <div class="ag-exp">${esc(issue.explanation)}</div>
        </div>`
      )
      .join("")}</div>`;
  }

  function statsLine(turn) {
    const unit =
      turn.unit === "chars" ? t("analysis.unit_chars") : t("analysis.unit_words");
    const chips = [
      `${icon("clock", 12)}${esc(fmtDuration(turn.durationMs))}`,
      `${icon("activity", 12)}${esc(t("analysis.wpm", { n: turn.wpm, unit }))}`,
    ];
    if (turn.pauseCount > 0) {
      chips.push(esc(t("analysis.pause_stat", { n: turn.pauseCount, ms: turn.pauseMs })));
    }
    if (turn.fillerCount > 0) {
      chips.push(`${icon("message", 12)}${esc(t("analysis.filler_stat", { n: turn.fillerCount }))}`);
    }
    return `<div class="analysis-stats">${chips
      .map((chip) => `<span class="chip chip-static">${chip}</span>`)
      .join("")}</div>`;
  }

  function analysisTurn(turn) {
    const errors = [];
    if (turn.asrError) {
      errors.push(
        `<div class="analysis-error">${icon("alert", 13)}<span>${esc(
          t("analysis.asr_error")
        )}: ${esc(errorText(turn.asrError))}</span></div>`
      );
    }
    if (turn.pronError) {
      errors.push(
        `<div class="analysis-error">${icon("alert", 13)}<span>${esc(
          t("analysis.pron_error")
        )}: ${esc(errorText(turn.pronError))}</span></div>`
      );
    }
    if (turn.asrText && turn.asrText !== turn.text) {
      errors.push(
        `<div class="analysis-asr">${icon("mic", 13)}<span>${esc(
          t("analysis.asr_text")
        )}: ${esc(turn.asrText)}</span></div>`
      );
    }
    const pron = turn.pron;
    return `<div class="analysis-turn">
      <div class="analysis-turn-head">
        <span class="analysis-turn-index">#${turn.turn}</span>
        <span class="analysis-turn-text">${esc(turn.text || "—")}</span>
      </div>
      ${statsLine(turn)}
      ${
        pron
          ? `<div class="analysis-scores">
              ${scoreBox("analysis.score_overall", pron.overall)}
              ${scoreBox("analysis.score_accuracy", pron.accuracy)}
              ${scoreBox("analysis.score_fluency", pron.fluency)}
              ${scoreBox("analysis.score_completeness", pron.completeness)}
            </div>
            ${wordsLine(pron)}`
          : ""
      }
      ${grammarList(turn.grammar)}
      ${errors.join("")}
    </div>`;
  }

  function analysisCard(report) {
    const turns = report.turns || [];
    const grammarError = report.grammarError
      ? `<div class="analysis-error">${icon("alert", 13)}<span>${esc(
          t("analysis.grammar_error")
        )}: ${esc(errorText(report.grammarError))}</span></div>`
      : "";
    return `<div class="card analysis-card" id="analysis-slot">
      <div class="analysis-head">
        ${icon("activity", 16)}
        <span class="section-title">${esc(t("detail.analysis"))}</span>
        ${statusPill(report.status)}
        <span class="faint small">${esc(
          t("analysis.turn_count", { n: turns.length })
        )}</span>
      </div>
      ${grammarError}
      ${report.summary ? `<div class="analysis-summary">${esc(report.summary)}</div>` : ""}
      ${
        turns.length
          ? `<div class="analysis-body">${turns.map(analysisTurn).join("")}</div>`
          : `<div class="faint small">${esc(t("analysis.no_turns"))}</div>`
      }
      <div class="setting-note">${esc(t("analysis.privacy_note"))}</div>
    </div>`;
  }

  function analysisRunningInner(state) {
    const done = (state && state.done) || 0;
    const total = (state && state.total) || 0;
    return `<div class="analysis-running"><span class="spinner"></span><span>${esc(
      t("analysis.running_progress", { done, total })
    )}</span></div>`;
  }

  function analysisRunningCard(state) {
    return `<div class="card analysis-card" id="analysis-slot">
      <div class="analysis-head">
        ${icon("activity", 16)}
        <span class="section-title">${esc(t("detail.analysis"))}</span>
        <span class="pill warm">${esc(t("analysis.status_running"))}</span>
      </div>
      ${analysisRunningInner(state)}
    </div>`;
  }

  function analysisFailedCard(message) {
    return `<div class="card analysis-card" id="analysis-slot">
      <div class="analysis-head">
        ${icon("activity", 16)}
        <span class="section-title">${esc(t("detail.analysis"))}</span>
        ${statusPill("partial")}
      </div>
      <div class="analysis-error">${icon("alert", 13)}<span>${esc(
      t("analysis.failed", { msg: String(message || "").slice(0, 200) })
    )}</span></div>
    </div>`;
  }

  function analysisMarkdown(report) {
    if (!report) return [];
    const lines = ["", "## " + t("detail.analysis"), ""];
    (report.turns || []).forEach((turn) => {
      lines.push(`### #${turn.turn} ${turn.text}`);
      const unit = turn.unit === "chars" ? t("analysis.unit_chars") : t("analysis.unit_words");
      lines.push(
        `- ${t("analysis.md_fluency")}: ${fmtDuration(turn.durationMs)} · ${turn.wpm} ${unit} · ${t(
          "analysis.pause_stat",
          { n: turn.pauseCount, ms: turn.pauseMs }
        )} · ${t("analysis.filler_stat", { n: turn.fillerCount })}`
      );
      if (turn.asrText && turn.asrText !== turn.text) {
        lines.push(`- ${t("analysis.asr_text")}: ${turn.asrText}`);
      }
      if (turn.pron) {
        lines.push(
          `- ${t("analysis.md_pron")}: ${t("analysis.score_overall")} ${score(
            turn.pron.overall
          )} / ${t("analysis.score_accuracy")} ${score(turn.pron.accuracy)} / ${t(
            "analysis.score_fluency"
          )} ${score(turn.pron.fluency)} / ${t("analysis.score_completeness")} ${score(
            turn.pron.completeness
          )}`
        );
      }
      (turn.grammar || []).forEach((issue) => {
        lines.push(`- ${issue.original} → ${issue.corrected}（${issue.explanation}）`);
      });
      if (turn.asrError) lines.push(`- ${t("analysis.asr_error")}: ${errorText(turn.asrError)}`);
      if (turn.pronError) lines.push(`- ${t("analysis.pron_error")}: ${errorText(turn.pronError)}`);
      lines.push("");
    });
    if (report.grammarError) {
      lines.push(`- ${t("analysis.grammar_error")}: ${errorText(report.grammarError)}`);
    }
    return lines;
  }

  // ------------------------------------------------------------------ page

  async function render(params) {
    const id = params.id;
    let session = null;
    try {
      session = await SP.api.loadSession(id);
    } catch (_) {}

    if (!session) {
      const content = el(`<div class="empty">
        <div class="empty-art">${icon("alert", 26)}</div>
        <div class="empty-title">${esc(t("detail.missing"))}</div>
        <div class="empty-sub">${esc(t("detail.missing_sub"))}</div>
      </div>`);
      return { titleKey: "detail.title", content };
    }

    const meta = session.meta;
    const practice = meta.mode === "PRACTICE";
    const report = session.report;
    const running = SP.analysis ? SP.analysis.isRunning(id) : null;
    const analysisHtml = session.analysis
      ? analysisCard(session.analysis)
      : running
      ? analysisRunningCard(running)
      : "";

    const content = el(`<div class="stack" style="gap:20px;max-width:900px">
      <div class="card">
        <div class="detail-head">
          <div class="grow">
            <div class="detail-title">${esc(meta.title || "—")}</div>
            <div class="chip-row">
              <span class="chip chip-static">${icon(practice ? "cap" : "message", 13)}${esc(
      t(practice ? "sess.mode_practice" : "sess.mode_chat")
    )}</span>
              <span class="chip chip-static">${icon("clock", 13)}${esc(
      fmtDuration(meta.durationMs)
    )}</span>
              <span class="chip chip-static">${icon("calendar", 13)}${esc(
      fmtDate(meta.createdAt)
    )}</span>
              <span class="chip chip-static">${icon("message", 13)}${esc(
      t("detail.messages", { n: meta.messageCount })
    )}</span>
              ${
                meta.language
                  ? `<span class="chip chip-static">${esc(
                      SP.languages.name(meta.language)
                    )}</span>`
                  : ""
              }
            </div>
          </div>
        </div>
      </div>

      ${
        report
          ? `<div class="card report-card">
              <div class="report-head">${icon("sparkles", 16)}<span class="section-title">${esc(
              t("detail.report")
            )}</span></div>
              <div class="md">${SP.markdown.render(report.content)}</div>
            </div>`
          : practice
          ? `<div class="card"><div class="empty" style="padding:24px">
              <div class="empty-art">${icon("sparkles", 24)}</div>
              <div class="empty-title">${esc(t("detail.report_none"))}</div>
            </div></div>`
          : ""
      }

      ${analysisHtml}

      <div class="card">
        <div class="card-title">${icon("message", 15)}<span>${esc(
      t("detail.transcript")
    )}</span></div>
        <div class="bubble-list">
          ${
            session.messages.length
              ? session.messages.map(bubble).join("")
              : `<div class="faint small">${esc(t("detail.no_messages"))}</div>`
          }
        </div>
      </div>
    </div>`);

    // While the Rust analysis is still running, live-update just the card (never the whole page).
    const slot = content.querySelector("#analysis-slot");
    if (slot && running && SP.analysis) {
      const stop = SP.analysis.onChange(async (event) => {
        if (!event || event.sessionId !== id) return;
        if (!document.body.contains(slot)) {
          stop();
          return;
        }
        if (event.type === "progress") {
          const line = slot.querySelector(".analysis-running");
          if (line) line.outerHTML = analysisRunningInner(event.state);
          return;
        }
        if (event.type === "done" || event.type === "failed") {
          stop();
          let fresh = null;
          try {
            fresh = await SP.api.loadSession(id);
          } catch (_) {}
          const html = fresh && fresh.analysis
            ? analysisCard(fresh.analysis)
            : event.type === "failed"
            ? analysisFailedCard(event.error)
            : "";
          if (document.body.contains(slot)) slot.outerHTML = html;
        }
      });
    }

    const fullText = () => {
      const parts = [`# ${meta.title}`, "", `${fmtDate(meta.createdAt)} · ${fmtDuration(meta.durationMs)}`];
      if (report) parts.push("", "## " + t("detail.report"), "", report.content);
      if (session.analysis) parts.push(...analysisMarkdown(session.analysis));
      parts.push("", "## " + t("detail.transcript"), "");
      session.messages.forEach((m) => {
        const who = m.role === "USER" ? "**" + t("sess.you") + "**" : "**" + t("sess.coach") + "**";
        parts.push(`${who}: ${m.text}`);
        if (m.translation) parts.push(`> ${m.translation}`);
        parts.push("");
      });
      return parts.join("\n");
    };

    const actions = [
      {
        icon: "file",
        label: t("detail.export_md"),
        onClick: async () => {
          try {
            const safe = (meta.title || "session").replace(/[\\/:*?"<>|]/g, "_").slice(0, 40);
            const path = await SP.api.writeExport(
              `SpkPrac-${safe}-${meta.id}.md`,
              fullText()
            );
            toast(t("detail.exported", { path }));
          } catch (e) {
            toast(String(e), "error");
          }
        },
      },
      {
        icon: "copy",
        title: t("detail.copy_all"),
        onClick: async () => {
          try {
            await navigator.clipboard.writeText(fullText());
            toast(t("common.copied"));
          } catch (e) {
            toast(String(e), "error");
          }
        },
      },
      {
        icon: "trash",
        title: t("detail.delete"),
        className: "btn-danger",
        onClick: async () => {
          const ok = await SP.ui.confirm({
            title: t("home.delete_title"),
            body: t("home.delete_body"),
            confirmLabel: t("common.delete"),
            cancelLabel: t("common.cancel"),
            danger: true,
          });
          if (!ok) return;
          await SP.api.deleteSession(id);
          toast(t("detail.deleted"));
          SP.app.navigate("home");
        },
      },
      {
        icon: "arrowLeft",
        title: t("detail.back"),
        onClick: () => SP.app.navigate("home"),
      },
    ];

    return {
      titleKey: "detail.title",
      sub: meta.title,
      actions,
      content,
    };
  }

  SP.screens.detail = { render };
})();
