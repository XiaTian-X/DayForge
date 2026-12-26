(() => {
    'use strict';
    const { scenarios, openScenario } = window.CompanionGrowth;
    const get = id => document.getElementById(id);
    const names = {
        start: '工作页摊开', first: '夹好第一页', half: '书签停在半程', done: '整理好目标页',
        part: '给今日卡夹一枚签', full: '今日工作页已理齐', empty: '收起今日夹签', unknown: '等待读数，收起夹签'
    };
    const gestures = { first: '理好第一页', half: '夹入半程页签', done: '摊开达标页', part: '夹好今日卡', full: '收齐今日页' };
    const poses = { start: 'ready', first: 'align', half: 'tilt', done: 'cap', part: 'align', full: 'smooth', empty: 'idle', unknown: 'notice' };
    let selected = scenarios[0];
    let index = 0;
    let readStep;

    function draw(animate) {
        const view = readStep(index, animate);
        const showGesture = view.gesture && !window.matchMedia('(prefers-reduced-motion: reduce)').matches;
        get('ribbon').getAnimations().forEach(animation => animation.cancel());
        get('subject').textContent = selected.subject;
        get('metric').textContent = view.title;
        get('value').textContent = view.value;
        get('unit').textContent = view.unit;
        get('detail').textContent = view.detail;
        get('secondary').textContent = view.secondary;
        get('parent-result').hidden = !view.result;
        get('parent-result').textContent = view.result;
        get('pose').textContent = names[view.stage];
        get('growth-art').src = 'art/cat-acting.svg#' + poses[view.stage];
        get('ribbon').className = 'ribbon ' + view.stage;
        if (showGesture) {
            get('ribbon').animate([{ transform: 'translateY(-9px)' }, { transform: 'translateY(0)' }], { duration: 300 });
        }
        get('effect').textContent = showGesture ? '本步动作 · ' + gestures[view.stage] : '当前静姿 · ' + names[view.stage];
        get('reason').textContent = view.reason;
        Array.from(get('sequence').children).forEach((li, i) => {
            const button = li.firstElementChild;
            if (i === index) button.setAttribute('aria-current', 'step');
            else button.removeAttribute('aria-current');
        });
        get('prev').disabled = index === 0;
        get('next').disabled = index === selected.frames.length - 1;
    }

    function loadScenario(id) {
        selected = scenarios.find(s => s.id === id);
        readStep = openScenario(selected);
        index = 0;
        get('sequence').replaceChildren(...selected.frames.map((frame, i) => {
            const li = document.createElement('li');
            const button = document.createElement('button');
            button.type = 'button';
            button.textContent = frame.label;
            button.addEventListener('click', () => { index = i; draw(false); });
            li.append(button);
            return li;
        }));
        draw(false);
    }

    for (const s of scenarios) get('scenario').add(new Option(s.name, s.id));
    get('scenario').addEventListener('change', e => loadScenario(e.target.value));
    get('prev').addEventListener('click', () => { if (index > 0) { index--; draw(false); } });
    get('next').addEventListener('click', () => { if (index + 1 < selected.frames.length) { index++; draw(true); } });
    loadScenario(selected.id);
})();
