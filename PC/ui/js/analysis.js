/* Post-session speech analysis orchestration (spec docs/v1.4.0-spec.md §1 / §8.3).
   The session controller keeps per-turn PCM in memory and hands it over here when the session ends.
   Audio is only ever encoded into the request payload; it is never written to localStorage or disk. */
(function () {
  const t = (k, v) => SP.i18n.t(k, v);

  /** What the user has actually configured (mirrors the Rust readiness checks). */
  function enabled() {
    const s = SP.store.settings || {};
    const asr =
      !!s.asrEnabled &&
      !!String(s.asrEndpoint || "").trim() &&
      !!String(s.asrKey || s.apiKey || "").trim();
    const grammar =
      !!s.grammarEnabled &&
      !!String(s.textEndpoint || "").trim() &&
      !!String(s.textModel || "").trim() &&
      !!String(s.apiKey || "").trim();
    const provider = String(s.pronProvider || "off").toLowerCase();
    const pron =
      provider === "azure"
        ? !!String(s.azureKey || "").trim()
        : provider === "aliyun"
        ? !!(s.aliyunAppKey && s.aliyunAccessKeyId && s.aliyunAccessKeySecret)
        : false;
    return { asr, grammar, pron, provider, any: asr || grammar || pron };
  }

  /** Concatenates Int16 PCM chunks (as Uint8Array views) into one base64 string for the IPC call. */
  function encodePcm(chunks) {
    const list = (chunks || []).filter((chunk) => chunk && chunk.byteLength);
    if (!list.length) return "";
    let total = 0;
    list.forEach((chunk) => (total += chunk.byteLength));
    const merged = new Uint8Array(total);
    let offset = 0;
    list.forEach((chunk) => {
      merged.set(new Uint8Array(chunk.buffer, chunk.byteOffset, chunk.byteLength), offset);
      offset += chunk.byteLength;
    });
    return SP.audio.bytesToBase64(merged);
  }

  const running = new Map(); // sessionId -> { done, total, stage, startedAt }
  const listeners = [];

  function emit(detail) {
    listeners.forEach((fn) => {
      try {
        fn(detail);
      } catch (e) {
        console.error(e);
      }
    });
  }

  SP.api.onAnalysisProgress((payload) => {
    if (!payload || !payload.sessionId) return;
    const state = running.get(payload.sessionId);
    if (!state) return;
    state.done = payload.done || state.done;
    state.total = payload.total || state.total;
    state.stage = payload.stage || state.stage;
    emit({ type: "progress", sessionId: payload.sessionId, state });
  });

  /**
   * Runs analysis for one saved session and attaches the report to its JSON.
   * Returns the report (or null when nothing is configured / the run failed).
   */
  async function start(options) {
    const sessionId = (options && options.sessionId) || "";
    const turns = (options && options.turns) || [];
    if (!sessionId || !turns.length || !enabled().any) return null;
    if (running.has(sessionId)) return null;
    running.set(sessionId, {
      done: 0,
      total: turns.length,
      stage: "turn",
      startedAt: Date.now(),
    });
    emit({ type: "started", sessionId });

    try {
      const report = await SP.api.runAnalysis({
        sessionId,
        language: options.language || "",
        turns,
      });
      await SP.api.attachAnalysis(sessionId, report);
      running.delete(sessionId);
      emit({ type: "done", sessionId, report });
      if (SP.ui && SP.ui.toast && report && report.status !== "off") {
        SP.ui.toast(t("analysis.done"));
      }
      return report;
    } catch (error) {
      running.delete(sessionId);
      const message = String((error && error.message) || error).slice(0, 160);
      emit({ type: "failed", sessionId, error: message });
      if (SP.ui && SP.ui.toast) {
        SP.ui.toast(t("analysis.failed", { msg: message }), "error");
      }
      return null;
    }
  }

  function isRunning(sessionId) {
    return running.get(sessionId) || null;
  }

  function onChange(fn) {
    listeners.push(fn);
    return () => {
      const index = listeners.indexOf(fn);
      if (index >= 0) listeners.splice(index, 1);
    };
  }

  window.SP = window.SP || {};
  SP.analysis = { enabled, encodePcm, start, isRunning, onChange };
})();
