const test = require('node:test');
const assert = require('node:assert/strict');
const { scenarios, project, viewAt, earned, challengeStage, openScenario } = require('./growth.js');

function journey(id) {
    const example = scenarios.find(s => s.id === id);
    return example.frames.map((frame, index) => viewAt(example, index));
}

test('highest eligible milestone wins when short targets coincide', () => {
    assert.deepEqual([1, 2, 3, 4].map(n => challengeStage(1, n)), ['done', 'half', 'first', 'first']);
    assert.equal(challengeStage(2, 3), 'half');
    assert.equal(challengeStage(5, 4), 'done');
    for (const n of [null, 0, -1]) assert.equal(challengeStage(1, n), 'unknown');
    assert.equal(challengeStage(-1, 4), 'unknown');
});

test('undo updates the bookmark and a second crossing does not replay the action', () => {
    const views = journey('water');
    assert.deepEqual(views.map(v => v.stage), ['first', 'half', 'half', 'first', 'half']);
    assert.deepEqual(views.map(v => v.gesture), [false, true, false, false, false]);
});

test('seeking past a milestone never replays it when revisiting an earlier step', () => {
    const water = scenarios.find(s => s.id === 'water');
    const read = openScenario(water);
    assert.equal(read(2).gesture, false);
    assert.equal(read(0).gesture, false);
    assert.equal(read(1, true).gesture, false);
    const fresh = openScenario(water);
    assert.equal(fresh(0).gesture, false);
    assert.equal(fresh(1, true).gesture, true);
    assert.equal(fresh(0).gesture, false);
    assert.equal(fresh(1, true).gesture, false);
});

test('a remote addition and an obsolete round update numbers without local celebration', () => {
    assert.deepEqual(journey('merge').map(v => [v.value, v.gesture]), [['1', false], ['1', false], ['2', false]]);
    assert.deepEqual(journey('restart').map(v => [v.value, v.gesture]), [['3', false], ['4', true], ['0', false], ['0', false]]);
});

test('only the verified contribution sufficient for the crossed milestone counts', () => {
    const pre = { kind: 'challenge', scope: 'a', days: 1, target: 6 };
    const post = { ...pre, days: 3 };
    const proof = { kind: 'newDays', scope: 'a', dates: ['2026-12-03', '2026-12-03'] };
    assert.equal(earned(pre, post, proof), false);
    assert.equal(earned(pre, post, { ...proof, dates: ['2026-12-03', '2026-12-04'] }), true);
    assert.equal(earned(pre, { ...post, target: 4 }, proof), false);
    assert.equal(earned(pre, { ...post, scope: 'b' }, proof), false);
});

test('unread children do not shrink the denominator; child completion never declares the parent successful', () => {
    const views = journey('incomplete');
    assert.deepEqual(views.map(v => v.stage), ['unknown', 'part', 'full', 'full']);
    assert.deepEqual(views.map(v => v.gesture), [false, false, true, false]);
    assert.equal(views[0].value, '—');
    assert.ok(views.every(v => v.result === '父目标 · 尚无最终结果'));
    const snapshot = scenarios.find(s => s.id === 'incomplete').frames[2].snapshot;
    assert.equal(project({ ...snapshot, result: true }).result, '父目标 · 已达成');
    assert.equal(project({ ...snapshot, result: false }).result, '父目标 · 已确认失败');
});

test('equal denominators, changed membership, and midnight do not grant a personal milestone', () => {
    const views = journey('membership');
    assert.deepEqual(views.map(v => [v.stage, v.gesture]), [['part', false], ['full', false], ['empty', false], ['empty', false]]);
    assert.equal(views.at(-1).result, '父目标 · 已达成');
    const pre = { kind: 'parent', scope: 'p', day: '2026-12-03', children: { a: false, b: false } };
    const proof = { scope: 'p', kind: 'child', child: 'a' };
    assert.equal(earned(pre, { ...pre, children: { a: true, c: false } }, proof), false);
    assert.equal(earned(pre, { ...pre, children: { a: true, b: true } }, proof), false);
    assert.equal(earned(pre, { ...pre, day: '2026-12-04', children: { a: true, b: false } }, proof), false);
});

test('unidentified rounds or missing contribution dates keep only verifiable daily facts', () => {
    const views = journey('round-unknown');
    assert.deepEqual(views.map(v => [v.stage, v.gesture]), [['unknown', false], ['unknown', false], ['half', false]]);
    assert.match(views[1].secondary, /8 杯/);
    const pre = { kind: 'challenge', days: 1, target: 4 };
    const dates = ['2026-12-03'];
    assert.equal(earned(pre, { ...pre, days: 2 }, { kind: 'newDays', dates }), false);
    for (const missing of [null, [], [null], ['2026-02-30'], '2026-12-03']) {
        assert.equal(earned({ ...pre, scope: 'a' }, { ...pre, scope: 'a', days: 2 }, { kind: 'newDays', scope: 'a', dates: missing }), false);
    }
});

test('parent progress requires the identified day and member list before a child can earn a gesture', () => {
    const pre = { kind: 'parent', scope: 'p', children: { a: false } };
    const proof = { scope: 'p', kind: 'child', child: 'a' };
    assert.equal(project(pre).value, '—');
    assert.equal(earned(pre, { ...pre, children: { a: true } }, proof), false);
    assert.equal(project({ ...pre, day: '2026-12-03', children: null }).stage, 'unknown');
    assert.equal(project({ ...pre, scope: '', day: '2026-12-03', result: true }).result, '');
});

test('timer expiry waits for the settled daily outcome and preserves the start policy on an edit', () => {
    const normal = journey('timer');
    assert.deepEqual(normal.map(v => [v.value, v.gesture]), [['1', false], ['1', false], ['2', true], ['2', false]]);
    const changed = journey('timer-policy');
    assert.deepEqual(changed.map(v => [v.value, v.gesture]), [['1', false], ['1', false], ['1', false]]);
    assert.match(changed.at(-1).secondary, /60 秒，门槛 300 秒/);
});
