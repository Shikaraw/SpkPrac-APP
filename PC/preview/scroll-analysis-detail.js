(() => {
  const el = document.querySelector("#analysis-slot");
  if (el) el.scrollIntoView({ block: "start" });
  const card = document.querySelector("#analysis-slot");
  return {
    hasCard: !!card,
    words: document.querySelectorAll(".analysis-words .aw").length,
    grammar: document.querySelectorAll(".analysis-grammar .ag-item").length,
    errors: document.querySelectorAll(".analysis-error").length,
    status: card ? card.innerText.slice(0, 60) : null,
  };
})()
