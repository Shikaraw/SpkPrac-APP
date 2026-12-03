(() => {
  const el = document.querySelector("#analysis-slot");
  if (el) el.scrollIntoView({ block: "center" });
  const card = document.querySelector("#analysis-slot");
  return {
    hasCard: !!card,
    running: !!(card && card.innerText.includes("正在分析")),
    text: card ? card.innerText.replace(/\s+/g, " ").slice(0, 120) : null,
  };
})()
