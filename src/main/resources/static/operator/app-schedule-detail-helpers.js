export function createAppScheduleDetailHelpers(options = {}) {
  const {
    valueOrDash,
    formatScheduleTriggerOriginToken,
    formatDateTimeSeconds,
  } = options;

  function setScheduleDetailTriggersExpanded(expanded) {
    const triggerToggleButton = document.getElementById("schedule-detail-triggers-toggle-btn");
    const triggerPanel = document.getElementById("schedule-detail-triggers-panel");
    if (!triggerToggleButton || !triggerPanel) {
      return;
    }
    const isExpanded = Boolean(expanded);
    triggerPanel.hidden = !isExpanded;
    triggerToggleButton.textContent = isExpanded ? "Hide recent triggers" : "Show recent triggers";
  }

  function buildScheduleTriggerEventLine(item, scheduleId, scheduleListQuery) {
    const line = document.createElement("li");
    line.className = "job-trigger-event-item";
    const requestedAt = typeof formatDateTimeSeconds === "function"
      ? formatDateTimeSeconds(item?.requestedAt)
      : valueOrDash(item?.requestedAt);
    const origin = formatScheduleTriggerOriginToken(item?.triggerOrigin);
    const decision = valueOrDash(item?.decisionStatus);
    const launchStatus = valueOrDash(item?.launchStatus);
    const triggerEventId = valueOrDash(item?.triggerEventId);
    const duplicateOfTriggerEventId = valueOrDash(item?.duplicateOfTriggerEventId);
    const launchedRunId = String(item?.launchedRunId || "").trim();

    const decisionToken = String(item?.decisionStatus || "").trim().toUpperCase();
    const decisionChip = document.createElement("span");
    decisionChip.className = "decision-chip";
    if (decisionToken === "DUPLICATE_SUPPRESSED") {
      decisionChip.classList.add("decision-chip-warning");
    } else if (decisionToken === "ACCEPTED") {
      decisionChip.classList.add("decision-chip-success");
    }
    decisionChip.textContent = decision;

    const metadata = document.createElement("span");
    metadata.textContent = `${requestedAt} | origin=${origin} | triggerEventId=${triggerEventId} | duplicateOf=${duplicateOfTriggerEventId} | launchedRunId=`;

    line.appendChild(decisionChip);
    line.appendChild(document.createTextNode(" "));
    const launchChip = document.createElement("span");
    launchChip.className = "decision-chip";
    const launchToken = String(item?.launchStatus || "").trim().toUpperCase();
    if (launchToken === "SUCCEEDED") {
      launchChip.classList.add("decision-chip-success");
    } else if (launchToken === "FAILED" || launchToken === "BLOCKED" || launchToken === "ABORTED") {
      launchChip.classList.add("decision-chip-error");
    }
    launchChip.textContent = `Launch: ${launchStatus}`;
    line.appendChild(launchChip);
    line.appendChild(document.createTextNode(" "));
    line.appendChild(metadata);

    if (launchedRunId !== "") {
      const runLink = document.createElement("a");
      const params = new URLSearchParams();
      params.set("from", "schedule");
      params.set("scheduleId", String(scheduleId || ""));
      if (String(scheduleListQuery || "").trim() !== "") {
        params.set("scheduleListQuery", String(scheduleListQuery || "").trim());
      }
      runLink.href = `#/runs/${encodeURIComponent(launchedRunId)}?${params.toString()}`;
      runLink.textContent = launchedRunId;
      line.appendChild(runLink);
    } else {
      line.appendChild(document.createTextNode("-"));
    }
    const launchMessage = String(item?.launchMessage || "").trim();
    if (launchMessage !== "") {
      line.title = launchMessage;
    }

    return line;
  }

  return {
    buildScheduleTriggerEventLine,
    setScheduleDetailTriggersExpanded,
  };
}
