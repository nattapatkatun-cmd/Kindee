'use strict';
// End-to-end tests against the real index.html in headless Chromium.
//
// These exist because index.html has no build step and no module boundaries, so a rename
// or a deleted variable produces a *runtime* ReferenceError that no syntax check can see.
// Two such regressions reached production before this suite existed:
//   • `todayD is not defined` — the Fitness Target tab threw and silently fell back to
//     its empty state, so the app looked like it had lost the user's target.
//   • editing the Fitness Target left the weight analysis serving a cached card built
//     against the previous target.
// Both are covered below.

const test = require('node:test');
const assert = require('node:assert');
const { launch, openApp, reopen, errorsFor, openWeightAnalysis } = require('./helpers/browser');
const { buildSeed, dateBack } = require('./fixtures/seed');

let browser;
test.before(async () => { browser = await launch(); });
test.after(async () => { if (browser) await browser.close(); });

const noErrors = async (page, what) => {
  const errs = await errorsFor(page);
  assert.deepStrictEqual(errs, [], what + ' produced JS errors:\n  ' + errs.join('\n  '));
};

test('every page and sub-tab renders without a JS error', async () => {
  const page = await openApp(browser, buildSeed());

  // Drive the app's own navigation rather than clicking DOM nodes: a click re-renders the
  // container, which invalidates any element handles taken beforehand and makes the walk
  // silently skip tabs. What matters here is that every render path executes, and calling
  // the navigation functions covers exactly the same code the click handlers do.
  const visited = await page.evaluate(async () => {
    const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
    const names = new Set();
    document.querySelectorAll('[onclick*="showFitnessTab"]').forEach((el) => {
      const m = /showFitnessTab\(\s*'([^']+)'/.exec(el.getAttribute('onclick') || '');
      if (m) names.add(m[1]);
    });
    const out = { pages: [], ftTabs: [...names] };
    for (const p of ['dashboard', 'analyze', 'log', 'fitness', 'weight', 'settings']) {
      if (typeof showPage === 'function') { showPage(p); out.pages.push(p); await sleep(150); }
    }
    showPage('fitness');
    for (const t of out.ftTabs) {
      if (typeof showFitnessTab === 'function') { showFitnessTab(t); await sleep(150); }
    }
    return out;
  });

  assert.ok(visited.pages.length === 6, 'all six top-level pages rendered');
  assert.ok(visited.ftTabs.length >= 5, 'expected the fitness sub-tabs, found ' + visited.ftTabs.length);

  await page.waitForTimeout(400);
  await noErrors(page, `${visited.pages.length} pages + ${visited.ftTabs.length} sub-tabs`);
  await page.close();
});

test('the Fitness Target tab renders for every shape of target data', async () => {
  // Regression guard for `todayD is not defined`: the projection branch only executes
  // when a target HAS a start date and a projectable trend, so the with-target case is
  // the one that actually exercises it. The other two guard the empty paths.
  for (const scenario of ['with-target', 'no-target', 'target-without-start-date']) {
    const seed = buildSeed();
    if (scenario === 'no-target') delete seed.gd_ft_target;
    if (scenario === 'target-without-start-date') {
      delete seed.gd_ft_target.startDate;
      delete seed.gd_ft_target.startBF;
    }

    const page = await openApp(browser, seed);
    const rendered = await page.evaluate(() => {
      showPage('fitness');
      if (typeof showFitnessTab === 'function') showFitnessTab('target');
      if (typeof renderTargetDashboard === 'function') renderTargetDashboard();
      // Scope to the dashboard container: the empty-state markup also lives in the static
      // HTML further up the page, so scanning document.body would always match it.
      const el = document.getElementById('ft-target-dashboard');
      const t = ((el && el.textContent) || '').replace(/\s+/g, ' ');
      return {
        found: !!el,
        hasTimeline: /สัปดาห์ที่/.test(t),
        hasEmptyState: /ยังไม่มี Fitness Target/.test(t),
      };
    });
    assert.ok(rendered.found, '#ft-target-dashboard should exist');
    await page.waitForTimeout(300);
    await noErrors(page, 'Fitness Target tab (' + scenario + ')');

    if (scenario === 'with-target') {
      assert.ok(rendered.hasTimeline, 'a target with a start date must render its timeline');
      assert.ok(!rendered.hasEmptyState, 'must not fall back to the empty state — that is the bug signature');
    }
    if (scenario === 'no-target') {
      assert.ok(rendered.hasEmptyState, 'with no target the empty state is correct');
    }
    await page.close();
  }
});

test('editing the Fitness Target changes the analysis, and survives a reload', async () => {
  const page = await openApp(browser, buildSeed());

  const targetInAnalysis = () => page.evaluate(() => {
    showPage('weight');
    if (typeof initWeightTab === 'function') initWeightTab();
    runWeightAnalysis();
    return (window._wtAnalysisData || {}).targetW;
  });

  assert.strictEqual(await targetInAnalysis(), 72, 'fixture starts at a 72 kg target');

  await page.evaluate(() => {
    showPage('settings');
    document.getElementById('ft-target-weight').value = 66;
    document.getElementById('ft-curr-bf').value = 21.5;
    document.getElementById('ft-target-bf').value = 15;
    document.getElementById('ft-target-duration').value = 12;
    saveFitnessTarget();
  });
  await page.waitForTimeout(400);
  assert.strictEqual(await targetInAnalysis(), 66, 'the analysis picks up the new target immediately');

  // The reported symptom was specifically "changed it, hit refresh, nothing moved" — the
  // analysis card is cached per calendar day, so only a real reload reproduces it.
  await reopen(page);
  await page.waitForTimeout(1800);
  assert.strictEqual(await targetInAnalysis(), 66, 'the new target survives a full page reload');

  await noErrors(page, 'editing the Fitness Target');
  await page.close();
});

test('the analysis card names the calorie goal it derives its deficit from', async () => {
  // requiredDeficit comes from the committed calorie goal, not the Fitness Target. That
  // is intentional, but it must be visible — otherwise editing the target appears to do
  // nothing and the two can drift apart silently.
  const page = await openApp(browser, buildSeed());
  const text = await openWeightAnalysis(page);
  assert.match(text, /Goal Engine:/, 'the Goal Engine line is present');
  assert.match(text, /จากเป้าแคลที่ตั้งไว้/, 'it states which number it came from');
  await noErrors(page, 'the weight analysis');
  await page.close();
});

test('changing the calorie goal invalidates the cached analysis', async () => {
  const page = await openApp(browser, buildSeed());

  const goalInAnalysis = () => page.evaluate(() => {
    showPage('weight');
    if (typeof initWeightTab === 'function') initWeightTab();
    runWeightAnalysis();
    return (window._wtAnalysisData || {}).userGoalCal;
  });

  assert.strictEqual(await goalInAnalysis(), 1800);

  await page.evaluate(() => {
    S.goals = { cal: 2100, pro: 150, crb: 200, fat: 62 };
    localStorage.setItem('gd_goals', JSON.stringify(S.goals));
    applyGoalValues({ cal: 2100, pro: 150, crb: 200, fat: 62 }, true);
  });
  await page.waitForTimeout(300);
  assert.strictEqual(await goalInAnalysis(), 2100, 'a goal change must not be masked by the same-day cache');

  await noErrors(page, 'changing the calorie goal');
  await page.close();
});

test('STATUS follows the smoothed 21d EMA, not a single-day scale spike', async () => {
  // The reported split: a lone water-drop makes the raw 7-day slope read steeper than
  // -1.0 kg/wk ("Losing Fast"), while the 21-day EMA the forecast/ACTION already use is
  // mild. STATUS must speak the same (EMA) signal, or it contradicts its own advice.
  const seed = buildSeed();
  // Twenty flat mornings at 75.7 kg, then one 74.2 kg reading today — a 1.5 kg overnight
  // "drop" that is water, not fat. The 7-day regression turns sharply negative; the 21-day
  // EMA barely moves.
  seed.gd_weight = [];
  for (let i = 20; i >= 0; i--) {
    seed.gd_weight.push({
      id: 2000 + i, date: dateBack(i), time: '07:30',
      weight: i === 0 ? 74.2 : 75.7, waist: 84, note: '',
    });
  }

  const page = await openApp(browser, seed);
  const data = await page.evaluate(() => {
    showPage('weight');
    if (typeof initWeightTab === 'function') initWeightTab();
    runWeightAnalysis();
    const d = window._wtAnalysisData || {};
    return { statusLabel: d.statusLabel, trendPerWeek: d.trendPerWeek, ema21PerWeek: d.ema21PerWeek, suppress: d.suppressRecommend };
  });

  // Preconditions that make this a real test of the fix, not an accident of the seed:
  assert.ok(!data.suppress, 'the seed must reach the trend-classified branch, not a suppressed one');
  assert.ok(data.trendPerWeek < -1.0, `raw 7-day slope must be in "Losing Fast" territory, got ${data.trendPerWeek}`);
  assert.ok(data.ema21PerWeek !== null && data.ema21PerWeek > -1.0, `21d EMA must be milder than the raw slope, got ${data.ema21PerWeek}`);

  // The fix: STATUS reflects the mild EMA, so it is NOT the alarmist raw-slope verdict.
  assert.notStrictEqual(data.statusLabel, 'Losing Fast ⚠️', 'STATUS must not fire on the raw one-day spike');
  assert.match(data.statusLabel, /On Track|Slow Progress|Plateau|Recomp/, 'STATUS is an EMA-consistent verdict');

  await noErrors(page, 'EMA-based STATUS');
  await page.close();
});

test('a stale calorie goal cannot push the required deficit past the 25%-of-TDEE safety cap', async () => {
  // Regression: requiredDeficit is derived from the user's committed Settings goal, but
  // that goal can go stale as Adaptive TDEE drifts upward after it was set. The
  // 25%-of-TDEE safety cap that buildGoalFromMode enforces on its own fresh calc was
  // never applied to this goal-anchored path, so an old, now-too-low goal could silently
  // demand an unbounded deficit with no safety warning, and the sync button would then
  // offer a different, uncapped-vs-capped mismatched number.
  const page = await openApp(browser, buildSeed());

  const data = await page.evaluate(() => {
    S.goals = { cal: 1000, pro: 150, crb: 180, fat: 62 };
    localStorage.setItem('gd_goals', JSON.stringify(S.goals));
    applyGoalValues({ cal: 1000, pro: 150, crb: 180, fat: 62 }, true);
    showPage('weight');
    if (typeof initWeightTab === 'function') initWeightTab();
    runWeightAnalysis();
    return window._wtAnalysisData;
  });

  assert.ok(data.trueTDEE, 'fixture must produce an Adaptive TDEE for this check to mean anything');
  const safeCap = Math.round(data.trueTDEE * 0.25);
  assert.ok(
    data.requiredDeficit <= safeCap + 1,
    `requiredDeficit (${data.requiredDeficit}) must not exceed the 25%-of-TDEE safety cap (${safeCap})`
  );
  assert.strictEqual(
    data.recommendedIntake, data.engineRecommendedIntake,
    'the sync button must offer the same number the analysis text just recommended'
  );

  const resultText = await page.evaluate(
    () => (document.getElementById('wt-analysis-result').textContent || '').replace(/\s+/g, ' ')
  );
  assert.match(resultText, /เกินเกณฑ์ปลอดภัย/, 'the safety-cap warning must be visible when the goal-anchored deficit gets capped');

  await noErrors(page, 'a stale calorie goal exceeding the safety cap');
  await page.close();
});

test('a same-day cache written under an older CACHE_VER is recomputed, not served stale', async () => {
  // Regression: runWeightAnalysis() gates its localStorage HTML cache on today's date AND
  // a hardcoded CACHE_VER string that must be bumped whenever the calc logic inside
  // buildAnalysisHTML changes — that's the whole point of the string, per its own comment.
  // The 25%-of-TDEE safety cap above changed that calc logic, but shipped once without
  // the version bump: the app kept serving every user's same-day pre-fix HTML snapshot
  // straight from cache, so the fix was live in the code but invisible in the running app
  // until the calendar day rolled over. This pins the version-gate actually doing its job:
  // a cache entry tagged with the last known-stale version must never be restored.
  const page = await openApp(browser, buildSeed());

  const fresh = await page.evaluate(() => {
    showPage('weight');
    if (typeof initWeightTab === 'function') initWeightTab();
    runWeightAnalysis();
    return (window._wtAnalysisData || {}).requiredDeficit;
  });

  const afterStaleCache = await page.evaluate((realDeficit) => {
    const today = localDateStr();
    // A same-day cache as it would have been written by the pre-fix build: tagged with
    // the version string that predates the safety-cap fix, carrying an obviously-wrong
    // uncapped number no current code path would ever produce.
    const staleData = Object.assign({}, window._wtAnalysisData, { requiredDeficit: realDeficit + 99999 });
    localStorage.setItem('gd_wt_analysis', JSON.stringify({ html: '<div>STALE PRE-FIX CACHE</div>', date: today, ver: 'v21_usergoal_recomp' }));
    localStorage.setItem('gd_wt_analysis_data', JSON.stringify({ date: today, data: staleData }));
    runWeightAnalysis();
    return (window._wtAnalysisData || {}).requiredDeficit;
  }, fresh);

  assert.strictEqual(
    afterStaleCache, fresh,
    'a same-day cache tagged with an older CACHE_VER must be recomputed, not restored verbatim'
  );

  const resultText = await page.evaluate(
    () => (document.getElementById('wt-analysis-result').textContent || '').replace(/\s+/g, ' ')
  );
  assert.doesNotMatch(resultText, /STALE PRE-FIX CACHE/, 'the stale cached HTML must not be what renders');

  await noErrors(page, 'recomputing past a stale-version same-day cache');
  await page.close();
});

test('viewing a past date shows that date\'s own calorie goal, not today\'s', async () => {
  // Reported symptom: changing the calorie target retroactively repainted every past
  // day's goal with the new number, flipping old "under goal" days to "over goal" (or
  // vice versa) after the fact. gd_goals_history records the goal that was actually in
  // force on each date it changed; the dashboard for a past date must read through it
  // instead of S.goals directly.
  const oldDate = dateBack(10);
  const seed = buildSeed();
  seed.gd_goals_history = [{ date: oldDate, cal: 1800, pro: 150, crb: 180, fat: 62 }];
  const page = await openApp(browser, seed);

  await page.evaluate(() => {
    applyGoalValues({ cal: 2200, pro: 170, crb: 220, fat: 70 }, true);
  });
  await page.waitForTimeout(300);

  const result = await page.evaluate((d) => {
    showPage('dashboard');
    DASH_DATE = d;
    updateDash();
    const past = document.getElementById('d-g').textContent;
    DASH_DATE = null;
    updateDash();
    const today = document.getElementById('d-g').textContent;
    return { past, today };
  }, oldDate);

  assert.strictEqual(result.past, '1800', 'the past date keeps the goal that was in force back then');
  assert.strictEqual(result.today, '2200', 'today reflects the newly saved goal');

  await noErrors(page, 'viewing a past date after changing the calorie goal');
  await page.close();
});

test("today's actual EA is measured from calories actually eaten, not the goal", async () => {
  // Reported symptom: after eating well over the goal the dashboard still showed a low
  // "EA จริง". The plan number is deliberately pinned to the goal (so it can't flash a
  // false RED-S alarm at breakfast), but the *actual* line was reusing that same goal
  // intake instead of what was logged — so "จริง" was only half real (real burn, planned
  // food). The fixture logs 1860 kcal eaten today against an 1800 goal, plus a workout, so
  // goal-based and eaten-based EA are ~1 point apart and the swap is observable.
  const page = await openApp(browser, buildSeed());

  const r = await page.evaluate(() => {
    const today = localDateStr();
    const eaten = mealsForDate(today).reduce((a, m) => a + (+m.calories || 0), 0);
    const res = getDashboardEA(today, true);
    return { eaten, res };
  });

  assert.ok(r.res && r.res.actual, 'the actual EA line is present once a session is logged');
  assert.ok(r.eaten > 0, 'the fixture logs food today');
  assert.strictEqual(
    r.res.actual.intakeKcal, Math.round(r.eaten),
    'actual EA uses the calories genuinely eaten, not the calorie goal',
  );
  // And the EA value itself follows the eaten intake: (eaten − burn) / lean mass.
  const expected = (r.eaten - r.res.actual.exerciseKcal) / r.res.lbm;
  assert.ok(
    Math.abs(r.res.actual.ea - expected) < 0.05,
    'actual EA = (eaten − credited burn) / FFM',
  );

  await noErrors(page, "today's actual EA");
  await page.close();
});

test('on a planned rest day the EA plan does not subtract a phantom training burn, and actual EA still surfaces from what was eaten', async () => {
  // Reported symptom: a rest day showed "EA 24.9 อันตราย (RED-S)" no matter what was
  // eaten. Two bugs: (1) the plan subtracted the historical training-day burn even though
  // no training happens on a rest day, inflating the danger; (2) the actual line was gated
  // on a logged workout, so on a rest day (never any) it never appeared — the eaten
  // calories could not move the number.
  const seed = buildSeed();
  // Make today a genuine rest day: a saved plan whose today-slot is a rest theme, and no
  // workout logged today (the fixture logs one on even-index days, including today).
  const today = dateBack(0);
  seed.gd_workouts = seed.gd_workouts.filter((w) => w.date !== today);
  const page = await openApp(browser, seed);

  const setup = await page.evaluate((todayStr) => {
    const weekday = new Date(todayStr + 'T12:00:00').getDay();
    const plan = { days: [{ day: PLAN_DAY_NAMES[weekday], theme: 'พัก', exercises: [], note: '' }] };
    localStorage.setItem('gd_workout_plan', JSON.stringify({ plan, savedAt: new Date().toISOString() }));

    const g = getEffectiveGoalToday();
    const eaten = mealsForDate(todayStr).reduce((a, m) => a + (+m.calories || 0), 0);
    const res = getDashboardEA(todayStr, true);
    return { dayType: g && g._dayType, planCal: g && g.cal, eaten, res };
  }, today);

  assert.strictEqual(setup.dayType, 'rest', 'today is resolving as a planned rest day');
  // (1) plan burn is zero on a rest day — the number is intake / FFM, not (intake − 267)/FFM.
  assert.strictEqual(setup.res.exerciseKcal, 0, 'rest-day plan subtracts no training burn');
  assert.strictEqual(setup.res.restPlan, true, 'the result is flagged as a rest-day plan');
  const planExpected = setup.planCal / setup.res.lbm;
  assert.ok(
    Math.abs(setup.res.ea - planExpected) < 0.05,
    'rest-day plan EA = goal intake / FFM (no phantom burn)',
  );
  // (2) actual EA appears from the eaten calories even with no workout logged.
  assert.ok(setup.res.actual, 'actual EA surfaces on a rest day once intake reaches the goal');
  assert.strictEqual(setup.res.actual.exerciseKcal, 0, 'no burn logged on the rest day');
  assert.strictEqual(setup.res.actual.intakeKcal, Math.round(setup.eaten), 'actual uses eaten calories');
  assert.ok(
    Math.abs(setup.res.actual.ea - setup.eaten / setup.res.lbm) < 0.05,
    'rest-day actual EA = eaten / FFM',
  );

  await noErrors(page, 'rest-day EA');
  await page.close();
});

test('a meal whose macros contradict its calories is reconciled before it is stored', async () => {
  const page = await openApp(browser, buildSeed());

  const saved = await page.evaluate(() => {
    showPage('analyze');
    // 650 kcal against P20/C30/F15 = 335 kcal by 4-4-9.
    showResult({
      foodName: 'ทดสอบ', description: '', calories: 650, protein: 20, carbs: 30, fat: 15,
      sodiumFlag: 'medium', carbLoadFlag: 'normal', mealContext: 'normal',
      retentionRisk: 20, analysisConfidence: 80, items: [],
    });
    curLabel = 'ของว่าง';
    saveMeal();
    const m = S.meals[S.meals.length - 1];
    return { cal: m.calories, pro: m.protein, crb: m.carbs, fat: m.fat };
  });

  assert.strictEqual(saved.cal, saved.pro * 4 + saved.crb * 4 + saved.fat * 9,
    'the stored meal must be internally consistent');
  await noErrors(page, 'saving a meal');
  await page.close();
});

test('multi-item meals reconcile both calories and macros to the item sums', async () => {
  const page = await openApp(browser, buildSeed());
  const result = await page.evaluate(() => {
    showPage('analyze');
    // Stated totals disagree with the items by more than the 10% tolerance, in both
    // calories (900 vs 1200) and protein (40 vs 62).
    showResult({
      foodName: 'รวม', calories: 900, protein: 40, carbs: 100, fat: 30,
      items: [
        { foodName: 'a', calories: 400, protein: 22, carbs: 45, fat: 12 },
        { foodName: 'b', calories: 400, protein: 20, carbs: 44, fat: 11 },
        { foodName: 'c', calories: 400, protein: 20, carbs: 45, fat: 12 },
      ],
      sodiumFlag: 'medium', carbLoadFlag: 'normal', mealContext: 'normal',
      retentionRisk: 20, analysisConfidence: 80,
    });
    return { cal: curResult.calories, pro: curResult.protein };
  });
  assert.strictEqual(result.pro, 62, 'protein follows the item sum, not the stated total');
  assert.ok(result.cal >= 1150, 'calories follow the item sum too, got ' + result.cal);
  await noErrors(page, 'a multi-item meal');
  await page.close();
});

test('out-of-range imported sleep values are rejected instead of scoring', async () => {
  const page = await openApp(browser, buildSeed());
  const outcome = await page.evaluate(() => {
    showPage('fitness');
    if (typeof showFitnessTab === 'function') showFitnessTab('sleep');
    if (typeof loadSleepUI === 'function') loadSleepUI();
    const set = (id, v) => { const e = document.getElementById(id); if (e) e.value = v; };
    set('sleep-hours', 7); set('sleep-minutes', 10);
    set('sleep-tib-h', 7); set('sleep-tib-m', 50);
    set('sleep-deep-h', 1); set('sleep-deep-m', 2);
    set('sleep-rem-h', 1); set('sleep-rem-m', 35);
    set('sleep-rhr', 56); set('sleep-hrv', 61); set('sleep-hrv-baseline', 60);
    set('sleep-bedtime', '23:40'); set('sleep-waketime', '06:50');
    saveSleep();
    const good = { hrv: S.sleepData.hrv, score: S.sleepData.sleepScore };

    // A screenshot import misreading 39 as 390 used to swing the score ~14 points, which
    // is enough to flip the Push/Rest recommendation and the day's calorie target.
    set('sleep-hrv', 390);
    saveSleep();
    return { good, hrvAfter: S.sleepData.hrv };
  });

  assert.strictEqual(outcome.hrvAfter, 61, 'the out-of-range HRV must not reach the score');
  assert.ok(outcome.good.score > 0, 'a valid save still computes a score without an AI call');
  await noErrors(page, 'saving sleep');
  await page.close();
});

test('the recommended-calorie sync respects the floor and stays reconciled', async () => {
  const page = await openApp(browser, buildSeed());
  const goal = await page.evaluate(() => {
    syncRecommendedCalToGoal(1200); // below the 1500 male floor on purpose
    return { ...S.goals };
  });
  assert.ok(goal.cal >= 1500, 'clamps to the safety floor, got ' + goal.cal);
  assert.strictEqual(goal.cal, goal.pro * 4 + goal.crb * 4 + goal.fat * 9,
    'macros must add up to the calorie target the app just wrote');
  await noErrors(page, 'syncing the recommended calories');
  await page.close();
});

test('the progression card collapses, filters by group, and keeps the deload warning visible', async () => {
  // Two sessions minimum per exercise or the row has no verdict and is dropped.
  const dateBack = (n) => {
    const d = new Date();
    d.setDate(d.getDate() - n);
    return d.toISOString().slice(0, 10);
  };
  const log = [];
  let id = 1;
  for (const [ex, base] of [['bench-press', 80], ['ohp', 50], ['deadlift', 140], ['bb-row', 70], ['squat', 110]]) {
    for (const [i, back] of [21, 14, 7].entries()) {
      const w = base + i * 2.5;
      log.push({ id: id++, date: dateBack(back), exerciseId: ex, exerciseName: ex,
        weight: w, reps: 8, rir: 2, e1RM: Math.round(w * (4 / 3) * 10) / 10 });
    }
  }
  const page = await openApp(browser, Object.assign(buildSeed(), {
    gd_strength_log: log,
    // A custom exercise carries group 'custom'; a fixed push/pull/legs/core pill row would
    // strand it behind "ทั้งหมด" with no way to select it.
    gd_custom_ex: [{ id: 'custom-x', name: 'Cable Crossover', muscle: 'Custom',
      group: 'custom', equipment: '—', tier: 'isolation', emoji: '🏷️', custom: true }],
  }));

  const state = () => page.evaluate(() => ({
    body: getComputedStyle(document.getElementById('progression-body')).display,
    caret: document.getElementById('progression-caret').textContent,
    summary: document.getElementById('progression-summary').textContent,
    pills: [...document.querySelectorAll('#progression-filter-row .ex-pill')].map((p) => p.textContent.trim()),
    rows: document.querySelectorAll('#progression-list > div').length,
  }));

  // Dispatch through the element's own onclick rather than page.click(). Offline — which
  // is every CI run — the sign-in overlay (#authGate) never resolves and covers the page,
  // so Playwright's actionability check blocks on "subtree intercepts pointer events"
  // until it times out. This still exercises the real onclick wiring, and it is the same
  // reason the rest of this suite drives the app's functions instead of clicking DOM.
  const tap = (sel, text) => page.evaluate(([s, t]) => {
    const el = t
      ? [...document.querySelectorAll(s)].find((e) => e.textContent.includes(t))
      : document.querySelector(s);
    if (!el) throw new Error('nothing to tap for ' + s + (t ? ' / ' + t : ''));
    el.click();
  }, [sel, text]);

  await page.evaluate(() => { showPage('fitness'); showFitnessTab('plan'); });
  await page.waitForTimeout(400);

  const collapsed = await state();
  assert.strictEqual(collapsed.body, 'none', 'starts collapsed');
  assert.strictEqual(collapsed.caret, '▼');
  // The counts have to survive collapsing, or closing the card hides the summary the
  // header exists to provide.
  assert.match(collapsed.summary, /5 ท่า/, 'header still reports the total while collapsed');

  await tap('#progression-header');
  await page.waitForTimeout(200);
  const open = await state();
  assert.strictEqual(open.body, 'block', 'expands on tap');
  assert.strictEqual(open.caret, '▲');
  assert.strictEqual(open.rows, 5);
  // Only groups actually trained get a pill, so no dead categories and no empty list.
  assert.deepStrictEqual(open.pills, ['ทั้งหมด 5', '🔴 Push 2', '🔵 Pull 2', '🟢 Legs 1']);

  await tap('#progression-filter-row .ex-pill', 'Pull');
  await page.waitForTimeout(200);
  const pull = await state();
  assert.strictEqual(pull.rows, 2, 'filters to the Pull lifts only');
  assert.strictEqual(pull.body, 'block', 'filtering does not close the card');

  await tap('#progression-header');
  await page.waitForTimeout(200);
  assert.strictEqual((await state()).body, 'none', 'collapses again');

  await noErrors(page, 'the progression card');
});

test('the deload "consecutive weeks" count is the real streak, not a fixed 6-week window', async () => {
  // The Timeline card shows the *program* week (days since the Fitness Target start); the
  // deload "เทรนต่อเนื่อง N สัปดาห์" line is anchored to the strength log instead, and the
  // two are different quantities on purpose. The old code reported
  // Object.keys(weekTon).sort().slice(-6).length — a lookback-window size capped at 6 —
  // so eight straight training weeks rendered as "6 สัปดาห์", colliding with the program
  // week and reading as a sync bug. It must report the true consecutive streak (8) and
  // break the run at a skipped week.
  const back = (n) => {
    const d = new Date();
    d.setDate(d.getDate() - n);
    return d.toISOString().slice(0, 10);
  };
  const log = [];
  // 8 consecutive weeks (7 days apart → adjacent Monday buckets), uniform tonnage so no
  // week is "light" and the whole run counts. A ninth, older, non-adjacent week is
  // separated by a gap and must NOT extend the streak.
  for (let w = 0; w < 8; w++) {
    log.push({ id: w + 1, date: back(3 + w * 7), exerciseId: 'bench-press',
      exerciseName: 'bench-press', weight: 100, reps: 8, rir: 2, e1RM: 133 });
  }
  log.push({ id: 99, date: back(3 + 9 * 7 + 7), exerciseId: 'bench-press', // gap week between
    exerciseName: 'bench-press', weight: 100, reps: 8, rir: 2, e1RM: 133 });

  // A second deload signal (sleep debt ≥ 6h) so checkDeloadNeed clears its ≥2-signal gate
  // and actually returns the signal text under test.
  const sleepLog = [];
  for (let i = 0; i < 12; i++) {
    sleepLog.push({ date: back(i), hours: 4, timeInBed: 4.5, rhr: 56, hrv: 61,
      hrvBaseline: 60, bedtime: '01:00', wakeTime: '05:00', sleepScore: 40 });
  }

  const page = await openApp(browser, Object.assign(buildSeed(), {
    gd_strength_log: log,
    gd_sleep_log: sleepLog,
  }));

  const res = await page.evaluate(() => checkDeloadNeed());
  assert.ok(res, 'deload fires once two independent signals stack');
  const streakSignal = res.signals.find((s) => s.includes('เทรนต่อเนื่อง'));
  assert.ok(streakSignal, 'the consecutive-week signal is present');
  assert.match(streakSignal, /เทรนต่อเนื่อง 8 สัปดาห์/, 'reports the real 8-week streak');
  assert.doesNotMatch(streakSignal, /เทรนต่อเนื่อง 6 สัปดาห์/, 'never the 6-week window artifact');

  await noErrors(page, 'the deload week-streak count');
});

test('food photos: in-app camera and gallery cap at 3, all go in one AI request, none are persisted', async () => {
  const page = await openApp(browser, buildSeed());

  const r = await page.evaluate(async () => {
    showPage('analyze');
    // Fake camera: a canvas stream stands in for getUserMedia.
    const src = document.createElement('canvas');
    src.width = 640; src.height = 480;
    const ctx = src.getContext('2d');
    const paint = setInterval(() => { ctx.fillStyle = '#c84'; ctx.fillRect(0, 0, 640, 480); }, 30);
    let stream;
    navigator.mediaDevices.getUserMedia = async () => (stream = src.captureStream(30));
    const tick = (ms) => new Promise((res) => setTimeout(res, ms));

    openFoodCamera();
    for (let i = 0; i < 20 && !document.getElementById('foodCamVideo').videoWidth; i++) await tick(50);
    const opened = document.getElementById('foodCam').classList.contains('open');
    captureFoodFrame();
    captureFoodFrame();
    const afterTwo = curImgs.length;
    captureFoodFrame(); // third fills the meal and closes the camera
    const closedAtMax = !document.getElementById('foodCam').classList.contains('open');
    const tracksStopped = stream.getTracks().every((t) => t.readyState === 'ended');
    clearInterval(paint);

    // Gallery multi-select beyond the cap is trimmed, not appended.
    removeFoodPhoto(0);
    const blob = await new Promise((res) => src.toBlob(res, 'image/jpeg'));
    const files = [1, 2, 3].map((i) => new File([blob], 'f' + i + '.jpg', { type: 'image/jpeg' }));
    handleFile({ target: { files, value: '' } });
    for (let i = 0; i < 40 && curImgs.length < 3; i++) await tick(50);
    await tick(200);
    const afterGallery = curImgs.length;

    let body = null;
    window.aiAvailable = () => true;
    window.geminiCall = (key, b) => { body = b; return new Promise(() => {}); };
    analyzePhoto('');
    const parts = body.contents[0].parts;

    const stored = Object.keys(localStorage).some((k) => /\/9j\//.test(localStorage.getItem(k) || ''));
    return {
      opened, afterTwo, closedAtMax, tracksStopped, afterGallery, stored,
      imageParts: parts.filter((p) => p.inline_data).length,
      dedupeRule: /ห้ามนับซ้ำ/.test(parts[0].text),
    };
  });

  assert.ok(r.opened, 'the in-app camera opens');
  assert.strictEqual(r.afterTwo, 2);
  assert.ok(r.closedAtMax, 'the camera closes once the 3rd photo is taken');
  assert.ok(r.tracksStopped, 'closing the camera stops the stream');
  assert.strictEqual(r.afterGallery, 3, 'gallery picks are trimmed to the 3-photo cap');
  assert.strictEqual(r.imageParts, 3, 'every photo goes into the single AI request');
  assert.ok(r.dedupeRule, 'a multi-photo prompt tells the model not to double-count');
  assert.strictEqual(r.stored, false, 'no photo is written to localStorage');
  await noErrors(page, 'multi-photo food capture');
  await page.close();
});

test('a weight or body-comp change clears the cached AI Deep-Dive, not just the analysis card', async () => {
  const page = await openApp(browser, buildSeed());

  const r = await page.evaluate(() => {
    showPage('weight');
    if (typeof initWeightTab === 'function') initWeightTab();
    const stale = () => localStorage.setItem('gd_wt_ai_result',
      JSON.stringify({ html: '<p>STALE-DEEP-DIVE</p>', date: localDateStr() }));
    const cleared = () => localStorage.getItem('gd_wt_ai_result') === null;
    const out = {};

    stale();
    document.getElementById('wt-input').value = '71.3';
    handleSaveWeight();
    out.save = cleared();
    runWeightAnalysis();
    out.notRestored = !/STALE-DEEP-DIVE/.test((document.getElementById('wt-ai-result') || {}).innerHTML || '');

    stale();
    handleDeleteWeight(WT.log[0].id);
    out.del = cleared();

    stale();
    deleteBodyCompLogEntry(getBodyCompLogs()[0].id);
    out.bodyComp = cleared();
    return out;
  });

  assert.ok(r.save, 'saving a weight clears gd_wt_ai_result');
  assert.ok(r.notRestored, 'the re-run analysis does not restore the old Deep-Dive text');
  assert.ok(r.del, 'deleting a weight clears gd_wt_ai_result');
  assert.ok(r.bodyComp, 'deleting a body-comp entry clears gd_wt_ai_result');
  await page.close();
});

test('logging or editing a meal through the favorite modal reconciles kcal with macros', async () => {
  const page = await openApp(browser, buildSeed());

  const r = await page.evaluate(() => {
    showPage('log');
    const fill = (cal) => {
      // kcal typed independently: P20/C30/F15 = 335 kcal by 4-4-9.
      document.getElementById('favUseCal').value = cal;
      document.getElementById('favUsePro').value = 20;
      document.getElementById('favUseCrb').value = 30;
      document.getElementById('favUseFat').value = 15;
      document.getElementById('favUseFib').value = 0;
    };
    openUseFavoriteModal(S.favorites[0].id);
    fill(800);
    confirmUseFavorite();
    const added = S.meals[S.meals.length - 1];

    editMeal(added.id);
    fill(900);
    confirmUseFavorite();
    const edited = S.meals.find((m) => m.id === added.id);
    const k = (m) => m.protein * 4 + m.carbs * 4 + m.fat * 9;
    return { addCal: added.calories, addMacro: k(added), editCal: edited.calories, editMacro: k(edited) };
  });

  assert.strictEqual(r.addCal, r.addMacro, 'a new meal from a favorite is internally consistent');
  assert.strictEqual(r.editCal, r.editMacro, 'an edited meal is internally consistent');
  await noErrors(page, 'the favorite modal');
  await page.close();
});

test('the in-app camera ignores a double tap and never opens after the user has left', async () => {
  const page = await openApp(browser, buildSeed());

  const r = await page.evaluate(async () => {
    showPage('analyze');
    const src = document.createElement('canvas');
    src.width = 64; src.height = 48;
    src.getContext('2d').fillRect(0, 0, 64, 48);
    const streams = [], pending = [];
    navigator.mediaDevices.getUserMedia = () => new Promise((res) => {
      pending.push(() => { const s = src.captureStream(5); streams.push(s); res(s); });
    });
    const tick = (ms) => new Promise((res) => setTimeout(res, ms));

    openFoodCamera();
    openFoodCamera(); // double tap while the permission prompt is up
    const requests = pending.length;
    showPage('log'); // user leaves before granting
    pending.forEach((grant) => grant());
    await tick(100);
    return {
      requests,
      opened: document.getElementById('foodCam').classList.contains('open'),
      stopped: streams.every((s) => s.getTracks().every((t) => t.readyState === 'ended')),
      held: _foodCamStream !== null,
    };
  });

  assert.strictEqual(r.requests, 1, 'a second tap does not start a second stream');
  assert.strictEqual(r.opened, false, 'the camera does not pop up over another page');
  assert.ok(r.stopped, 'the late stream is stopped (camera light off)');
  assert.strictEqual(r.held, false);
  await noErrors(page, 'cancelled camera open');
  await page.close();
});

test('answering the photo clarify question keeps the description typed with the photos', async () => {
  const page = await openApp(browser, buildSeed());

  const text = await page.evaluate(() => {
    showPage('analyze');
    switchMode('photo');
    curImgs = ['/9j/AAAA'];
    document.getElementById('photoDesc').value = 'น้ำมันน้อย ไม่ใส่ไข่';
    document.getElementById('clarifyInput').value = 'จานใหญ่';
    let body = null;
    window.aiAvailable = () => true;
    window.geminiCall = (key, b) => { body = b; return new Promise(() => {}); };
    reanalyze();
    return body.contents[0].parts[0].text;
  });

  assert.match(text, /น้ำมันน้อย ไม่ใส่ไข่/, 'the original description is still sent');
  assert.match(text, /จานใหญ่/, 'the clarify answer is sent');
  await page.close();
});

// ── Whole-app review fixes ───────────────────────────────────────────────────

// A stand-in for window.FB: every load* resolves from the given tables, every write is
// recorded and resolves (or rejects, for ids listed in failIds).
const fakeFBSource = `
  window.__fbWrites = [];
  window.makeFakeFB = function(lists, settings, failIds) {
    failIds = failIds || [];
    return new Proxy({}, { get: function(_, k) {
      return function() {
        var a = Array.prototype.slice.call(arguments);
        if (String(k).indexOf('load') === 0) {
          if (k === 'loadSetting') return Promise.resolve(a[0] in settings ? settings[a[0]] : (a[1] === undefined ? null : a[1]));
          return Promise.resolve(lists[k] || []);
        }
        window.__fbWrites.push([k].concat(a));
        var id = a[0] && a[0].id != null ? a[0].id : a[0];
        return failIds.indexOf(id) >= 0 ? Promise.reject(new Error('offline')) : Promise.resolve();
      };
    } });
  };`;

test('the offline queue keeps a write that failed, and drops only those that succeeded', async () => {
  const page = await openApp(browser, buildSeed());
  const r = await page.evaluate(async (src) => {
    eval(src);
    window.FB_OK = false; window.FB = null;
    queueFBWrite('meal', 'save', { id: 101, foodName: 'a' });
    queueFBWrite('meal', 'save', { id: 102, foodName: 'b' });
    window.FB = makeFakeFB({}, {}, [102]); window.FB_OK = true;
    await drainFBQueue();
    return JSON.parse(localStorage.getItem('gd_pending_fb') || '[]').map((i) => i.data.id);
  }, fakeFBSource);
  assert.deepStrictEqual(r, [102], 'the failed write stays queued for the next drain');
  await page.close();
});

test('loading from Firebase keeps offline-logged entries, queued settings and the diet break', async () => {
  const page = await openApp(browser, buildSeed());
  const r = await page.evaluate(async (src) => {
    eval(src);
    window.FB_OK = false; window.FB = null;
    // Logged before Firebase was ready.
    const meal = { id: 777, date: localDateStr(), foodName: 'ออฟไลน์', calories: 400, protein: 30, carbs: 40, fat: 13.3 };
    S.meals.push(meal); queueFBWrite('meal', 'save', meal);
    S.favorites.unshift({ id: 888, foodName: 'โปรดออฟไลน์', calories: 100, protein: 10, carbs: 10, fat: 2.2 });
    queueFBWrite('favorite', 'save', S.favorites[0]);
    S.goals = { cal: 2222, pro: 150, crb: 230, fat: 70 };
    fbSaveSettingOrQueue('goals', S.goals);

    window.FB = makeFakeFB({ loadMeals: [], loadFavorites: [] },
      { goals: { cal: 1500, pro: 100, crb: 150, fat: 50 },
        dietBreak: { active: true, startDate: localDateStr(), days: 14, updatedAt: Date.now() } });
    window.FB_OK = true;
    loadRemoteData();
    for (let i = 0; i < 40 && !S.meals.some((m) => m.id === 777 && S.goals.cal); i++) await new Promise((res) => setTimeout(res, 50));
    await new Promise((res) => setTimeout(res, 300));
    return {
      meal: S.meals.some((m) => m.id === 777),
      fav: S.favorites.some((f) => f.id === 888),
      goal: S.goals.cal,
      dietBreak: !!getActiveDietBreak(),
    };
  }, fakeFBSource);
  assert.ok(r.meal, 'a meal logged offline is not wiped by the remote copy');
  assert.ok(r.fav, 'a favorite saved offline survives');
  assert.strictEqual(r.goal, 2222, 'a goal edit still queued is not overwritten by the older cloud value');
  assert.ok(r.dietBreak, 'the diet break is read back from Firestore');
  await page.close();
});

test('chat: two meals in one AI reply give two confirm cards with distinct ids', async () => {
  const page = await openApp(browser, buildSeed());
  const r = await page.evaluate(async () => {
    window.aiAvailable = () => true;
    window.geminiCall = () => Promise.resolve({ candidates: [{ content: { parts: [
      { text: 'บันทึกให้นะครับ' },
      { functionCall: { name: 'log_meal', args: { foodName: 'ข้าวมันไก่', calories: 600, protein: 25, carbs: 75, fat: 22 } } },
      { functionCall: { name: 'log_meal', args: { foodName: 'ชาเย็น', calories: 200, protein: 3, carbs: 35, fat: 5.5 } } },
    ] } }] });
    openChat();
    document.getElementById('chatInput').value = 'กินข้าวมันไก่กับชาเย็น';
    sendChatMessage();
    await new Promise((res) => setTimeout(res, 300));
    const cards = document.querySelectorAll('[id^="chat-meal-card-"]');
    const before = S.meals.length;
    cards.forEach((c) => c.querySelector('.chat-meal-btn').click());
    const added = S.meals.slice(before);
    return { cards: cards.length, ids: added.map((m) => m.id) };
  });
  assert.strictEqual(r.cards, 2, 'both meals get a card');
  assert.strictEqual(new Set(r.ids).size, 2, 'each confirmed meal has its own id');
  await noErrors(page, 'chat multi-meal');
  await page.close();
});

test('a weight note is rendered as text, not HTML', async () => {
  const seed = buildSeed();
  seed.gd_weight = seed.gd_weight.concat([{ id: 999, date: seed.gd_weight[0].date, time: '07:00', weight: 77,
    note: '<img src=x onerror="window.__xss=1">' }]);
  const page = await openApp(browser, seed);
  const r = await page.evaluate(async () => {
    showPage('weight');
    await new Promise((res) => setTimeout(res, 300));
    return { img: !!document.querySelector('#wt-log-list img'), xss: !!window.__xss };
  });
  assert.strictEqual(r.img, false);
  assert.strictEqual(r.xss, false);
  await page.close();
});

test('the 21st progress photo saves offline instead of throwing on a null window.FB', async () => {
  const seed = buildSeed();
  seed.gd_progress_photos = Array.from({ length: 20 }, (_, i) => ({ id: i + 1, date: '2026-01-01', angle: 'front', imageUrl: 'https://x/' + i }));
  const page = await openApp(browser, seed);
  const r = await page.evaluate(() => {
    window.FB_OK = false; window.FB = null;
    _vpImgB64 = '/9j/AAAA';
    saveProgressPhotoLog();
    const logs = getProgressPhotos();
    return { n: logs.length, lastIsNew: !!logs[logs.length - 1].imageB64 };
  });
  assert.strictEqual(r.n, 20);
  assert.ok(r.lastIsNew, 'the new photo is stored');
  await noErrors(page, 'offline progress photo');
  await page.close();
});

test('confirming a recovery adjustment clears every goal-dependent cache', async () => {
  const page = await openApp(browser, buildSeed());
  const r = await page.evaluate(() => {
    const today = localDateStr();
    localStorage.setItem('gd_recovery_adj', JSON.stringify({ date: today, rec: 'Push', delta: 152, carbDelta: 38, proDelta: 0, reason: 'x' }));
    ['gd_daily_summary', 'gd_weekly_summary', 'gd_wt_analysis', 'gd_wt_analysis_data', 'gd_wt_ai_result']
      .forEach((k) => localStorage.setItem(k, JSON.stringify({ date: today })));
    applyRecoveryAdj();
    return ['gd_daily_summary', 'gd_weekly_summary', 'gd_wt_analysis', 'gd_wt_analysis_data', 'gd_wt_ai_result']
      .filter((k) => localStorage.getItem(k) !== null);
  });
  assert.deepStrictEqual(r, [], 'no stale analysis survives the goal change');
  await page.close();
});

test('a corrupt gd_sleep value does not stop the app from starting', async () => {
  const seed = buildSeed();
  seed.gd_sleep = '{not json';
  const page = await openApp(browser, seed);
  const r = await page.evaluate(() => typeof S !== 'undefined' && S.sleepData === null && typeof updateDash === 'function');
  assert.ok(r);
  await noErrors(page, 'corrupt gd_sleep');
  await page.close();
});

test('a weight check-in synced from another device clears the cached analysis; an unchanged sync keeps AI results', async () => {
  const page = await openApp(browser, buildSeed());
  const r = await page.evaluate(async (src) => {
    eval(src);
    const CACHES = ['gd_daily_summary', 'gd_weekly_summary', 'gd_wt_analysis', 'gd_wt_analysis_data', 'gd_wt_ai_result'];
    // A sentinel, not mere presence: the app may legitimately rebuild a cache after clearing it.
    const fill = () => CACHES.forEach((k) => localStorage.setItem(k, JSON.stringify({ date: localDateStr(), html: '__stale__' })));
    const left = () => CACHES.filter((k) => (localStorage.getItem(k) || '').indexOf('__stale__') >= 0);
    const settle = () => new Promise((res) => setTimeout(res, 400));
    const local = JSON.parse(localStorage.getItem('gd_weight'));
    // Firestore hands fields back in its own order — the same data must still compare equal.
    const reordered = (list) => list.map((e) => Object.fromEntries(Object.entries(e).reverse()));
    const settings = { goals: S.goals, fitnessTarget: JSON.parse(localStorage.getItem('gd_ft_target') || 'null') };
    const lists = { loadMeals: S.meals, loadFavorites: S.favorites,
      loadBodyComps: JSON.parse(localStorage.getItem('gd_body_comp_logs') || '[]') };

    // Unchanged data: count clears directly (the weekly report rebuilds its own cache anyway).
    let clears = 0;
    const realClear = window.clearGoalDependentCaches;
    window.clearGoalDependentCaches = function () { clears++; return realClear(); };
    window.FB = makeFakeFB(Object.assign({}, lists, { loadWeights: reordered(local) }), settings); window.FB_OK = true;
    loadRemoteData(); await settle();
    const unchanged = clears;
    window.clearGoalDependentCaches = realClear;

    fill();
    const newer = local.concat([{ id: 5555, date: localDateStr(), time: '21:00', weight: 70.1 }]);
    window.FB = makeFakeFB(Object.assign({}, lists, { loadWeights: newer }), settings);
    loadRemoteData(); await settle();
    const viaLoad = left();

    fill();
    window.FB = makeFakeFB({ loadWeights: newer.concat([{ id: 5556, date: localDateStr(), time: '22:00', weight: 70 }]) }, {});
    initWeightTab(); await settle();
    return { unchanged, viaLoad, viaWeightTab: left() };
  }, fakeFBSource);
  assert.strictEqual(r.unchanged, 0, 'identical remote data must not throw away cached AI results');
  assert.deepStrictEqual(r.viaLoad, [], 'loadRemoteData with a new check-in clears every goal-dependent cache');
  assert.deepStrictEqual(r.viaWeightTab, [], 'the weight tab refresh clears them too');
  await page.close();
});

test('a deleted custom exercise stays deleted after the log rebuild and a sync from another device', async () => {
  const seed = buildSeed();
  const ex = { id: 'custom-zercher-squat', name: 'Zercher Squat', muscle: 'Custom', group: 'custom', equipment: '—',
    tier: 'compound', emoji: '🏷️', ytQuery: 'zercher+squat+form', custom: true };
  seed.gd_custom_ex = [ex];
  seed.gd_strength_log = [{ id: 1, date: seed.gd_weight[0].date, exerciseId: ex.id, exerciseName: ex.name, weight: 60, reps: 5 }];
  const page = await openApp(browser, seed);
  const r = await page.evaluate(async (src) => {
    eval(src);
    const shown = () => { renderExList(); return document.getElementById('ex-list').innerHTML.indexOf('Zercher Squat') >= 0; };
    const before = shown();
    window.confirm = () => true;
    deleteCustomExercise('custom-zercher-squat');
    const afterDelete = shown();
    rebuildCustomExercisesFromLog();
    const afterRebuild = shown();
    // Another device that still has it pushes its copy of the list.
    const exDef = JSON.parse(localStorage.getItem('gd_custom_ex'))[0] || { id: 'custom-zercher-squat', name: 'Zercher Squat', muscle: 'Custom', group: 'custom', equipment: '—', custom: true };
    window.FB = makeFakeFB({ loadMeals: S.meals }, { goals: S.goals, customExercises: [exDef] }); window.FB_OK = true;
    loadRemoteData(); await new Promise((res) => setTimeout(res, 400));
    const afterSync = shown();
    const historyName = getExById('custom-zercher-squat') && getExById('custom-zercher-squat').name;
    ensureCustomExercise('Zercher Squat');
    return { before, afterDelete, afterRebuild, afterSync, historyName, readded: shown() };
  }, fakeFBSource);
  assert.ok(r.before, 'listed before the delete');
  assert.ok(!r.afterDelete, 'gone after the delete');
  assert.ok(!r.afterRebuild, 'the strength-log self-heal does not bring it back');
  assert.ok(!r.afterSync, 'a sync from a device that still has it does not bring it back');
  assert.strictEqual(r.historyName, 'Zercher Squat', 'its history still resolves to a name');
  assert.ok(r.readded, 'adding it again by name un-hides it');
  await noErrors(page, 'custom exercise delete');
  await page.close();
});

test('undoing a meal delete does not drop a meal logged while the undo toast was up', async () => {
  const page = await openApp(browser, buildSeed());
  const r = await page.evaluate(() => {
    window.FB_OK = false; window.FB = null;
    const victim = S.meals[S.meals.length - 1];
    delMeal(victim.id);
    S.meals.push({ id: 424242, date: localDateStr(), foodName: 'ระหว่าง undo', calories: 100, protein: 10, carbs: 10, fat: 2.2 });
    document.getElementById('undo-link').click();
    const stored = JSON.parse(localStorage.getItem('gd_meals'));
    return { victim: stored.some((m) => m.id === victim.id), newer: stored.some((m) => m.id === 424242) };
  });
  assert.ok(r.victim, 'the deleted meal comes back');
  assert.ok(r.newer, 'the meal logged during the toast is kept');
  await page.close();
});

test('a Polar sync updates the log, today and the check-in, and a manual save keeps its marks', async () => {
  const seed = buildSeed();
  const today = dateBack(0), yesterday = dateBack(1);
  seed.gd_sleep_log = seed.gd_sleep_log.filter((s) => s.date !== today);
  seed.gd_sleep = seed.gd_sleep_log[seed.gd_sleep_log.length - 1];
  const page = await openApp(browser, seed);
  const r = await page.evaluate(({ today, yesterday }) => {
    window.FB_OK = false; window.FB = null;
    const night = (date) => ({ date, hours: 7.5, timeInBed: 8, deepSleep: 80, remSleep: 100, bedtime: '23:30', wakeTime: '07:30',
      hrv: 64, respRate: 14.2, nightHR: 51, polarStrain: 58, polarTolerance: 60 });
    showPage('fitness'); showFitnessTab('sleep');
    const changed = applyPolarNights([night(today), night(yesterday)]);
    const row = (d) => JSON.parse(localStorage.getItem('gd_sleep_log')).find((s) => s.date === d);
    const out = { changed, again: applyPolarNights([night(today), night(yesterday)]), today: row(today), yesterday: row(yesterday),
      live: S.sleepData.date, dirty: !!getSyncDirty('gd_sleep_log')[today] };
    loadSleepUI();
    document.getElementById('sleep-hrv').value = '40';
    saveSleep();
    applyPolarNights([Object.assign(night(today), { polarStrain: 62 })]);
    out.afterManual = row(today);
    const card = document.getElementById('daily-checkin-card');
    out.hours = card.querySelector('[data-metric="hours"]').textContent;
    out.card = { shown: card.style.display !== 'none', rows: card.querySelectorAll('[data-metric]').length, bad: /NaN|undefined/.test(card.innerHTML) };
    out.polarHidden = document.getElementById('polar-card').style.display === 'none';
    return out;
  }, { today, yesterday });
  assert.strictEqual(r.changed, 2);
  assert.strictEqual(r.again, 0, 'a second identical sync is a no-op');
  assert.strictEqual(r.today.hrvBaseline, 61, 'baseline comes from the previous nights');
  assert.ok(r.today.sleepScore > 0);
  assert.strictEqual(r.live, today);
  assert.ok(r.dirty, 'marked for upload');
  assert.strictEqual(r.yesterday.hrv, 61, 'the typed HRV is kept');
  assert.strictEqual(r.yesterday.polarStrain, 58, 'the blank is filled');
  assert.strictEqual(r.afterManual.hrv, 40, 'the typed correction survives the next sync');
  assert.strictEqual(r.afterManual.polarStrain, 62, "Polar's own field still refreshes after a manual save");
  assert.strictEqual(r.afterManual.nightHR, 51);
  assert.ok(r.card.shown && r.card.rows >= 8 && !r.card.bad, JSON.stringify(r.card));
  assert.ok(r.hours.includes('7 ชม. 30 นาที'), r.hours);
  assert.ok(r.polarHidden, 'hidden until the Worker says it is available');
  await noErrors(page, 'Polar sync');
  await page.close();
});

test('a weight session saved without a time is completed by the Polar sync', async () => {
  const page = await openApp(browser, buildSeed());
  const r = await page.evaluate(() => {
    window.FB_OK = false; window.FB = null;
    localStorage.setItem('gd_polar_connected', '1');
    showPage('fitness');
    selectPreset('ยกเวท', '🏋️', 3.5);
    document.getElementById('strength-picker-section').style.display = 'block';
    ST.sessionExercises = [{ exerciseId: 'bench', e1RM: 80 }];
    document.getElementById('ft-min').value = '';
    document.getElementById('ft-cal-burn').value = '';
    const before = FT.workouts.length;
    addWorkout();
    const saved = FT.workouts[FT.workouts.length - 1];
    const out = { added: FT.workouts.length - before, pending: saved.polar_pending, list: document.getElementById('page-fitness').textContent.includes('รอข้อมูลจาก Polar') };
    const p = (n) => String(n).padStart(2, '0');
    const t = new Date();
    const start = `${t.getFullYear()}-${p(t.getMonth() + 1)}-${p(t.getDate())}T${p(t.getHours())}:${p(t.getMinutes())}:00`;
    applyPolarExercises([{ id: 'L1', start, min: 60, kcal: 500, avgHr: 118, sport: 'OTHER', detail: 'STRENGTH_TRAINING' }]);
    const done = FT.workouts.find((w) => w.id === saved.id);
    out.done = [done.duration_min, done.calories_burned === calcBurnKcal(3.5, 60), done.avg_hr, !!done.polar_pending];
    return out;
  });
  assert.deepStrictEqual(r, { added: 1, pending: true, list: true, done: [60, true, 118, false] });
  await noErrors(page, 'Polar weight session');
  await page.close();
});

// A Firestore stand-in that keeps water and watch documents, so a second "device" can write.
const watchFBSource = fakeFBSource + `
  window.makeWatchFB = function(water, sessions) {
    var base = makeFakeFB({}, {}), db = { water: new Map(water.map(function(e){ return [e.id, e]; })), sessions: new Map(sessions.map(function(e){ return [e.id, e]; })), health: {} };
    window.__db = db;
    var own = {
      loadWaterEvents: function(){ var r = Array.from(db.water.values()); return new Promise(function(ok){ setTimeout(function(){ ok(r); }, 30); }); },
      saveWaterEvent: function(e){ db.water.set(e.id, e); return Promise.resolve(); },
      delWaterEvent: function(id){ db.water.delete(id); return Promise.resolve(); },
      loadWatchSessions: function(){ return Promise.resolve(Array.from(db.sessions.values())); },
      delWatchSession: function(id){ db.sessions.delete(id); return Promise.resolve(); },
      loadHealthDays: function(){ return Promise.resolve(Object.values(db.health)); },
      saveHealthDay: function(d){ db.health[d.id] = Object.assign({}, db.health[d.id], { date: d.id, weightNo: d.weightNo }); return Promise.resolve(); }
    };
    return new Proxy({}, { get: function(_, k){ return own[k] || base[k]; } });
  };`;

test('a reminder opens its page, once, and leaves Polar\'s query alone', async () => {
  const links = require('./fixtures/watch/links.json');
  const page = await openApp(browser, buildSeed());
  const where = () => page.evaluate(() => {
    const shown = document.querySelector('.page.active').id.replace('page-', '');
    const tab = document.querySelector('[id^="ftab-"].active').id.replace('ftab-', '');
    return { at: shown === 'fitness' ? shown + '-' + tab : shown, hash: location.hash, search: location.search };
  });

  // Kindee already open, with the chat in front and the dashboard on a past day.
  await page.evaluate(() => { window.__same = true; DASH_DATE = '2020-01-01'; openChat(); });
  for (const go of new Set(Object.values(links))) {
    await page.evaluate((g) => { location.hash = 'go=' + g; }, go);
    await page.waitForFunction(() => location.hash === '');
    assert.deepStrictEqual(await where(), { at: go, hash: '', search: '' });
  }
  assert.deepStrictEqual(await page.evaluate(() => [window.__same, DASH_DATE, document.getElementById('chatOverlay').classList.contains('open')]),
    [true, null, false], 'without loading again, today, and with nothing in front');
  await page.evaluate(() => { showPage('log'); location.hash = 'go=constructor'; });
  await page.waitForFunction(() => location.hash === '');
  assert.strictEqual((await where()).at, 'log', 'an unknown page changes nothing');

  // Opened by the reminder.
  const base = page.url().split(/[?#]/)[0];
  await page.goto(base + '?code=abc&state=polar-x#go=fitness-sleep', { waitUntil: 'load' });
  assert.deepStrictEqual(await where(), { at: 'fitness-sleep', hash: '', search: '?code=abc&state=polar-x' });
  await page.reload({ waitUntil: 'load' });
  assert.strictEqual((await where()).at, 'dashboard', 'a refresh does not repeat it');
  await noErrors(page, 'deep links');
  await page.close();
});

test('water from the watch and the phone adds up, on top of the old daily total', async () => {
  const page = await openApp(browser, buildSeed());
  const r = await page.evaluate(async (src) => {
    eval(src);
    const today = localDateStr(), out = {};
    const w = (id, ml, at) => ({ id, date: today, ml, at, src: 'watch' });
    window.FB = makeWatchFB([w('w1', 500, 1)], []); window.FB_OK = true;
    out.base = getTodayWaterMl();
    addWater(250);
    await syncFromWatch();
    out.both = getTodayWaterMl();
    out.shown = document.getElementById('dash-water-val').textContent;
    // Tapped while a read is in flight, and confirmed before that read returns.
    const p = syncFromWatch();
    addWater(1000);
    await p;
    out.inFlight = getTodayWaterMl();
    undoLastWater();
    __db.water.set('w2', w('w2', 300, Date.now() + 1000));
    await syncFromWatch();
    out.withW2 = getTodayWaterMl();
    undoLastWater();
    await syncFromWatch();
    out.undoWatch = getTodayWaterMl();
    out.cloud = [...__db.water.values()].reduce((a, e) => a + e.ml, 0);
    out.oldTotal = JSON.parse(localStorage.getItem('gd_water_log'))[today];
    // Offline: the read rejects and nothing is lost.
    window.FB = { loadWaterEvents: () => Promise.reject(new Error('offline')), loadWatchSessions: () => Promise.reject(new Error('offline')), loadHealthDays: () => Promise.reject(new Error('offline')), saveSetting: () => Promise.resolve() };
    await syncFromWatch();
    out.offline = getTodayWaterMl();
    return out;
  }, watchFBSource);
  assert.deepStrictEqual({ ...r, shown: r.shown.split(' ')[0] }, { base: 2000, both: 2750, shown: '2750', inFlight: 3750, withW2: 3050,
    undoWatch: 2750, cloud: 750, oldTotal: 2000, offline: 2750 });
  await noErrors(page, 'water sync');
  await page.close();
});

test('a weight session from the watch becomes log rows and one workout, once, and Polar completes it', async () => {
  const page = await openApp(browser, buildSeed());
  const r = await page.evaluate(async (src) => {
    eval(src);
    localStorage.setItem('gd_polar_connected', '1');
    const ex = EXERCISE_DB[0], today = localDateStr(), end = Date.now(), start = end - 50 * 60000;
    const prev = new Date(end - 7 * 864e5);
    saveStrengthLog([
      { id: 1, date: localDateStr(prev), exerciseId: ex.id, exerciseName: ex.name, set: 1, weight: 50, reps: 8, rir: null, e1RM: calcE1RM(50, 8, null) },
      { id: 2, date: localDateStr(new Date(start)), exerciseId: ex.id, exerciseName: ex.name, set: 1, weight: 40, reps: 8, rir: null, e1RM: calcE1RM(40, 8, null) },
    ]);
    const session = { id: start, startedAt: start, endedAt: end, exercises: [
      { exerciseId: ex.id, name: ex.name, sets: [{ weight: 60, reps: 8, rir: 1 }, { weight: 60, reps: 6, rir: 0 }] },
      { exerciseId: null, name: 'Zottman Wrist Roller', sets: [{ weight: 0, reps: 12, rir: null }] }] };
    const before = FT.workouts.length;
    window.FB = makeWatchFB([], [session, { id: 'broken' }]); window.FB_OK = true;
    await syncFromWatch();
    __db.sessions.set(session.id, session);   // another read that still sees it
    await syncFromWatch();
    _watch.seen = {};                          // and after a restart
    await syncFromWatch();
    await new Promise((res) => setTimeout(res, 50));
    const log = getStrengthLog(), w = FT.workouts.find((x) => x.id === session.id);
    const out = {
      rows: log.filter((e) => e.id >= start).map((e) => [e.exerciseId === ex.id, e.set, e.weight, e.reps, e.isPR]),
      phoneRowKept: log.some((e) => e.id === 2), added: FT.workouts.length - before,
      pending: w.polar_pending, inbox: [...__db.sessions.keys()], queue: JSON.parse(localStorage.getItem('gd_pending_fb') || '[]').length,
      saved: __fbWrites.filter((x) => x[0] === 'saveWorkout').length,
    };
    const p = (n) => String(n).padStart(2, '0'), t = new Date(start);
    applyPolarExercises([{ id: 'P1', start: `${t.getFullYear()}-${p(t.getMonth() + 1)}-${p(t.getDate())}T${p(t.getHours())}:${p(t.getMinutes())}:00`, min: 52, kcal: 400, avgHr: 120, sport: 'OTHER', detail: 'STRENGTH_TRAINING' }]);
    const d = FT.workouts.find((x) => x.id === session.id);
    out.polar = [d.duration_min, d.calories_burned === calcBurnKcal(3.5, 52), d.avg_hr, !!d.polar_pending, FT.workouts.length - before];
    return out;
  }, watchFBSource);
  assert.deepStrictEqual(r, {
    rows: [[true, 2, 60, 8, true], [true, 3, 60, 6, false], [false, 1, 0, 12, true]],
    phoneRowKept: true, added: 1, pending: true, inbox: ['broken'], queue: 0, saved: 1,
    polar: [52, true, 120, false, 1],
  });
  await noErrors(page, 'watch session');
  await page.close();
});

test('scale weight and resting HR from the phone app arrive once and respect what was typed', async () => {
  const page = await openApp(browser, buildSeed());
  const r = await page.evaluate(async ([src, sample]) => {
    eval(src);
    const back = (n) => { const d = new Date(localDateStr() + 'T12:00:00'); d.setDate(d.getDate() - n); return localDateStr(d); };
    const day = (n, kg, bpm) => ({ ...sample, sleep: undefined, date: back(n), weight: { ...sample.weight, kg, at: new Date(back(n) + 'T07:30:00').getTime() }, rhr: { ...sample.rhr, bpm } });
    WT.log = [{ id: 1, date: back(3), time: '07:00', weight: 72, waist: 80, note: '' }, { id: 2, date: back(2), time: '07:00', weight: 71.8, waist: null, note: '' }];
    localStorage.setItem('gd_weight', JSON.stringify(WT.log));
    const night = (n, x) => ({ date: back(n), hours: 7, hrv: null, rhr: null, ...x });
    localStorage.setItem('gd_sleep_log', JSON.stringify([
      ...[9, 8, 7, 6, 5, 4].map((n) => night(n, { rhr: 48 })), night(2, { rhr: 50 }), night(1), night(0)]));
    localStorage.setItem('gd_wt_analysis', 'old');
    window.FB = makeWatchFB([], []); window.FB_OK = true;
    __db.health = Object.fromEntries([day(2, 70, 61), day(1, 71.5, 58), day(0, 95, 57)].map((d) => [d.date, d]));
    const asked = [];
    window.confirm = (t) => { asked.push(t); return false; };
    await syncFromWatch(); await syncFromWatch();
    const log = () => WT.log.map((e) => [e.date === back(2) ? 'typed' : e.date === back(1) ? 'scale' : e.date === back(0) ? 'odd' : 'old', e.weight]);
    const sleep = JSON.parse(localStorage.getItem('gd_sleep_log')), row = (n) => sleep.find((s) => s.date === back(n));
    const out = { log: log(), asked: asked.length, no: __db.health[back(0)].weightNo, profile: S.profile.weight, cache: localStorage.getItem('gd_wt_analysis'),
      rhr: [2, 1, 0].map((n) => row(n).rhr),
      base: [computeAutoRHRBaseline(back(0), 'auto'), (computeAutoRHRBaseline(back(0), 'typed') || {}).nights],
      saved: __fbWrites.filter((x) => x[0] === 'saveWeight').length };
    handleDeleteWeight(WT.log.find((e) => e.src === 'hc').id);
    await syncFromWatch();
    out.deleted = log();
    // Saving the form keeps the mark that the value is not typed.
    syncSleepLog({ ...row(1), rhrAuto: undefined });
    out.kind = rhrKind(JSON.parse(localStorage.getItem('gd_sleep_log')).find((s) => s.date === back(1)));
    return out;
  }, [watchFBSource, require('./fixtures/watch/health.json')]);
  assert.deepStrictEqual(r, { log: [['old', 72], ['typed', 71.8], ['scale', 71.5]], asked: 1, no: 95, profile: 71.5, cache: null,
    rhr: [50, 58, 57], base: [null, 7], saved: 1, deleted: [['old', 72], ['typed', 71.8]], kind: 'auto' });
  await noErrors(page, 'health days');
  await page.close();
});

test('the plan for the phone reminders waits for the cloud, matches the screen and uploads on change', async () => {
  const page = await openApp(browser, buildSeed());
  const r = await page.evaluate(async (src) => {
    eval(src);
    window.FB = makeWatchFB([], []); window.FB_OK = true;
    const today = localDateStr(), up = () => __fbWrites.filter((x) => x[0] === 'saveSetting' && x[1] === 'notifyPlan');
    localStorage.setItem('gd_sleep_log', JSON.stringify([{ date: today, hours: 7, bedtime: '23:30', wakeTime: '07:00' }]));
    localStorage.removeItem('gd_notify_plan_sig');
    _watch.ready = false; publishNotifyPlan();
    const out = { early: up().length };
    await syncFromWatch(); publishNotifyPlan();
    out.n = up().length; out.plan = up()[0][2];
    const g = getEffectiveGoalToday();
    out.goal = out.plan.cal === Math.round(g.cal) && out.plan.pro === Math.round(g.pro) && out.plan.date === today;
    out.bed = out.plan.bedtime === computeGradualBedtimeTarget('07:00', today, computeSleepOpportunityHours(today), '23:30').hhmm;
    S.meals = S.meals.concat([]); localStorage.setItem('gd_body_comp_logs', JSON.stringify([{ id: 1, date: '2026-01-02' }]));
    publishNotifyPlan();
    out.changed = [up().length, up().pop()[2].bodyCompDate];
    return out;
  }, watchFBSource);
  assert.deepStrictEqual([r.early, r.n, r.goal, r.bed, r.changed], [0, 1, true, true, [2, '2026-01-02']]);
  assert.deepStrictEqual(Object.keys(r.plan).sort(), Object.keys(require('./fixtures/watch/notify.json')).sort());
  await noErrors(page, 'notify plan');
  await page.close();
});

test('a night of whole hours shows 0 minutes, not the grey example number', async () => {
  const page = await openApp(browser, buildSeed());
  const r = await page.evaluate(() => {
    const v = (id) => document.getElementById(id).value, out = [];
    // 3.999 h is 4:00, not 3:60
    [[4, 4.33], [3.999, 5], [4.2, 4.5]].forEach(([hours, timeInBed]) => {
      _fillSleepForm({ hours, timeInBed });
      out.push([v('sleep-hours'), v('sleep-minutes'), v('sleep-tib-h'), v('sleep-tib-m')].join(' '));
    });
    _fillSleepForm({ rhr: 58 });
    out.push(v('sleep-hours') + v('sleep-minutes'));
    return out;
  });
  assert.deepStrictEqual(r, ['4 0 4 20', '4 0 5 0', '4 12 4 30', '']);
  await noErrors(page, 'whole hours');
  await page.close();
});
test('a short night Polar skipped comes from Samsung Health at once, and Polar still wins', async () => {
  const page = await openApp(browser, buildSeed());
  const r = await page.evaluate(async ([src, sample]) => {
    eval(src);
    localStorage.setItem('gd_polar_connected', '1');
    localStorage.setItem('gd_sleep_log', '[]');
    window.FB = makeWatchFB([], []); window.FB_OK = true;
    const today = localDateStr(), row = () => JSON.parse(localStorage.getItem('gd_sleep_log'))[0];
    __db.health = { [today]: { date: today, sleep: sample.sleep, rhr: sample.rhr } };
    await syncFromWatch();
    const out = { first: [row().hours, row().bedtime, row().rhr, row().sleepScore > 0, S.sleepData.hours] };
    applyPolarNights([{ date: today, hours: 4.5, bedtime: '01:15', wakeTime: '06:00', hrv: 50 }]);
    await syncFromWatch();
    out.polar = [row().hours, row().bedtime, row().deepSleep, row().hrv, S.sleepData.hours];
    // A longer night comes in at once too, whatever the time: an empty form looks like lost data.
    localStorage.setItem('gd_sleep_log', '[]'); S.sleepData = null; loadSleepUI();
    __db.health[today].sleep = Object.assign({}, sample.sleep, { hours: 4.2, timeInBed: 4.5 });
    await syncFromWatch();
    out.longer = [row().hours, S.sleepData.hours, _sleepFormIsBlank()];
    applyPolarNights([{ date: today, hours: 4.1, bedtime: '01:15', wakeTime: '06:00' }]);
    out.longer.push(row().hours);
    return out;
  }, [watchFBSource, require('./fixtures/watch/health.json')]);
  assert.deepStrictEqual(r, { first: [3.25, '02:30', 58, true, 3.25], polar: [4.5, '01:15', null, 50, 4.5], longer: [4.2, 4.2, false, 4.1] });
  await noErrors(page, 'short night');
  await page.close();
});

test('the watch plan carries last weights and rest times, and uploads only on change', async () => {
  const page = await openApp(browser, buildSeed());
  const r = await page.evaluate(async (src) => {
    eval(src);
    const ex = EXERCISE_DB.find((e) => exerciseTier(e) === 'compound');
    window.FB = makeWatchFB([], []); window.FB_OK = true;
    localStorage.setItem('gd_workout_plan', JSON.stringify({ savedAt: '2026-12-01T00:00:00Z', plan: { days: PLAN_DAY_NAMES.map((day, i) => ({
      day, theme: i ? 'พัก' : 'Push', exercises: i ? [] : [{ name: ex.name, type: 'strength', sets: 4, reps: 8 }, { name: 'วิ่ง', type: 'cardio', duration_min: 30 }] })) } }));
    saveStrengthLog([{ id: 1, date: '2026-12-20', exerciseId: ex.id, weight: 55, reps: 7, e1RM: 68 }]);
    publishWatchPlan(); publishWatchPlan();
    const up = __fbWrites.filter((x) => x[0] === 'saveSetting' && x[1] === 'watchPlan');
    return { n: up.length, days: up[0][2].days.length, sunday: up[0][2].days[0], id: ex.id, name: ex.name, goal: up[0][2].waterGoalMl === getWaterGoalMl(),
      library: up[0][2].library, dbSize: EXERCISE_DB.length,
      custom: (() => {
        const last = () => __fbWrites.filter((x) => x[0] === 'saveSetting' && x[1] === 'watchPlan').pop()[2].library;
        const mine = () => last().filter((e) => e.group === 'custom').map((e) => e.name);
        document.getElementById('ex-search-input').value = 'Zercher';
        addCustomExerciseFromSearch();
        const added = mine();
        window.confirm = () => true;
        deleteCustomExercise('custom-zercher');
        return [added, mine()];
      })() };
  }, watchFBSource);
  assert.strictEqual(r.n, 1);
  assert.strictEqual(r.days, 7);
  assert.ok(r.goal);
  assert.deepStrictEqual(r.sunday, { dow: 0, theme: 'Push', exercises: [
    { exerciseId: r.id, name: r.name, sets: 4, reps: 8, restSec: 120, lastWeight: 55, lastReps: 7 }] });
  // The file the Wear OS app's tests parse: same fields, same types.
  const shape = (o) => Object.entries(o).map(([k, v]) => k + ':' + typeof v).sort();
  const sample = require('./fixtures/watch/plan.json');
  assert.deepStrictEqual(shape(r.sunday), shape(sample.days[0]));
  assert.deepStrictEqual(shape(r.sunday.exercises[0]), shape(sample.days[0].exercises[0]));
  assert.deepStrictEqual(shape(r.library.find((e) => e.exerciseId === r.id)), shape(sample.library[0]));
  assert.ok(r.library.length >= r.dbSize, 'every exercise of the picker is offered');
  const lifted = r.library.find((e) => e.exerciseId === r.id);
  assert.deepStrictEqual([lifted.lastWeight, lifted.reps, lifted.restSec], [55, 7, 120]);
  assert.deepStrictEqual(r.custom, [['Zercher'], []], 'own exercises come and go with the picker');
  await noErrors(page, 'watch plan');
  await page.close();
});

test('saving an exercise twice from the sheet replaces the day\'s sets and keeps the PR baseline', async () => {
  const page = await openApp(browser, buildSeed());
  const r = await page.evaluate(() => {
    window.FB_OK = false; window.FB = null;
    const ex = EXERCISE_DB[0];
    saveStrengthLog([{ id: 1, date: '2026-01-01', exerciseId: ex.id, weight: 50, reps: 8, e1RM: calcE1RM(50, 8, null) }]);
    showPage('fitness');
    const save = (sets) => { openExSheet(ex.id); ST.sets = sets; renderSetRows(); confirmExerciseFromSheet(); };
    save([{ weight: 60, reps: 8, rir: 1, done: true }]);
    save([{ weight: 60, reps: 8, rir: '', done: true }, { weight: 65, reps: 5, rir: 0, done: true }, { weight: 65, reps: '', done: false }]);
    return getStrengthLog().filter((e) => e.id !== 1).map((e) => [e.date === localDateStr(), e.exerciseName === ex.name, e.muscle === ex.muscle, e.set, e.weight, e.reps, e.rir, e.e1RM, e.isPR]);
  });
  assert.deepStrictEqual(r, [[true, true, true, 1, 60, 8, null, 76, true], [true, true, true, 2, 65, 5, 0, 75.8, false]]);
  await noErrors(page, 'exercise sheet');
  await page.close();
});

// Two devices against one fake Firestore; counts what each load really reads.
test('a collection is read again only when another device wrote to it, and never lost on a failed read', async () => {
  const page = await openApp(browser, buildSeed());
  const r = await page.evaluate(async () => {
    window.FB_OK = false; window.FB = null;
    const db = { meals: new Map([[1, { id: 1 }]]), revs: {} }; let reads = 0, down = false;
    const ok = (v) => down ? Promise.reject(new Error('RESOURCE_EXHAUSTED')) : Promise.resolve(v);
    const raw = () => {
      const FB = {
        loadRevs: () => ok(JSON.parse(JSON.stringify(db.revs))),
        saveRevs: (f) => ok().then(() => Object.keys(f).forEach((c) => { db.revs[c] = Object.assign({}, db.revs[c], f[c]); })),
        loadMeals: () => { reads++; return ok([...db.meals.values()]); },
        saveMeal: (m) => ok().then(() => { db.meals.set(m.id, m); }), delMeal: (id) => ok().then(() => { db.meals.delete(id); }),
      };
      Object.values(REV_COLLECTIONS).forEach((c) => [c.load, ...c.writes].forEach((k) => { FB[k] = FB[k] || (() => ok([])); }));
      return FB;
    };
    ['gd_revs_seen', 'gd_revs_pending', 'gd_meals'].forEach((k) => localStorage.removeItem(k));
    const FB = withReadCheck(raw()), out = [];
    const load = async (merge = true) => {
      const before = reads, rows = await FB.loadMeals();
      if (merge) { localStorage.setItem('gd_meals', JSON.stringify(rows)); FB.markMerged(['meals']); }
      out.push([reads - before, rows.length]);
    };
    await load(false); await load(); await load();          // dropped half way: read again; then the local copy
    localStorage.setItem('gd_meals', JSON.stringify([{ id: 1 }, { id: 2 }]));
    await FB.saveMeal({ id: 2 }); await FB.announceWrites();
    await load();                                           // its own write
    db.meals.set(3, { id: 3 }); db.revs.meals.other = 5;
    await load(); await load();                             // another device's write
    const during = FB.loadMeals();                          // logged while a load is under way
    await FB.saveMeal({ id: 4 });
    localStorage.setItem('gd_meals', JSON.stringify(await during)); FB.markMerged(['meals']);
    await load();
    down = true;
    const failed = await FB.loadMeals().then(() => 'resolved', () => 'rejected');
    await FB.delMeal(3).catch(() => {}); await FB.announceWrites();
    const kept = !!JSON.parse(localStorage.getItem('gd_revs_pending')).meals;
    down = false; await FB.announceWrites();
    const sent = Object.keys(JSON.parse(localStorage.getItem('gd_revs_pending'))).length;
    const seen = JSON.parse(localStorage.getItem('gd_revs_seen')); seen.meals.day = '2020-01-01';
    localStorage.setItem('gd_revs_seen', JSON.stringify(seen));
    await load();                                           // a new day
    return { out, failed, kept, sent };
  });
  assert.deepStrictEqual(r, { out: [[1, 1], [1, 1], [0, 1], [0, 2], [1, 3], [0, 3], [1, 4], [1, 4]], failed: 'rejected', kept: true, sent: 0 });
  await noErrors(page, 'read check');
  await page.close();
});

test('water and health days are read in full once a day, then only the last days', async () => {
  const page = await openApp(browser, buildSeed());
  const r = await page.evaluate(async (src) => {
    eval(src);
    const FB = makeWatchFB([], []), asked = { water: [], health: [] }, ago = (d) => Math.round((new Date(localDateStr() + 'T12:00:00') - new Date(d + 'T12:00:00')) / 864e5);
    window.FB = new Proxy({}, { get: (_, k) => k === 'loadWaterEvents' ? (d) => { asked.water.push(ago(d)); return FB[k](d); }
      : k === 'loadHealthDays' ? (d) => { asked.health.push(ago(d)); return FB[k](d); } : k === 'markMerged' ? undefined : FB[k] });
    window.FB_OK = true;
    const old = new Date(); old.setDate(old.getDate() - 30);
    saveWaterEvents([{ id: 'old', date: localDateStr(old), ml: 300, at: 1, src: 'app' }]);
    __db.water.set('old', getWaterEvents()[0]);
    await syncFromWatch(); await syncFromWatch();
    return { asked, old: getWaterEvents().some((e) => e.id === 'old') };
  }, watchFBSource);
  assert.deepStrictEqual(r, { asked: { water: [120, 4], health: [31, 4] }, old: true });
  await page.close();
});

test('reopening the app costs no AI call and keeps the AI results, even when the goal was set on another device', async () => {
  const seed = buildSeed(), cloud = seed.gd_goals;
  delete seed.gd_goals;                       // this device never saved a goal itself
  const page = await openApp(browser, seed, { settleMs: 500 });
  const open = () => page.evaluate(async (cloud) => {
    let ai = 0;
    window.fetch = (u) => { if (String(u).includes('/gemini')) ai++;
      return Promise.resolve(new Response(JSON.stringify({ candidates: [{ content: { parts: [{ text: '{"good":["GOOD' + Date.now() + '"],"watch":[]}' }] } }] }))); };
    const settle = () => new Promise((r) => setTimeout(r, 500));
    const lists = { loadMeals: S.meals, loadFavorites: S.favorites, loadBodyComps: safeJSON('gd_body_comp_logs', []), loadWorkouts: FT.workouts,
      loadWeights: safeJSON('gd_weight', []), loadStrengthLog: getStrengthLog(), loadSleepLog: safeJSON('gd_sleep_log', []) };
    const settings = { goals: cloud, profile: safeJSON('gd_profile', null), fitnessTarget: safeJSON('gd_ft_target', null) };
    window.AUTH_USER = { uid: 'u', getIdToken: () => Promise.resolve('t') };
    window.FB = new Proxy({}, { get: (_, k) => k === 'markMerged' ? undefined : (a, d) => Promise.resolve(
      k === 'loadSetting' ? (a in settings ? settings[a] : d === undefined ? null : d) : k.startsWith('load') ? (lists[k] || []) : undefined) });
    window.FB_OK = true;
    loadRemoteData(); await settle();
    const onOpen = ai, kept = !!localStorage.getItem('gd_daily_summary');
    localStorage.setItem('gd_daily_summary', JSON.stringify({ date: localDateStr(), html: 'x' }));
    // A new weight today clears the caches, but says nothing new about last week.
    clearGoalDependentCaches(); localStorage.setItem('gd_daily_summary', JSON.stringify({ date: localDateStr(), html: 'x' }));
    render(); await settle();
    const afterEdit = ai - onOpen, shown = /GOOD/.test(document.getElementById('weekly-report-body').textContent);
    return { onOpen, kept, afterEdit, shown };
  }, cloud);
  const first = await open();
  assert.deepStrictEqual([first.onOpen, first.afterEdit, first.shown], [1, 0, true], 'written once');
  for (let i = 0; i < 2; i++) {
    await reopen(page); await page.waitForTimeout(500);
    assert.deepStrictEqual(await open(), { onOpen: 0, kept: true, afterEdit: 0, shown: true });
  }
  const refreshed = await page.evaluate(async () => {
    let ai = 0; const f = window.fetch; window.fetch = (u) => { ai++; return f(u); };
    document.querySelector('.wk-refresh-btn').click(); await new Promise((r) => setTimeout(r, 300)); return ai;
  });
  assert.strictEqual(refreshed, 1, 'the refresh button still asks again');
  await noErrors(page, 'reopening');
  await page.close();
});

test('the five fitness tabs and four analysis panes, with the old tab names still working', async () => {
  const page = await openApp(browser, buildSeed());
  const r = await page.evaluate(() => {
    showPage('fitness');
    const seen = () => [
      [...document.querySelectorAll('[id^="ftab-content-"]')].filter((e) => e.style.display !== 'none').map((e) => e.id.replace('ftab-content-', '')).join(),
      document.querySelector('.tab-pill[id^="ftab-"].active').id.replace('ftab-', ''),
      [...document.querySelectorAll('[id^="ins-pane-"]')].filter((e) => e.style.display !== 'none').map((e) => e.id.replace('ins-pane-', '')).join(),
    ].join('/');
    const out = {};
    for (const t of ['today', 'plan', 'strength', 'sleep']) { showFitnessTab(t); out[t] = seen().split('/').slice(0, 2).join('/'); }
    for (const t of ['chart', 'target', 'insights']) { showFitnessTab(t); out[t] = seen(); }
    showFitnessTab('insights', 'weight'); out.weight = seen();
    showInsightsPane('behavior'); out.behavior = seen();
    const inside = (id) => { const p = document.getElementById(id).closest('[id^="ins-pane-"],[id^="ftab-content-"]'); return p.id; };
    out.where = ['ftChartCombined', 'ftChartNet', 'targetTrendChart', 'ft-target-dashboard', 'recovery-analysis-card', 'polar-card', 'daily-checkin-card'].map(inside);
    return out;
  });
  assert.deepStrictEqual(r, {
    today: 'today/today', plan: 'plan/plan', strength: 'strength/strength', sleep: 'sleep/sleep',
    chart: 'insights/insights/week', target: 'insights/insights/target', insights: 'insights/insights/week',
    weight: 'insights/insights/weight', behavior: 'insights/insights/behavior',
    where: ['ins-pane-week', 'ins-pane-week', 'ins-pane-weight', 'ins-pane-target', 'ftab-content-sleep', 'ftab-content-sleep', 'ftab-content-sleep'],
  });
  // Tabs and header stay on screen, with nothing to swipe, on every width the app is used at.
  for (const width of [360, 430, 768]) {
    await page.setViewportSize({ width, height: 800 });
    const fit = await page.evaluate(() => {
      const row = document.querySelector('.tab-fit');
      const btns = [...document.querySelectorAll('.hdr-btn')].map((b) => b.getBoundingClientRect());
      return { swipe: row.scrollWidth > row.clientWidth, cut: [...document.querySelectorAll('.tab-fit button,.seg-row button')].filter((b) => b.offsetParent && b.scrollWidth > b.clientWidth).length,
        small: btns.filter((b) => b.width < 44 || b.height < 44 || b.right > innerWidth).length, logo: document.querySelector('.logo-icon').getBoundingClientRect().left >= 0,
        wide: document.documentElement.scrollWidth > innerWidth };
    });
    assert.deepStrictEqual(fit, { swipe: false, cut: 0, small: 0, logo: true, wide: false }, width + 'px');
  }
  // The largest text on the narrowest phone: Settings, where it is turned down again, stays reachable.
  await page.setViewportSize({ width: 360, height: 800 });
  const big = await page.evaluate(() => {
    document.documentElement.style.zoom = Math.max(...TEXT_SCALE_LEVELS) + '%';
    const head = document.querySelector('.header').getBoundingClientRect(), last = [...document.querySelectorAll('.hdr-btn')].pop().getBoundingClientRect();
    return { inside: last.right <= head.right, cut: [...document.querySelectorAll('.tab-fit button,.seg-row button')].filter((b) => b.offsetParent && b.scrollWidth > b.clientWidth).map((b) => b.textContent) };
  });
  assert.deepStrictEqual(big, { inside: true, cut: [] });
  await noErrors(page, 'fitness tabs');
  await page.close();
});

test('the plan tab opens on today, switches day in one tap, and today\'s plan still opens the exercise sheet', async () => {
  const names = ['วันอาทิตย์', 'วันจันทร์', 'วันอังคาร', 'วันพุธ', 'วันพฤหัสบดี', 'วันศุกร์', 'วันเสาร์'];
  const today = new Date(dateBack(0) + 'T12:00:00').getDay();
  const rest = (today + 1) % 7;
  const days = names.map((day, i) => (i === rest ? { day, theme: 'พัก', exercises: [] }
    : { day, theme: 'Lift ' + i, exercises: [{ name: 'Bench Press', sets: 3, reps: '8', intensity: 'RIR 2', cal: 90 }] }));
  const page = await openApp(browser, Object.assign(buildSeed(), { gd_workout_plan: { savedAt: '2026-01-01T00:00:00Z', plan: { summary: 'S', days } } }));
  const r = await page.evaluate((restName) => {
    window.FB_OK = false; window.FB = null;
    showPage('fitness'); showFitnessTab('plan');
    const shown = () => [...document.querySelectorAll('#planResult .plan-day-badge')].map((e) => e.textContent);
    const strip = () => [...document.querySelectorAll('.plan-strip-day')];
    const out = { first: shown(), order: strip().map((b) => b.textContent).join(' '), rests: strip().filter((b) => b.querySelector('.rest')).length };
    strip().find((b) => b.getAttribute('aria-label').startsWith(restName)).click();
    out.tapped = shown(); out.active = strip().filter((b) => b.classList.contains('active')).length;
    selectPlanDay('all'); out.all = shown().length;
    showFitnessTab('today');
    const form = document.getElementById('add-workout-card');
    out.folded = !form.open;
    document.querySelector('#today-plan-body button').click();
    out.sheet = document.getElementById('ex-sheet-overlay').classList.contains('open') || getComputedStyle(document.getElementById('ex-sheet-overlay')).display !== 'none';
    out.opened = form.open;
    return out;
  }, names[rest]);
  assert.deepStrictEqual(r, { first: [names[today]], order: 'จ อ พ พฤ ศ ส อา', rests: 1, tapped: [names[rest]], active: 1, all: 7, folded: true, sheet: true, opened: true });
  await noErrors(page, 'plan day strip');
  await page.close();
});

test('the sleep form folds once the night has data, and the summary shows the reminder\'s bedtime', async () => {
  const page = await openApp(browser, buildSeed());
  const r = await page.evaluate((missing) => {
    window.FB_OK = false; window.FB = null;
    const fold = document.getElementById('sleep-form-fold'), sum = document.getElementById('sleep-summary-card'), out = {};
    showPage('fitness'); showFitnessTab('sleep');
    out.withData = fold.open;
    const bed = buildNotifyPlan().bedtime;
    out.bed = !!bed && sum.textContent.includes(bed);
    onSleepDateChange(missing); out.emptyNight = fold.open;
    onSleepDateChange(localDateStr()); out.back = fold.open;
    // No night yet today: the form is open and the card says whose night it shows.
    localStorage.setItem('gd_sleep_log', JSON.stringify(safeJSON('gd_sleep_log', []).filter((s) => s.date !== localDateStr())));
    S.sleepData = null;
    showFitnessTab('sleep');
    out.noToday = [fold.open, sum.textContent.includes('คืนล่าสุด'), sum.textContent.includes('รอข้อมูลคืนที่ผ่านมา')];
    return out;
  }, dateBack(60));
  assert.deepStrictEqual(r, { withData: false, bed: true, emptyNight: true, back: false, noToday: [true, true, true] });
  await noErrors(page, 'sleep tab');
  await page.close();
});

test('"what should I eat" quotes the dashboard\'s goal and fills the chat without sending', async () => {
  const seed = buildSeed();
  seed.gd_meals = seed.gd_meals.filter((m) => m.date !== dateBack(0) || m.label === 'มื้อเช้า');
  const page = await openApp(browser, seed);
  const r = await page.evaluate(() => {
    let sent = 0; window.sendChatMessage = () => { sent++; };
    updateDash();
    const btn = document.getElementById('macro-gap-btn'), g = getEffectiveGoalToday();
    const out = { shown: btn.style.display !== 'none', pro: btn.textContent.includes('ขาดโปรตีน ' + Math.round(g.pro - 42) + 'g'), left: btn.textContent.includes('เหลือ ' + Math.round(g.cal - 620) + ' kcal') };
    btn.click();
    const text = document.getElementById('chatInput').value;
    out.asked = text.includes('เป้าวันนี้ ' + g.cal + ' kcal') && text.includes('620 kcal');
    out.open = document.getElementById('chatOverlay').classList.contains('open');
    out.sent = sent;
    closeChat();
    // Another day has nothing left to eat, and a day without a meal has nothing to go on.
    DASH_DATE = _shiftDateStr(localDateStr(), -1); updateDash();
    out.past = btn.style.display === 'none';
    DASH_DATE = null; S.meals = S.meals.filter((m) => m.date !== localDateStr()); updateDash();
    out.noMeal = btn.style.display === 'none';
    return out;
  });
  assert.deepStrictEqual(r, { shown: true, pro: true, left: true, asked: true, open: true, sent: 0, past: true, noMeal: true });
  await noErrors(page, 'macro gap');
  await page.close();
});

test('the weight and recovery cards open their pages, and the 28-day grid is drawn', async () => {
  const page = await openApp(browser, buildSeed());
  const r = await page.evaluate(() => {
    const at = () => document.querySelector('.page.active').id + '/' + document.querySelector('[id^="ftab-"].active').id;
    const out = { cells: document.querySelectorAll('.cs-grid .cs').length, today: document.querySelectorAll('.cs-today').length };
    document.getElementById('dash-weight-result').click(); out.weight = at().split('/')[0];
    showPage('dashboard');
    document.getElementById('dash-recovery-result').click(); out.sleep = at();
    return out;
  });
  assert.deepStrictEqual(r, { cells: 28, today: 1, weight: 'page-weight', sleep: 'page-fitness/ftab-sleep' });
  await noErrors(page, 'dashboard cards');
  await page.close();
});

test('a scanned label asks how many servings, then saves in one tap', async () => {
  const page = await openApp(browser, buildSeed());
  const r = await page.evaluate(async () => {
    const wait = () => new Promise((res) => setTimeout(res, 50));
    const shown = (id) => getComputedStyle(document.getElementById(id)).display !== 'none';
    window.aiAvailable = () => true;
    let answer, body, finish;
    window.geminiCall = (k, b) => { body = b; return new Promise((res) => { finish = () => res({ candidates: [{ content: { parts: [{ text: JSON.stringify(answer) }] } }] }); }); };
    const scan = async (a) => { answer = a; scanLabel('data:image/jpeg;base64,/9j/AAAA'); const loading = shown('loadingDiv'); finish(); await wait(); return loading; };
    showPage('analyze');
    const out = {};
    out.loading = await scan({ found: true, foodName: 'นมถั่วเหลือง', basis: 'serving', servingText: '1 กล่อง (200 มล.)', servingAmount: 200, unit: 'ml', servingsPerPack: 4, calories: 120, protein: 7, carbs: 14, fat: 4, fiber: 1, sodium: 100 });
    out.sent = body.contents[0].parts.length;
    out.asked = [shown('labelCard'), shown('resultCard'), document.getElementById('lb-ask').textContent, curResult];
    out.choices = [...document.querySelectorAll('#lb-amounts button')].map((b) => b.dataset.amount);
    document.querySelector('#lb-amounts [data-amount="2"]').click();
    out.two = [shown('resultCard'), document.getElementById('resCal').textContent, document.getElementById('resPro').textContent];
    const n = S.meals.length;
    saveMeal();
    const m = S.meals[S.meals.length - 1];
    out.saved = [S.meals.length - n, m.foodName, m.calories, m.protein, m.carbs, m.fat, shown('labelCard')];

    await scan({ found: true, basis: 'serving', servingText: '1 ซอง', calories: 150, protein: null, carbs: null, fat: 5, sodium: 300 });
    pickLabelAmount(1);
    out.front = [shown('resultCard'), shown('lb-missing'), curResult];
    document.getElementById('lb-protein').value = '3'; document.getElementById('lb-carbs').value = '23'; updateLabelResult();
    out.filled = curResult.calories;
    addFoodPhoto('data:image/jpeg;base64,/9j/AAAA');
    out.moved = [shown('labelCard'), curResult];
    resetAnalyze();

    // Left while it was reading: the answer must not come back over what is on screen.
    scanLabel('data:image/jpeg;base64,/9j/AAAA'); const late = finish;
    switchMode('text'); late(); await wait();
    out.late = [shown('labelCard'), shown('loadingDiv')];
    switchMode('photo');
    await scan({ found: false });
    out.none = shown('labelCard');
    return out;
  });
  assert.deepStrictEqual([r.loading, r.sent], [true, 2]);
  assert.deepStrictEqual(r.asked, [true, false, 'กินไปกี่หน่วยบริโภค?', null], 'no amount is assumed');
  assert.deepStrictEqual(r.choices, ['0.5', '1', '2', '4']);
  assert.deepStrictEqual(r.two, [true, '240', '14g']);
  assert.deepStrictEqual(r.saved, [1, 'นมถั่วเหลือง', 240, 14, 28, 8, false]);
  assert.deepStrictEqual(r.front, [false, true, null], 'a front label lacks protein and carbs');
  assert.strictEqual(r.filled, 150);
  assert.deepStrictEqual(r.moved, [false, null]);
  assert.deepStrictEqual(r.late, [false, false]);
  assert.strictEqual(r.none, false);
  await noErrors(page, 'scanning a label');
  await page.close();
});

test('two photos of one angle can be compared by sliding, with that day\'s numbers', async () => {
  const px = 'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==';
  const seed = buildSeed();
  const photo = (id, back, angle) => ({ id, date: dateBack(back), angle, imageB64: px });
  seed.gd_progress_photos = [photo(1, 60, 'front'), photo(2, 30, 'side'), photo(3, 30, 'front'), photo(4, 1, 'front')];
  seed.gd_weight = [{ id: 1, date: dateBack(60), time: '07:00', weight: 80, waist: 92 }, { id: 2, date: dateBack(2), time: '07:00', weight: 76.4, waist: 88 }];
  const page = await openApp(browser, seed);
  await page.setViewportSize({ width: 360, height: 800 });
  await page.evaluate(() => { showPage('weight'); initWeightTab(); });
  await page.waitForTimeout(200);
  const before = await page.evaluate(() => document.querySelectorAll('#vp-cmp-body img').length);
  assert.strictEqual(before, 0, 'no image is loaded until it is opened');
  // Clicked in the page: in CI the sign-in overlay covers it.
  await page.evaluate(() => document.querySelector('#vp-compare > summary').click());
  await page.waitForSelector('#vp-cmp-before');
  const r = await page.evaluate(() => {
    const slider = document.querySelector('#vp-cmp-body input[type=range]');
    slider.value = 20; slider.dispatchEvent(new Event('input'));
    const box = document.querySelector('.vp-cmp-view').getBoundingClientRect();
    return {
      angles: document.querySelectorAll('#vp-cmp-angles button').length,
      picked: [document.getElementById('vp-cmp-a').value, document.getElementById('vp-cmp-b').value],
      clip: document.getElementById('vp-cmp-before').style.clipPath, line: document.getElementById('vp-cmp-line').style.left,
      text: document.querySelector('.vp-cmp-table').textContent, fits: box.right <= innerWidth && document.documentElement.scrollWidth <= innerWidth,
    };
  });
  assert.strictEqual(r.angles, 1, 'one side photo cannot be compared');
  assert.deepStrictEqual(r.picked, ['1', '4'], 'the oldest and the newest');
  assert.match(r.clip, /80%/);
  assert.strictEqual(r.line, '20%');
  assert.match(r.text, /80 กก\..*76\.4 กก\.วัด.*-3\.6/, 'a weight from the day before says so');
  assert.match(r.text, /-4/);
  assert.ok(r.fits);
  await noErrors(page, 'comparing photos');
  await page.close();
});

test('a Polar session logged as the wrong activity can be corrected, and a sync leaves it so', async () => {
  const page = await openApp(browser, Object.assign(buildSeed(), { gd_workouts: [], gd_wh: 'https://script.google.com/x' }));
  await page.setViewportSize({ width: 360, height: 780 });
  const r = await page.evaluate(() => {
    const out = {}, $ = (id) => document.getElementById(id), sheet = [];
    const real = window.fetch;
    window.fetch = (u, o) => { if (o && /Workouts/.test(o.body || '')) sheet.push(JSON.parse(o.body)); return real(u, o); };
    const type = (id, v) => { $(id).focus(); $(id).value = v; $(id).dispatchEvent(new Event('input')); };
    const run = { id: 'P1', start: localDateStr() + 'T07:00:00', min: 40, kcal: 300, avgHr: 130, sport: 'RUNNING', detail: 'TREADMILL_RUNNING' };
    localStorage.setItem('gd_polar_exercises', JSON.stringify([run]));
    showPage('fitness'); showFitnessTab('today');
    applyPolarExercises([run]);
    const w = () => FT.workouts.find((x) => x.polar_id === 'P1');
    out.imported = [w().name, w().calories_burned, w().session_steps, sheet.length];
    delete w().polar_kcal;   // imported before it was stored
    const id = w().id;
    document.querySelector('#ft-today-list [aria-label="แก้ไข workout"]').click();
    out.open = [$('we-activity').value, $('we-kcal').value, $('we-use-polar').classList.contains('active')];
    $('we-activity').value = 'เดินชันลู่'; $('we-activity').dispatchEvent(new Event('change'));
    out.defaultMet = +$('we-kcal').value === calcBurnKcal(8.8, 40);
    type('we-speed', '5'); type('we-incline', '10');
    const met = treadmillWalkMet(5, 10);
    const box = document.querySelector('#workoutEditModal > div').getBoundingClientRect();
    out.fits = box.left >= 0 && box.right <= innerWidth && box.bottom <= innerHeight;
    saveWorkoutEdit();
    out.saved = [w().id === id, w().name, w().met === met, w().calories_burned === calcBurnKcal(met, 40), w().cal_source, w().session_steps, w().polar_kcal, w().avg_hr];
    out.stored = JSON.parse(localStorage.getItem('gd_workouts')).find((x) => x.id === id).name;
    applyPolarExercises([run]);
    out.synced = [FT.workouts.length, w().name];
    out.sheet = sheet.map((x) => [x.action, x.workout.id === id, x.workout.name]);
    openWorkoutEdit(id);
    out.again = [$('we-activity').value, $('we-speed').value, $('we-incline').value];
    pickWorkoutEditKcal('polar'); saveWorkoutEdit();
    out.polar = [w().calories_burned, w().cal_source, w().name];

    // Weights: only the time and the calories, the exercises stay.
    FT.workouts.push({ id: 5, date: localDateStr(), time: '18:00', name: 'ยกเวท: Squat', icon: 'x', duration_min: 60, calories_burned: calcBurnKcal(3.5, 60), cal_source: 'met', met: 3.5, exercises: [{ exerciseId: 'squat', e1RM: 100 }] });
    openWorkoutEdit(5);
    out.noActivity = $('we-activity-box').style.display;
    type('we-min', '45'); saveWorkoutEdit();
    const l = FT.workouts.find((x) => x.id === 5);
    out.lift = [l.name, l.duration_min, l.calories_burned === calcBurnKcal(3.5, 45), l.exercises.length];
    return out;
  });
  assert.deepStrictEqual(r.imported, ['วิ่งลู่', 300, 6400, 1]);
  assert.deepStrictEqual(r.open, ['วิ่งลู่', '300', true]);
  assert.ok(r.defaultMet && r.fits);
  assert.deepStrictEqual(r.saved, [true, 'เดินชันลู่', true, true, 'met', 4400, 300, 130]);
  assert.strictEqual(r.stored, 'เดินชันลู่');
  assert.deepStrictEqual(r.synced, [1, 'เดินชันลู่']);
  assert.deepStrictEqual(r.sheet, [['addWorkout', true, 'วิ่งลู่'], ['updateWorkout', true, 'เดินชันลู่']], 'an edit replaces the row in the sheet');
  assert.deepStrictEqual(r.again, ['เดินชันลู่', '5', '10']);
  assert.deepStrictEqual(r.polar, [300, 'override', 'เดินชันลู่']);
  assert.strictEqual(r.noActivity, 'none');
  assert.deepStrictEqual(r.lift, ['ยกเวท: Squat', 45, true, 1]);
  await noErrors(page, 'editing a workout');
  await page.close();
});

test('quick log lists the menus of this time of day first, and one tap still logs', async () => {
  const seed = buildSeed(), meals = [];
  const add = (back, foodName, time, label) => meals.push({ id: 7000 + meals.length, date: dateBack(back), time, label, foodName, calories: 400, protein: 30, carbs: 40, fat: 13 });
  [12, 11, 10].forEach((d) => add(d, 'โจ๊กหมู', '08:00', 'มื้อเช้า'));
  [6, 5].forEach((d) => add(d, 'ปลาเผา', '19:00', 'มื้อเย็น'));
  for (let i = 0; i < 9; i++) add(1, 'เมนู ' + i, '13:00', 'มื้อกลางวัน');
  const fav = (id, foodName) => ({ id, foodName, calories: 400, protein: 30, carbs: 40, fat: 13, items: [] });
  const page = await openApp(browser, Object.assign(seed, { gd_meals: meals, gd_favorites: [fav(1, 'ไข่ต้ม'), fav(2, 'ปลาเผา')] }));
  await page.setViewportSize({ width: 360, height: 780 });
  const r = await page.evaluate(() => {
    const names = (id) => [...document.querySelectorAll('#' + id + ' .meal-item')].map((e) =>
      e.querySelector('.meal-name').textContent + (e.querySelector('.quicklog-often') ? '*' : ''));
    const at = (h) => { window.dayHour = () => h; openQuickLogSheet(); return { fav: names('quicklog-fav-list'), recent: names('quicklog-recent-list') }; };
    const out = { key: S.favorites.length, night: at(25), morning: at(8), evening: at(19) };
    const box = document.getElementById('quicklog-sheet');
    out.fits = box.scrollWidth <= box.clientWidth;
    const n = S.meals.length;
    document.querySelector('#quicklog-fav-list .meal-item').click();
    out.asked = document.getElementById('favUseName').textContent;
    confirmUseFavorite();
    out.logged = [S.meals.length - n, S.meals[S.meals.length - 1].foodName];
    return out;
  });
  assert.strictEqual(r.key, 2);
  const last8 = [8, 7, 6, 5, 4, 3, 2, 1].map((i) => 'เมนู ' + i);
  assert.deepStrictEqual(r.night, { fav: ['ไข่ต้ม', 'ปลาเผา'], recent: last8 }, 'nothing usual at this hour: as before');
  assert.deepStrictEqual(r.morning, { fav: ['ไข่ต้ม', 'ปลาเผา'], recent: ['โจ๊กหมู*', ...last8] }, 'found further back than the last eight');
  assert.deepStrictEqual(r.evening, { fav: ['ปลาเผา*', 'ไข่ต้ม'], recent: ['ปลาเผา', ...last8] }, 'marked once');
  assert.ok(r.fits);
  assert.deepStrictEqual(r.asked, 'ปลาเผา');
  assert.deepStrictEqual(r.logged, [1, 'ปลาเผา']);
  await noErrors(page, 'quick log by time of day');
  await page.close();
});

test('SpO2, VO2 max and skin temperature show and reach the AI only once they arrive, and score nothing', async () => {
  const page = await openApp(browser, buildSeed());
  await page.setViewportSize({ width: 360, height: 780 });
  const r = await page.evaluate(async ([src, sample]) => {
    eval(src);
    const back = (n) => { const d = new Date(localDateStr() + 'T12:00:00'); d.setDate(d.getDate() - n); return localDateStr(d); };
    const $ = (id) => document.getElementById(id), prompts = [];
    window.geminiCall = (key, body) => { prompts.push(JSON.stringify(body)); return new Promise(() => {}); };
    localStorage.setItem('gd_vitals', '{}');
    S.sleepData = JSON.parse(localStorage.getItem('gd_sleep_log')).find((s) => s.date === back(0));
    const look = () => {
      showPage('fitness'); showFitnessTab('sleep');
      const sleep = $('sleep-summary-card').textContent;
      showFitnessTab('insights');
      return { sleep: /SpO2|อุณหภูมิ/.test(sleep), card: $('vitals-card').style.display, chat: /SpO2/.test(buildChatContext()) };
    };
    const numbers = () => JSON.stringify([calculateSleepScoreFromData(S.sleepData), getEffectiveGoalToday()]);
    const out = { before: look() }, was = numbers();
    window.FB = makeWatchFB([], []); window.FB_OK = true;
    const day = (n, x) => ({ date: back(n), ...x });
    __db.health = Object.fromEntries([
      day(20, { vo2Max: { value: 42.8 } }), ...[6, 5, 4, 3, 2].map((n) => day(n, { spo2: { avg: 96, min: 93, asleep: true } })),
      day(0, { spo2: sample.spo2, vo2Max: sample.vo2Max, skinTemp: { delta: 1.2 } }),
    ].map((d) => [d.date, d]));
    await syncFromWatch();
    out.after = look();
    out.same = numbers() === was;
    out.uploaded = __fbWrites.some((w) => /vitals/i.test(JSON.stringify(w)));
    const card = $('vitals-card');
    out.text = card.textContent; out.spark = !!$('vo2-spark'); out.strong = $('vitals-signal').className;
    out.fits = card.scrollWidth <= card.clientWidth && document.documentElement.scrollWidth <= 360;
    out.chatText = vitalsPromptText();
    out.back0 = back(0);
    window.aiAvailable = () => true;
    generateDailySummary(); generateMorningRecovery();
    out.prompts = prompts.map((p) => p.split('SpO2 ช่วงหลับ').length - 1);
    return out;
  }, [watchFBSource, require('./fixtures/watch/health.json')]);
  assert.deepStrictEqual(r.before, { sleep: false, card: 'none', chat: false });
  assert.deepStrictEqual(r.after, { sleep: true, card: 'block', chat: true });
  assert.ok(r.same, 'the score and the goal do not move');
  assert.ok(!r.uploaded && r.fits && r.spark);
  assert.strictEqual(r.strong, '', 'one signal, said softly');
  assert.match(r.text, /VO2 max.*ดีขึ้น \+1\.4 ใน 20 วัน.*44\.2.*SpO2 ช่วงหลับ.*95\.4%.*\+1\.2°C.*อุณหภูมิผิวสูงกว่าปกติ 1\.2°C/s);
  assert.ok(r.chatText.includes('SpO2 ช่วงหลับ (' + r.back0 + '): เฉลี่ย 95.4% ต่ำสุด 91.0% | เฉลี่ย 14 วันก่อนหน้า 96.0% (5 ค่า)'));
  assert.deepStrictEqual(r.prompts, [1, 1], 'the daily coach and the morning recovery, once each');
  assert.match(r.chatText, /ห้ามนำไปคำนวณ Sleep Score หรือเป้าแคลอรี่/);
  await noErrors(page, 'vitals');
  await page.close();
});

test('the bottom menu fills the screen at every width', async () => {
  const page = await openApp(browser, buildSeed());
  for (const width of [320, 360, 403, 430, 599, 700]) {
    await page.setViewportSize({ width, height: 800 });
    const r = await page.evaluate(() => {
      const nav = document.querySelector('.nav'), box = nav.getBoundingClientRect();
      const b = [...nav.querySelectorAll('.nav-btn')].map((e) => e.getBoundingClientRect());
      return { left: b[0].left - box.left, right: box.right - b[b.length - 1].right, spread: Math.max(...b.map((x) => x.width)) - Math.min(...b.map((x) => x.width)),
        fits: nav.scrollWidth <= nav.clientWidth && [...nav.querySelectorAll('.nav-btn')].every((e) => e.scrollWidth <= e.clientWidth) };
    });
    assert.ok(Math.abs(r.left - r.right) < 1 && r.left <= 10 && r.spread < 1 && r.fits, width + 'px: ' + JSON.stringify(r));
  }
  await page.close();
});

test('chart lines follow the theme, also when it is switched with a chart open', async () => {
  const page = await openApp(browser, buildSeed());
  const r = await page.evaluate(() => {
    const drawn = [], was = document.body.dataset.theme, out = {};
    window.Chart = class { constructor(c, o) { this.o = o; this.updated = 0; window.Chart.instances[drawn.push(this)] = this; } update() { this.updated++; } destroy() {} };
    window.Chart.instances = {};
    showPage('fitness'); showFitnessTab('sleep'); showFitnessTab('insights');
    const lines = drawn.flatMap((x) => Object.values(x.o.options.scales)).map((x) => x.grid).filter((g) => g && g.drawOnChartArea !== false);
    out.charts = drawn.length;
    out.all = lines.every((g) => g.color === chartGrid);
    out.before = chartGrid(); toggleTheme(); out.after = chartGrid();
    out.redrawn = drawn.every((x) => x.updated === 1);
    if (document.body.dataset.theme !== was) toggleTheme();
    return out;
  });
  assert.ok(r.charts >= 3 && r.all && r.redrawn, JSON.stringify(r));
  assert.notStrictEqual(r.before, r.after);
  const html = require('fs').readFileSync(require('path').join(__dirname, '..', 'index.html'), 'utf8');
  assert.doesNotMatch(html, /grid:\s*\{\s*color:\s*['"]/, 'a fixed colour suits one theme only');
  await page.close();
});
