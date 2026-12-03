(() => {
  const el = document.querySelector("#sw-asr");
  if (el) el.scrollIntoView({ block: "center" });
  return {
    hasSection: document.body.innerText.includes("语音分析"),
    providerShown: !!document.querySelector("#pron-azure") &&
      getComputedStyle(document.querySelector("#pron-azure")).display !== "none",
  };
})()
