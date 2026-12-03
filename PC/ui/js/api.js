/* Thin wrapper over the Tauri IPC bridge.
   When the page is opened in a plain browser (design preview / headless screenshot) a mock backend
   backed by localStorage keeps every screen usable. */
(function () {
  const T = window.__TAURI__;
  const native = !!(T && T.core && T.core.invoke);

  const invoke = (cmd, args) => T.core.invoke(cmd, args);
  const listen = (event, cb) => T.event.listen(event, (e) => cb(e.payload));

  // ------------------------------------------------------------------ mock backend
  const MOCK_KEY = "spkprac.settings";
  const MOCK_SESSIONS = "spkprac.sessions";

  const mockSettings = () =>
    JSON.parse(
      localStorage.getItem(MOCK_KEY) ||
        JSON.stringify({
          apiKey: "",
          rtEndpoint: "wss://cn-beijing.maas.qianwenaiapi.com/api-ws/v1/realtime",
          rtModel: "qwen3.8-omni-flash-realtime",
          flavor: "QWEN",
          textEndpoint:
            "https://maas.qianwenaiapi.com/compatible-mode/v1/chat/completions",
          textModel: "qwen3.8-flash",
          voice: "Tina",
          cloneEndpoint:
            "https://cn-beijing.maas.qianwenaiapi.com/api/v1/services/audio/tts/customization",
          clonedVoices: [],
          vadMode: "AUTO",
          vadThreshold: 0.5,
          silenceMs: 600,
          subtitleAi: true,
          subtitleUser: true,
          translateEnabled: false,
          translateLang: "zh",
          asrLang: "",
          inputDeviceId: "",
          outputDeviceId: "",
          chatPrompt: "",
          chatSpeakLang: "auto",
          pracLang: "en",
          pracLevel: "B1-B2",
          pracTopic: "",
          pracCorrection: "SOMETIMES",
          pracReport: true,
          themeMode: "SYSTEM",
          captionSize: "MEDIUM",
          language: "zh",
          animations: true,
          showWaveform: true,
          micGain: 1.0,
          autoReconnect: true,
          bargeIn: true,
          autoCheckUpdate: true,
          updateProxy: true,
          lastUpdateCheckAt: 0,
          asrEnabled: false,
          asrEndpoint: "",
          asrModel: "whisper-1",
          asrKey: "",
          grammarEnabled: false,
          pronProvider: "off",
          azureKey: "",
          azureRegion: "eastasia",
          aliyunAppKey: "",
          aliyunAccessKeyId: "",
          aliyunAccessKeySecret: "",
          aliyunRegion: "cn-shanghai",
        })
    );

  function mockSessions() {
    return JSON.parse(localStorage.getItem(MOCK_SESSIONS) || "[]");
  }

  /** Mirrors the Rust snippet rule (≤ 80 chars, … context) for browser previews. */
  function mockSnippet(text, needle) {
    const chars = Array.from(String(text || ""));
    const lower = String(text || "").toLowerCase();
    const pos = lower.indexOf(needle);
    if (pos < 0) return "";
    const hit = Math.min(Array.from(lower.slice(0, pos)).length, chars.length - 1);
    const hitEnd = Math.min(chars.length, hit + Array.from(needle).length);
    let start = Math.max(0, hit - 30);
    let end = Math.min(chars.length, start + 78);
    if (end < hitEnd) {
      end = Math.min(chars.length, hitEnd);
      start = Math.max(0, end - 78);
    }
    const body = chars
      .slice(start, end)
      .join("")
      .replace(/\s+/g, " ")
      .trim()
      .slice(0, 78);
    if (!body) return "";
    return (start > 0 ? "…" : "") + body + (end < chars.length ? "…" : "");
  }

  const now = Date.now();

  /** Deterministic browser-preview replacement for the Rust analysis engine. */
  function mockAnalysisReport(turns) {
    const list = (turns || []).map((turn, index) => {
      const text = String(turn.text || "");
      const words = text
        .split(/\s+/)
        .filter(Boolean)
        .slice(0, 6)
        .map((word, wordIndex) => ({
          word: word.replace(/[^\w']/g, ""),
          score: [92, 74, 58, 88, 96, 81][wordIndex % 6],
          errorType: wordIndex === 2 ? "Mispronunciation" : "None",
        }));
      const hasIssue = index === 0;
      return {
        turn: turn.turn || index + 1,
        text,
        asrText: index === 0 ? text : null,
        grammar: hasIssue
          ? [
              {
                turn: index + 1,
                original: "I go to school yesterday",
                corrected: "I went to school yesterday",
                type: "tense",
                explanation: "“yesterday” 表示过去，动词要用过去式 went。",
                severity: 2,
              },
            ]
          : [],
        pron: {
          provider: "azure",
          overall: 86,
          accuracy: 84,
          fluency: 90,
          completeness: 100,
          words,
        },
        durationMs: 3200 + index * 900,
        wpm: 118,
        unit: "words",
        pauseCount: 1,
        pauseMs: 460,
        fillerCount: index === 1 ? 1 : 0,
        asrError: null,
        pronError: null,
      };
    });
    return {
      status: list.length ? "done" : "partial",
      createdAt: Date.now(),
      turns: list,
      summary: null,
      grammarError: null,
    };
  }
  const sample = [
    {
      meta: {
        id: "s_sample_1",
        mode: "PRACTICE",
        title: "English 点餐场景练习",
        language: "en",
        createdAt: now - 3600_000 * 5,
        durationMs: 412_000,
        messageCount: 8,
      },
      messages: [
        { id: "m1", role: "USER", text: "I want to order a coffee and a croissant.", ts: now - 3600_000 * 5, kind: "normal" },
        { id: "m2", role: "ASSISTANT", text: "Great choice! Would you like your coffee black or with milk?", ts: now - 3600_000 * 5 + 8000, kind: "normal" },
        { id: "m3", role: "USER", text: "With milk please. And how much is the total?", ts: now - 3600_000 * 5 + 16000, kind: "normal" },
        { id: "m4", role: "ASSISTANT", text: "That comes to five euros fifty. Small correction: it is more natural to say \"How much is it in total?\"", ts: now - 3600_000 * 5 + 24000, kind: "normal" },
      ],
      report: {
        content:
          "## 总体表现\n本次对话表达清晰、流利度不错，点餐场景用语基本准确。\n\n## 语法与用词问题\n- *how much is the total* → **how much is it in total**\n- *I want to order* 语气略直，可用 **I'd like to order**\n\n## 更地道的表达\n- **Could I get a coffee with milk, please?**\n- **What's the total?**\n\n## 下次练习建议\n- 多做数字与价格表达练习\n- 尝试加入礼貌用语",
        generatedAt: now - 3600_000 * 4,
      },
      analysis: {
        status: "partial",
        createdAt: now - 3600_000 * 4,
        turns: [
          {
            turn: 1,
            text: "I want to order a coffee and a croissant.",
            asrText: "I want to order a coffee and a croissant.",
            grammar: [
              {
                turn: 1,
                original: "I want to order",
                corrected: "I'd like to order",
                type: "word_choice",
                explanation: "点餐时 “I'd like to…” 比 “I want to…” 更礼貌自然。",
                severity: 1,
              },
            ],
            pron: {
              provider: "azure",
              overall: 88,
              accuracy: 85,
              fluency: 92,
              completeness: 100,
              words: [
                { word: "I", score: 98, errorType: "None" },
                { word: "want", score: 91, errorType: "None" },
                { word: "to", score: 84, errorType: "None" },
                { word: "order", score: 62, errorType: "Mispronunciation" },
                { word: "a", score: 96, errorType: "None" },
                { word: "coffee", score: 79, errorType: "None" },
                { word: "and", score: 95, errorType: "None" },
                { word: "a", score: 97, errorType: "None" },
                { word: "croissant", score: 58, errorType: "Mispronunciation" },
              ],
            },
            durationMs: 4120,
            wpm: 116,
            unit: "words",
            pauseCount: 1,
            pauseMs: 420,
            fillerCount: 0,
            asrError: null,
            pronError: null,
          },
          {
            turn: 2,
            text: "With milk please. And how much is the total?",
            asrText: null,
            grammar: [],
            pron: null,
            durationMs: 34700,
            wpm: 104,
            unit: "words",
            pauseCount: 2,
            pauseMs: 910,
            fillerCount: 1,
            asrError: "HTTP 401: invalid api key",
            pronError: "audio_too_long",
          },
        ],
        summary: null,
        grammarError: null,
      },
    },
    {
      meta: {
        id: "s_sample_2",
        mode: "CHAT",
        title: "周末去哪儿玩",
        language: "",
        createdAt: now - 86400_000,
        durationMs: 725_000,
        messageCount: 12,
      },
      messages: [
        { id: "m1", role: "USER", text: "帮我推荐一下周末适合去哪里放松。", ts: now - 86400_000, kind: "normal" },
        { id: "m2", role: "ASSISTANT", text: "如果天气好，可以去城郊的湿地公园走走，人少而且空气清新。", ts: now - 86400_000 + 6000, kind: "normal" },
      ],
      report: null,
    },
  ];

  const mock = {
    app_info: () => ({
      version: "1.3.0",
      dataDir: "C:\\Users\\You\\AppData\\Roaming\\com.spkprac.pc",
      sessionsDir: "C:\\Users\\You\\AppData\\Roaming\\com.spkprac.pc\\sessions",
      platform: "windows",
    }),
    settings_get: () => mockSettings(),
    settings_save: ({ settings }) => {
      localStorage.setItem(MOCK_KEY, JSON.stringify(settings));
      return null;
    },
    settings_voices: () =>
      (window.SP && SP.voice && SP.voice.PRESETS ? SP.voice.PRESETS.slice() : []),
    // Browser preview: the cloned-voice endpoints are simulated from localStorage so the
    // management/detail screens can be reviewed without a key or a network.
    voice_list: () => {
      const list = mockSettings().clonedVoices || [];
      return list.map((v) => ({
        voiceId: v.voiceId,
        status: v.status,
        gmtCreate: "",
        gmtModified: "",
      }));
    },
    voice_create: ({ prefix }) => ({
      voiceId: "mock-" + (prefix || "voice") + "-" + Math.random().toString(36).slice(2, 8),
    }),
    voice_query: ({ voiceId }) => {
      const found = (mockSettings().clonedVoices || []).find((v) => v.voiceId === voiceId);
      return {
        voiceId,
        status: found ? found.status : "OK",
        targetModel: found ? found.targetModel : "",
        gmtCreate: "",
        gmtModified: "",
        resourceLink: "",
      };
    },
    voice_update: () => null,
    voice_delete: ({ voiceId }) => {
      const s = mockSettings();
      s.clonedVoices = (s.clonedVoices || []).filter((v) => v.voiceId !== voiceId);
      localStorage.setItem(MOCK_KEY, JSON.stringify(s));
      return null;
    },
    sessions_list: () => {
      const stored = mockSessions();
      return (stored.length ? stored : sample).map((s) => s.meta);
    },
    sessions_load: ({ id }) => {
      const stored = mockSessions();
      return (stored.length ? stored : sample).find((s) => s.meta.id === id) || null;
    },
    sessions_save: ({ session }) => {
      const stored = mockSessions();
      const idx = stored.findIndex((s) => s.meta.id === session.meta.id);
      if (idx >= 0) stored[idx] = session;
      else stored.push(session);
      localStorage.setItem(MOCK_SESSIONS, JSON.stringify(stored));
      return null;
    },
    sessions_delete: ({ id }) => {
      const base = mockSessions().length ? mockSessions() : sample;
      localStorage.setItem(
        MOCK_SESSIONS,
        JSON.stringify(base.filter((s) => s.meta.id !== id))
      );
      return null;
    },
    sessions_delete_all: () => {
      localStorage.setItem(MOCK_SESSIONS, "[]");
      return null;
    },
    sessions_stats: () => {
      const list = (mockSessions().length ? mockSessions() : sample).map((s) => s.meta);
      return {
        sessions: list.length,
        totalMs: list.reduce((a, m) => a + m.durationMs, 0),
        streakDays: 3,
        practiceSessions: list.filter((m) => m.mode === "PRACTICE").length,
      };
    },
    // Browser preview for the transcript content search (spec §3.1).
    sessions_search: ({ query }) => {
      const q = String(query || "").trim().toLowerCase();
      if (!q) return [];
      const list = mockSessions().length ? mockSessions() : sample;
      return list
        .map((session) => {
          const hit = (session.messages || []).find((m) =>
            String(m.text || "").toLowerCase().includes(q)
          );
          return hit ? { id: session.meta.id, snippet: mockSnippet(hit.text, q) } : null;
        })
        .filter(Boolean);
    },
    // Browser-preview stand-in for the Rust speech-analysis engine (spec v1.4.0).
    analysis_run: ({ turns }) => mockAnalysisReport(turns),
    session_attach_analysis: ({ id, analysisReport }) => {
      const stored = mockSessions();
      const found = stored.find((session) => session.meta.id === id);
      if (found) {
        found.analysis = analysisReport;
        localStorage.setItem(MOCK_SESSIONS, JSON.stringify(stored));
      }
      return null;
    },
    analysis_test_asr: () => "ok (mock ASR)",
    sessions_export_all: () => "# mock export\n",
    session_export_text: ({ id }) => {
      const s = (mockSessions().length ? mockSessions() : sample).find((x) => x.meta.id === id);
      return s ? s.messages.map((m) => `${m.role}: ${m.text}`).join("\n") : "";
    },
    write_export: ({ fileName }) => `C:\\Users\\You\\Documents\\SpkPrac\\${fileName}`,
    open_external: () => null,
    reveal_path: () => null,
    open_dir: () => null,
    rt_connect: () => {
      throw new Error("mock: no realtime transport in browser preview");
    },
    rt_send: () => null,
    rt_close: () => null,
    text_complete: ({ messages }) => {
      const system = (messages && messages[0] && messages[0][1]) || "";
      const user = (messages && messages[1] && messages[1][1]) || "";
      if (String(system).indexOf("translation engine") >= 0) {
        return "这是浏览器预览的模拟译文：" + user;
      }
      return (
        "## 模拟 AI 解释\n\n- **含义**：" +
        user +
        "\n- **用法**：这是浏览器 mock 返回的占位内容。\n\n示例：*Could I get a coffee with milk, please?*"
      );
    },
    check_update: () => ({ kind: "uptodate", info: null, message: null }),
    download_update: () => "C:\\mock.exe",
  };

  function call(cmd, args) {
    if (native) return invoke(cmd, args);
    const fn = mock[cmd];
    if (!fn) return Promise.reject(new Error("mock missing: " + cmd));
    try {
      return Promise.resolve(fn(args || {}));
    } catch (e) {
      return Promise.reject(e);
    }
  }

  const handlers = { rtEvent: [], rtStatus: [], updateProgress: [], analysisProgress: [] };

  if (native) {
    listen("rt-event", (payload) => handlers.rtEvent.forEach((cb) => cb(payload)))
      .catch((e) => console.error("rt-event listen failed", e));
    listen("rt-status", (payload) => handlers.rtStatus.forEach((cb) => cb(payload)))
      .catch((e) => console.error("rt-status listen failed", e));
    listen("update-progress", (payload) =>
      handlers.updateProgress.forEach((cb) => cb(payload))
    ).catch((e) => console.error("update-progress listen failed", e));
    listen("analysis-progress", (payload) =>
      handlers.analysisProgress.forEach((cb) => cb(payload))
    ).catch((e) => console.error("analysis-progress listen failed", e));
  }

  window.SP = window.SP || {};
  SP.api = {
    native,
    info: () => call("app_info"),
    getSettings: () => call("settings_get"),
    saveSettings: (settings) => call("settings_save", { settings }),
    voices: () => call("settings_voices"),
    voiceList: (apiKey, endpoint, model) =>
      call("voice_list", { apiKey, endpoint, model }),
    voiceCreate: (payload) =>
      call("voice_create", {
        apiKey: payload.apiKey,
        endpoint: payload.endpoint,
        model: payload.model,
        targetModel: payload.targetModel,
        prefix: payload.prefix,
        audioBase64: payload.audioBase64,
        audioMime: payload.audioMime,
        enablePreprocess: payload.enablePreprocess,
      }),
    voiceQuery: (apiKey, endpoint, model, voiceId) =>
      call("voice_query", { apiKey, endpoint, model, voiceId }),
    voiceUpdate: (apiKey, endpoint, model, voiceId, audioBase64, audioMime) =>
      call("voice_update", {
        apiKey,
        endpoint,
        model,
        voiceId,
        audioBase64,
        audioMime,
      }),
    voiceDelete: (apiKey, endpoint, model, voiceId) =>
      call("voice_delete", { apiKey, endpoint, model, voiceId }),
    listSessions: () => call("sessions_list"),
    loadSession: (id) => call("sessions_load", { id }),
    saveSession: (session) => call("sessions_save", { session }),
    deleteSession: (id) => call("sessions_delete", { id }),
    deleteAllSessions: () => call("sessions_delete_all"),
    stats: () => call("sessions_stats"),
    searchSessions: (query) => call("sessions_search", { query }),
    runAnalysis: ({ sessionId, language, turns }) =>
      call("analysis_run", { sessionId, language, turns }),
    attachAnalysis: (id, analysisReport) =>
      call("session_attach_analysis", { id, analysisReport }),
    testAsr: () => call("analysis_test_asr"),
    exportAll: () => call("sessions_export_all"),
    exportText: (id) => call("session_export_text", { id }),
    writeExport: (fileName, content) => call("write_export", { fileName, content }),
    openExternal: (url) => call("open_external", { url }),
    revealPath: (path) => call("reveal_path", { path }),
    openDir: (path) => call("open_dir", { path }),
    rtConnect: (endpoint, apiKey, model) =>
      call("rt_connect", { endpoint, apiKey, model }),
    rtSend: (text) => call("rt_send", { text }),
    rtClose: () => call("rt_close"),
    complete: ({ endpoint, apiKey, model, messages, temperature, maxTokens }) =>
      call("text_complete", {
        endpoint,
        apiKey,
        model,
        messages,
        temperature: temperature == null ? 0.3 : temperature,
        maxTokens: maxTokens == null ? 2048 : maxTokens,
      }),
    checkUpdate: (proxy) => call("check_update", { proxy }),
    downloadUpdate: (url, fileName, proxy, total) =>
      call("download_update", { url, fileName, proxy, total }),
    // Only exposed by the browser mock so a design-preview page can drive the state machine.
    _emitRt: (payload) => handlers.rtEvent.forEach((cb) => cb(payload)),
    _emitStatus: (payload) => handlers.rtStatus.forEach((cb) => cb(payload)),
    _emitAnalysisProgress: (payload) =>
      handlers.analysisProgress.forEach((cb) => cb(payload)),
    onRtEvent: (cb) => handlers.rtEvent.push(cb),
    onRtStatus: (cb) => handlers.rtStatus.push(cb),
    onUpdateProgress: (cb) => handlers.updateProgress.push(cb),
    onAnalysisProgress: (cb) => handlers.analysisProgress.push(cb),
  };
})();
