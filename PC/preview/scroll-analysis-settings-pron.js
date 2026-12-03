(() => {
  const el = document.querySelector("#seg-pron");
  if (el) el.scrollIntoView({ block: "center" });
  const azure = document.querySelector("#pron-azure");
  return {
    pronShown: !!el,
    azureVisible: !!azure && getComputedStyle(azure).display !== "none",
    aliyunVisible: !!document.querySelector("#pron-aliyun") &&
      getComputedStyle(document.querySelector("#pron-aliyun")).display !== "none",
  };
})()
