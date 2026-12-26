// Local rehearsal direction. Each image fragment selects one named, static SVG view.
(function () {
  "use strict";

  const characters = [
    { id: "cat", name: "小猫记录员" },
    { id: "panda", name: "小熊猫记录员" }
  ];
  const faces = {
    composed: {
      name: "从容",
      overlap: ["align", ["把铅笔理直，稳稳压住手边的本子。", "两爪摆正，端端坐在两张卡边。"], "嗯，我照看着。"],
      answer: ["notice", "抬起头，视线落在这张卡上。", "嗯，我在听。"],
      relief: ["cap", ["把铅笔平放在合起的本子旁，两肩这才松下来。", "两爪交叠放好，肩膀松下来。"], "妥了。"]
    },
    flustered: {
      name: "毛躁",
      overlap: ["fumble", ["一爪去耳边找笔，一爪扶住歪过去的本子，额角冒了汗。", "一只爪子摸到脸颊，另一只忙往回收，额角冒了汗。"], ["来了！……哦，笔在这儿！", "来了！……哎，我站稳了。"]],
      answer: ["notice", "赶紧停下手，抬头去看这张卡。", "在呢！"],
      relief: ["wipe", "垮下肩膀，用空出来的爪子抹了一把额头。", "呼——可算能擦把汗了！"]
    },
    playful: {
      name: "俏皮",
      overlap: ["tilt", ["歪着头，朝本子里露出来的绿书签眨眼。", "歪着脑袋，两耳俏皮地偏向一边。"], ["书签，帮我守着这页。", "耳朵竖好，咱们一起听。"]],
      answer: ["tilt", "把头一偏，耳朵转向这张卡。", "这里，这里。"],
      relief: ["tap", ["伸爪轻碰绿书签，像和它击了个掌。", "一只爪子轻碰脸颊，笑着歪了歪头。"], ["辛苦啦，小书签。", "嘿，喘口气。"]]
    },
    gentle: {
      name: "温柔",
      overlap: ["cradle", ["用爪子轻轻托住本子，把位置留给另一页。", "低下头，把两爪轻轻拢在身前。"], "别急，我陪着。"],
      answer: ["cradle", "微微侧过身来，给这张卡留出位置。", "嗯，你想看这里呀。"],
      relief: ["smooth", ["把封面轻轻抚平，安静地朝你笑了一下。", "慢慢放下爪子，朝你安静地笑了一下。"], ""]
    },
    taciturn: {
      name: "寡言",
      overlap: ["nod", ["一爪稳住封面，低头凝神看着眼前的卡。", "两爪端稳，低头凝神看着眼前的卡。"], ""],
      answer: ["nod", "朝这张卡点了一下头。", ""],
      relief: ["closed", ["爪子在合起的封面上安稳地停了一拍。", "两爪安稳地停在膝前。"], ""]
    },
    shy: {
      name: "害羞",
      overlap: ["peek", "把脸稍稍藏到肩后，侧着头看最近的卡。", ""],
      answer: ["peek", "先侧过脸，再朝这张卡偷偷看去。", ""],
      relief: ["reappear", "从肩后慢慢探出头来，爪子也放下了。", ""]
    }
  };
  const personalities = Object.entries(faces).map(([id, face]) => ({ id, name: face.name }));
  const motions = {
    align: "align", fumble: "fumble", tilt: "tilt", cradle: "cradle", nod: "nod", peek: "peek",
    notice: "tilt", cap: "settle", wipe: "wipe", tap: "tilt", smooth: "cradle",
    closed: "settle", reappear: "peek"
  };
  const names = { reading: "阅读", stretch: "拉伸", water: "喝水" };

  function present(characterId, personalityId, state) {
    const cat = characterId !== "panda";
    const character = cat ? "cat" : "panda";
    const face = faces[personalityId] || faces.composed;
    const { stage, question, focus, timer, items } = state;
    const label = names[focus];
    const target = items[focus];
    const other = focus === "water" ? items.stretch : items.water;

    function view(pose, description, aside = "", motion = "still") {
      return { image: "art/" + character + "-acting.svg#" + pose, description, aside, motion };
    }

    function directed([pose, description, aside]) {
      const select = (line) => Array.isArray(line) ? line[cat ? 0 : 1] : line;
      return view(pose, select(description), select(aside), motions[pose]);
    }

    if (names[question]) {
      const cue = directed(face.answer);
      return { ...cue, description: cue.description.replace("这张卡", names[question] + "卡") };
    }

    if (stage === "relief" && state.closureCount > 0 &&
        items.stretch.phase === "saved" && items.water.phase === "saved") {
      return directed(face.relief);
    }

    if (stage === "mark" && target?.phase === "saved") {
      // Keep this still until the current mark leaves the stage. A receipt
      // delivered on the other card must not select a second marking image.
      if (state.markWhileBusy && personalityId === "flustered") {
        const pose = cat ? "partial-" + focus : "partial";
        const action = cat ? (focus === "water" ? "拨了一下珠子" : "在本子上落了一笔") : "低头点了一下";
        return view(pose, "朝" + label + "卡" + action + "，额角的汗还在。", "", "mark");
      }
      const image = cat ? (focus === "water" ? "cat-count-mark.svg" : "cat-writing.svg") : "panda-mark.webp";
      const action = cat ? (focus === "water" ? "拨了一下算盘珠。" : "在本子上添了一笔。") : "举爪挥了一下。";
      return { image: "art/" + image, description: label + "这笔有了结果，它" + action, aside: "", motion: "mark" };
    }

    if (stage === "problem" && target) {
      return view("notice", "收住动作，给" + label + "卡上的说明留出位置。");
    }

    if (stage === "overlap" && items.stretch.phase === "pending" && items.water.phase === "pending") {
      return directed(face.overlap);
    }

    if (stage === "waiting" || stage === "overlap") {
      if (target?.phase === "early") {
        return view("notice", "收回爪子，目光停在" + label + "卡上。");
      }
      if (target?.phase === "pending") {
        if (state.groupEligible === true && other.phase === "saved" && personalityId === "flustered") {
          return view("fumble", "额角还带着汗，又稳住了爪子，照看" + label + "这笔。");
        }
        if (cat && focus === "water") {
          return view("wait-water", "望着喝水卡，爪子停在算盘边，珠子还在原处。");
        }
        return view("ready", cat ? "扶住本子，笔尖停在纸页上方。" : "微微前倾，朝" + label + "卡等着。");
      }
    }

    if (timer === "paused") {
      return cat
        ? { image: "art/cat-timer-pause.svg", description: "蜷在垫上，尾巴贴着身侧。", aside: "", motion: "still" }
        : view("pause", "坐回垫上，低下头，肩膀静静垂着。");
    }
    if (timer === "running") {
      return cat
        ? { image: "art/cat-timer-focus.svg", description: "坐在沙漏旁，静静陪读。", aside: "", motion: "still" }
        : view("focus", "端坐在阅读卡旁，安静守候。");
    }
    return view("idle", "收回目光，安静坐好。");
  }

  const api = { personalities, characters, present };
  if (typeof window !== "undefined") window.CompanionCast = api;
  if (typeof module !== "undefined" && module.exports) module.exports = api;
})();
