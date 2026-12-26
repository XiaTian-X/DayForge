const test = require("node:test");
const assert = require("node:assert/strict");
const { readFileSync } = require("node:fs");
const { join } = require("node:path");
const { createHash } = require("node:crypto");
const { runInNewContext } = require("node:vm");
const { characters, personalities, present } = require("./cast.js");
const { initial, step } = require("./engine.js");

function admit(state, item) {
  return step(state, { type: "admit", item });
}

function receipt(state, item, type) {
  return step(state, { type, item, id: state.items[item].id });
}

const settle = (state) => step(state, { type: "settle" });
const waiting = admit(initial(), "stretch");
const busy = admit(waiting, "water");
const marked = receipt(busy, "water", "saved");
const complete = receipt(marked, "stretch", "saved");
const relief = settle(complete);
const asked = step(busy, { type: "ask", item: "stretch" });

test("the offline classic script and CommonJS export the same repertoire", () => {
  const browser = { window: {} };
  runInNewContext(readFileSync(join(__dirname, "cast.js"), "utf8"), browser);
  const liveCast = browser.window.CompanionCast;
  assert.deepEqual(Array.from(liveCast.characters, (entry) => entry.id), ["cat", "panda"]);
  assert.deepEqual(Array.from(liveCast.personalities, (entry) => entry.name),
    ["从容", "毛躁", "俏皮", "温柔", "寡言", "害羞"]);
  assert.equal(liveCast.present("cat", "flustered", busy).image, present("cat", "flustered", busy).image);
});

test("every selected frame is a local file and every fragment resolves to a named still", () => {
  const scenes = [
    initial(), waiting, admit(initial(), "water"), busy, marked, asked, complete, relief, settle(relief),
    receipt(busy, "water", "early"), receipt(busy, "water", "failed"),
    settle(marked), receipt(admit(admit(initial(), "water"), "stretch"), "stretch", "saved"),
    step(initial(), { type: "timer", value: "paused" }), step(initial(), { type: "timer", value: "ended" })
  ];
  for (const { id: character } of characters) {
    for (const { id: personality } of personalities) {
      for (const scene of scenes) {
        const cue = present(character, personality, scene);
        assert.match(cue.image, new RegExp("^art/" + character + "-[a-z-]+\\.(svg|webp)(#[a-z-]+)?$"));
        assert.ok(cue.description && cue.motion);
        const [file, view] = cue.image.split("#");
        const image = readFileSync(join(__dirname, file));
        assert.ok(image.length > 0);
        if (view) assert.match(image.toString(), new RegExp('<view id="' + view + '" viewBox="'));
      }
    }
  }
});

test("unaltered cat frames match the revision 2 appearance manifest and the panda wave matches its original", () => {
  const original = {
    "cat-count-mark.svg": "67c76f9cf28c9190b542ed16511dfdd3df89c653648385e5249aeb8798d57a4d",
    "cat-timer-focus.svg": "24d39dafc19c8dc8d43dee1d8edbf17987b91fb791b7f5cef0617cc91bebc477",
    "cat-timer-pause.svg": "b51213c6f5fb88266b21e834a25e0dea512128b4978f8c4c43346d802437ad40",
    "cat-writing.svg": "7e60610c69391d652ab5c079d1875f29aadbdb64dd2dd1a88245d17ed0eade2b",
    "panda-mark.webp": "fb047b05cd2fb06b344e232e9fe54ed0e1476909bab87c51bf090412d88df7a9"
  };
  for (const [file, hash] of Object.entries(original)) {
    const bytes = readFileSync(join(__dirname, "art", file));
    assert.equal(createHash("sha256").update(bytes).digest("hex"), hash);
  }
});

test("the same character has distinct waiting silhouettes and closing stills for each personality", () => {
  for (const { id: character } of characters) {
    for (const scene of [busy, relief]) {
      const frames = personalities.map(({ id }) => present(character, id, scene).image);
      assert.equal(new Set(frames).size, personalities.length);
    }
    const performances = [initial(), waiting, busy, asked, marked, relief, settle(relief)];
    for (const scene of performances) {
      for (const silent of ["taciturn", "shy"]) assert.equal(present(character, silent, scene).aside, "");
    }
    const single = present(character, "flustered", waiting);
    assert.doesNotMatch(single.description + single.aside, /汗/);
    assert.equal(present(character, "composed", busy).motion, "align");
    assert.equal(present(character, "flustered", busy).motion, "fumble");
    assert.equal(present(character, "taciturn", asked).motion, "nod");
    assert.equal(present(character, "flustered", relief).motion, "wipe");
    assert.notEqual(present(character, "flustered", settle(relief)).motion, "wipe");
  }
});

test("the panda adapts prop lines to the objects visible on its own still", () => {
  for (const { id } of personalities) {
    for (const scene of [initial(), waiting, busy, asked, marked, relief]) {
      const cue = present("panda", id, scene);
      assert.doesNotMatch(cue.description + cue.aside, /铅笔|笔帽|书签|算盘|沙漏/);
    }
  }
  assert.match(present("cat", "playful", busy).aside, /书签/);
  assert.match(present("cat", "flustered", busy).aside, /笔/);
});

test("an early count proof withdraws the busy cue and never draws the bead or waves", () => {
  for (const start of [admit(initial(), "water"), busy]) {
    const early = receipt(start, "water", "early");
    for (const { id: character } of characters) {
      for (const { id } of personalities) {
        const cue = present(character, id, early);
        assert.equal(cue.motion, "still");
        assert.match(cue.description, /喝水卡/);
        assert.doesNotMatch(cue.description + cue.aside, /都在等|正在写|挥|拨|擦汗|妥了/);
        assert.doesNotMatch(cue.image, /mark|writing|wipe/);
      }
      assert.equal(present(character, "composed", receipt(early, "water", "saved")).motion, "mark");
    }
  }
});

test("a partial mark belongs to the visible result, and another receipt cannot steal an answer", () => {
  for (const { id: character } of characters) {
    const partial = present(character, "flustered", marked);
    assert.equal(partial.motion, "mark");
    assert.match(partial.description, /喝水.*汗还在/);
    assert.doesNotMatch(partial.image, /wipe/);
    // The background receipt arrives before this mark has left the stage.
    for (const result of ["saved", "failed", "unknown", "unchanged", "undo"]) {
      const otherReturned = receipt(marked, "stretch", result);
      assert.deepEqual(present(character, "flustered", otherReturned), partial);
    }
    const interrupted = receipt(asked, "water", "saved");
    const ownReceipt = receipt(interrupted, "stretch", "saved");
    for (const { id } of personalities) {
      const answer = present(character, id, asked);
      assert.match(answer.description, /拉伸卡/);
      assert.deepEqual(present(character, id, interrupted), answer);
      assert.deepEqual(present(character, id, ownReceipt), answer);
    }
  }
});

test("unknown, failed, unchanged, undone and a saved count with unread progress never prompt a wave or wipe", () => {
  for (const problem of ["unknown", "failed", "unchanged", "undo", "readFailed"]) {
    const source = problem === "readFailed" ? receipt(busy, "water", "early") : busy;
    const issue = receipt(source, "water", problem);
    assert.equal(issue.stage, "problem");
    const finished = receipt(issue, "stretch", "saved");
    for (const { id: character } of characters) {
      for (const scene of [issue, finished, settle(finished)]) {
        const cue = present(character, "flustered", scene);
        assert.notEqual(cue.motion, "wipe");
        assert.doesNotMatch(cue.aside, /可算|妥了/);
      }
      const cue = present(character, "flustered", issue);
      assert.match(cue.description, /喝水卡/);
      assert.doesNotMatch(cue.image, /mark|wipe/);
      assert.equal(cue.aside, "");
    }
  }
});

test("the closing beat releases into the current timer posture, including a same-session pause", () => {
  for (const timer of ["running", "paused", "ended"]) {
    const changed = step(marked, { type: "timer", value: timer });
    const closing = settle(receipt(changed, "stretch", "saved"));
    const resting = settle(closing);
    for (const { id: character } of characters) {
      assert.equal(present(character, "flustered", closing).motion, "wipe");
      const cue = present(character, "flustered", resting);
      assert.equal(cue.motion, "still");
      if (timer === "paused") assert.match(cue.description, /垫/);
      if (timer === "running") assert.match(cue.description, /陪读|阅读卡/);
      if (timer === "ended") assert.doesNotMatch(cue.description, /沙漏|垫|陪读|守候/);
    }
  }
});
