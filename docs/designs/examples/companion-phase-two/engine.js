// A rehearsal advances only when given a fictional input, receipt or stage cue.
(function () {
  "use strict";

  function initial() {
    return {
      timer: "running",
      items: {
        stretch: { phase: "idle", id: null },
        water: { phase: "idle", id: null }
      },
      question: null,
      stage: "focus",
      focus: null,
      markWhileBusy: false,
      closureCount: 0,
      nextId: 1,
      visitStartId: 1,
      // null outside a group. A disqualifying receipt stays with the group
      // even when a new input replaces that member's visible card.
      groupEligible: null,
      closurePending: false
    };
  }

  function isItem(item) {
    return item === "water" || item === "stretch";
  }

  function awaitingResult(item) {
    return item.phase === "pending" || item.phase === "early";
  }

  function pose(state, stage, focus) {
    if (state.stage === stage && state.focus === focus) return state;
    // The other card can settle mid-gesture. Keep this mark's drawing until
    // the gesture itself ends so a late receipt cannot replay its movement.
    const markWhileBusy = stage === "mark" && Object.values(state.items).some(
      item => item.id >= state.visitStartId && awaitingResult(item)
    );
    return { ...state, stage, focus, markWhileBusy };
  }

  function followCurrent(state) {
    const { stretch, water } = state.items;
    if (awaitingResult(stretch) && awaitingResult(water)) {
      const bothInVisit = Math.min(stretch.id, water.id) >= state.visitStartId;
      return pose(state, bothInVisit ? "overlap" : "waiting", stretch.id > water.id ? "stretch" : "water");
    }
    if (awaitingResult(stretch)) return pose(state, "waiting", "stretch");
    if (awaitingResult(water)) return pose(state, "waiting", "water");
    const timerStage = { running: "focus", paused: "pause", ended: "idle" };
    return pose(state, timerStage[state.timer], null);
  }

  function admit(state, item) {
    if (!isItem(item)) return state;
    const previous = state.items[item];
    // An uncertain write can only be verified under its existing identity.
    if (awaitingResult(previous) || previous.phase === "unknown") return state;
    const other = item === "stretch" ? state.items.water : state.items.stretch;
    return followCurrent({
      ...state,
      items: { ...state.items, [item]: { phase: "pending", id: state.nextId } },
      nextId: state.nextId + 1,
      question: null,
      groupEligible: awaitingResult(other) && other.id >= state.visitStartId ? (state.groupEligible ?? true) : null,
      closurePending: false
    });
  }

  function receipt(state, { type, item, id }) {
    if (!isItem(item)) return state;
    const previous = state.items[item];
    if (id == null || previous.id !== id) return state;

    if (type === "early") {
      if (item !== "water" || previous.phase !== "pending") return state;
      return { ...state, items: { ...state.items, water: { phase: "early", id } } };
    }
    if (type === "readFailed" && previous.phase !== "early") return state;
    const verifying = previous.phase === "unknown" || previous.phase === "saved_unread";
    switch (previous.phase) {
      case "pending":
        break;
      case "early":
        // The original command already proved an addition. A contradictory
        // reply to that command cannot retract the fact.
        if (type !== "saved" && type !== "readFailed") return state;
        break;
      case "saved_unread":
        if (type !== "saved") return state;
        break;
      case "unknown":
        if (type === "unknown") return state;
        break;
      case "saved":
        // Here undo represents a separately confirmed reversal of this
        // visible fact, rather than a second outcome of the original write.
        if (type !== "undo") return state;
        break;
      default:
        return state;
    }

    const phase = { undo: "undone", readFailed: "saved_unread" }[type] ?? type;
    const items = { ...state.items, [item]: { phase, id } };
    const waiting = awaitingResult(items.stretch) || awaitingResult(items.water);
    const stillEligible = state.groupEligible === true && phase === "saved" && !verifying;
    const next = {
      ...state,
      items,
      groupEligible: waiting && state.groupEligible !== null ? stillEligible : null,
      closurePending: !waiting && stillEligible && !state.question
    };
    if (state.question) return next;
    // An older visit may still resolve its original card. Never replay its
    // mark after returning or interrupt a newer card's in-progress gesture.
    if (id < state.visitStartId) {
      return ["overlap", "waiting"].includes(state.stage) ? followCurrent(next) : next;
    }
    if (verifying) {
      return state.stage === "problem" && state.focus === item ? followCurrent(next) : next;
    }

    if (state.focus === item || (!waiting && state.focus === null)) {
      return pose(next, phase === "saved" ? "mark" : "problem", item);
    }
    // The earlier input finished behind a newer one. Keep any visible beat on
    // that newer card. In an overlap the remaining card now stands alone.
    return state.stage === "overlap" ? followCurrent(next) : next;
  }

  function step(state, event) {
    switch (event.type) {
      case "admit":
        return admit(state, event.item);
      case "early":
      case "readFailed":
      case "saved":
      case "unknown":
      case "failed":
      case "unchanged":
      case "undo":
        return receipt(state, event);
      case "ask":
        if (!isItem(event.item) && event.item !== "reading") return state;
        return pose({ ...state, question: event.item, closurePending: false }, "answer", event.item);
      case "dismiss":
        return state.question ? followCurrent({ ...state, question: null }) : state;
      case "hide":
        return followCurrent({
          ...state, question: null, closurePending: false, groupEligible: null,
          visitStartId: state.nextId
        });
      case "timer": {
        if (!["running", "paused", "ended"].includes(event.value) || state.timer === event.value) return state;
        const next = { ...state, timer: event.value };
        return ["focus", "pause", "idle"].includes(state.stage) ? followCurrent(next) : next;
      }
      case "settle":
        if (state.closurePending) {
          return pose({ ...state, closurePending: false, closureCount: state.closureCount + 1 }, "relief", null);
        }
        return ["mark", "relief", "problem"].includes(state.stage) ? followCurrent(state) : state;
      case "reset":
        return { ...initial(), nextId: state.nextId, visitStartId: state.nextId };
      default:
        return state;
    }
  }

  const api = { initial, step };
  if (typeof window !== "undefined") window.CompanionRehearsal = api;
  if (typeof module !== "undefined" && module.exports) module.exports = api;
})();
