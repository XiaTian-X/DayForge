const assert = require("node:assert/strict");
const { readFileSync } = require("node:fs");
const { test } = require("node:test");
const vm = require("node:vm");
const { initial, step } = require("./engine.js");

const admit = (state, item) => step(state, { type: "admit", item });
const ask = (state, item) => step(state, { type: "ask", item });
const settle = state => step(state, { type: "settle" });
const timer = (state, value) => step(state, { type: "timer", value });
const reply = (state, item, type) => step(state, { type, item, id: state.items[item].id });

function assertPose(state, stage, focus = null) {
  assert.deepEqual([state.stage, state.focus], [stage, focus]);
}

function both(first = "stretch", second = "water") {
  return admit(admit(initial(), first), second);
}

test("the offline classic script exposes the same two entry points", () => {
  const context = { window: {} };
  vm.runInNewContext(readFileSync(require.resolve("./engine.js"), "utf8"), context);
  const api = context.window.CompanionRehearsal;
  assert.deepEqual(Object.keys(api).sort(), ["initial", "step"]);
  const state = api.step(api.initial(), { type: "admit", item: "stretch" });
  assertPose(state, "waiting", "stretch");
});

test("a static pose and an unresolved input survive any number of stage cues", () => {
  const original = initial();
  assert.equal(original.timer, "running");
  assertPose(original, "focus");
  assert.equal(settle(original), original);
  const pending = admit(original, "stretch");
  assert.deepEqual(original.items.stretch, { phase: "idle", id: null });
  assertPose(pending, "waiting", "stretch");
  assert.equal(admit(pending, "stretch"), pending);
  assert.equal(settle(settle(pending)), pending);
  assert.equal(reply(pending, "stretch", "early"), pending);
  const saved = reply(pending, "stretch", "saved");
  assertPose(saved, "mark", "stretch");
  assert.equal(reply(saved, "stretch", "saved"), saved);
  assertPose(settle(saved), "focus");
  assert.equal(settle(saved).closureCount, 0);
});

test("an early water receipt changes only the water card and keeps the final input outstanding", () => {
  const pair = both();
  const early = reply(pair, "water", "early");
  assert.deepEqual(early, { ...pair, items: { ...pair.items, water: { phase: "early", id: pair.items.water.id } } });
  assert.equal(admit(early, "water"), early);
  for (const type of ["early", "unknown", "failed", "unchanged", "undo"]) {
    assert.equal(reply(early, "water", type), early);
  }
  const stretchSaved = reply(early, "stretch", "saved");
  assertPose(stretchSaved, "waiting", "water");
  assert.equal(settle(stretchSaved), stretchSaved);
  const marked = reply(stretchSaved, "water", "saved");
  assertPose(marked, "mark", "water");
  assert.equal(reply(marked, "water", "early"), marked);
  const relief = settle(marked);
  assertPose(relief, "relief");
  assert.equal(relief.closureCount, 1);
  assert.equal(reply(relief, "water", "saved"), relief);
});

test("a failed progress read ends the water wait without losing local proof or gaining an action", () => {
  for (const stretchFirst of [false, true]) {
    let state = reply(both(), "water", "early");
    const waterId = state.items.water.id;
    if (stretchFirst) state = reply(state, "stretch", "saved");
    state = reply(state, "water", "readFailed");
    assert.deepEqual(state.items.water, { phase: "saved_unread", id: waterId });
    assertPose(state, "problem", "water");
    for (const type of ["readFailed", "early", "unknown", "failed", "unchanged", "undo"]) {
      assert.equal(reply(state, "water", type), state);
    }
    state = settle(state);
    if (stretchFirst) {
      assertPose(state, "focus");
    } else {
      assertPose(state, "waiting", "stretch");
    }
    const quietState = state;
    state = reply(state, "water", "saved");
    assert.deepEqual(state, { ...quietState, items: { ...quietState.items, water: { phase: "saved", id: waterId } } });
    if (!stretchFirst) state = reply(state, "stretch", "saved");
    state = settle(state);
    assertPose(state, "focus");
    assert.equal(state.closureCount, 0);
  }
});

test("read failure needs matching early water proof and an old command cannot update a new card", () => {
  let state = both();
  assert.equal(reply(state, "stretch", "readFailed"), state);
  assert.equal(reply(state, "water", "readFailed"), state);
  state = reply(state, "water", "early");
  const waterId = state.items.water.id;
  assert.equal(step(state, { type: "readFailed", item: "water", id: state.items.stretch.id }), state);
  state = reply(ask(state, "stretch"), "water", "readFailed");
  assertPose(state, "answer", "stretch");
  assert.equal(state.items.water.phase, "saved_unread");
  state = admit(state, "water");
  assert.notEqual(state.items.water.id, waterId);
  for (const type of ["saved", "readFailed", "undo"]) {
    assert.equal(step(state, { type, item: "water", id: waterId }), state);
  }
  state = settle(reply(reply(state, "water", "saved"), "stretch", "saved"));
  assert.equal(state.closureCount, 0);
});

for (const [older, newer] of [["stretch", "water"], ["water", "stretch"]]) {
  for (const olderFirst of [true, false]) {
    const [first, last] = olderFirst ? [older, newer] : [newer, older];
    test(`${older} then ${newer}, ${first} replies first, closes exactly once`, () => {
      let state = both(older, newer);
      assertPose(state, "overlap", newer);
      assert.equal(admit(state, newer), state);
      state = reply(state, first, "saved");
      assertPose(state, olderFirst ? "waiting" : "mark", olderFirst ? newer : first);
      state = settle(state);
      assertPose(state, "waiting", last);
      assert.equal(state.closureCount, 0);
      state = reply(state, last, "saved");
      assertPose(state, "mark", last);
      state = settle(state);
      assertPose(state, "relief");
      assert.equal(state.closureCount, 1);
      state = settle(settle(state));
      assertPose(state, "focus");
      assert.equal(state.closureCount, 1);
    });
  }
}

test("the question stays with its named source when either receipt or a timer update arrives", () => {
  for (const source of ["stretch", "water", "reading"]) {
    for (const [first, last] of [["water", "stretch"], ["stretch", "water"]]) {
      let state = ask(both(), source);
      state = timer(state, "paused");
      state = reply(state, first, "saved");
      assertPose(state, "answer", source);
      assert.equal(state.items[first].phase, "saved");
      assert.equal(state.items[last].phase, "pending");
      state = reply(ask(state, source), last, "saved");
      assertPose(state, "answer", source);
      assert.equal(state.items[last].phase, "saved");
      assert.equal(state.question, source);
      assert.equal(settle(state), state);
      state = step(state, { type: "dismiss" });
      assertPose(state, "pause");
      assert.equal(settle(state), state);
      assert.equal(state.closureCount, 0);
    }
  }
});

test("a rejected input leaves the question open, an admitted input takes over", () => {
  let state = ask(admit(initial(), "stretch"), "reading");
  assert.equal(admit(state, "stretch"), state);
  state = admit(state, "water");
  assert.equal(state.question, null);
  assertPose(state, "overlap", "water");
  state = reply(ask(state, "stretch"), "water", "saved");
  assertPose(step(state, { type: "dismiss" }), "waiting", "stretch");
});

test("a short action returns to the latest reading state, including a session that ended", () => {
  for (const [value, stage] of [["paused", "pause"], ["ended", "idle"], ["running", "focus"]]) {
    let state = reply(admit(timer(initial(), "paused"), "water"), "water", "saved");
    state = timer(state, value);
    assertPose(state, "mark", "water");
    state = settle(state);
    assertPose(state, stage);
    assert.equal(settle(state), state);
  }
});

test("unknown, failed, unchanged and undone each disqualify the group in either order", () => {
  for (const [type, phase] of [["unknown", "unknown"], ["failed", "failed"], ["unchanged", "unchanged"], ["undo", "undone"]]) {
    for (const problemFirst of [true, false]) {
      let state = both();
      if (problemFirst) {
        state = reply(state, "water", type);
        assertPose(state, "problem", "water");
        state = settle(state);
        assertPose(state, "waiting", "stretch");
        state = reply(state, "stretch", "saved");
      } else {
        state = reply(state, "stretch", "saved");
        state = reply(state, "water", type);
      }
      assert.equal(state.items.stretch.phase, "saved");
      assert.equal(state.items.water.phase, phase);
      state = settle(state);
      assertPose(state, "focus");
      assert.equal(state.closureCount, 0);
    }
  }
});

test("verification resolves the original unknown without admitting a retry or earning a mark", () => {
  let state = reply(both(), "water", "unknown");
  assert.equal(admit(state, "water"), state);
  const originalId = state.items.water.id;
  state = reply(state, "water", "saved");
  assert.deepEqual(state.items.water, { phase: "saved", id: originalId });
  assertPose(state, "waiting", "stretch");
  state = settle(reply(state, "stretch", "saved"));
  assert.equal(state.closureCount, 0);
  assertPose(state, "focus");
});

test("a third input before the final result joins the group, including a disqualifying input", () => {
  for (const [thirdResult, expectedCount] of [["saved", 1], ["undo", 0]]) {
    let state = reply(both(), "stretch", "saved");
    const firstId = state.items.stretch.id;
    state = admit(state, "stretch");
    assert.notEqual(state.items.stretch.id, firstId);
    assert.equal(step(state, { type: "saved", id: firstId, item: "stretch" }), state);
    state = reply(state, "water", "saved");
    assertPose(state, "waiting", "stretch");
    assert.equal(settle(state), state);
    state = settle(reply(state, "stretch", thirdResult));
    assert.equal(state.closureCount, expectedCount);
    assertPose(state, expectedCount ? "relief" : "focus");
  }
  let state = reply(both(), "water", "failed");
  state = admit(state, "water");
  state = reply(reply(state, "water", "saved"), "stretch", "saved");
  assert.equal(settle(state).closureCount, 0);
});

test("a second receipt cannot change the drawing of a mark already on screen", () => {
  const mark = reply(both(), "water", "saved");
  assertPose(mark, "mark", "water");
  assert.equal(mark.markWhileBusy, true);
  for (const type of ["saved", "unknown", "failed", "unchanged", "undo"]) {
    const state = reply(mark, "stretch", type);
    assertPose(state, "mark", "water");
    assert.equal(state.markWhileBusy, true);
    assert.equal(settle(state).markWhileBusy, false);
  }
  const single = reply(admit(initial(), "water"), "water", "saved");
  assertPose(single, "mark", "water");
  assert.equal(single.markWhileBusy, false);
});

test("a new input, question or confirmed reversal can interrupt an undrawn closing pose", () => {
  const bothSaved = reply(reply(both(), "water", "saved"), "stretch", "saved");
  assertPose(bothSaved, "mark", "water");
  assert.equal(bothSaved.closureCount, 0);
  let state = admit(bothSaved, "stretch");
  assertPose(state, "waiting", "stretch");
  assert.equal(settle(reply(state, "stretch", "saved")).closureCount, 0);
  state = step(ask(bothSaved, "reading"), { type: "dismiss" });
  assert.equal(settle(state).closureCount, 0);
  state = reply(bothSaved, "stretch", "undo");
  assert.equal(state.items.stretch.phase, "undone");
  assert.equal(settle(state).closureCount, 0);
});

test("reversing a saved member before its partner finishes preserves both facts", () => {
  let state = reply(both(), "water", "saved");
  state = reply(state, "water", "undo");
  assert.equal(reply(state, "water", "saved"), state);
  state = reply(state, "stretch", "saved");
  assert.deepEqual([state.items.stretch.phase, state.items.water.phase], ["saved", "undone"]);
  assert.equal(settle(state).closureCount, 0);
});

test("hiding drops an undrawn beat or question while preserving current cards and timer", () => {
  let state = timer(both(), "paused");
  state = reply(reply(state, "stretch", "saved"), "water", "saved");
  assert.equal(state.closurePending, true);
  const hidden = step(state, { type: "hide" });
  assert.equal(hidden.items, state.items);
  assertPose(hidden, "pause");
  assert.equal(settle(hidden).closureCount, 0);
  state = ask(admit(hidden, "stretch"), "reading");
  state = step(state, { type: "hide" });
  assert.equal(state.question, null);
  assertPose(state, "waiting", "stretch");
  assert.equal(state.items.water.phase, "saved");
});

test("receipts for a group spanning a visibility change settle the cards without replaying any gesture", () => {
  for (const [first, last] of [["water", "stretch"], ["stretch", "water"]]) {
    for (const firstBeforeHide of [true, false]) {
      let state = reply(both(), "water", "early");
      if (firstBeforeHide) state = reply(state, first, "saved");
      state = step(timer(state, "paused"), { type: "hide" });
      if (!firstBeforeHide) {
        state = reply(state, first, "saved");
        assertPose(state, "waiting", last);
      }
      state = reply(state, last, "saved");
      assertPose(state, "pause");
      assert.deepEqual([state.items.stretch.phase, state.items.water.phase], ["saved", "saved"]);
      assert.equal(settle(state).closureCount, 0);

      state = admit(admit(state, "water"), "stretch");
      assertPose(state, "overlap", "stretch");
      state = settle(reply(reply(state, "stretch", "saved"), "water", "saved"));
      assertPose(state, "relief");
      assert.equal(state.closureCount, 1);
    }
  }
});

test("a new visible input cannot recruit a prior visit's outstanding card", () => {
  const hidden = step(admit(initial(), "stretch"), { type: "hide" });
  let state = admit(hidden, "water");
  assertPose(state, "waiting", "water");
  state = reply(state, "water", "saved");
  assertPose(state, "mark", "water");
  assert.equal(state.markWhileBusy, false);
  state = reply(state, "stretch", "saved");
  assertPose(state, "mark", "water");
  state = settle(state);
  assertPose(state, "focus");
  assert.equal(state.closureCount, 0);

  // Water belongs to the new visit and can join its own new stretch input.
  state = reply(admit(hidden, "water"), "stretch", "saved");
  state = admit(state, "stretch");
  assertPose(state, "overlap", "stretch");
  state = settle(reply(reply(state, "water", "saved"), "stretch", "saved"));
  assertPose(state, "relief");
  assert.equal(state.closureCount, 1);
});

test("the wrong item, missing ids, stale ids and a prior rehearsal cannot replace current facts", () => {
  let state = both();
  const oldId = state.items.water.id;
  assert.equal(step(state, { type: "saved", item: "stretch", id: oldId }), state);
  assert.equal(step(state, { type: "saved", item: "water" }), state);
  state = step(reply(state, "water", "early"), { type: "reset" });
  assertPose(state, "focus");
  assert.equal(state.items.water.id, null);
  state = admit(state, "water");
  assert.notEqual(state.items.water.id, oldId);
  for (const type of ["early", "readFailed", "saved", "undo", "unknown", "failed", "unchanged"]) {
    assert.equal(step(state, { type, item: "water", id: oldId }), state);
  }
});
