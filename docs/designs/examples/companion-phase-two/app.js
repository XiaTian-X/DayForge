(function () {
  "use strict";

  const engine = window.CompanionRehearsal;
  const cast = window.CompanionCast;
  const byId = (id) => document.getElementById(id);
  const names = { reading: "阅读", stretch: "拉伸", water: "喝水" };
  const kinds = { reading: "计时 · 25 分钟试演", stretch: "普通打卡", water: "计数 · 每次一杯" };
  const timerFacts = {
    running: "本段阅读正在计时。",
    paused: "本段阅读已暂停，可以继续。",
    ended: "本段阅读已结束。"
  };
  const facts = {
    idle: "还没有发起这笔记录。",
    pending: "正在记录，等待保存结果。",
    early: "已保存在本机，正在读取进度。",
    saved: "已保存在本机。",
    saved_unread: "已保存在本机，进度暂未刷新。",
    unknown: "本次变更待核实。",
    failed: "这笔明确未写入，可以重新记录。",
    unchanged: "这次操作没有产生变更。",
    undone: "这笔记录已撤销。"
  };
  const receiptLabels = {
    saved: "确认新增",
    early: "提前回执 · 本机已存",
    readFailed: "进度读取失败",
    unknown: "结果待核实",
    failed: "明确未写入",
    unchanged: "本次无变化",
    undo: "确认已撤销"
  };
  const stageLabels = {
    focus: "守候阅读", pause: "陪伴休息", idle: "安静待机", waiting: "照看记录",
    overlap: "照看两笔", mark: "确认点记", relief: "收尾归位", answer: "就地应答", problem: "查看结果"
  };
  const shortBeats = new Set(["mark", "relief", "problem"]);
  const sourceCards = new Map();
  const receipts = new Map();
  let state = engine.initial();
  let beatTimeout;
  let speechTimeout;
  let loadedImage = "";
  let blindPair = null;
  let blindIndex = 0;

  function fact(item) {
    return item === "reading" ? timerFacts[state.timer] : facts[state.items[item].phase];
  }

  function fillCastSelect(id, options) {
    for (const { id: value, name } of options) {
      byId(id).add(new Option(name, value));
    }
  }

  function buildCard(item) {
    const card = document.createElement("article");
    card.className = "source-card";
    card.dataset.item = item;
    card.setAttribute("aria-labelledby", "title-" + item);
    const actions = item === "reading"
      ? '<button type="button" class="action primary-action" data-action="toggle-timer"></button><button type="button" class="action" data-action="end-timer" aria-label="结束阅读">结束</button>'
      : '<button type="button" class="action primary-action" data-action="admit">' + (item === "water" ? "记一杯水" : "拉伸打卡") + '</button>';
    card.innerHTML =
      '<div class="card-heading"><div class="card-identity"><span class="card-icon icon-' + item + '" aria-hidden="true"></span>' +
      '<div><h3 id="title-' + item + '">' + names[item] + '</h3><span class="source-type">' + kinds[item] + '</span></div></div>' +
      '<div class="card-actions">' + actions + '</div></div>' +
      '<p class="fact-line" id="fact-' + item + '"><span class="fact-prefix"></span><span class="fact-text"></span></p>' +
      '<div class="card-tools"><button type="button" class="text-button" data-action="ask" aria-controls="fact-' + item + '">问问伙伴 · ' + names[item] + '</button>' +
      '<button type="button" class="text-button" data-action="dismiss" aria-label="收起' + names[item] + '答复" hidden>收起</button></div>';
    if (item !== "reading") {
      const verify = document.createElement("a");
      verify.className = "text-button verify-link";
      verify.href = "#receipt-" + item;
      verify.hidden = true;
      verify.textContent = "查看记录";
      verify.setAttribute("aria-label", "查看" + names[item] + "的记录");
      verify.addEventListener("click", (event) => {
        event.preventDefault();
        receipts.get(item).select.focus();
      });
      card.querySelector(".card-tools").append(verify);
    }
    card.addEventListener("click", (event) => {
      const button = event.target.closest("button");
      if (!button || button.getAttribute("aria-disabled") === "true") return;
      switch (button.dataset.action) {
        case "toggle-timer":
          dispatch({ type: "timer", value: state.timer === "paused" ? "running" : "paused" });
          break;
        case "end-timer": dispatch({ type: "timer", value: "ended" }); break;
        case "ask": dispatch({ type: "ask", item }); break;
        case "admit": dispatch({ type: "admit", item }); break;
        case "review-undo": {
          const { select } = receipts.get(item);
          select.value = "undo";
          select.dispatchEvent(new Event("change"));
          select.focus();
          break;
        }
        case "dismiss":
          card.querySelector('[data-action="ask"]').focus();
          dispatch({ type: "dismiss" });
          break;
      }
    });
    sourceCards.set(item, card);
    byId("source-cards").append(card);
  }

  function buildReceipt(item) {
    const row = document.createElement("div");
    row.className = "receipt-row";
    row.innerHTML = '<label for="receipt-' + item + '">' + names[item] + '</label>' +
      '<select id="receipt-' + item + '" aria-label="' + names[item] + '回执" aria-describedby="proof-' + item + '"></select>' +
      '<button type="button" class="deliver" aria-label="送达' + names[item] + '回执">送达</button>' +
      '<small class="proof" id="proof-' + item + '"></small>';
    const select = row.querySelector("select");
    const send = row.querySelector("button");
    const proof = row.querySelector(".proof");
    const controls = { select, send, proof, signature: null };
    select.addEventListener("change", () => {
      send.setAttribute("aria-disabled", String(!select.value));
    });
    send.addEventListener("click", () => {
      if (!select.value || send.getAttribute("aria-disabled") === "true") return;
      dispatch({ type: select.value, item, id: state.items[item].id });
    });
    receipts.set(item, controls);
    byId("receipt-rows").append(row);
  }

  function renderReceipt(item) {
    const { phase, id } = state.items[item];
    const controls = receipts.get(item);
    const signature = phase + "/" + id;
    if (controls.signature === signature) return;
    controls.signature = signature;
    const { select, send, proof } = controls;
    // The reducer decides which receipts can apply to this exact input.
    const choices = Object.keys(receiptLabels).filter((type) => engine.step(state, { type, item, id }) !== state);
    select.replaceChildren(new Option(choices.length ? "选择回执" : "等待来源卡输入", ""));
    for (const type of choices) {
      let label = receiptLabels[type];
      if (phase === "saved" && type === "undo") label = "撤销已存事实";
      if (phase === "saved_unread" && type === "saved") label = "刷新成功";
      if (phase === "unknown") label = "核实 · " + label;
      select.add(new Option(label, type));
    }
    select.disabled = !choices.length;
    send.setAttribute("aria-disabled", "true");
    proof.textContent = id === null ? "尚无记录" : "虚构记录 #" + id + " · " + fact(item);
  }

  function renderCard(item, card) {
    const answering = state.question === item;
    card.dataset.question = String(answering);
    card.querySelector(".fact-prefix").textContent = answering ? "伙伴答" : "现态";
    card.querySelector(".fact-text").textContent = fact(item);
    card.querySelector('[data-action="ask"]').setAttribute("aria-expanded", String(answering));
    card.querySelector('[data-action="dismiss"]').hidden = !answering;
    if (item === "reading") {
      const toggle = card.querySelector('[data-action="toggle-timer"]');
      const toggleName = state.timer === "paused" ? "继续" : "暂停";
      toggle.textContent = toggleName;
      toggle.setAttribute("aria-label", toggleName + "阅读");
      for (const button of card.querySelectorAll(".action")) {
        button.setAttribute("aria-disabled", String(state.timer === "ended"));
      }
    } else {
      const { phase } = state.items[item];
      card.dataset.phase = phase;
      const action = card.querySelector(".primary-action");
      if (item === "stretch") {
        const completed = phase === "saved";
        action.dataset.action = completed ? "review-undo" : "admit";
        action.textContent = completed ? "已完成 · 撤销" : "拉伸打卡";
      }
      action.setAttribute("aria-disabled", String(["pending", "early", "unknown"].includes(phase)));
      const verify = card.querySelector(".verify-link");
      verify.hidden = phase !== "unknown" && phase !== "saved_unread";
      verify.textContent = phase === "saved_unread" ? "查看刷新入口" : "查看记录";
      verify.setAttribute("aria-label", verify.textContent + " · " + names[item]);
    }
  }

  function renderStage() {
    const personality = blindPair ? blindPair[blindIndex] : byId("personality").value;
    const pose = cast.present(byId("character").value, personality, state);
    const art = byId("cast-image");
    if (loadedImage !== pose.image) {
      loadedImage = pose.image;
      // Never show the preceding character or a success frame while loading.
      const previous = art;
      const replacement = document.createElement("img");
      replacement.id = previous.id;
      replacement.alt = "";
      replacement.width = 184;
      replacement.height = 184;
      replacement.hidden = true;
      replacement.dataset.motion = pose.motion;
      replacement.onload = () => { replacement.hidden = false; };
      replacement.src = pose.image;
      previous.replaceWith(replacement);
    } else {
      art.dataset.motion = pose.motion;
    }
    byId("stage-label").textContent = blindPair ? (blindIndex ? "乙" : "甲") : stageLabels[state.stage];
    byId("description").textContent = blindPair ? "" : pose.description;
    byId("aside").textContent = !blindPair && pose.aside ? "「" + pose.aside + "」" : "";
  }

  function render(previous) {
    sourceCards.forEach((card, item) => {
      const questionChanged = !!previous && (previous.question === item) !== (state.question === item);
      const sourceChanged = !previous || (item === "reading"
        ? previous.timer !== state.timer
        : previous.items[item] !== state.items[item]);
      if (sourceChanged || questionChanged) renderCard(item, card);
    });
    receipts.forEach((controls, item) => renderReceipt(item));
    renderStage();
  }

  function speak(message) {
    clearTimeout(speechTimeout);
    const node = byId("announcement");
    node.textContent = "";
    // Clearing between separate inquiries allows the same answer to be heard again.
    speechTimeout = setTimeout(() => { node.textContent = message; }, 95);
  }

  function announce(event, previous) {
    if (event.type === "settle") return;
    if (event.type === "reset") {
      speak("已重置试演，阅读正在计时，两张习惯卡都可以操作。");
      return;
    }
    if (event.type === "dismiss") {
      speak("已收起" + names[previous.question] + "答复。");
      return;
    }
    const item = event.type === "timer" ? "reading" : event.item;
    if (state.question && state.question !== item) return;
    if (item) speak(names[item] + "。" + fact(item));
  }

  function scheduleBeat() {
    clearTimeout(beatTimeout);
    if (!document.hidden && shortBeats.has(state.stage)) {
      beatTimeout = setTimeout(() => dispatch({ type: "settle" }), state.stage === "relief" ? 1300 : 820);
    }
  }

  function dispatch(event) {
    const previous = state;
    state = engine.step(state, event);
    if (state === previous) return;
    render(previous);
    if (previous.stage !== state.stage || previous.focus !== state.focus || event.type === "reset") scheduleBeat();
    announce(event, previous);
  }

  fillCastSelect("character", cast.characters);
  fillCastSelect("personality", cast.personalities);
  for (const item of Object.keys(names)) buildCard(item);
  for (const item of ["stretch", "water"]) buildReceipt(item);
  byId("reset").addEventListener("click", () => dispatch({ type: "reset" }));
  for (const id of ["character", "personality"]) byId(id).addEventListener("change", renderStage);
  const blindToggle = byId("blind-toggle");
  const blindButtons = [byId("blind-a"), byId("blind-b")];
  function chooseBlind(index) {
    blindIndex = index;
    blindButtons.forEach((button, i) => button.setAttribute("aria-pressed", String(i === index)));
    renderStage();
  }
  blindToggle.addEventListener("click", () => {
    const entering = !blindPair;
    const result = byId("blind-result");
    if (entering) {
      clearTimeout(speechTimeout);
      byId("announcement").textContent = "";
      blindPair = Math.random() < .5 ? ["composed", "flustered"] : ["flustered", "composed"];
      result.textContent = "";
    } else {
      const [a, b] = blindPair.map((id) => cast.personalities.find((personality) => personality.id === id).name);
      result.textContent = "刚才甲为" + a + "，乙为" + b + "。";
      speak(result.textContent);
      blindPair = null;
    }
    blindToggle.setAttribute("aria-pressed", String(entering));
    blindToggle.textContent = entering ? "退出并揭示" : "盲看动作";
    byId("casting").hidden = entering;
    byId("blind-controls").hidden = !entering;
    byId("blind-hint").hidden = !entering;
    result.hidden = entering;
    chooseBlind(0);
  });
  blindButtons.forEach((button, index) => button.addEventListener("click", () => chooseBlind(index)));
  const motionPreference = window.matchMedia("(prefers-reduced-motion: reduce)");
  function syncMotionSetting() {
    const checkbox = byId("static-mode");
    checkbox.checked = motionPreference.matches || checkbox.dataset.userChoice === "true";
    checkbox.disabled = motionPreference.matches;
    checkbox.title = motionPreference.matches ? "系统已启用减少动态" : "";
    document.body.classList.toggle("static", checkbox.checked);
  }
  byId("static-mode").addEventListener("change", (event) => {
    event.target.dataset.userChoice = String(event.target.checked);
    syncMotionSetting();
  });
  motionPreference.addEventListener("change", syncMotionSetting);
  document.addEventListener("visibilitychange", () => {
    if (!document.hidden) return;
    clearTimeout(beatTimeout);
    clearTimeout(speechTimeout);
    byId("announcement").textContent = "";
    // Skip missed acting beats when the page next becomes visible.
    state = engine.step(state, { type: "hide" });
    render();
  });
  // On a tall phone the same stage remains visible while operating lower cards.
  // Short windows and large text leave the whole viewport available to controls.
  const stagePanel = document.querySelector(".stage-panel");
  function fitPhoneStage() {
    const height = Math.ceil(stagePanel.getBoundingClientRect().height);
    const pin = window.innerWidth <= 680 && height <= window.innerHeight * .43;
    document.documentElement.classList.toggle("pin-stage", pin);
    document.documentElement.style.setProperty("--stage-height", height + "px");
  }
  new ResizeObserver(fitPhoneStage).observe(stagePanel);
  window.addEventListener("resize", fitPhoneStage);
  syncMotionSetting();
  render();
})();
