// Each frame is a synthetic, already-published read model for the design rehearsal.
(() => {
    'use strict';

    const scope = 'water/round-1';
    const day = '2026-12-03';

    function challenge(days, cups, extra = {}) {
        return { kind: 'challenge', scope, target: 4, days, cups, ...extra };
    }

    function reading(days, dailyStatus) {
        return { kind: 'challenge', scope: 'reading/round-1', target: 4, days, reading: dailyStatus };
    }

    function parent(children, extra = {}) {
        return { kind: 'parent', scope: 'reading-plan', day, children, calendarDay: 7, result: null, ...extra };
    }

    function frame(label, snapshot, reason, proof = null) {
        return { label, snapshot, reason, proof };
    }

    const localDay = { kind: 'newDays', scope, dates: [day] };
    const scenarios = [
        {
            id: 'water', name: '跨过半程后撤回', subject: '四日饮水挑战',
            frames: [
                frame('起点', challenge(1, 7), '本轮已有一个达标日。今天还差一杯才达到八杯。'),
                frame('新增一杯', challenge(2, 8), '这一杯让今天从未达标变为达标，本轮第一次跨过半程。', localDay),
                frame('再记一杯', challenge(2, 9), '今天仍是同一个达标日。原卡增加一杯，书签停在原处。'),
                frame('撤回两杯', challenge(1, 7), '原命令撤销后的读数回到七杯。书签随当前事实退回。'),
                frame('重新达标', challenge(2, 8), '今天再次达标。书签回到先前到达过的半程位置。', localDay)
            ]
        },
        {
            id: 'merge', name: '昨天的补录同时到达', subject: '四日饮水挑战',
            frames: [
                frame('起点', challenge(1, 0), '今天还没有记录；昨天停在七杯。'),
                frame('本机记一杯', challenge(1, 1), '原命令已在本机保存。今天只到一杯。'),
                frame('昨天补齐', challenge(2, 1), '另一设备补齐的是昨天。显示最新进度，本机这杯没有促成半程。')
            ]
        },
        {
            id: 'round-unknown', name: '旧记录暂时查不到轮次', subject: '四日饮水挑战',
            frames: [
                frame('轮次待核实', challenge(1, 7, { scope: null }), '原卡可以读到今天的七杯。暂时查不到是哪一轮，先收起挑战书签。'),
                frame('本机已记一杯', challenge(2, 8, { scope: null }), '这杯已经保存。今天的杯数更新，挑战进度仍待核实。'),
                frame('轮次查明', challenge(2, 8), '现在可以确认是这一轮，书签静静放到半程。')
            ]
        },
        {
            id: 'restart', name: '达标后另开新轮', subject: '四日饮水挑战',
            frames: [
                frame('差一天', challenge(3, 7), '原轮已达标三天。'),
                frame('达标', challenge(4, 8), '本机这一杯让第四天达标。结束或继续追踪由原目标决定。', localDay),
                frame('确认新轮', challenge(0, 0, { scope: 'water/round-2' }), '已通过原业务完成并重新挑战。新轮单独计数，今天的目标仍为八杯。'),
                frame('旧结果迟到', challenge(0, 0, { scope: 'water/round-2' }), '原轮的回执不能移动新轮的书签。', localDay)
            ]
        },
        {
            id: 'timer', name: '一分钟专注正常结算', subject: '四日阅读挑战',
            frames: [
                frame('计时中', reading(1, '今日已结算 0 秒，门槛 60 秒'), '读数在走。这一段仍未结算。'),
                frame('倒计时归零', reading(1, '正在核实本次结束'), '需要等这次停止记录和业务日读数一同确认。'),
                frame('终态与日读数就绪', reading(2, '今日已结算 60 秒，门槛 60 秒'), '同一段专注已存入本日，今天由未达标变为达标。', { kind: 'newDays', scope: 'reading/round-1', dates: [day] }),
                frame('重复交付', reading(2, '今日已结算 60 秒，门槛 60 秒'), '还是同一段，页签位置保留，只收过一次。')
            ]
        },
        {
            id: 'timer-policy', name: '途中调整每日时长', subject: '四日阅读挑战',
            frames: [
                frame('启动一分钟', reading(1, '今日已结算 0 秒，门槛 60 秒'), '原轮只有一个已达标日，那一天已结算至少五分钟。'),
                frame('日门槛改为五分钟', reading(1, '今日已结算 0 秒，门槛 300 秒'), '已启动的会话仍按一分钟结束。工作页读取新发布的日门槛。'),
                frame('原会话结束', reading(1, '今日已结算 60 秒，门槛 300 秒'), '这一分钟已保存。当天累计未达五分钟，本轮书签保持原位。')
            ]
        },
        {
            id: 'incomplete', name: '目标有一项尚未读全', subject: '阅读计划',
            frames: [
                frame('读取中', parent({ note: true, reading: null }), '读书的资格尚未查明。保留已知的笔记结果，暂缓显示今日比例。'),
                frame('读数齐全', parent({ note: true, reading: false }), '今天的笔记已完成，读书仍未完成。现在可以确认分母是二。'),
                frame('读书完成', parent({ note: true, reading: true }), '同一批子项中，读书由未完成变为完成。今天可以收齐工作页。', { kind: 'child', scope: 'reading-plan', child: 'reading' }),
                frame('查看父目标', parent({ note: true, reading: true }), '即使到了第七天且今日全齐，父目标的最终结果仍要由独立来源确认。')
            ]
        },
        {
            id: 'membership', name: '子项范围发生变化', subject: '阅读计划',
            frames: [
                frame('起点', parent({ note: true, reading: false }), '今日两项，只有笔记已完成。'),
                frame('换入已完成项', parent({ note: true, review: true }), '合资格子项仍是两项，但成员换了。显示 2/2，省略全齐动作。'),
                frame('换日', parent({}, { day: '2026-12-04', calendarDay: 8 }), '已核实新的一天没有合资格子项。无需画空进度条，也不产生父目标结果。'),
                frame('收到父目标结果', parent({}, { day: '2026-12-04', calendarDay: 8, result: true }), '父目标自己的结果现已确认达成，静态标在父目标处。今日依然没有可计入的子项。')
            ]
        }
    ];

    function challengeStage(days, target) {
        if (!Number.isSafeInteger(days) || days < 0 || !Number.isSafeInteger(target) || target < 1) return 'unknown';
        if (days >= target) return 'done';
        if (days >= Math.ceil(target / 2)) return 'half';
        return days > 0 ? 'first' : 'start';
    }

    function childStage(children) {
        if (!children || typeof children !== 'object' || Array.isArray(children)) return 'unknown';
        const values = Object.values(children);
        if (values.some(value => typeof value !== 'boolean')) return 'unknown';
        if (!values.length) return 'empty';
        if (values.every(Boolean)) return 'full';
        return values.some(Boolean) ? 'part' : 'start';
    }

    function identified(scope) {
        return typeof scope === 'string' && scope.trim().length > 0;
    }

    function businessDate(value) {
        if (typeof value !== 'string' || !/^\d{4}-\d{2}-\d{2}$/.test(value)) return false;
        const date = new Date(value + 'T00:00:00Z');
        return Number.isFinite(date.getTime()) && date.toISOString().slice(0, 10) === value;
    }

    function stageOf(snapshot) {
        if (!identified(snapshot.scope)) return 'unknown';
        if (snapshot.kind === 'challenge') return challengeStage(snapshot.days, snapshot.target);
        return businessDate(snapshot.day) ? childStage(snapshot.children) : 'unknown';
    }

    function project(snapshot) {
        const stage = stageOf(snapshot);
        if (snapshot.kind === 'challenge') {
            const known = stage !== 'unknown';
            return {
                stage, title: known ? '本轮达标日' : '进度待核实',
                value: known ? String(snapshot.days) : '—',
                unit: known ? '天' : '',
                detail: known ? '目标 ' + snapshot.target + ' 个达标日' : '本轮身份、目标或达标日待核实',
                secondary: snapshot.reading ?? (Number.isSafeInteger(snapshot.cups) ? '今天喝水 ' + snapshot.cups + ' 杯，日目标 8 杯' : ''),
                result: ''
            };
        }
        const members = Object.values(snapshot.children ?? {});
        const known = stage !== 'unknown' && stage !== 'empty';
        const status = snapshot.result === true ? '已达成' : snapshot.result === false ? '已确认失败' : '尚无最终结果';
        return {
            stage, title: '今日完成子项',
            value: known ? String(members.filter(Boolean).length) : '—',
            unit: known ? '/ ' + members.length + ' 项' : '',
            detail: stage === 'unknown' ? '今日子项范围待核实' : stage === 'empty' ? '今日无可计入的子项' : '按今天合资格的子项计算',
            secondary: identified(snapshot.scope) && Number.isSafeInteger(snapshot.calendarDay)
                ? (snapshot.calendarDay > 7 ? '7 天期限已过' : '期限第 ' + snapshot.calendarDay + ' 天，共 7 天') : '',
            result: identified(snapshot.scope) ? '父目标 · ' + status : ''
        };
    }

    function earned(previous, next, proof) {
        if (!previous || !proof || previous.kind !== next.kind || previous.scope !== next.scope || proof.scope !== next.scope) return false;
        const before = stageOf(previous);
        const after = stageOf(next);
        if (before === 'unknown' || after === 'unknown' || before === after) return false;
        if (next.kind === 'challenge') {
            if (proof.kind !== 'newDays' || previous.target !== next.target || next.days <= previous.days) return false;
            if (!Array.isArray(proof.dates) || !proof.dates.every(businessDate)) return false;
            const owned = new Set(proof.dates).size;
            return owned > 0 && owned <= next.days - previous.days && challengeStage(previous.days + owned, next.target) === after;
        }
        if (proof.kind !== 'child' || previous.day !== next.day) return false;
        const names = Object.keys(previous.children);
        return (after === 'part' || after === 'full') &&
            previous.children[proof.child] === false && next.children[proof.child] === true &&
            names.length === Object.keys(next.children).length &&
            names.every(key => key === proof.child || next.children[key] === previous.children[key]);
    }

    // Seeking reconstructs the steps up to the requested point. Stage memory is scoped
    // to this simulated visit, object, day/round and target.
    function viewAt(scenario, index) {
        const seen = new Set();
        let gesture = false;
        for (let i = 0; i <= index; i++) {
            const current = scenario.frames[i];
            const snapshot = current.snapshot;
            const stage = project(snapshot).stage;
            const key = JSON.stringify([snapshot.kind, snapshot.scope, snapshot.day, snapshot.target, stage]);
            gesture = earned(scenario.frames[i - 1]?.snapshot, snapshot, current.proof) && !seen.has(key);
            if (gesture) seen.add(key);
        }
        const current = scenario.frames[index];
        return { ...project(current.snapshot), gesture, reason: current.reason };
    }

    // Jumping to any step places its whole history in the past for this visit.
    function openScenario(scenario) {
        let furthestViewed = 0;
        return function readStep(index, advance = false) {
            const view = viewAt(scenario, index);
            const gesture = advance && index > furthestViewed && view.gesture;
            furthestViewed = Math.max(index, furthestViewed);
            return { ...view, gesture };
        };
    }

    const api = { scenarios, project, challengeStage, earned, viewAt, openScenario };
    if (typeof module !== 'undefined' && module.exports) module.exports = api;
    else window.CompanionGrowth = api;
})();
