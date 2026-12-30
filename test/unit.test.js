'use strict';
// Unit tests for the calculation engines, run against the real function bodies extracted
// from index.html. No browser, no DOM — these are fast and should stay that way.
//
// Every assertion here is tied to a reference formula or a documented invariant, not to
// whatever the code happened to return when the test was written. If a number changes,
// the test should be telling you the physiology changed, not that a snapshot went stale.

const test = require('node:test');
const assert = require('node:assert');
const { load } = require('./helpers/extract');

// ── Activity expenditure ──────────────────────────────────────────────────────
test('calcBurnKcal matches the standard MET equation', () => {
  const ctx = load(['calcBurnKcal'], {
    prelude: 'var S = { profile: { weight: 70 } };\nfunction getLatestCheckinWeight(){ return S.profile.weight; }',
  });
  // kcal = MET × 3.5 mL O2/kg/min × kg / 200
  const textbook = (met, kg, min) => (met * 3.5 * kg * min) / 200;

  assert.strictEqual(ctx.calcBurnKcal(8.5, 45), Math.round(textbook(8.5, 70, 45)), '8.5 MET / 45 min / 70 kg');
  assert.strictEqual(ctx.calcBurnKcal(3.5, 60), Math.round(textbook(3.5, 70, 60)), 'walking, 1 h');
  assert.strictEqual(ctx.calcBurnKcal(0, 45), 0, 'zero MET burns nothing');
  assert.strictEqual(ctx.calcBurnKcal(8.5, 0), 0, 'zero minutes burns nothing');

  // Regression: the 1.05 factor was missing, running ~4.8% under every published table.
  assert.ok(ctx.calcBurnKcal(8.5, 45) > 8.5 * 70 * 0.75, 'must not drop the 3.5/200 conversion');
});

test('calcStepCalories is NET of resting metabolism', () => {
  const ctx = load(['calcStepCalories'], {
    consts: ['STEP_KCAL_NET_PER_STEP_AT_70KG'],
    prelude: 'var S = { profile: { weight: 70 } };\nfunction getLatestCheckinWeight(){ return S.profile.weight; }',
  });
  // Walking ≈ 3.5 METs at ~110 steps/min. NET subtracts the 1 MET resting cost, which
  // BMR/TDEE already accounts for — using the gross figure as a deduction double-counts it.
  const netPerMin = ((3.5 - 1) * 3.5 * 70) / 200;
  const expected10k = (netPerMin / 110) * 10000;

  assert.ok(Math.abs(ctx.calcStepCalories(10000) - expected10k) <= 6,
    `10k steps @70kg should be ~${Math.round(expected10k)} net, got ${ctx.calcStepCalories(10000)}`);
  assert.ok(ctx.calcStepCalories(10000) < 340, 'must be below the ~370 kcal GROSS figure');
  assert.strictEqual(ctx.calcStepCalories(0), 0);

  ctx.S.profile.weight = 140;
  assert.ok(Math.abs(ctx.calcStepCalories(10000) - 2 * expected10k) <= 12, 'scales linearly with bodyweight');
});

// ── Protein ───────────────────────────────────────────────────────────────────
test('protein tracks lean mass continuously across the whole %BF range', () => {
  const ctx = load(
    ['buildGoalFromMode', 'getGoalModeConfig', 'normalizeGoalMode', 'calcBMRFromProfile', 'getActivityMultiplier', 'calcFormulaTDEE'],
    {
      prelude: `
        var MOCK = { weight: 70, bf: null };
        var S = { profile: {}, goals: { cal: 2000 } };
        function getLatestCheckinWeight(){ return MOCK.weight; }
        function safeJSON(k, d){ return d; }
        function getLatestBodyCompBySource(){ return MOCK.bf != null ? { bf: MOCK.bf } : null; }
        function readAnalyzerContext(){ return null; }`,
    }
  );
  const profile = { age: 30, weight: 70, height: 175, gender: 'male', activity: 1.55, goalType: 'fat_loss' };

  let prev = null;
  for (let bf = 15; bf <= 35; bf += 0.5) {
    ctx.MOCK.bf = bf;
    const g = ctx.buildGoalFromMode('fat_loss', profile, 2500);
    const perLbm = g.pro / (70 * (1 - bf / 100));

    // Requirement scales with fat-free mass; 2.4 g/kg LBM sits inside the 2.3–3.1 g/kg
    // FFM band recommended for athletes in an energy deficit.
    assert.ok(Math.abs(perLbm - 2.4) < 0.05, `${bf}%BF should hold ~2.4 g/kg LBM, got ${perLbm.toFixed(2)}`);

    if (prev !== null) {
      // The old code switched bases at a %BF threshold, so the target FELL ~13 g the
      // moment body fat rose past 25% — and jumped back when it dipped under.
      assert.ok(g.pro <= prev, `protein must not RISE as %BF rises (at ${bf}%)`);
      assert.ok(prev - g.pro <= 2, `no discontinuity at ${bf}%BF (${prev} → ${g.pro})`);
    }
    prev = g.pro;
  }

  ctx.MOCK.bf = 20;
  assert.strictEqual(ctx.buildGoalFromMode('fat_loss', profile, 2500).proteinBasis, 'lbm', 'basis is reported honestly');
});

test('buildGoalFromMode keeps calories and macros reconciled', () => {
  const ctx = load(
    ['buildGoalFromMode', 'getGoalModeConfig', 'normalizeGoalMode', 'calcBMRFromProfile', 'getActivityMultiplier', 'calcFormulaTDEE'],
    {
      prelude: `
        var MOCK = { weight: 70, bf: null };
        var S = { profile: {}, goals: { cal: 2000 } };
        function getLatestCheckinWeight(){ return MOCK.weight; }
        function safeJSON(k, d){ return d; }
        function getLatestBodyCompBySource(){ return MOCK.bf != null ? { bf: MOCK.bf } : null; }
        function readAnalyzerContext(){ return null; }`,
    }
  );
  for (const [gender, weight, bf, tdee] of [['male', 70, 20, 2500], ['female', 55, 28, 1900], ['male', 100, 35, 2000]]) {
    ctx.MOCK.weight = weight;
    ctx.MOCK.bf = bf;
    const g = ctx.buildGoalFromMode('fat_loss', { age: 30, weight, height: 175, gender, activity: 1.55 }, tdee);
    const macroKcal = g.pro * 4 + g.crb * 4 + g.fat * 9;
    // The app's own Settings validator flags a gap > 15 kcal in red; a goal the engine
    // generates must never fail that check.
    assert.ok(Math.abs(macroKcal - g.cal) <= 15, `${gender} ${weight}kg ${bf}%BF: cal ${g.cal} vs macros ${macroKcal}`);
    assert.ok(g.cal >= (gender === 'female' ? 1200 : 1500), 'respects the gender calorie floor');
  }
});

test('buildGoalFromMode caps proposed protein at 2.2 g/kg bodyweight', () => {
  const ctx = load(
    ['buildGoalFromMode', 'getGoalModeConfig', 'normalizeGoalMode', 'calcBMRFromProfile', 'getActivityMultiplier', 'calcFormulaTDEE'],
    {
      prelude: `
        var MOCK = { weight: 63, bf: 11 };
        var S = { profile: {}, goals: { cal: 2500 } };
        function getLatestCheckinWeight(){ return MOCK.weight; }
        function safeJSON(k, d){ return d; }
        function getLatestBodyCompBySource(){ return MOCK.bf != null ? { bf: MOCK.bf } : null; }
        function readAnalyzerContext(){ return null; }`,
    }
  );
  // Very lean recomp user: LBM = 63×0.89 = 56.07, ×(2.2+0.4 g/kg LBM) = 146 g ≈ 2.32 g/kg BW,
  // above the 2.2 g/kg BW ceiling. Pre-cap code prescribed the full 146 g ("lifted wholesale").
  const profile = { age: 30, weight: 63, height: 172, gender: 'male', activity: 1.55, goalType: 'recomp' };
  const g = ctx.buildGoalFromMode('recomp', profile, 2500);
  const cap = Math.round(63 * 2.2); // 139
  assert.ok(g.pro <= cap, `protein must not exceed 2.2 g/kg BW (${cap}g), got ${g.pro}g`);
  assert.strictEqual(g.pro, cap, 'a lean LBM basis is trimmed to exactly the 2.2 g/kg BW ceiling');
  assert.ok(/capped/.test(g.proteinBasis), 'the cap is reported honestly in proteinBasis');
  // Macros must still reconcile (CLAUDE.md invariant).
  assert.ok(Math.abs((g.pro * 4 + g.crb * 4 + g.fat * 9) - g.cal) <= 15, 'macros reconcile after the cap');

  // A higher-%BF user is nowhere near the ceiling → untouched.
  ctx.MOCK.weight = 90; ctx.MOCK.bf = 30;
  const heavy = ctx.buildGoalFromMode('recomp', { age: 30, weight: 90, height: 178, gender: 'male', activity: 1.55 }, 2600);
  assert.ok(!/capped/.test(heavy.proteinBasis), 'the cap only trims; it never binds a normal-%BF target');
});

// ── Goal-engine: smoothed weight for the maintenance/recomp trigger ──────────────
function loadRecompTrigger() {
  return load(
    ['isRecompHoldState', 'getSmoothedRecentWeight', 'entriesWithinDays', 'getLatestCheckinWeight', 'normalizeGoalMode'],
    {
      prelude: `
        var MOCK = { log: [], ft: null, today: '2026-09-03' };
        function localDateStr(){ return MOCK.today; }
        var WT = { get log(){ return MOCK.log; } };
        var S = { profile: { goalType: 'recomp' } };
        var window = { get _fitnessTarget(){ return MOCK.ft; } };
        function safeJSON(k, d){ if (k === 'gd_weight') return MOCK.log; if (k === 'gd_profile') return S.profile; return d; }
        function profileSafe(){ return S.profile; }`,
    }
  );
}
function buildWeightLog(priorW, lastW) {
  const out = [];
  for (let i = 12; i >= 0; i--) {
    const d = new Date('2026-09-03T12:00:00');
    d.setDate(d.getDate() - i);
    out.push({ date: d.toISOString().slice(0, 10), time: '07:30', weight: i === 0 ? lastW : priorW });
  }
  return out;
}

test('getSmoothedRecentWeight is not dragged to a single low reading', () => {
  const ctx = loadRecompTrigger();
  ctx.MOCK.log = buildWeightLog(64.0, 62.9); // twelve days at 64.0, one 62.9 water dip
  const smoothed = ctx.getSmoothedRecentWeight();
  assert.ok(smoothed > 63.3, `a lone 62.9 must not pull the smoothed weight under 63.3, got ${smoothed.toFixed(2)}`);
  assert.ok(smoothed < 64.05, 'still tracks the recent level, not stuck at the old mean');
  assert.strictEqual(ctx.getLatestCheckinWeight(), 62.9, 'the raw last reading really is the 62.9 dip');
});

test('recomp/maintenance trigger judges goal-met on the smoothed weight, not one reading', () => {
  const ctx = loadRecompTrigger();
  ctx.MOCK.ft = { weight: 63, bf: 12, currBF: 15 }; // %BF still above goal → recomp candidate
  // One 62.9 morning dips to/under the 63.3 tolerance, but the body is really ~63.8.
  ctx.MOCK.log = buildWeightLog(64.0, 62.9);
  assert.strictEqual(ctx.isRecompHoldState(), false,
    'a single low reading must not declare the weight goal met (the "ถึงเป้าปลอม" bug)');

  // Genuinely at target for a sustained stretch → the trigger fires as intended.
  ctx.MOCK.log = buildWeightLog(63.0, 62.9);
  assert.strictEqual(ctx.isRecompHoldState(), true,
    'once the smoothed weight is actually at goal (and %BF still high) recomp-hold engages');
});

// ── Goal-engine: STATUS classifier runs on the smoothed trend ────────────────────
test('classifyWeightStatus separates a mild EMA trend from a noisy raw slope', () => {
  const { classifyWeightStatus } = load(['classifyWeightStatus']);
  const reqLoss = -0.41; // fat-loss goal: on-track threshold = -0.246 kg/wk

  // The smoothed 21d EMA (~-0.28) the ACTION/forecast already use → On Track.
  const ema = classifyWeightStatus(-0.28, 'fat_loss', reqLoss);
  assert.strictEqual(ema.label, 'On Track ✅');
  assert.ok(ema.isOnTrack);

  // The raw 7-day scale slope on the same day (~-1.01, a water drop) would read as the
  // alarmist "Losing Fast" — the split the user saw between STATUS and ACTION.
  const raw = classifyWeightStatus(-1.01, 'fat_loss', reqLoss);
  assert.strictEqual(raw.label, 'Losing Fast ⚠️');
  assert.ok(!raw.isOnTrack);

  // Maintain and lean-gain keep their own bands.
  assert.strictEqual(classifyWeightStatus(0.1, 'maintain', 0).label, 'On Track ✅');
  assert.strictEqual(classifyWeightStatus(0.6, 'maintain', 0).label, 'Drifting ⚠️');
  assert.strictEqual(classifyWeightStatus(0.0, 'lean_gain', 0).label, 'Not Gaining ⚠️');
});

// ── Composite verdict: scale trend is not the whole story ────────────────────────
// "On Track" used to read the weight scale alone, so a green weight trend could sit on top of
// muscle loss / a protein shortfall / a fat-only lean gain and still show ✅. These lock in the
// worst-case downgrade so the verdict stops misleading.
test('classifyWeightStatus downgrades a green verdict when a composition guard trips', () => {
  const { classifyWeightStatus } = load(['classifyWeightStatus']);
  const reqLoss = -0.41; // fat-loss on-track threshold = -0.246 kg/wk

  // Baseline: on-rate loss with no guards → green (unchanged behavior).
  const clean = classifyWeightStatus(-0.28, 'fat_loss', reqLoss, []);
  assert.strictEqual(clean.label, 'On Track ✅');
  assert.ok(clean.isOnTrack);

  // Same on-track rate, but lean mass is falling → must NOT read green; demoted to a warning
  // that names the reason. (Fails against the scale-only classifier, which ignored the guard.)
  const guarded = classifyWeightStatus(-0.28, 'fat_loss', reqLoss, [{ msg: 'กล้ามลด 2.4%' }]);
  assert.ok(!guarded.isOnTrack, 'guarded verdict is not on track');
  assert.ok(guarded.guarded, 'flagged as guarded');
  assert.strictEqual(guarded.color, '#f59e0b');
  assert.ok(/กล้ามลด 2\.4%/.test(guarded.guardMsg));

  // Holds for maintain and lean_gain too — not just fat loss (CLAUDE.md failure mode #1).
  assert.ok(!classifyWeightStatus(0.1, 'maintain', 0, [{ msg: 'x' }]).isOnTrack);
  assert.ok(!classifyWeightStatus(0.2, 'lean_gain', 0, [{ msg: 'x' }]).isOnTrack);

  // A guard never UPGRADES a verdict that was already failing on rate.
  const slow = classifyWeightStatus(-0.05, 'fat_loss', reqLoss, [{ msg: 'x' }]);
  assert.ok(!slow.isOnTrack);
  assert.strictEqual(slow.guarded, undefined);
});

test('compositionGuards flags lean loss, protein shortfall and fat-only lean gain', () => {
  // Stub the DOM-backed collaborators so the pure guard logic runs in Node.
  const noLean = { prelude: 'function normalizeGoalMode(m){return m;}\nfunction getLeanMassChange(){return null;}' };

  // No InBody, protein on target → no guards, no false alarms on missing data.
  assert.strictEqual(load(['compositionGuards'], noLean).compositionGuards('fat_loss', { proGoal: 160, avgPro: 155 }).length, 0);

  // Protein well under the committed goal (< 85%) → protein guard.
  let g = load(['compositionGuards'], noLean).compositionGuards('fat_loss', { proGoal: 160, avgPro: 120 });
  assert.strictEqual(g.length, 1);
  assert.strictEqual(g[0].code, 'protein');

  // Lean mass falling ≥1.5% with strength regressing → lean guard.
  g = load(['compositionGuards'], { prelude: 'function normalizeGoalMode(m){return m;}\nfunction getLeanMassChange(){return {dropPct:2.4,strengthConfirms:true};}' })
    .compositionGuards('recomp', { proGoal: 160, avgPro: 155 });
  assert.strictEqual(g[0].code, 'lean');
  assert.ok(/แรงถดถอย/.test(g[0].msg));

  // lean_gain with %BF climbing fast → bf guard; the same %BF is ignored for other modes.
  g = load(['compositionGuards'], noLean).compositionGuards('lean_gain', { proGoal: 160, avgPro: 155, bfPerWeek: 0.3 });
  assert.strictEqual(g[0].code, 'bf');
  assert.strictEqual(load(['compositionGuards'], noLean).compositionGuards('fat_loss', { proGoal: 160, avgPro: 155, bfPerWeek: 0.3 }).length, 0);
});

test('isSuggestedChangeInNoise holds the goal when the change is inside intake variance', () => {
  const { isSuggestedChangeInNoise } = load(['isSuggestedChangeInNoise']);
  // The reported case: a +306 kcal suggestion under a ±394 kcal intake swing is noise → hold.
  assert.strictEqual(isSuggestedChangeInNoise(306, 394), true, 'change < variance ⇒ in noise, hold');
  // A change that clears the swing is a real signal → act on it.
  assert.strictEqual(isSuggestedChangeInNoise(500, 394), false, 'change > variance ⇒ act');
  assert.strictEqual(isSuggestedChangeInNoise(394, 394), false, 'equal is not "inside" the swing');
  // No change / no variance data is never "in noise".
  assert.strictEqual(isSuggestedChangeInNoise(0, 394), false, 'a zero suggestion is not a suppressed signal');
  assert.strictEqual(isSuggestedChangeInNoise(null, 394), false);
  assert.strictEqual(isSuggestedChangeInNoise(200, null), false, 'no variance sample ⇒ do not claim noise');
});

// ── Sleep ─────────────────────────────────────────────────────────────────────
test('scoreDuration ranks oversleep below a solid night and grades short nights', () => {
  const { scoreDuration } = load(['scoreDuration']);
  assert.ok(scoreDuration(12) < scoreDuration(8.5), '12 h must score below 8.5 h');
  assert.ok(scoreDuration(10) < scoreDuration(9.2), 'past the optimal band the score declines');
  assert.ok(scoreDuration(2) < scoreDuration(5.9), 'a 2 h night must score below a 5.9 h night');
  assert.ok(scoreDuration(9.2) >= scoreDuration(8.5), '9–9.5 h is the peak band');
  assert.strictEqual(scoreDuration(0), 0);
});

test('unmeasured sleep pillars are dropped, never filled with a placeholder', () => {
  const ctx = load(['calculateSleepScoreFromData', 'scoreDuration', 'scoreEfficiency', 'scoreStages', 'scorePhysio']);

  const phoneOnly = ctx.calculateSleepScoreFromData({ hours: 4.0 });
  assert.strictEqual(phoneOnly.pillars.stages, null, 'no stage data → null, not 50');
  assert.strictEqual(phoneOnly.pillars.physio, null, 'no HRV/RHR → null, not 50');
  // With only Duration measured, the score IS the duration score. A hard-coded 50 at
  // 20% weight each used to drag a 4 h night up to 37 ("Fair").
  assert.strictEqual(phoneOnly.sleepScore, ctx.scoreDuration(4.0));
  assert.strictEqual(phoneOnly.scoreLabel, 'Poor');

  const full = ctx.calculateSleepScoreFromData({
    hours: 7.5, timeInBed: 8, deepSleep: 70, remSleep: 100, hrv: 65, hrvBaseline: 60, consistency: 80,
  });
  assert.ok(full.sleepScore > 0 && full.sleepScore <= 100, 'stays in range with every pillar present');
  for (const v of Object.values(full.pillars)) assert.ok(v !== null, 'all pillars measured');
});

test('sleep efficiency cannot exceed 100%', () => {
  const { scoreEfficiency } = load(['scoreEfficiency']);
  // A misread screenshot import used to yield >100% and land in the TOP band.
  assert.strictEqual(scoreEfficiency(7.83, 7.33), null, 'more sleep than time in bed is not a top score');
  assert.strictEqual(scoreEfficiency(6.67, 6.83), 95, '97.6% is legitimately excellent');
  assert.strictEqual(scoreEfficiency(7, 0), null);
  assert.strictEqual(scoreEfficiency(0, 8), null);
});

// ── Meal data ─────────────────────────────────────────────────────────────────
test('reconcileMealMacros keeps calories and macros consistent', () => {
  const { reconcileMealMacros } = load(['reconcileMealMacros']);

  const wrong = reconcileMealMacros({ calories: 650, protein: 20, carbs: 30, fat: 15 });
  assert.strictEqual(wrong.calories, 20 * 4 + 30 * 4 + 15 * 9, 'macros win when the gap is large');
  assert.strictEqual(wrong._calAdjustedFrom, 650, 'the correction is disclosed, not silent');

  const ok = reconcileMealMacros({ calories: 520, protein: 40, carbs: 60, fat: 12 });
  assert.strictEqual(ok.calories, 520, 'within 10% the stated calories are kept');
  assert.strictEqual(ok._calAdjustedFrom, undefined);

  // An AI returning prose where a number belongs used to put NaN on the dashboard ring.
  const junk = reconcileMealMacros({ calories: 'ประมาณ 550', protein: 20, carbs: 30, fat: 15 });
  assert.ok(Number.isFinite(junk.calories), 'never emits NaN');
  assert.strictEqual(junk.calories, 335, 'unparseable calories are derived from macros');

  const noMacros = reconcileMealMacros({ calories: 300, protein: null, carbs: undefined, fat: 'x' });
  assert.deepStrictEqual(
    [noMacros.calories, noMacros.protein, noMacros.carbs, noMacros.fat],
    [300, 0, 0, 0],
    'with no macros the calorie figure stands'
  );
  assert.strictEqual(noMacros.fiber, 0, 'missing fiber defaults to 0, never NaN/undefined');

  // Fiber is a subset of carbs, not a fifth term in the 4/4/9 calorie check — it must
  // survive reconciliation unchanged and never trigger a _calAdjustedFrom correction.
  const withFiber = reconcileMealMacros({ calories: 520, protein: 40, carbs: 60, fat: 12, fiber: 8.456 });
  assert.strictEqual(withFiber.fiber, 8.46, 'fiber is sanitized/rounded like the other macros');
  assert.strictEqual(withFiber._calAdjustedFrom, undefined, 'fiber does not factor into the calorie reconciliation');
});

// ── Fitness target ────────────────────────────────────────────────────────────
test('calcTargetFeasibility rejects targets needing impossible lean gain', () => {
  const ctx = load(['calcTargetFeasibility', 'elapsedDaysSince', 'calcBMRFromProfile', 'getActivityMultiplier', 'calcFormulaTDEE'], {
    prelude: `
      var MOCK = { weight: 75 };
      var S = { goals: { cal: 2000 } };
      function getLatestCheckinWeight(){ return MOCK.weight; }
      function profileSafe(){ return {}; }
      function localDateStr(){ return '2026-07-25'; }
      function readAnalyzerContext(){ return null; }`,
  });
  const profile = { gender: 'male', weight: 75, age: 30, height: 175, activity: 1.55 };

  // Same weight, far lower %BF ⇒ must BUILD muscle while running a deficit.
  const impossible = ctx.calcTargetFeasibility({ currBF: 22, bf: 12, weight: 75, duration: 12 }, profile);
  assert.ok(impossible.leanGainUnrealistic, 'flags the contradiction');
  assert.strictEqual(impossible.status, 'unrealistic');
  assert.ok(impossible.impliedLeanGainPerMonth > 0.25, 'exceeds the realistic in-deficit rate');

  // A straight cut holding lean mass is fine.
  const fine = ctx.calcTargetFeasibility({ currBF: 22, bf: 15, weight: 69, duration: 12 }, profile);
  assert.ok(!fine.leanGainUnrealistic, 'a legitimate cut is not flagged');
});

// ── Date handling ─────────────────────────────────────────────────────────────
test('elapsedDaysSince counts whole days regardless of timezone', () => {
  const ctx = load(['elapsedDaysSince'], { prelude: "function localDateStr(){ return '2026-08-01'; }" });
  // 'YYYY-MM-DD' parses as UTC midnight while new Date() is local; anchoring both ends at
  // local noon is what stops the program week rolling over at 07:00 in Bangkok.
  assert.strictEqual(ctx.elapsedDaysSince('2026-07-25'), 7);
  assert.strictEqual(ctx.elapsedDaysSince('2026-08-01'), 0);
  assert.strictEqual(ctx.elapsedDaysSince('2026-09-01'), 0, 'future start dates clamp at zero');
  assert.strictEqual(ctx.elapsedDaysSince(null), 0);
  assert.strictEqual(ctx.elapsedDaysSince(''), 0);
});

test('entriesWithinDays uses a day window, not a row count', () => {
  const ctx = load(['entriesWithinDays'], { prelude: "function localDateStr(){ return '2026-07-25'; }" });

  // 21 weekly weigh-ins span ~147 days. slice(-21) would hand all of them to something
  // labelled "21d trend" — a five-month slope diluting a real recent cut.
  const weekly = [];
  for (let i = 20; i >= 0; i--) {
    const d = new Date('2026-07-25T12:00:00');
    d.setDate(d.getDate() - i * 7);
    weekly.push({ date: d.toISOString().slice(0, 10), weight: 80 - i * 0.1 });
  }
  assert.ok(ctx.entriesWithinDays(weekly, 21).length <= 4, 'a weekly logger has ≤4 points in 21 days');

  const daily = [];
  for (let i = 19; i >= 0; i--) {
    const d = new Date('2026-07-25T12:00:00');
    d.setDate(d.getDate() - i);
    daily.push({ date: d.toISOString().slice(0, 10), weight: 80 - i * 0.05 });
  }
  assert.strictEqual(ctx.entriesWithinDays(daily, 21).length, 20, 'a daily logger keeps every point');

  const mixed = [
    { date: '2026-01-01', weight: 90 },
    { date: '2026-07-24', weight: 79 },
    { date: '2026-07-20', weight: 80 },
    { date: '2026-07-22', weight: null },
  ];
  const win = ctx.entriesWithinDays(mixed, 21);
  assert.deepStrictEqual(win.map((e) => e.date), ['2026-07-20', '2026-07-24'], 'filters, drops nulls, sorts oldest-first');
});

// ── Bedtime target / habitual schedule anchors ────────────────────────────────
// The target bedtime is solved as `habitual wake − need − debt repayment`. Deriving it
// from THIS MORNING's single wake reading instead ratchets the schedule later every
// time the user sleeps in: late wake → later target → later wake. These tests pin the
// anchor to a bucketed median and pin the weekday/weekend split that sits on top of it.

const SCHEDULE_PRELUDE = `
  var LS = {};
  var localStorage = { getItem: function(k){ return LS[k] || null; } };
  var DEBT = null;
  function computeSleepDebt(){ return DEBT; }
  function safeJSON(k, d){ return LS[k] ? JSON.parse(LS[k]) : d; }
`;
const SCHEDULE_FNS = [
  'localDateStr', '_timeToMin', '_isWeekendDateStr', '_shiftDateStr', '_medianOf',
  '_fmtClockMin', '_scheduleMinsInWindow', '_typicalScheduleMin',
  'computeTypicalBedtimeMin', 'computeTypicalWakeAnchor', 'computeGradualBedtimeTarget',
];
const SCHEDULE_CONSTS = [
  'BEDTIME_SHIFT_CAP_MIN', 'BEDTIME_SHIFT_CAP_DEBT_MIN', 'BEDTIME_OUTLIER_MIN', 'SCHEDULE_WINDOW_DAYS',
  'SCHEDULE_WINDOW_WIDE_DAYS', 'SCHEDULE_MIN_NIGHTS', 'WEEKEND_WAKE_MAX_LAG_MIN',
];
const loadSchedule = () => load(SCHEDULE_FNS, { consts: SCHEDULE_CONSTS, prelude: SCHEDULE_PRELUDE });

/** `nights` days of history ending on `endDate`, wake/bed chosen per weekday vs weekend. */
function buildSleepLog(endDate, nights, pick) {
  const log = [];
  for (let i = nights - 1; i >= 0; i--) {
    const d = new Date(endDate + 'T12:00:00');
    d.setDate(d.getDate() - i);
    const date = d.toISOString().slice(0, 10);
    const isWeekend = d.getDay() === 0 || d.getDay() === 6;
    const { bedtime, wakeTime, hours = 7.5 } = pick(date, isWeekend);
    log.push({ date, bedtime, wakeTime, hours });
  }
  return log;
}

test('a single lie-in cannot push the target bedtime later (oversleep ratchet)', () => {
  const ctx = loadSchedule();
  // Habitual 00:30 → 08:00. One morning the user wakes at 10:00 with no sleep debt at all,
  // so nothing but the anchor itself stands between them and a later recommended bedtime.
  const endDate = '2026-07-27'; // Monday morning; tonight ends Tuesday ⇒ weekday bucket
  const log = buildSleepLog(endDate, 28, (date) => ({
    bedtime: '00:30',
    wakeTime: date === endDate ? '10:00' : '08:00',
  }));
  ctx.LS['gd_sleep_log'] = JSON.stringify(log);
  ctx.DEBT = null;

  const g = ctx.computeGradualBedtimeTarget('10:00', endDate, 8, '00:30');
  assert.strictEqual(g.wakeAnchorHHMM, '08:00', 'one lie-in does not move a 28-night median');
  assert.strictEqual(g.wakeAnchorBucket, 'weekday');
  // Solved against 08:00 the target can only hold or move earlier. Solved against the raw
  // 10:00 reading it lands at 00:50 — twenty minutes LATER than the habit it should defend.
  assert.ok(
    ctx._timeToMin(g.hhmm, true) <= ctx._timeToMin('00:30', true),
    `target ${g.hhmm} must not be later than the habitual 00:30`,
  );
});

test('wake anchor buckets by tomorrow morning, not today', () => {
  const ctx = loadSchedule();
  // Weekday mornings 07:00, weekend mornings 07:45 — a 45min lag, inside the cap.
  const pick = (date, isWeekend) => ({ bedtime: isWeekend ? '00:00' : '23:15', wakeTime: isWeekend ? '07:45' : '07:00' });

  // Sunday morning. Tonight is Sunday NIGHT, which ends on Monday ⇒ weekday anchor,
  // even though "today" is a weekend day. Bucketing off forDate would get this backwards.
  ctx.LS['gd_sleep_log'] = JSON.stringify(buildSleepLog('2026-07-26', 42, pick));
  const sunday = ctx.computeGradualBedtimeTarget('07:45', '2026-07-26', 8, '00:00');
  assert.strictEqual(sunday.wakeAnchorBucket, 'weekday');
  assert.strictEqual(sunday.wakeAnchorHHMM, '07:00');

  // Friday morning. Tonight ends on Saturday ⇒ weekend anchor.
  ctx.LS['gd_sleep_log'] = JSON.stringify(buildSleepLog('2026-07-24', 42, pick));
  const friday = ctx.computeGradualBedtimeTarget('07:00', '2026-07-24', 8, '23:15');
  assert.strictEqual(friday.wakeAnchorBucket, 'weekend');
  assert.strictEqual(friday.wakeAnchorHHMM, '07:45');

  // The split has to actually reach the recommendation, not just the metadata.
  assert.strictEqual(sunday.desiredHHMM, '23:00');
  assert.strictEqual(friday.desiredHHMM, '23:45');
});

test('weekend wake anchor is capped near the weekday anchor (social jetlag)', () => {
  const ctx = loadSchedule();
  // A real 3.5h social-jetlag pattern: 07:00 weekdays, 10:30 weekends.
  ctx.LS['gd_sleep_log'] = JSON.stringify(buildSleepLog('2026-07-24', 42, (date, isWeekend) => ({
    bedtime: isWeekend ? '02:00' : '23:15',
    wakeTime: isWeekend ? '10:30' : '07:00',
  })));

  const friday = ctx.computeGradualBedtimeTarget('07:00', '2026-07-24', 8, '23:15');
  assert.strictEqual(friday.wakeAnchorCapped, true);
  // Uncapped this anchors at 10:30 and prescribes a 02:30 bedtime — the app endorsing the
  // very weekend phase shift buildDebtPlanText() warns about one row below it.
  assert.strictEqual(friday.wakeAnchorHHMM, '08:00', 'clamped to weekday + WEEKEND_WAKE_MAX_LAG_MIN');
  assert.strictEqual(
    friday.wakeAnchorHHMM,
    ctx._fmtClockMin(ctx._timeToMin('07:00', false) + ctx.WEEKEND_WAKE_MAX_LAG_MIN),
  );
});

test('sparse history falls back down the ladder instead of giving up', () => {
  const ctx = loadSchedule();
  // Four nights logged, all weekday mornings: the weekend bucket can never reach
  // SCHEDULE_MIN_NIGHTS, so a Friday night has to fall through to the pooled median
  // rather than dropping back to the raw reading.
  ctx.LS['gd_sleep_log'] = JSON.stringify([
    { date: '2026-07-21', bedtime: '23:30', wakeTime: '07:00', hours: 7.5 },
    { date: '2026-07-22', bedtime: '23:40', wakeTime: '07:10', hours: 7.5 },
    { date: '2026-07-23', bedtime: '23:20', wakeTime: '07:00', hours: 7.6 },
    { date: '2026-07-24', bedtime: '23:35', wakeTime: '07:05', hours: 7.5 },
  ]);
  const friday = ctx.computeGradualBedtimeTarget('07:05', '2026-07-24', 8, '23:35');
  assert.strictEqual(friday.wakeAnchorBucket, 'pooled');
  assert.strictEqual(friday.wakeAnchorNights, 4);
  // 07:00, 07:00, 07:05, 07:10 ⇒ mean of the middle pair.
  assert.strictEqual(friday.wakeAnchorHHMM, '07:03', 'median of the four logged mornings');

  // One night is not a median of anything — fall back to the raw wake time, and say so.
  ctx.LS['gd_sleep_log'] = JSON.stringify([{ date: '2026-07-24', bedtime: '23:35', wakeTime: '07:05', hours: 7.5 }]);
  const firstNight = ctx.computeGradualBedtimeTarget('07:05', '2026-07-24', 8, '23:35');
  assert.strictEqual(firstNight.wakeAnchorHHMM, null);
  assert.strictEqual(firstNight.wakeFallbackHHMM, '07:05');
  assert.strictEqual(firstNight.desiredHHMM, '23:05', 'still produces a usable target');
});

test('bedtime outlier test buckets weekday vs weekend', () => {
  const ctx = loadSchedule();
  // Bedtime is habitually 23:15 on weeknights and 02:00 at weekends. A 02:00 Saturday
  // bedtime is normal FOR A SATURDAY; judged against a weekday-dominated median it looks
  // like a 165-minute aberration and the target gets anchored on the wrong time.
  ctx.LS['gd_sleep_log'] = JSON.stringify(buildSleepLog('2026-07-25', 42, (date, isWeekend) => ({
    bedtime: isWeekend ? '02:00' : '23:15',
    wakeTime: isWeekend ? '07:45' : '07:00',
  })));
  // 2026-07-25 is a Saturday morning ⇒ last night was Friday night, a weekend night.
  const g = ctx.computeGradualBedtimeTarget('07:45', '2026-07-25', 8, '02:00');
  assert.strictEqual(g.outlier, false, '02:00 is the weekend habit, not an outlier');
  assert.strictEqual(ctx._fmtClockMin(ctx.computeTypicalBedtimeMin('2026-07-25', true)), '02:00');
  assert.strictEqual(ctx._fmtClockMin(ctx.computeTypicalBedtimeMin('2026-07-25', false)), '23:15');
});

test('a weekend night is not crawled back to the weekday schedule 20 minutes at a time', () => {
  const ctx = loadSchedule();
  // Weekday 23:15 → 07:00, weekend 02:00 → 09:00.
  const pick = (date, isWeekend) => ({
    bedtime: isWeekend ? '02:00' : '23:15',
    wakeTime: isWeekend ? '09:00' : '07:00',
    hours: isWeekend ? 7 : 7.75,
  });
  ctx.LS['gd_sleep_log'] = JSON.stringify(buildSleepLog('2026-07-26', 42, pick));

  // Sunday morning: last night was Saturday night (02:00), tonight ends Monday at 07:00.
  // Stepping 20min/night from 02:00 prescribes 01:40 before a 07:00 alarm — 5h20 of sleep —
  // and would need eight nights to reach 23:00, by which point it is the weekend again.
  // The 20-minute cap moves a phase to a NEW one; 23:15 is a phase this user already has.
  const sunday = ctx.computeGradualBedtimeTarget('09:00', '2026-07-26', 8, '02:00');
  assert.strictEqual(sunday.wakeAnchorBucket, 'weekday');
  assert.strictEqual(sunday.desiredHHMM, '23:00');
  assert.strictEqual(sunday.hhmm, '23:00', 'returns to the weekday bedtime in one step');
  assert.strictEqual(sunday.anchorIsTypical, true, 'anchored on the habitual time, not last night');
  assert.strictEqual(sunday.anchorHHMM, '23:15');
  assert.strictEqual(sunday.returnedToSchedule, true);
  assert.ok(
    ctx._timeToMin(sunday.hhmm, true) + 8 * 60 <= ctx._timeToMin('07:00', false) + 1440,
    'the target must actually leave room for the need before the weekday alarm',
  );

  // Saturday morning — still inside the weekend bucket, so nothing special happens.
  const saturday = ctx.computeGradualBedtimeTarget('09:00', '2026-07-25', 8, '02:00');
  assert.strictEqual(saturday.anchorIsTypical, false, 'same bucket ⇒ anchor stays on last night');
  assert.strictEqual(saturday.returnedToSchedule, false);
});

test('while the bedtime is still far from the goal, the advice does not promise a full night', () => {
  const ctx = loadSchedule();
  // A reported case: habit ~01:39 → 06:12 with 14 h of debt. The card said 01:19 "to really sleep 7 h".
  ctx.DEBT = { hours: 14, nights: 14, needHours: 7 };
  ctx.LS['gd_sleep_log'] = JSON.stringify(buildSleepLog('2026-12-30', 28, () => ({ bedtime: '01:39', wakeTime: '06:12', hours: 4 })));
  const g = ctx.computeGradualBedtimeTarget('06:12', '2026-12-30', 7.6, '01:39');
  assert.deepStrictEqual([g.hhmm, g.desiredHHMM, g.roomMin, g.short, g.nightsToGoal, g.repayMin], ['00:39', '21:51', 333, true, 3, 45]);

  const text = load(['buildDebtPlanText', 'buildWeakPillarAction', 'expectedSleepText', 'hoursMinutes'], {
    consts: ['SLEEP_NEED_DEFAULT_HOURS'], prelude: 'function computeSleepNeedHours(){ return 7; }' });
  const opp = { need: 7, hours: 7.6, effPct: 93 };
  const pillars = { duration: 20, efficiency: 90, stages: 90, physio: 90, consistency: 90 };
  const weak = text.buildWeakPillarAction(pillars, { date: '2026-12-30', hours: 4 }, g, opp);
  assert.match(weak, /ยังไม่ถึง 7 ชม\./);
  assert.doesNotMatch(weak, /เพื่อให้ถึง/);
  assert.ok(weak.includes(text.hoursMinutes(310 / 60)), '333 min in bed at 93% is about 5 h 10: ' + weak);
  assert.doesNotMatch(text.buildDebtPlanText(ctx.DEBT, g), /45/, 'no extra 45 minutes on a night that is short already');

  // Someone whose habit already fits keeps the promise, and is not told to add the same minutes twice.
  ctx.LS['gd_sleep_log'] = JSON.stringify(buildSleepLog('2026-12-30', 28, () => ({ bedtime: '22:00', wakeTime: '06:12', hours: 6 })));
  const fits = ctx.computeGradualBedtimeTarget('06:12', '2026-12-30', 7.6, '22:00');
  assert.deepStrictEqual([fits.hhmm, fits.short], ['21:51', false]);
  assert.match(text.buildWeakPillarAction(pillars, { date: '2026-12-30', hours: 4 }, fits, opp), /เพื่อให้ถึง 7 ชม\./);
  assert.match(text.buildDebtPlanText(ctx.DEBT, fits), /รวมเวลาใช้หนี้คืนละ 45 นาทีแล้ว/);
});

test('with a large sleep debt, following the bedtime reaches the goal instead of being sent back', () => {
  const ctx = loadSchedule();
  ctx.DEBT = { hours: 14, nights: 14, needHours: 7 };
  // Habit 01:39 → 06:12 every night, up to Monday morning 2026-07-20.
  const log = buildSleepLog('2026-07-20', 28, () => ({ bedtime: '01:39', wakeTime: '06:12', hours: 4 }));
  const seen = [];
  const follow = (date, bed) => {
    log.push({ date, bedtime: bed, wakeTime: '06:12', hours: 6 });
    ctx.LS['gd_sleep_log'] = JSON.stringify(log);
    return ctx.computeGradualBedtimeTarget('06:12', date, 7.6, bed);
  };
  ctx.LS['gd_sleep_log'] = JSON.stringify(log);
  let g = ctx.computeGradualBedtimeTarget('06:12', '2026-07-20', 7.6, '01:39');
  seen.push(g.hhmm);
  for (const d of ['21', '22', '23']) { g = follow('2026-07-' + d, g.hhmm); seen.push(g.hhmm); }
  assert.deepStrictEqual(seen, ['00:39', '23:39', '22:39', '21:51'], 'an hour a night, never back toward 01:39');

  // One late night (Thursday morning instead of 22:39): carry on from the night before it.
  log.pop();
  const late = follow('2026-07-23', '03:00');
  assert.deepStrictEqual([late.outlier, late.anchorHHMM, late.anchorLabel, late.hhmm], [true, '23:39', 'เวลานอนล่าสุดก่อนหน้านี้', '22:39']);

  // The same after a late weekend: Sunday night goes on from Thursday night, not from the 28-day habit.
  log.pop();
  follow('2026-07-23', '22:39'); follow('2026-07-24', '22:00'); follow('2026-07-25', '02:00');
  const sunday = follow('2026-07-26', '02:00');
  assert.deepStrictEqual([sunday.anchorHHMM, sunday.hhmm, sunday.returnedToSchedule], ['22:00', '21:51', true]);

  // Less debt: 20 minutes a night as before, and the progress still counts.
  ctx.DEBT = { hours: 5, nights: 14, needHours: 7 };
  const slow = ctx.computeGradualBedtimeTarget('06:12', '2026-07-22', 7.6, '00:09');
  assert.deepStrictEqual([slow.hhmm, slow.stepMin, slow.outlier], ['23:49', 20, false]);
});

test('the 20-minute phase-shift cap still governs shifts inside one bucket', () => {
  const ctx = loadSchedule();
  // Habit 00:50 → 08:20 every night. Wanting 8h against an 08:20 anchor means a 00:20
  // bedtime — a real 30-minute phase shift, which is exactly what the cap is for.
  ctx.LS['gd_sleep_log'] = JSON.stringify(buildSleepLog('2026-07-27', 28, () => ({
    bedtime: '00:50', wakeTime: '08:20', hours: 7.2,
  })));
  const g = ctx.computeGradualBedtimeTarget('08:20', '2026-07-27', 8, '00:50');
  assert.strictEqual(g.desiredHHMM, '00:20');
  assert.strictEqual(g.hhmm, '00:30', 'capped to BEDTIME_SHIFT_CAP_MIN from the anchor');
  assert.strictEqual(g.shifted, true);
  assert.strictEqual(g.anchorIsTypical, false);
  assert.strictEqual(
    ctx._timeToMin('00:50', true) - ctx._timeToMin(g.hhmm, true),
    ctx.BEDTIME_SHIFT_CAP_MIN,
  );
});

// ── Energy Availability (EA) ────────────────────────────────────────────────────
test('calcEnergyAvailability matches (intake − exercise) / fat-free mass', () => {
  const ctx = load(['calcEnergyAvailability'], { consts: ['EA_DANGER', 'EA_OPTIMAL'] });

  // Reference: EA = (energy intake − exercise energy expenditure) / lean body mass, in
  // kcal per kg FFM per day (Loucks 2004). NEAT/steps are deliberately NOT subtracted.
  const ref = (intake, exercise, kg, bf) => (intake - exercise) / (kg * (1 - bf / 100));

  const r = ctx.calcEnergyAvailability(1596, 400, 60, 28);
  assert.strictEqual(r.status, 'ok');
  assert.ok(Math.abs(r.lbm - 43.2) < 1e-9, 'LBM = weight × (1 − bf/100)');
  assert.ok(Math.abs(r.ea - ref(1596, 400, 60, 28)) < 1e-9, 'EA formula matches the reference');

  // Exercise is subtracted; two days with equal intake but more training yield lower EA.
  assert.ok(
    ctx.calcEnergyAvailability(1600, 500, 60, 28).ea < ctx.calcEnergyAvailability(1600, 100, 60, 28).ea,
    'more exercise ⇒ lower EA at equal intake',
  );
});

test('EA zones are pinned to the RED-S constants (30 / 45)', () => {
  const ctx = load(['calcEnergyAvailability'], { consts: ['EA_DANGER', 'EA_OPTIMAL'] });
  const lbm = 50, kg = 62.5, bf = 20; // 62.5 × 0.8 = exactly 50 kg FFM
  const atEA = (target) => ctx.calcEnergyAvailability(target * lbm, 0, kg, bf);

  assert.strictEqual(atEA(ctx.EA_DANGER - 1).zone, 'danger', 'below 30 ⇒ danger');
  assert.strictEqual(atEA(ctx.EA_DANGER + 1).zone, 'low', 'between 30 and 45 ⇒ low');
  assert.strictEqual(atEA(ctx.EA_OPTIMAL + 1).zone, 'optimal', '45+ ⇒ optimal');
  // Inclusive-low boundaries: exactly 30 is no longer danger, exactly 45 is optimal.
  assert.strictEqual(atEA(ctx.EA_DANGER).zone, 'low');
  assert.strictEqual(atEA(ctx.EA_OPTIMAL).zone, 'optimal');
});

test('EA catches the RED-S danger the raw calorie floor misses', () => {
  const ctx = load(['calcEnergyAvailability'], { consts: ['EA_DANGER', 'EA_OPTIMAL'] });
  // A lean woman eating 1596 kcal — comfortably ABOVE the 1200 female floor buildGoalFromMode
  // enforces — still drops into the danger zone once a 400 kcal session is paid for. The
  // intake floor never subtracts exercise nor scales by lean mass, so only EA sees this.
  const floorFemale = 1200, intake = 1596;
  assert.ok(intake > floorFemale, 'precondition: intake clears the raw floor');

  const trained = ctx.calcEnergyAvailability(intake, 400, 60, 28);
  assert.strictEqual(trained.zone, 'danger', 'yet EA is in the danger zone');
  assert.ok(trained.ea < ctx.EA_DANGER);

  // The same intake with no training is NOT in danger — it's the training load, not the
  // intake alone, that tips her over.
  assert.notStrictEqual(ctx.calcEnergyAvailability(intake, 0, 60, 28).zone, 'danger');
});

test('calcEnergyAvailability needs a lean-mass basis to compute', () => {
  const ctx = load(['calcEnergyAvailability'], { consts: ['EA_DANGER', 'EA_OPTIMAL'] });
  assert.strictEqual(ctx.calcEnergyAvailability(1800, 300, 0, 25).status, 'insufficient', 'no weight');
  assert.strictEqual(ctx.calcEnergyAvailability(1800, 300, 60, null).status, 'insufficient', 'no %BF');
  assert.strictEqual(ctx.calcEnergyAvailability(1800, 300, 60, 2).status, 'insufficient', 'implausible %BF rejected');
});

// ── EA: typical training-day burn (for the forward-looking plan number) ─────────
test('getAvgTrainingDayCreditedBurn averages TRAINING days only, within the window, excluding today', () => {
  const ctx = load(['getAvgTrainingDayCreditedBurn'], {
    consts: ['EA_AVG_WINDOW_DAYS', 'EA_AVG_MIN_TRAIN_DAYS'],
    prelude: `
      var BURN = {};
      function creditedBurnSum(list){ return list.reduce(function(a,b){ return a + b; }, 0); }
      function workoutsForDate(ds){ return BURN[ds] ? [BURN[ds]] : []; }
      function localDateStr(){ return '2026-08-16'; }`,
  });
  const dayBefore = (n) => {
    const d = new Date('2026-08-16T12:00:00'); d.setDate(d.getDate() - n);
    return d.getFullYear() + '-' + String(d.getMonth() + 1).padStart(2, '0') + '-' + String(d.getDate()).padStart(2, '0');
  };

  // Four training days at 400 kcal; the other days are rest days (no entry at all).
  [1, 3, 5, 7].forEach((n) => { ctx.BURN[dayBefore(n)] = 400; });
  const r = ctx.getAvgTrainingDayCreditedBurn('2026-08-16');
  assert.ok(r, 'enough training days ⇒ returns a result');
  assert.strictEqual(r.days, 4, 'counts training days only, not calendar days');
  assert.ok(Math.abs(r.burn - 400) < 1e-9, 'averages over training days (rest days must not drag it to ~114)');

  // Today is what we plan FOR, so it is excluded from its own average.
  ctx.BURN['2026-08-16'] = 9999;
  assert.ok(Math.abs(ctx.getAvgTrainingDayCreditedBurn('2026-08-16').burn - 400) < 1e-9, "today's own session is not counted");
});

test('getAvgTrainingDayCreditedBurn needs a minimum sample and respects the window', () => {
  const ctx = load(['getAvgTrainingDayCreditedBurn'], {
    consts: ['EA_AVG_WINDOW_DAYS', 'EA_AVG_MIN_TRAIN_DAYS'],
    prelude: `
      var BURN = {};
      function creditedBurnSum(list){ return list.reduce(function(a,b){ return a + b; }, 0); }
      function workoutsForDate(ds){ return BURN[ds] ? [BURN[ds]] : []; }
      function localDateStr(){ return '2026-08-16'; }`,
  });
  const dayBefore = (n) => {
    const d = new Date('2026-08-16T12:00:00'); d.setDate(d.getDate() - n);
    return d.getFullYear() + '-' + String(d.getMonth() + 1).padStart(2, '0') + '-' + String(d.getDate()).padStart(2, '0');
  };

  ctx.BURN[dayBefore(2)] = 300; ctx.BURN[dayBefore(4)] = 300; // only 2 < min 3
  assert.strictEqual(ctx.getAvgTrainingDayCreditedBurn('2026-08-16'), null, 'below the minimum ⇒ null (fall back to same-day logic)');

  ctx.BURN[dayBefore(6)] = 300; // now 3 within window
  assert.ok(ctx.getAvgTrainingDayCreditedBurn('2026-08-16'), 'exactly the minimum ⇒ result');

  // A session older than the window does not rescue the count.
  delete ctx.BURN[dayBefore(6)];
  ctx.BURN[dayBefore(40)] = 300; // outside the 28-day window
  assert.strictEqual(ctx.getAvgTrainingDayCreditedBurn('2026-08-16'), null, 'outside the window is not counted');
});

// ── EA: training-day plan detection & day-specific expected burn ─────────────────
test('isTrainingDayByPlan is true only for a planned training weekday', () => {
  const ctx = load(['isTrainingDayByPlan'], {
    prelude: `
      var PLAN = null;
      var PLAN_DAY_NAMES = ['วันอาทิตย์','วันจันทร์','วันอังคาร','วันพุธ','วันพฤหัสบดี','วันศุกร์','วันเสาร์'];
      function getSavedPlanObj(){ return PLAN; }
      function appTodayWeekday(){ return 1; }`, // Monday
  });
  // No plan → false. This is the whole point of the stricter check: without a plan we must
  // NOT treat "not a rest day" as a training day, or the bump would fire every day.
  assert.strictEqual(ctx.isTrainingDayByPlan(), false, 'no plan ⇒ false');

  ctx.PLAN = { days: [{ day: 'วันจันทร์', exercises: [{}], theme: 'Upper' }] };
  assert.strictEqual(ctx.isTrainingDayByPlan(), true, 'weekday has exercises ⇒ training day');

  ctx.PLAN = { days: [{ day: 'วันจันทร์', exercises: [{}], theme: 'วันพัก' }] };
  assert.strictEqual(ctx.isTrainingDayByPlan(), false, 'rest theme ⇒ not a training day');

  ctx.PLAN = { days: [{ day: 'วันจันทร์', exercises: [], theme: 'Upper' }] };
  assert.strictEqual(ctx.isTrainingDayByPlan(), false, 'no exercises ⇒ not a training day');
});

test('getExpectedTrainingBurnForDay prefers the same weekday, then falls back to overall', () => {
  const ctx = load(['getExpectedTrainingBurnForDay', 'getAvgTrainingDayCreditedBurn'], {
    consts: ['EA_AVG_WINDOW_DAYS', 'EA_AVG_MIN_TRAIN_DAYS', 'EA_WEEKDAY_MIN_SAMPLE'],
    prelude: `
      var BURN = {};
      function creditedBurnSum(list){ return list.reduce(function(a,b){ return a + b; }, 0); }
      function workoutsForDate(ds){ return BURN[ds] ? [BURN[ds]] : []; }
      function localDateStr(){ return '2026-08-16'; }`,
  });
  const before = (n) => {
    const d = new Date('2026-08-16T12:00:00'); d.setDate(d.getDate() - n);
    return d.getFullYear() + '-' + String(d.getMonth() + 1).padStart(2, '0') + '-' + String(d.getDate()).padStart(2, '0');
  };
  // 7 and 14 days back are the SAME weekday as the reference date.
  ctx.BURN[before(7)] = 500;
  ctx.BURN[before(14)] = 300;
  ctx.BURN[before(1)] = 999; // different weekday
  ctx.BURN[before(3)] = 999; // different weekday
  let r = ctx.getExpectedTrainingBurnForDay('2026-08-16');
  assert.strictEqual(r.basis, 'weekday', 'enough same-weekday sessions ⇒ weekday basis');
  assert.strictEqual(r.days, 2);
  assert.ok(Math.abs(r.burn - 400) < 1e-9, 'weekday average uses only the same-weekday sessions');

  // Drop to a single same-weekday session → below EA_WEEKDAY_MIN_SAMPLE → fall back to the
  // overall training-day average (which now has 3 training days: 7, 1, 3 days back).
  delete ctx.BURN[before(14)];
  r = ctx.getExpectedTrainingBurnForDay('2026-08-16');
  assert.strictEqual(r.basis, 'overall', 'too few same-weekday sessions ⇒ overall basis');
  assert.ok(Math.abs(r.burn - (500 + 999 + 999) / 3) < 1e-9);
});

// ── EA: training-day calorie floor (the goal-engine adjustment) ──────────────────
function loadEAAdj() {
  return load(['getEATrainingDayAdjGoal'], {
    consts: ['EA_ADJ_TRIGGER', 'EA_ADJ_TARGET', 'EA_ADJ_MIN_KCAL'],
    prelude: `
      var MOCK = { train:true, weight:65, bf:20, expected:{burn:400,basis:'weekday'}, tdee:2200 };
      var S = { profile:{}, goals:{ cal:1600, pro:140, crb:161, fat:44 } };
      function isTrainingDayByPlan(){ return MOCK.train; }
      function getLatestCheckinWeight(){ return MOCK.weight; }
      function getCurrentBodyFatPct(){ return MOCK.bf; }
      function getExpectedTrainingBurnForDay(){ return MOCK.expected; }
      function creditedBurnSum(){ return 0; }
      function workoutsForDate(){ return []; }
      function getGoalForDate(){ return S.goals; }
      function safeJSON(k,d){ return d; }
      function readAnalyzerContext(){ return null; }
      function calcFormulaTDEE(){ return MOCK.tdee; }
      function localDateStr(){ return '2026-08-16'; }`,
  });
}

test('EA training-day bump clears the floor with a margin and keeps macros reconciled', () => {
  const ctx = loadEAAdj();
  // LBM = 65 × 0.8 = 52. eaBefore = (1600 − 400)/52 = 23.1 < 30 → must bump.
  const g = ctx.getEATrainingDayAdjGoal();
  assert.ok(g, 'a deep-deficit training day is adjusted');
  assert.strictEqual(g._dayType, 'training_ea');
  // Lands just ABOVE 30 (target 31) so carb-gram rounding can't leave it re-flagged as
  // danger — but still well inside the amber band, not over-fed.
  assert.ok(g._eaAfter >= 30, `EA must clear the RED-S floor, got ${g._eaAfter.toFixed(2)}`);
  assert.ok(g._eaAfter < 32, `EA stays a small margin above the floor, got ${g._eaAfter.toFixed(2)}`);
  assert.strictEqual(g.pro, 140, 'protein unchanged');
  assert.strictEqual(g.fat, 44, 'fat unchanged');
  assert.ok(g.crb > 161, 'the raise is funded with carbs');
  // Macros must still reconcile to the shown calories (CLAUDE.md invariant).
  assert.ok(Math.abs((g.pro * 4 + g.crb * 4 + g.fat * 9) - g.cal) <= g.cal * 0.1, 'P×4+C×4+F×9 ≈ kcal');
});

test('EA training-day bump leaves an already-safe day on the full deficit', () => {
  const ctx = loadEAAdj();
  ctx.S.goals = { cal: 2000, pro: 140, crb: 261, fat: 44 }; // eaBefore = (2000−400)/52 = 30.8 ≥ 30
  assert.strictEqual(ctx.getEATrainingDayAdjGoal(), null, 'no bump when EA is already ≥ 30');
});

test('EA training-day bump only fires on a planned training day with a lean-mass basis', () => {
  const ctx = loadEAAdj();
  ctx.MOCK.train = false;
  assert.strictEqual(ctx.getEATrainingDayAdjGoal(), null, 'rest day / no plan ⇒ null');
  ctx.MOCK.train = true;
  ctx.MOCK.bf = null;
  assert.strictEqual(ctx.getEATrainingDayAdjGoal(), null, 'no %BF ⇒ null');
});

test('EA training-day bump never pushes a cutting day into surplus (caps at maintenance)', () => {
  const ctx = loadEAAdj();
  ctx.MOCK.weight = 75; ctx.MOCK.bf = 20;              // LBM = 60
  ctx.MOCK.expected = { burn: 600, basis: 'weekday' };
  ctx.MOCK.tdee = 1900;
  ctx.S.goals = { cal: 1400, pro: 150, crb: 111, fat: 44 }; // eaBefore = (1400−600)/60 = 13.3
  const g = ctx.getEATrainingDayAdjGoal();
  assert.ok(g, 'still adjusts');
  assert.ok(g.cal <= 1900 + 4, 'capped at maintenance TDEE, not the full EA-30 requirement');
  assert.ok(g._eaAfter < 30, 'when the base deficit is too deep the cap leaves EA below floor (a real signal, not a surplus)');
});

// ── EA: feasibility guard (training-day EA at the prescribed deficit) ────────────
test('calcTargetFeasibility flags a deficit that starves training days (low EA)', () => {
  const ctx = load(['calcTargetFeasibility', 'elapsedDaysSince', 'calcBMRFromProfile', 'getActivityMultiplier', 'calcFormulaTDEE'], {
    prelude: `
      var MOCK = { weight: 75, expected: { burn: 700, basis: 'overall' } };
      var S = { goals: { cal: 2000 } };
      function getLatestCheckinWeight(){ return MOCK.weight; }
      function profileSafe(){ return {}; }
      function localDateStr(){ return '2026-07-25'; }
      function readAnalyzerContext(){ return null; }
      // The feasibility EA sanity check reads the OVERALL training-day average (a static plan
      // property), not a specific weekday's, so it reads the same on any day the tab is opened.
      function getAvgTrainingDayCreditedBurn(){ return MOCK.expected; }`,
  });
  const profile = { gender: 'male', weight: 75, age: 30, height: 175, activity: 1.55 };
  const target = { currBF: 22, bf: 18, weight: 72, duration: 12 };

  // ~700 kcal typical session against a ~2300 intake and 58.5 kg FFM → EA < 30.
  const low = ctx.calcTargetFeasibility(target, profile);
  assert.strictEqual(low.eaExpectedBurn, 700, 'reports the burn it subtracted');
  assert.ok(low.eaLow, 'training-day EA below 30 is flagged');
  assert.ok(low.eaTrainingDay < low.eaRestDay, 'training day EA is lower than the rest-day figure');

  // A lighter typical session clears the floor → not flagged.
  ctx.MOCK.expected = { burn: 300, basis: 'overall' };
  const ok = ctx.calcTargetFeasibility(target, profile);
  assert.ok(!ok.eaLow, 'a lighter training load is not flagged');
  assert.ok(ok.eaTrainingDay != null, 'EA is still reported when history exists');

  // No training history → the guard stays silent instead of guessing.
  ctx.MOCK.expected = null;
  const noHist = ctx.calcTargetFeasibility(target, profile);
  assert.strictEqual(noHist.eaTrainingDay, null, 'no history ⇒ no EA verdict');
  assert.strictEqual(noHist.eaLow, false);
});

// ── Diet Break (planned maintenance phase) ──────────────────────────────────────
function loadDietBreak() {
  return load(['getActiveDietBreak', 'getDietBreakAdjGoal'], {
    prelude: `
      var MOCK = { db:null, tdee:2350 };
      var S = { profile:{ goalType:'fat_loss' }, goals:{ cal:1600, pro:140, crb:161, fat:44 } };
      function safeJSON(k, d){ return k === 'gd_diet_break' ? MOCK.db : d; }
      function localDateStr(){ return '2026-08-16'; }
      function getGoalForDate(){ return S.goals; }
      function readAnalyzerContext(){ return null; }
      function calcFormulaTDEE(){ return MOCK.tdee; }`,
  });
}

test('getActiveDietBreak is windowed by date and reports the day number', () => {
  const ctx = loadDietBreak();
  ctx.MOCK.db = { active: true, startDate: '2026-08-10', days: 14 }; // window [08-10, 08-24)

  const a = ctx.getActiveDietBreak(); // today = 2026-08-16
  assert.ok(a, 'inside the window ⇒ active');
  assert.strictEqual(a.totalDays, 14);
  assert.strictEqual(a.dayNum, 7, '08-10 is day 1, so 08-16 is day 7');
  assert.strictEqual(a.endStr, '2026-08-24');

  assert.strictEqual(ctx.getActiveDietBreak('2026-08-24'), null, 'the end date is exclusive (break over)');
  assert.strictEqual(ctx.getActiveDietBreak('2026-08-09'), null, 'before the start ⇒ inactive');

  ctx.MOCK.db = { active: false, startDate: '2026-08-10', days: 14 };
  assert.strictEqual(ctx.getActiveDietBreak(), null, 'cancelled break ⇒ inactive');
});

test('getDietBreakAdjGoal lifts intake to maintenance, keeping protein and reconciling macros', () => {
  const ctx = loadDietBreak();
  ctx.MOCK.db = { active: true, startDate: '2026-08-10', days: 14 };

  const g = ctx.getDietBreakAdjGoal();
  assert.ok(g, 'active break ⇒ adjusted goal');
  assert.strictEqual(g._dayType, 'diet_break');
  assert.ok(Math.abs(g.cal - 2350) <= 4, `calories lifted to ~maintenance TDEE, got ${g.cal}`);
  assert.ok(g.cal > 1600, 'deficit removed (above the base cutting goal)');
  assert.strictEqual(g.pro, 140, 'protein held (muscle protection)');
  assert.strictEqual(g.fat, 44, 'fat held; the surplus goes to carbs');
  assert.ok(g.crb > 161, 'extra energy funded with carbs');
  assert.ok(Math.abs((g.pro * 4 + g.crb * 4 + g.fat * 9) - g.cal) <= 4, 'macros reconcile to calories');
});

test('getDietBreakAdjGoal is null when inactive or already at/above maintenance', () => {
  const ctx = loadDietBreak();
  assert.strictEqual(ctx.getDietBreakAdjGoal(), null, 'no break record ⇒ null');

  ctx.MOCK.db = { active: true, startDate: '2026-08-10', days: 14 };
  ctx.MOCK.tdee = 1500; // below the base goal — nothing to raise
  assert.strictEqual(ctx.getDietBreakAdjGoal(), null, 'TDEE ≤ base goal ⇒ no-op');
});

// ── Diet Break auto-suggestion (Phase 2) ────────────────────────────────────────
function loadDBSuggest() {
  return load(['evaluateDietBreakSuggestion', '_daysBetweenStr'], {
    consts: ['DIET_BREAK_SUGGEST_LOSS_PCT', 'DIET_BREAK_SUGGEST_WEEKS', 'DIET_BREAK_STALL_MIN_WEEKS', 'DIET_BREAK_TDEE_DROP_PCT', 'DIET_BREAK_MIN_CONFIDENCE', 'DIET_BREAK_LOWEA_DAYS', 'DIET_BREAK_RECOVERY_DROP'],
    prelude: `
      var MOCK = { db:null, target:null, weight:[], wa:null, formulaTDEE:null };
      var window = { get _wtAnalysisData(){ return MOCK.wa; } };
      var S = { profile:{ goalType:'fat_loss' } };
      function safeJSON(k, d){ if (k === 'gd_diet_break') return MOCK.db; if (k === 'gd_ft_target') return MOCK.target; if (k === 'gd_weight') return MOCK.weight; return d; }
      function localDateStr(){ return '2026-08-16'; }
      function normalizeGoalMode(m){ return m; }
      function calcFormulaTDEE(){ return MOCK.formulaTDEE; }
      function getActiveDietBreak(){ return MOCK.db && MOCK.db.active ? { dayNum:1 } : null; }`,
  });
}

test('diet-break suggestion fires on ≥5% cumulative loss', () => {
  const ctx = loadDBSuggest();
  ctx.MOCK.target = { startDate: '2026-07-20' };
  // 70 → 66 kg = 5.7% lost.
  ctx.MOCK.weight = [
    { date: '2026-07-20', weight: 70 },
    { date: '2026-08-16', weight: 66 },
  ];
  const s = ctx.evaluateDietBreakSuggestion();
  assert.ok(s, 'suggestion returned');
  assert.ok(s.reasons.some((r) => r.key === 'loss'), 'flags the cumulative loss');
  assert.ok(s.lossPct >= 5);
});

test('diet-break suggestion fires after a long continuous deficit', () => {
  const ctx = loadDBSuggest();
  ctx.MOCK.target = { startDate: '2026-05-01' }; // ~15 weeks before 08-16
  ctx.MOCK.weight = [
    { date: '2026-05-01', weight: 70 },
    { date: '2026-08-16', weight: 68.5 }, // only ~2% lost — time is the trigger, not loss
  ];
  const s = ctx.evaluateDietBreakSuggestion();
  assert.ok(s, 'suggestion returned');
  assert.ok(s.reasons.some((r) => r.key === 'time'), 'flags the long stint');
  assert.ok(!s.reasons.some((r) => r.key === 'loss'), 'loss alone did not trip it');
});

test('diet-break suggestion stays quiet early, on maintenance mode, and during a break', () => {
  const ctx = loadDBSuggest();
  // Recent, small loss, short stint → nothing to suggest.
  ctx.MOCK.target = { startDate: '2026-08-02' }; // 2 weeks
  ctx.MOCK.weight = [
    { date: '2026-08-02', weight: 70 },
    { date: '2026-08-16', weight: 69.3 }, // 1% in 2 weeks
  ];
  assert.strictEqual(ctx.evaluateDietBreakSuggestion(), null, 'too early / too little ⇒ no nag');

  // Not a cutting goal → never suggested.
  ctx.MOCK.target = { startDate: '2026-05-01' };
  ctx.MOCK.weight = [{ date: '2026-05-01', weight: 70 }, { date: '2026-08-16', weight: 66 }];
  ctx.S.profile.goalType = 'maintain';
  assert.strictEqual(ctx.evaluateDietBreakSuggestion(), null, 'maintenance goal ⇒ no suggestion');

  // Already on a break → not suggested.
  ctx.S.profile.goalType = 'fat_loss';
  ctx.MOCK.db = { active: true, startDate: '2026-08-14', days: 14 };
  assert.strictEqual(ctx.evaluateDietBreakSuggestion(), null, 'already resting ⇒ no suggestion');
});

test('diet-break anchor resets after a finished break (no immediate re-nag)', () => {
  const ctx = loadDBSuggest();
  ctx.MOCK.target = { startDate: '2026-05-01' };
  // A break ran 07-25 → 08-08; the fresh cut since then is short and small.
  ctx.MOCK.db = { active: false, startDate: '2026-07-25', days: 14 }; // ends 2026-08-08
  ctx.MOCK.weight = [
    { date: '2026-05-01', weight: 72 },
    { date: '2026-08-08', weight: 68 }, // most loss happened BEFORE the break
    { date: '2026-08-16', weight: 67.8 }, // since the break: ~0.3% over ~1 week
  ];
  assert.strictEqual(ctx.evaluateDietBreakSuggestion(), null, 'clock restarts at the break end, so no instant re-suggestion');
});

test('diet-break suggestion: adaptive TDEE well below formula fires it, but only at high confidence', () => {
  const ctx = loadDBSuggest();
  ctx.MOCK.target = { startDate: '2026-08-01' }; // short + small loss → only adaptation can fire
  ctx.MOCK.weight = [{ date: '2026-08-01', weight: 70 }, { date: '2026-08-16', weight: 69.5 }];
  ctx.MOCK.formulaTDEE = 2400;

  // Adaptive 2050 = 14.6% below formula, confidence 70 → fires.
  ctx.MOCK.wa = { trueTDEE: 2050, confidencePct: 70, statusLabel: 'On Track ✅', n: 18 };
  let s = ctx.evaluateDietBreakSuggestion();
  assert.ok(s && s.reasons.some((r) => r.key === 'adaptation'), 'high-confidence TDEE drop flags adaptation');
  assert.strictEqual(s.tdeeConfidence, 70, 'confidence is passed through for the UI');
  assert.strictEqual(s.tdeeDays, 18);

  // Same drop, low confidence (under-logging fakes it) → suppressed.
  ctx.MOCK.wa = { trueTDEE: 2050, confidencePct: 40, statusLabel: 'On Track ✅', n: 18 };
  assert.strictEqual(ctx.evaluateDietBreakSuggestion(), null, 'low confidence ⇒ TDEE drop is not trusted');

  // A small drop (under the 12% bar) at high confidence → not flagged.
  ctx.MOCK.wa = { trueTDEE: 2250, confidencePct: 70, statusLabel: 'On Track ✅', n: 18 }; // 6.25% below
  assert.strictEqual(ctx.evaluateDietBreakSuggestion(), null, 'a modest TDEE gap is not adaptation');
});

test('diet-break stall trigger is gated on analyzer confidence', () => {
  const ctx = loadDBSuggest();
  ctx.MOCK.target = { startDate: '2026-07-05' }; // ~6 weeks: past the stall minimum, under the time trigger
  ctx.MOCK.weight = [{ date: '2026-07-05', weight: 70 }, { date: '2026-08-16', weight: 69 }]; // ~1.4%

  ctx.MOCK.wa = { statusLabel: 'Plateau ➡️', logRate: 0.8, confidencePct: 70 };
  assert.ok(ctx.evaluateDietBreakSuggestion().reasons.some((r) => r.key === 'stall'), 'confident stall fires');

  ctx.MOCK.wa = { statusLabel: 'Plateau ➡️', logRate: 0.8, confidencePct: 40 };
  assert.strictEqual(ctx.evaluateDietBreakSuggestion(), null, 'a stall on low-confidence data is not trusted');
});

test('countLowEADaysRecent counts logged days below the RED-S floor, skips unlogged days', () => {
  const ctx = load(['countLowEADaysRecent'], {
    prelude: `
      var MOCK = { weight:65, bf:20, meals:{}, burns:{} };
      var S = { profile:{} };
      function getLatestCheckinWeight(){ return MOCK.weight; }
      function getCurrentBodyFatPct(){ return MOCK.bf; }
      function localDateStr(){ return '2026-08-16'; }
      function mealsForDate(ds){ return MOCK.meals[ds] || []; }
      function workoutsForDate(ds){ return MOCK.burns[ds] != null ? [{ c: MOCK.burns[ds] }] : []; }
      function creditedBurnSum(list){ return list.reduce(function(a,w){ return a + (w.c || 0); }, 0); }`,
  });
  const before = (n) => {
    const d = new Date('2026-08-16T12:00:00'); d.setDate(d.getDate() - n);
    return d.getFullYear() + '-' + String(d.getMonth() + 1).padStart(2, '0') + '-' + String(d.getDate()).padStart(2, '0');
  };
  // LBM = 65 × 0.8 = 52. EA < 30 ⇔ (intake − burn) < 1560.
  [1, 2, 3].forEach((n) => { ctx.MOCK.meals[before(n)] = [{ calories: 1500 }]; ctx.MOCK.burns[before(n)] = 100; }); // 1400/52 = 26.9 → low
  ctx.MOCK.meals[before(4)] = [{ calories: 2000 }]; // 38.5 → safe
  // before(5) has no meals → unlogged, must be skipped, not counted as low
  assert.strictEqual(ctx.countLowEADaysRecent(14), 3);

  ctx.MOCK.bf = null; // no lean-mass basis → can't judge EA
  assert.strictEqual(ctx.countLowEADaysRecent(14), 0);
});

// ── Progress-trend source isolation (AI Daily Coach) ──────────────────────────
// InBody and a home BIA scale carry different systematic %BF offsets, so a slope that
// mixes them turns a device switch into a fake trend (AUDIT finding F1). The Daily
// Coach's PROGRESS TREND must pick exactly ONE source and never merge.
test('pickBodyCompSource never mixes measurement sources', () => {
  const ctx = load(['pickBodyCompSource']);

  // InBody has ≥4 readings → it wins even though the scale logged far more often.
  const rows = [
    { date: '2026-01-01', source: 'inbody', bf: 22 },
    { date: '2026-02-01', source: 'inbody', bf: 21 },
    { date: '2026-03-01', source: 'inbody', bf: 20 },
    { date: '2026-04-01', source: 'inbody', bf: 19 },
    { date: '2026-04-02', source: 'eufy', bf: 25 },
    { date: '2026-04-03', source: 'eufy', bf: 25.4 },
    { date: '2026-04-04', source: 'eufy', bf: 24.8 },
    { date: '2026-04-05', source: 'eufy', bf: 25.1 },
    { date: '2026-04-06', source: 'eufy', bf: 24.9 },
  ];
  const pick = ctx.pickBodyCompSource(rows, 'bf', 4);
  assert.strictEqual(pick.source, 'inbody');
  assert.strictEqual(pick.fallback, false);
  assert.strictEqual(pick.rows.length, 4, 'only the 4 InBody rows, never blended with the 5 eufy rows');
  assert.ok(pick.rows.every((r) => r.source === 'inbody'), 'every returned row is a single source');
  assert.strictEqual(pick.rows.map((r) => r.date).join(','), '2026-01-01,2026-02-01,2026-03-01,2026-04-01', 'sorted oldest-first');
});

test('pickBodyCompSource falls back to the single largest non-InBody source', () => {
  const ctx = load(['pickBodyCompSource']);

  // InBody has only 2 (< 4) → fall back to the device with the most readings, alone.
  const rows = [
    { date: '2026-03-01', source: 'inbody', bf: 20 },
    { date: '2026-04-01', source: 'inbody', bf: 19 },
    { date: '2026-04-02', source: 'eufy', bf: 25 },
    { date: '2026-04-03', source: 'eufy', bf: 24.8 },
    { date: '2026-04-04', source: 'eufy', bf: 24.6 },
    { date: '2026-04-05', source: 'manual', bf: 23 },
  ];
  const pick = ctx.pickBodyCompSource(rows, 'bf', 4);
  assert.strictEqual(pick.source, 'eufy');
  assert.strictEqual(pick.fallback, true, 'flagged so the caller can label it non-InBody');
  assert.ok(pick.rows.every((r) => r.source === 'eufy'), 'no InBody or manual rows leak in');

  // InBody present but below threshold and nothing else → reported insufficient, not merged.
  const onlyInbody = ctx.pickBodyCompSource(
    [{ date: '2026-03-01', source: 'inbody', bf: 20 }, { date: '2026-04-01', source: 'inbody', bf: 19 }],
    'bf', 4
  );
  assert.strictEqual(onlyInbody.insufficient, true);

  assert.strictEqual(ctx.pickBodyCompSource([], 'bf', 4), null, 'no data → null');
});

test('bodyCompMetricTrend returns a weekly rate and absolute delta, or null below minPts', () => {
  const ctx = load(['bodyCompMetricTrend', 'estimateEMATrend']);

  const rows = [
    { date: '2026-01-01', source: 'inbody', bf: 22 },
    { date: '2026-02-01', source: 'inbody', bf: 21 },
    { date: '2026-03-01', source: 'inbody', bf: 20 },
    { date: '2026-04-01', source: 'inbody', bf: 19 },
  ];
  const tr = ctx.bodyCompMetricTrend(rows, 'bf', 3);
  assert.ok(tr, 'four points is enough');
  assert.ok(tr.perWeek < 0, 'falling %BF → negative weekly rate');
  assert.strictEqual(tr.delta, -3, 'absolute change first→last');
  assert.strictEqual(tr.from, 22);
  assert.strictEqual(tr.to, 19);
  assert.strictEqual(tr.points, 4);
  assert.ok(tr.spanDays > 80 && tr.spanDays < 95, 'span measured in days, irregular spacing kept');

  assert.strictEqual(ctx.bodyCompMetricTrend(rows.slice(0, 2), 'bf', 3), null, 'below minPts → null, never a guessed slope');
});

// ── Second-pass regressions (PR #93 follow-up) ────────────────────────────────
// Each of these fails against the behaviour it replaced — that is the point of writing them.

test('a finished program reports its original duration, not a 2-week floor', () => {
  const ctx = load(['calcTargetFeasibility', 'elapsedDaysSince', 'calcBMRFromProfile', 'getActivityMultiplier', 'calcFormulaTDEE'], {
    prelude: `
      var S = { goals: { cal: 2000 } };
      function getLatestCheckinWeight(){ return 75; }
      function profileSafe(){ return {}; }
      function localDateStr(){ return '2026-09-07'; }
      function readAnalyzerContext(){ return null; }
      function getAvgTrainingDayCreditedBurn(){ return null; }`,
  });
  const profile = { gender: 'male', weight: 75, age: 30, height: 175, activity: 1.55 };
  const target = { currBF: 22, bf: 18, weight: 72, duration: 12 };

  // Started 18 weeks ago on a 12-week plan: the window is long gone.
  const over = ctx.calcTargetFeasibility(Object.assign({ startDate: '2026-05-04' }, target), profile);
  assert.strictEqual(over.programOver, true, 'the elapsed window is reported');
  assert.strictEqual(over.duration, 12, 'falls back to the original duration');
  // The old Math.max(2, …) floor turned the same target into ~1,950 kcal/day forever, which
  // leaked into the Goal Engine, the weekly review and both AI prompts.
  assert.ok(over.requiredDeficit < 600, 'no inflated deficit, got ' + over.requiredDeficit);

  // A program still running keeps planning on the weeks that remain.
  const live = ctx.calcTargetFeasibility(Object.assign({ startDate: '2026-08-10' }, target), profile);
  assert.strictEqual(live.programOver, false);
  assert.ok(live.duration < 12, 'a live program still subtracts elapsed weeks');
});

test('a fat-loss goal that implies no deficit can never read "On Track"', () => {
  const { classifyWeightStatus } = load(['classifyWeightStatus']);
  // Committed goal at/above Adaptive TDEE ⇒ implied deficit ≤ 0 ⇒ requiredWeeklyLoss goes
  // POSITIVE, and the old `trend <= reqLoss * 0.6` then blessed a weight GAIN as on-track.
  const gaining = classifyWeightStatus(0.10, 'fat_loss', 0.2);
  assert.ok(!gaining.isOnTrack, 'gaining 0.10 kg/wk is not on track for fat loss');
  // A real loss target is unaffected.
  assert.ok(classifyWeightStatus(-0.28, 'fat_loss', -0.41).isOnTrack);
});

test('the recovery adjustment layers on the day’s real base, not the raw goal', () => {
  const ctx = load(['getRecoveryAdjGoals'], {
    prelude: `
      var MOCK = { db:null, rest:null, ea:null };
      var S = { goals: { cal:1800, pro:140, crb:180, fat:60 } };
      var LS = { gd_recovery_adj: JSON.stringify({ date:'2026-09-07', confirmed:true, delta:0, carbDelta:-20, proDelta:20, reason:'rest swap' }) };
      var localStorage = { getItem: function(k){ return LS[k] || null; } };
      function localDateStr(){ return '2026-09-07'; }
      function getDietBreakAdjGoal(){ return MOCK.db; }
      function getDayTypeAdjGoal(){ return MOCK.rest; }
      function getEATrainingDayAdjGoal(){ return MOCK.ea; }`,
  });

  // Diet Break is maintenance: confirming a recovery tweak must not snap back to S.goals.
  ctx.MOCK.db = { cal:2400, pro:140, crb:325, fat:60, _dayType:'diet_break', _dbDay:3, _dbTotal:14, _dbMaintenance:2400 };
  let g = ctx.getRecoveryAdjGoals();
  assert.strictEqual(g.cal, 2400, 'diet-break maintenance survives the recovery layer');
  assert.strictEqual(g.crb, 305, 'the carb swap applies on top of it');
  assert.strictEqual(g._dayType, 'diet_break', 'the marker driving the on-screen note is preserved');
  assert.strictEqual(g._dbTotal, 14);

  // Same for the training-day EA bump.
  ctx.MOCK.db = null;
  ctx.MOCK.ea = { cal:2050, pro:140, crb:230, fat:60, _dayType:'training_ea', _eaAddKcal:200 };
  g = ctx.getRecoveryAdjGoals();
  assert.strictEqual(g.cal, 2050, 'the EA floor survives the recovery layer');
  assert.strictEqual(g._dayType, 'training_ea');
});

test('the per-day goal snapshot keeps the markers its readers branch on', () => {
  const ctx = load(['recordEffectiveGoalSnapshot', 'clearEffectiveGoalSnapshot', 'getEffectiveGoalForDate'], {
    consts: ['_egSnapLastKey'],
    prelude: `
      var LS = {};
      var localStorage = { getItem:function(k){ return LS[k] || null; }, setItem:function(k,v){ LS[k] = v; } };
      function safeJSON(k, d){ try { return LS[k] ? JSON.parse(LS[k]) : d; } catch(e) { return d; } }
      var TODAY = '2026-09-07';
      function localDateStr(d){ return d ? new Date(d.getTime()).toISOString().slice(0,10) : TODAY; }
      function getDietBreakAdjGoal(){ return null; }
      function getDayTypeAdjGoal(){ return null; }
      function getGoalForDate(){ return { cal:1800, pro:140, crb:180, fat:60 }; }`,
  });

  ctx.recordEffectiveGoalSnapshot({ cal:1650, pro:140, crb:130, fat:60, _dayType:'rest', _carbCutKcal:200, _carbCutPct:0.25 });
  ctx.TODAY = '2026-09-08'; // yesterday is now a past date

  const past = ctx.getEffectiveGoalForDate('2026-09-07');
  assert.strictEqual(past.cal, 1650, 'the calories that were actually shown');
  // Storing cal/macros alone made computeWeekStats count "รest days: 0" and dropped the
  // dashboard's rest-day note for every snapshotted day.
  assert.strictEqual(past._dayType, 'rest', 'the day type is carried through');
  assert.strictEqual(past._carbCutKcal, 200);

  // Logging a workout on that day invalidates it, so the goal re-derives instead of staying frozen.
  ctx.clearEffectiveGoalSnapshot('2026-09-07');
  assert.strictEqual(ctx.getEffectiveGoalForDate('2026-09-07').cal, 1800, 'falls back to the recompute');
});

test('sleep consistency ignores nights logged AFTER the one being scored', () => {
  const ctx = load(['computeConsistency', '_timeToMin', '_midpoint', '_std'], {
    prelude: `var LS = {}; var localStorage = { getItem:function(k){ return LS[k] || null; } };`,
  });
  // Three steady nights up to 09-03, then a much later run on a totally different schedule.
  ctx.LS['gd_sleep_log'] = JSON.stringify([
    { date:'2026-09-01', bedtime:'23:00', wakeTime:'07:00' },
    { date:'2026-09-02', bedtime:'23:00', wakeTime:'07:00' },
    { date:'2026-09-10', bedtime:'03:00', wakeTime:'11:00' },
    { date:'2026-09-11', bedtime:'03:00', wakeTime:'11:00' },
    { date:'2026-09-12', bedtime:'03:00', wakeTime:'11:00' },
  ]);
  // Backdating / importing 09-03 used to score it against 09-10..12 — nights that had not
  // happened yet relative to it — and the slice(-4) then dropped 09-03 itself.
  assert.strictEqual(ctx.computeConsistency('23:00', '07:00', '2026-09-03'), 95,
    'scored against its own neighbours, this is a perfectly regular night');
});

test('the bedtime window allows for onset latency and normal awakenings', () => {
  const ctx = load(['computeSleepOpportunity', 'computeSleepOpportunityHours', 'computeSleepNeedHours'], {
    consts: ['SLEEP_NEED_DEFAULT_HOURS', 'SLEEP_NEED_FLOOR_HOURS', 'SLEEP_NEED_LOOKBACK_DAYS', 'SLEEP_NEED_MIN_NIGHTS'],
    prelude: `
      var LS = {}; var localStorage = { getItem:function(k){ return LS[k] || null; } };
      function localDateStr(d){ return d ? new Date(d.getTime()).toISOString().slice(0,10) : '2026-09-07'; }`,
  });

  // No history: default need 8 h of ACTUAL sleep needs more than 8 h in bed at 90% efficiency.
  const bare = ctx.computeSleepOpportunity('2026-09-07');
  assert.strictEqual(bare.need, 8);
  assert.ok(bare.hours > bare.need, 'time in bed must exceed actual-sleep need');
  assert.ok(Math.abs(bare.hours - 8 / 0.90) < 0.06, 'need ÷ default efficiency, got ' + bare.hours);
  assert.ok(bare.bufferMin >= 30, 'the buffer is disclosed in minutes, got ' + bare.bufferMin);
  assert.strictEqual(bare.measured, false);

  // With ≥5 measured nights it uses the user's OWN efficiency (7 h asleep / 8 h in bed).
  const nights = [];
  for (let i = 1; i <= 12; i++) nights.push({ date: '2026-08-' + String(10 + i).padStart(2, '0'), hours: 7, timeInBed: 8 });
  ctx.LS['gd_sleep_log'] = JSON.stringify(nights);
  const measured = ctx.computeSleepOpportunity('2026-09-07');
  assert.strictEqual(measured.measured, true);
  assert.strictEqual(measured.effPct, 88, '7/8 = 87.5% rounds to 88');
  assert.strictEqual(measured.need, 7, 'median actual sleep, floored at 7');
  assert.strictEqual(measured.hours, 8, '7 h asleep at 87.5% efficiency needs 8 h in bed');
  assert.strictEqual(ctx.computeSleepOpportunityHours('2026-09-07'), 8, 'the wrapper returns the same number');
});

test('the Physio pillar tracks a personal baseline, not absolute cutoffs', () => {
  const { scorePhysio } = load(['scorePhysio']);
  // Day-to-day rMSSD swings ~30% in healthy adults, so a few percent under baseline is normal
  // variation. The old bands scored -3% as 56 and -6% as 32, flipping Push/Rest on noise.
  assert.strictEqual(scorePhysio(57, 60), 88, 'exactly -5% is still normal variation');
  assert.ok(scorePhysio(58, 60) >= 88, 'a -3.3% night is not a suppressed night');
  assert.ok(scorePhysio(51, 60) < scorePhysio(58, 60), 'a genuine -15% drop still scores lower');
  assert.strictEqual(scorePhysio(63, 60), 100, '+5% or better is a strong night');

  // RHR is graded against the user's own rolling baseline when one exists...
  assert.strictEqual(scorePhysio(null, null, 60, 60), 85, 'at baseline');
  assert.strictEqual(scorePhysio(null, null, 68, 60), 32, '+8 bpm over baseline');
  // ...and falls back to absolute bands until there is enough history for one.
  assert.strictEqual(scorePhysio(null, null, 52), 80);
  assert.strictEqual(scorePhysio(null, null, null), null, 'no physio data ⇒ pillar dropped');
});

test('goal-met is judged on the smoothed weight, not one low morning', () => {
  const ctx = load(['isWeightGoalMet'], {
    prelude: `
      var MOCK = { smooth:null, latest:null };
      function getSmoothedRecentWeight(){ return MOCK.smooth; }
      function getLatestCheckinWeight(){ return MOCK.latest; }`,
  });
  // A single dehydrated morning dips under the target while the trend is still above it.
  ctx.MOCK.smooth = 72.6; ctx.MOCK.latest = 71.8;
  assert.strictEqual(ctx.isWeightGoalMet(72), false, 'one low reading does not reach the goal');
  // Same 0.3 kg tolerance the analyzer's recompHold trigger uses.
  ctx.MOCK.smooth = 72.2;
  assert.strictEqual(ctx.isWeightGoalMet(72), true);
  assert.strictEqual(ctx.isWeightGoalMet(null), false, 'no target ⇒ never "met"');
});

// ── Carry-over cleanup (PR #96) ───────────────────────────────────────────────

test('the rest-day carb cut is sized on CREDITED burn, like every other burn reader', () => {
  const ctx = load(['getDayTypeAdjGoal'], {
    consts: ['REST_DAY_CARB_CUT_PCT', 'RECOMP_REST_DAY_CARB_CUT_PCT', 'REST_DAY_MAX_CUT_FRAC'],
    prelude: `
      var MOCK = { credited: null };
      var S = { profile: {}, goals: { cal:2000, pro:150, crb:200, fat:60 } };
      function isTodayRestDayByPlan(){ return true; }
      function todayWorkouts(){ return []; }
      function workoutsForDate(){ return []; }
      function getGoalForDate(){ return S.goals; }
      function isRecompHoldState(){ return false; }
      function calcBMRFromProfile(){ return 1600; }
      function getAvgTrainingDayCreditedBurn(){ return MOCK.credited; }`,
  });

  // A typical session burns 250 gross but only 150 credited (the "true active" figure netCal and
  // EA use). A rest day only needs to remove the fuel that credited burn represents — sizing the
  // cut on the gross number removed energy the TDEE baseline already covers.
  ctx.MOCK.credited = { burn: 150, days: 5 };
  const cut = ctx.getDayTypeAdjGoal();
  assert.strictEqual(cut._carbCutKcal, 150, 'cut is capped at the credited training-day burn');
  assert.strictEqual(cut.cal, 1850);
  assert.strictEqual(cut._dayType, 'rest');

  // With too little history to average, the flat percentage still applies (25% of 200 g carbs).
  ctx.MOCK.credited = null;
  assert.strictEqual(ctx.getDayTypeAdjGoal()._carbCutKcal, 200, 'falls back to the flat cut');
});

test("a range chart reads TODAY's goal from the same source as the dashboard ring", () => {
  const ctx = load(['effectiveGoalForDay', 'goalCalForDay'], {
    prelude: `
      function localDateStr(){ return '2026-09-08'; }
      // The ring shows the EA-bumped target; the past-date resolver deliberately never replays it.
      function getEffectiveGoalToday(){ return { cal: 2150, _dayType: 'training_ea' }; }
      function getEffectiveGoalForDate(){ return { cal: 1950 }; }`,
  });
  assert.strictEqual(ctx.goalCalForDay('2026-09-08'), 2150,
    "today's bar must be judged against the number the ring actually shows");
  assert.strictEqual(ctx.goalCalForDay('2026-09-07'), 1950, 'past days keep their own goal');
});

// ── Recovery-adjusted goal (PR #97) ───────────────────────────────────────────
// This decides a real change to today's calorie + macro targets and used to live inside the
// Morning Recovery network callback, untested.

test('the Push bump is capped at maintenance for every non-surplus mode', () => {
  const { computeRecoveryAdjustment } = load(['computeRecoveryAdjustment']);

  // Normal fat-loss training day with room under TDEE — the full bump applies.
  const room = computeRecoveryAdjustment('Push', { base: { cal: 1900 }, tdee: 2400, mode: 'fat_loss' });
  assert.strictEqual(room.delta, 152);
  assert.strictEqual(room.carbDelta, 38);
  assert.strictEqual(room.delta, room.carbDelta * 4, 'calories stay derived from the carb grams');

  // 'maintain' has deficit 0, so its target already sits AT maintenance: +152 every training
  // day is a real surplus. This mode used to be exempt from the cap along with lean_gain.
  const maintain = computeRecoveryAdjustment('Push', { base: { cal: 2380 }, tdee: 2400, mode: 'maintain' });
  assert.strictEqual(maintain.delta, 20, 'trimmed to the remaining room under TDEE');
  assert.strictEqual(maintain.carbDelta, 5);

  // A lean-gain phase is *supposed* to run a surplus — it stays uncapped.
  const gain = computeRecoveryAdjustment('Push', { base: { cal: 2380 }, tdee: 2400, mode: 'lean_gain' });
  assert.strictEqual(gain.delta, 152, 'lean gain is not capped at maintenance');

  // Already at/above maintenance ⇒ nothing to add, and the banner says so instead of "+0 kcal".
  const atCap = computeRecoveryAdjustment('Push', { base: { cal: 2400, _dayType: 'training_ea' }, tdee: 2400, mode: 'recomp' });
  assert.strictEqual(atCap.delta, 0);
  assert.match(atCap.reason, /แตะ maintenance/);
});

test('the recovery banner states what the delta layers on and where it lands', () => {
  const { computeRecoveryAdjustment } = load(['computeRecoveryAdjustment']);

  // "+152 kcal" alone never told the user the number the ring would show.
  const plain = computeRecoveryAdjustment('Push', { base: { cal: 1900 }, tdee: 2400, mode: 'fat_loss' });
  assert.match(plain.reason, /1900 → 2052 kcal/, 'names the resulting target');
  assert.match(plain.reason, /เป้าที่ตั้งไว้/);

  // On a day whose base is NOT the raw saved goal, name which base it started from.
  const onEA = computeRecoveryAdjustment('Push', { base: { cal: 2050, _dayType: 'training_ea' }, tdee: 2600, mode: 'recomp' });
  assert.match(onEA.reason, /ฐานวันเทรน \(EA bump\) 2050 → 2202 kcal/);

  // A macro-only swap must not read as a calorie change.
  const rest = computeRecoveryAdjustment('Rest', { base: { cal: 1900 }, tdee: 2400, mode: 'fat_loss' });
  assert.strictEqual(rest.delta, 0);
  assert.strictEqual(rest.carbDelta, -20);
  assert.strictEqual(rest.proDelta, 20, 'gram-for-gram, both macros are 4 kcal/g');
  assert.match(rest.reason, /แคลคงเดิม 1900 kcal/);
});

test('Push adds nothing on a planned rest day or during a diet break', () => {
  const { computeRecoveryAdjustment } = load(['computeRecoveryAdjustment']);

  const restDay = computeRecoveryAdjustment('Push', { base: { cal: 1700, _dayType: 'rest' }, tdee: 2400, mode: 'fat_loss', restDayPlan: true });
  assert.strictEqual(restDay.delta, 0, 'no session to fuel');
  assert.strictEqual(restDay.carbDelta, 0);
  assert.match(restDay.reason, /วันพักตามแผน/);

  const onBreak = computeRecoveryAdjustment('Push', { base: { cal: 2400, _dayType: 'diet_break' }, tdee: 2400, mode: 'fat_loss', dietBreak: true });
  assert.strictEqual(onBreak.delta, 0, 'a diet break already eats at maintenance');
  assert.match(onBreak.reason, /Diet Break/);
});

test('sleep look-back windows do not shift a day outside UTC+4 and beyond', () => {
  // new Date('YYYY-MM-DD') is UTC midnight; in London that is 01:00 local, which the
  // 04:00 day boundary in localDateStr() files under the PREVIOUS day — so a 30-day
  // window silently became 31. Bangkok (07:00) hid it.
  const prevTZ = process.env.TZ;
  try {
    for (const tz of ['Europe/London', 'America/New_York', 'Asia/Bangkok']) {
      process.env.TZ = tz;
      const nights = ['2026-10-12', '2026-10-13', '2026-10-14', '2026-10-15', '2026-10-16']
        .map((date) => ({ date, hrv: 50 }));
      nights.push({ date: '2026-09-16', hrv: 110 }); // 31 days back: outside the 30-day window
      const store = { gd_sleep_log: JSON.stringify(nights) };
      const ctx = load(['localDateStr', 'computeAutoHRVBaseline'], {
        consts: ['HRV_BASELINE_WINDOW_DAYS', 'HRV_BASELINE_MIN_NIGHTS'],
        prelude: 'var localStorage = { getItem: function(k){ return STORE[k] || null; } };',
      });
      ctx.STORE = store;
      const b = ctx.computeAutoHRVBaseline('2026-10-17');
      assert.strictEqual(b.nights, 5, tz + ': the night 31 days back is outside the window');
      assert.strictEqual(b.value, 50, tz);
    }
  } finally {
    if (prevTZ === undefined) delete process.env.TZ; else process.env.TZ = prevTZ;
  }
});

// ── Whole-app review fixes ───────────────────────────────────────────────────

test('weekly weight trend regresses on the date, not the entry index', () => {
  const ctx = load(['_linReg', 'weeklyWeightSlope']);
  // Two weigh-ins six days apart, −0.6 kg: −0.7 kg/wk. The index regression read −4.2.
  assert.strictEqual(ctx.weeklyWeightSlope([{ date: '2026-10-05', weight: 80 }, { date: '2026-10-11', weight: 79.4 }]), -0.7);
  assert.strictEqual(ctx.weeklyWeightSlope([{ date: '2026-10-05', weight: 80 }, { date: '2026-10-05', weight: 79.8 }]), null,
    'weigh-ins on one date carry no slope');
  assert.strictEqual(ctx.weeklyWeightSlope([{ date: '2026-10-05', weight: 80 }]), null);
});

test('the weekly report covers the last COMPLETE week, never a Sunday still in progress', () => {
  const ctx = load(['localDateStr', 'weeklyReportWeekEnd']);
  assert.strictEqual(ctx.weeklyReportWeekEnd('2026-10-18'), '2026-10-11', 'on Sunday: the previous week');
  assert.strictEqual(ctx.weeklyReportWeekEnd('2026-10-19'), '2026-10-18', 'on Monday: the week that just ended');
  assert.strictEqual(ctx.weeklyReportWeekEnd('2026-10-14'), '2026-10-11');
});

test('per-date sync: remote wins unless this device edited the date', () => {
  const ctx = load(['mergeByDateDirty']);
  const merged = ctx.mergeByDateDirty({ '2026-10-17': 8000 }, { '2026-10-17': 5000, '2026-10-16': 3000 }, {});
  assert.strictEqual(merged['2026-10-17'], 8000, 'a stale local value no longer overwrites a newer remote one');
  assert.strictEqual(merged['2026-10-16'], 3000, 'dates Firestore lacks are kept');
  const dirty = ctx.mergeByDateDirty({ '2026-10-17': 8000 }, { '2026-10-17': 9000 }, { '2026-10-17': 1 });
  assert.strictEqual(dirty['2026-10-17'], 9000, 'a date edited here since the last upload wins');
  assert.strictEqual(ctx.mergeByDateDirty(null, { a: 1 }, {}).a, 1, 'no remote copy → keep local');
});

const queueSandbox = (queue) => load(['safeJSON', 'applyPendingFBQueue', 'hasPendingFBSetting'], {
  prelude: `var STORE = { gd_pending_fb: ${JSON.stringify(JSON.stringify(queue))} };
    var localStorage = { getItem: function(k){ return STORE[k] == null ? null : STORE[k]; } };`,
});

test('offline-queued saves and deletes are replayed onto the remote copy', () => {
  const ctx = queueSandbox([
    { type: 'meal', op: 'save', data: { id: 3, foodName: 'offline' }, ts: 1 },
    { type: 'meal', op: 'del', data: 1, ts: 2 },
    { type: 'setting', op: 'save', data: { id: 'setting:goals', key: 'goals', v: {} }, ts: 3 },
  ]);
  const out = ctx.applyPendingFBQueue('meal', [{ id: 1 }, { id: 2 }]);
  assert.deepStrictEqual(out.map((m) => m.id).sort(), [2, 3], 'logged offline → shown; deleted offline → not resurrected');
  assert.strictEqual(ctx.hasPendingFBSetting('goals'), true);
  assert.strictEqual(ctx.hasPendingFBSetting('profile'), false);
});

test('the allowlist check does not lock an allowed user out when offline', async () => {
  const ctx = load(['checkUserAllowed'], {
    prelude: `var STORE = {};
      var localStorage = { getItem: function(k){ return STORE[k] == null ? null : STORE[k]; },
        setItem: function(k, v){ STORE[k] = String(v); }, removeItem: function(k){ delete STORE[k]; } };
      var NEXT = null;
      var db = { collection: function(){ return { doc: function(){ return { get: function(){ return NEXT(); } }; } }; } };`,
  });
  const user = { uid: 'u1', email: 'a@b.c' };
  const offline = () => Promise.reject(Object.assign(new Error('client is offline'), { code: 'unavailable' }));
  const denied = () => Promise.reject(Object.assign(new Error('denied'), { code: 'permission-denied' }));

  ctx.NEXT = offline;
  assert.strictEqual(await ctx.checkUserAllowed(user, ctx.db), false, 'never confirmed on this device → not allowed');
  ctx.NEXT = () => Promise.resolve({ exists: true });
  assert.strictEqual(await ctx.checkUserAllowed(user, ctx.db), true);
  ctx.NEXT = offline;
  assert.strictEqual(await ctx.checkUserAllowed(user, ctx.db), true, 'confirmed before → offline launch still works');
  ctx.NEXT = denied;
  assert.strictEqual(await ctx.checkUserAllowed(user, ctx.db), false, 'a rules denial is still a denial');
});

// ── Durable writes: queue first, drop on confirmation ─────────────────────────
const durableSandbox = () => load(
  ['safeJSON', '_fbNextTs', 'queueFBWrite', 'fbWrite', '_fbDequeue', '_fbQueueOp', '_fbQueueKey', 'fbSaveSettingOrQueue', 'hasPendingFBSetting'],
  { prelude: `var STORE = {};
    var localStorage = { getItem: function(k){ return STORE[k] == null ? null : STORE[k]; },
      setItem: function(k, v){ STORE[k] = String(v); }, removeItem: function(k){ delete STORE[k]; } };
    var PENDING = [];
    var window = { FB_OK: true, FB: {
      saveMeal: function(){ return new Promise(function(res, rej){ PENDING.push({ res: res, rej: rej }); }); },
      saveSetting: function(){ return new Promise(function(res, rej){ PENDING.push({ res: res, rej: rej }); }); } } };` },
);
const queued = (ctx) => JSON.parse(ctx.STORE.gd_pending_fb || '[]');
const tick = () => new Promise((r) => setImmediate(r));

test('a write made while Firestore is unreachable stays queued until it is confirmed', async () => {
  // FB_OK is true on an offline launch, and an offline set() never resolves — the old
  // "FB_OK ? direct : queue" code dropped the entry from memory on the floor.
  const ctx = durableSandbox();
  ctx.fbWrite('meal', 'save', { id: 7, foodName: 'x' });
  await tick();
  assert.strictEqual(queued(ctx).length, 1, 'pending write is persisted while unconfirmed');
  ctx.PENDING[0].res();
  await tick();
  assert.strictEqual(queued(ctx).length, 0, 'confirmed write leaves the queue');
});

test('a rejected write is kept for retry, and a newer settings save replaces an older queued one', async () => {
  const ctx = durableSandbox();
  ctx.fbWrite('meal', 'save', { id: 8 });
  ctx.PENDING[0].rej(new Error('boom'));
  await tick();
  assert.strictEqual(queued(ctx).length, 1, 'failure keeps the entry');
  ctx.fbSaveSettingOrQueue('goals', { cal: 1 });
  ctx.fbSaveSettingOrQueue('goals', { cal: 2 });
  const goals = queued(ctx).filter((i) => i.type === 'setting');
  assert.strictEqual(goals.length, 1);
  assert.strictEqual(goals[0].data.v.cal, 2, 'only the newest value is replayed');
  assert.strictEqual(ctx.hasPendingFBSetting('goals'), true);
});

test('no code path writes meals/weights/etc. to Firestore without going through the queue', () => {
  const src = require('fs').readFileSync(require('./helpers/extract').SOURCE, 'utf8');
  const re = /window\.FB\.(save|del)(Meal|Favorite|Workout|Weight|BodyComp|StrengthEntry|WaterEvent|WatchSession|HealthDay)\(/g;
  const hits = src.split('\n').map((l, i) => [i + 1, l]).filter(([, l]) => re.test(l) && !(re.lastIndex = 0));
  assert.deepStrictEqual(hits, [], 'use fbWrite(type, op, data) — direct calls are lost when offline');
  assert.ok(!/window\.FB_OK\)\s*window\.FB\.\w+\(\w+\);\s*else\s*queueFBWrite/.test(src));
});

test('settings are written through the offline queue, not straight to Firestore', () => {
  // A bare window.FB.saveSetting() is lost when offline (FB_OK is true on an offline launch).
  // The only direct writers allowed are the per-date maps, which re-upload from their own
  // dirty marks (pushDateMapSetting and goalsHistory) instead of relying on the queue.
  const src = require('fs').readFileSync(require('./helpers/extract').SOURCE, 'utf8');
  const hits = src.split('\n').map((l, i) => [i + 1, l.trim()])
    .filter(([, l]) => /window\.FB\.saveSetting\(/.test(l))
    .filter(([, l]) => !/saveSetting\((settingKey\b|'goalsHistory')/.test(l));
  assert.deepStrictEqual(hits, [], 'use fbSaveSettingOrQueue(key, value)');
});

// ── Sleep log: locally recomputed / imported nights must be marked dirty ──────
test('migrateSleepScores marks every night it recomputes dirty so the cloud copy cannot revert it', () => {
  const ctx = load(['safeJSON', 'markSyncDirty', 'rescoreSleepLog', 'migrateSleepScores'], {
    consts: ['SLEEP_SCORE_ENGINE_VER'],
    prelude: `var STORE = { gd_sleep_log: JSON.stringify([
        { date: '2026-10-01', hours: 7, sleepScore: 1, scoreLabel: 'old', recoveryScore: 1, recoveryEmoji: 'x' },
        { date: '2026-10-02', hours: 7, sleepScore: 99, scoreLabel: 'L', recoveryScore: 5, recoveryEmoji: 'e' }]) };
      var localStorage = { getItem: function(k){ return STORE[k] == null ? null : STORE[k]; },
        setItem: function(k, v){ STORE[k] = String(v); }, removeItem: function(k){ delete STORE[k]; } };
      var S = { sleepData: null };
      var calculateSleepScoreFromData = function(s){
        return s.date === '2026-10-02' ? { sleepScore: 99, scoreLabel: 'L', score: 5, emoji: 'e' }
                                       : { sleepScore: 80, scoreLabel: 'new', score: 3, emoji: 'y' }; };`,
  });
  ctx.migrateSleepScores();
  const dirty = JSON.parse(ctx.STORE.gd_dirty_gd_sleep_log || '{}');
  assert.deepStrictEqual(Object.keys(dirty), ['2026-10-01'], 'only the changed night is marked');
});

test('rescoreSleepLog runs on its own (not only once per engine version) and reports whether it changed anything', () => {
  const mk = () => load(['safeJSON', 'markSyncDirty', 'rescoreSleepLog'], {
    prelude: `var STORE = { gd_sleep_log: JSON.stringify([{ date: '2026-10-01', hours: 7, sleepScore: 1, scoreLabel: 'old', recoveryScore: 1, recoveryEmoji: 'x' }]) };
      var localStorage = { getItem: function(k){ return STORE[k] == null ? null : STORE[k]; },
        setItem: function(k, v){ STORE[k] = String(v); }, removeItem: function(k){ delete STORE[k]; } };
      var calculateSleepScoreFromData = function(){ return { sleepScore: 80, scoreLabel: 'new', score: 3, emoji: 'y' }; };`,
  });
  const ctx = mk();
  assert.strictEqual(ctx.rescoreSleepLog(), true);
  assert.strictEqual(JSON.parse(ctx.STORE.gd_sleep_log)[0].sleepScore, 80);
  assert.ok('2026-10-01' in JSON.parse(ctx.STORE.gd_dirty_gd_sleep_log));
  assert.strictEqual(ctx.rescoreSleepLog(), false, 'second pass: nothing left to change, nothing re-marked');
  ctx.STORE.gd_sleep_log = '{broken';
  assert.strictEqual(ctx.rescoreSleepLog(), null, 'unreadable log is reported, not silently treated as done');
});

test('loadRemoteData re-scores the merged sleep log on every load', () => {
  const { functionSource, SOURCE } = require('./helpers/extract');
  const body = functionSource(require('fs').readFileSync(SOURCE, 'utf8'), 'loadRemoteData');
  assert.ok(/rescoreSleepLog\(\)/.test(body), 'a cloud-only night keeps an old engine score otherwise');
  assert.ok(/hasPendingFBSetting\('behaviors'\)/.test(body) && /hasPendingFBSetting\('behaviorLog'\)/.test(body),
    'a queued local behaviour edit must not be overwritten by the cloud copy');
});

test('behaviours and the behaviour log are written through the durable queue', () => {
  const ctx = load(['safeJSON', '_fbNextTs', 'queueFBWrite', 'fbWrite', '_fbDequeue', '_fbQueueOp', '_fbQueueKey',
    'fbSaveSettingOrQueue', '_saveBehaviors', '_saveBehaviorLog'], {
    prelude: `var STORE = {};
      var localStorage = { getItem: function(k){ return STORE[k] == null ? null : STORE[k]; },
        setItem: function(k, v){ STORE[k] = String(v); }, removeItem: function(k){ delete STORE[k]; } };
      var S = { webhook: '' }; var window = { FB_OK: false, FB: null };`,
  });
  ctx._saveBehaviors([{ id: 1 }]);
  ctx._saveBehaviorLog([{ d: 1 }]);
  const keys = JSON.parse(ctx.STORE.gd_pending_fb).filter((i) => i.type === 'setting').map((i) => i.data.key).sort();
  assert.deepStrictEqual(keys, ['behaviorLog', 'behaviors']);
});

test('two queued writes to one id in the same millisecond keep distinct queue keys', async () => {
  const ctx = load(['safeJSON', '_fbNextTs', 'queueFBWrite', 'fbWrite', '_fbDequeue', '_fbQueueOp', '_fbQueueKey', 'fbSaveSettingOrQueue'], {
    prelude: `var STORE = {}; var FIXED = 5000;
      var localStorage = { getItem: function(k){ return STORE[k] == null ? null : STORE[k]; },
        setItem: function(k, v){ STORE[k] = String(v); }, removeItem: function(k){ delete STORE[k]; } };
      var Date = { now: function(){ return FIXED; } };
      var PENDING = [];
      var window = { FB_OK: true, FB: { saveSetting: function(){ return new Promise(function(res){ PENDING.push(res); }); } } };`,
  });
  ctx.fbSaveSettingOrQueue('fitnessTarget', { v: 1 });
  ctx.fbSaveSettingOrQueue('fitnessTarget', { v: 2 });   // same ms, same id: replaces the first
  ctx.PENDING[0]();                                       // the FIRST write confirms
  await tick();
  const left = queued(ctx);
  assert.strictEqual(left.length, 1, 'confirming the superseded write must not drop the newer one');
  assert.strictEqual(left[0].data.v.v, 2);
});

test('a corrupt or unwritable offline queue never throws out of a save', () => {
  const ctx = load(['safeJSON', '_fbNextTs', 'queueFBWrite', 'fbWrite', '_fbDequeue', '_fbQueueOp', '_fbQueueKey'], {
    prelude: `var STORE = { gd_pending_fb: '{not json' };
      var localStorage = { getItem: function(k){ return STORE[k] == null ? null : STORE[k]; },
        setItem: function(){ throw new Error('QuotaExceededError'); }, removeItem: function(k){ delete STORE[k]; } };
      var window = { FB_OK: false, FB: null };`,
  });
  assert.doesNotThrow(() => ctx.fbWrite('meal', 'save', { id: 1 }));
});

test('every goal-dependent cache is cleared in one place', () => {
  const src = require('fs').readFileSync(require('./helpers/extract').SOURCE, 'utf8');
  // clearGoalDependentCaches() lists the keys in an array, so a literal removeItem of the
  // analysis keys anywhere means a hand-rolled list has crept back in.
  assert.strictEqual((src.match(/removeItem\('gd_wt_analysis(_data)?'\)/g) || []).length, 0,
    'hand-rolled removeItem lists drift out of step — call clearGoalDependentCaches()');
  assert.strictEqual((src.match(/removeItem\('gd_wt_ai_result'\)/g) || []).length, 2,
    'only the intentional APP_LOGIC_VERSION and calorie-context partial clears may remain');
});

// ── Polar sync: typed values win ──
const POLAR_NIGHT = { date: '2026-12-24', hours: 6.75, timeInBed: 7.5, deepSleep: 75, remSleep: 90,
  bedtime: '23:40', wakeTime: '07:10', hrv: 48, respRate: 14.3, nightHR: 52, polarStrain: 58, polarTolerance: 46 };

test('Polar never overwrites a typed value, fills only blanks, and refreshes its own', () => {
  const { mergePolarNight } = load(['mergePolarNight']);
  const typed = mergePolarNight({ date: '2026-12-24', hours: 7, hrv: 60, rhr: 55 }, POLAR_NIGHT);
  assert.strictEqual(typed.hours, 7);
  assert.strictEqual(typed.hrv, 60);
  assert.strictEqual(typed.rhr, 55);
  assert.strictEqual(typed.deepSleep, 75, 'a blank is filled');

  const first = mergePolarNight(null, POLAR_NIGHT);
  assert.strictEqual(first.rhr, undefined, 'the night average is never stored as a resting HR');
  assert.strictEqual(mergePolarNight(first, POLAR_NIGHT), null, 'the same data again changes nothing');
  const later = Object.assign({}, POLAR_NIGHT, { hrv: 50, polarStrain: 61 });
  assert.strictEqual(mergePolarNight(first, later).polarStrain, 61, "Polar's own value is refreshed");
  const edited = Object.assign({}, first, { hrv: 44 });
  assert.strictEqual(mergePolarNight(edited, later).hrv, 44, 'an edited value has become the user\'s');
});

test('Polar durations that do not fit a typed sleep duration are left out', () => {
  const { mergePolarNight } = load(['mergePolarNight']);
  const r = mergePolarNight({ date: '2026-12-24', hours: 2 }, POLAR_NIGHT);
  assert.strictEqual(r.deepSleep, undefined, '165 min of stages cannot fit in 2 h');
  const long = mergePolarNight({ date: '2026-12-24', hours: 8 }, POLAR_NIGHT);
  assert.strictEqual(long.timeInBed, undefined, '7.5 h in bed cannot hold 8 h of sleep');
  assert.strictEqual(mergePolarNight(null, { date: '2026-12-24', hrv: 50 }), null, 'no night, no row');
});

test('check-in hours read as hours and minutes, and the change matches the two values shown', () => {
  const { hoursMinutes, computeDailyCheckin } = load(['hoursMinutes', 'computeDailyCheckin', 'localDateStr', 'rhrKind'], { consts: ['CHECKIN_WINDOW_DAYS', 'CHECKIN_MIN_NIGHTS'] });
  assert.deepStrictEqual([4, 4.98, 3.999, 0.5, 0, 14.02].map(hoursMinutes),
    ['4 ชม. 0 นาที', '4 ชม. 59 นาที', '4 ชม. 0 นาที', '30 นาที', '0 นาที', '14 ชม. 1 นาที']);
  const log = [6, 6, 6, 6, 6.02, 4.98].map((hours, i) => ({ date: '2026-12-1' + i, hours }));
  const m = computeDailyCheckin(log, '2026-12-15', () => null).metrics.find((x) => x.key === 'hours');
  assert.strictEqual(hoursMinutes(Math.abs(m.diff)), '1 ชม. 1 นาที');   // 4:59 against 6:00
});

test('daily check-in compares the latest night with the 30 days before it', () => {
  const { computeDailyCheckin } = load(['computeDailyCheckin', 'localDateStr', 'rhrKind'], { consts: ['CHECKIN_WINDOW_DAYS', 'CHECKIN_MIN_NIGHTS'] });
  const log = [{ date: '2026-10-01', hours: 1, hrv: 10 }]; // outside the window
  for (let d = 10; d <= 15; d++) log.push({ date: '2026-12-' + d, hours: 7, timeInBed: 8, hrv: 50, sleepScore: 70 });
  log.push({ date: '2026-12-16', hours: 8, timeInBed: 8, hrv: 56, sleepScore: 90 });
  const c = computeDailyCheckin(log, '2026-12-18', () => 1);
  const m = Object.fromEntries(c.metrics.map((x) => [x.key, x]));
  assert.strictEqual(c.date, '2026-12-16');
  assert.strictEqual(m.hrv.avg, 50, 'the night itself and older nights are not in its baseline');
  assert.strictEqual(m.hrv.diff, 6);
  assert.strictEqual(m.hrv.series.length, 31);
  assert.strictEqual(m.efficiency.value, 100);
  assert.ok(!m.rhr, 'a metric with no data is left out');
  assert.deepStrictEqual(Array.from(c.week, (w) => w.score), [70, 70, 70, 70, 70, 70, 90]);
  assert.strictEqual(computeDailyCheckin(log.slice(-4), '2026-12-18', () => 1).metrics[0].avg, null, 'under 5 nights there is no baseline');
  assert.strictEqual(computeDailyCheckin([], '2026-12-18', () => 1), null);
});

test('Polar steps fill empty days and refresh their own, never a typed count', () => {
  const { mergePolarSteps } = load(['mergePolarSteps']);
  const days = [{ date: '2026-12-23', steps: 9000 }, { date: '2026-12-24', steps: 500 }, { date: '2026-12-26', steps: 1 }];
  const first = mergePolarSteps({ '2026-12-23': 7000 }, {}, days, '2026-12-25');
  assert.strictEqual(first.steps['2026-12-23'], 7000, 'typed');
  assert.strictEqual(first.steps['2026-12-24'], 500);
  assert.ok(!first.steps['2026-12-26'], 'no future dates');
  const later = [{ date: '2026-12-24', steps: 8000 }];
  assert.strictEqual(mergePolarSteps(first.steps, first.auto, later, '2026-12-25').steps['2026-12-24'], 8000);
  const edited = Object.assign({}, first.steps, { '2026-12-24': 600 });
  assert.strictEqual(mergePolarSteps(edited, first.auto, later, '2026-12-25').dates.length, 0);
});

test('Polar sessions complete a waiting weight session, add cardio once, keep typed values', () => {
  const { mergePolarExercises } = load(['mergePolarExercises'], {
    consts: ['POLAR_STRENGTH_RE'],
    prelude: require('fs').readFileSync(require('./helpers/extract').SOURCE, 'utf8').match(/\nvar POLAR_SPORTS = \[[\s\S]*?\n\];/)[0],
  });
  const opts = { dateOf: () => '2026-12-24', burnFor: (met, min) => Math.round(met * min), presets: [{ name: 'วิ่งถนน', icon: 'R', met: 8.5 }] };
  const lift = { id: 'L1', start: '2026-12-24T18:00:00', min: 60, kcal: 500, avgHr: 118, sport: 'OTHER', detail: 'STRENGTH_TRAINING' };
  const run = { id: 'R1', start: '2026-12-24T07:00:00', min: 30, kcal: 280, avgHr: 150, sport: 'RUNNING', detail: 'RUNNING' };
  const pending = { id: 1, date: '2026-12-24', time: '19:05', met: 3.5, duration_min: 0, calories_burned: 0, polar_pending: true, exercises: [{}] };
  const a = mergePolarExercises([pending], {}, [lift, run], opts);
  const w = a.workouts.find((x) => x.id === 1);
  assert.deepStrictEqual([w.duration_min, w.calories_burned, w.avg_hr, w.polar_pending], [60, 210, 118, undefined]);
  assert.strictEqual(a.added, 1);
  assert.strictEqual(a.workouts.find((x) => x.polar_id === 'R1').calories_burned, 280);
  // Deleted afterwards: it stays deleted.
  assert.strictEqual(mergePolarExercises([w], a.seen, [lift, run], opts).changed.length, 0);
  const typed = { id: 2, date: '2026-12-24', duration_min: 32, calories_burned: 250, avg_hr: 0 };
  const b = mergePolarExercises([typed], {}, [run], opts);
  assert.strictEqual(b.added, 0);
  assert.deepStrictEqual([b.workouts[0].calories_burned, b.workouts[0].avg_hr], [250, 150]);
  // Weight session with no sets logged yet: not created, not marked, picked up later.
  const c = mergePolarExercises([], {}, [lift], opts);
  assert.strictEqual(JSON.stringify([c.waiting, c.changed.length, c.seen]), '[1,0,{}]');
});

test('an incline walk on a treadmill is costed by the ACSM walking equation', () => {
  const { treadmillWalkMet } = load(['treadmillWalkMet']);
  // Published worked example: 3.5 mph at 5% is 21.3 mL/kg/min, about 6.1 METs.
  assert.ok(Math.abs(treadmillWalkMet(3.5 * 1.609, 5) - 6.1) < 0.05);
  const ref = (kmh, pct) => { const v = kmh * 1000 / 60; return (0.1 * v + 1.8 * v * pct / 100 + 3.5) / 3.5; };
  assert.ok(Math.abs(treadmillWalkMet(5, 12) - ref(5, 12)) < 0.01);
  assert.strictEqual(treadmillWalkMet(12, 5), null, 'a running speed is not a walk');
  assert.strictEqual(treadmillWalkMet(NaN, 5), null);
});

test('a check-in change is better or worse only for metrics that have a direction', () => {
  const { checkinVerdict } = load(['checkinVerdict']);
  const v = (m) => { const r = checkinVerdict(m); return r.word + '/' + r.tone; };
  assert.strictEqual(v({ key: 'debt', better: 'down', diff: 0.7, avg: 11.2 }), 'แย่ลง/warn');
  assert.strictEqual(v({ key: 'consistency', better: 'up', diff: -39, avg: 64 }), 'แย่ลง/bad');
  assert.strictEqual(v({ key: 'hrv', better: 'up', diff: 4, avg: 42 }), 'ดีขึ้น/good');
  assert.strictEqual(v({ key: 'respRate', better: null, diff: -0.4, avg: 15 }), 'ปกติ/mid');
  assert.strictEqual(v({ key: 'strain', better: null, diff: -8, avg: 13 }), 'ซ้อมเบา/mid');
});

// ── Watch ─────────────────────────────────────────────────────────────────────
const waterSandbox = (queue) => load(['safeJSON', 'applyPendingFBQueue', 'isValidWaterEvent', 'mergeWaterEvents'], {
  prelude: `var STORE = { gd_pending_fb: ${JSON.stringify(JSON.stringify(queue))} };
    var localStorage = { getItem: function(k){ return STORE[k] == null ? null : STORE[k]; } };`,
});

test('water: the cloud copy wins inside its window, queued edits are replayed, junk is dropped', () => {
  const ev = (id, date, ml = 250) => ({ id, date, ml, at: 1, src: 'watch' });
  const ctx = waterSandbox([
    { type: 'water', op: 'save', data: ev('offline', '2026-12-29'), ts: 1 },
    { type: 'water', op: 'del', data: 'undone', ts: 2 },
  ]);
  const out = ctx.mergeWaterEvents(
    [ev('old', '2026-01-01'), ev('deletedElsewhere', '2026-12-29')],
    [ev('watch', '2026-12-29', 500), ev('undone', '2026-12-29'), ev('neg', '2026-12-29', -5), ev('huge', '2026-12-29', 1e6),
      { ...ev('text', '2026-12-29'), ml: '250' }, null],
    '2026-09-01');
  assert.deepStrictEqual(Array.from(out, (e) => e.id), ['old', 'watch', 'offline']);
});

// The Wear OS app's own tests assert that it writes exactly these files (android/core).
test('what the watch app writes is accepted unchanged', () => {
  const fixture = (name) => require('./fixtures/watch/' + name + '.json');
  const ctx = load(['localDateStr', 'normalizeWatchSession', 'isValidWaterEvent']);
  const session = fixture('session'), n = ctx.normalizeWatchSession(session);
  assert.strictEqual(n.id, session.id);
  assert.strictEqual(n.min, 10);
  // An unknown exercise arrives as null and is held as ''.
  assert.deepStrictEqual(JSON.parse(JSON.stringify(n.exercises)),
    session.exercises.map((x) => ({ ...x, exerciseId: x.exerciseId || '' })));
  assert.ok(ctx.isValidWaterEvent(fixture('water')));
});

test('watch session: dated by the 04:00 boundary, bad sets dropped, runaway duration not trusted', () => {
  const ctx = load(['localDateStr', 'normalizeWatchSession']);
  const at = (h, m) => new Date(2026, 11, 29, h, m).getTime();
  const ses = (o) => ({ id: at(1, 0), startedAt: at(1, 0), endedAt: at(1, 50),
    exercises: [{ exerciseId: 'x', name: 'X', sets: [{ weight: 60, reps: 8, rir: 2 }, { weight: 60, reps: 0 }, { weight: -5, reps: 5, rir: 40 }] }], ...o });
  const n = ctx.normalizeWatchSession(ses());
  assert.strictEqual(n.date, '2026-12-28', '01:00 still belongs to the previous day');
  assert.strictEqual(n.min, 50);
  assert.deepStrictEqual(JSON.parse(JSON.stringify(n.exercises[0].sets)),
    [{ weight: 60, reps: 8, rir: 2 }, { weight: 0, reps: 5, rir: null }]);
  assert.strictEqual(ctx.normalizeWatchSession(ses({ endedAt: at(23, 0) })).min, 0);
  assert.strictEqual(ctx.normalizeWatchSession(ses({ exercises: [] })), null);
  assert.strictEqual(ctx.normalizeWatchSession(ses({ id: 'abc' })), null);
  assert.strictEqual(ctx.normalizeWatchSession(null), null);
});

// ── Phone app (Health Connect) ────────────────────────────────────────────────
test('a scale weight never replaces a typed one, and odd jumps are asked about', () => {
  const { planHealthWeight, isOddWeight } = load(['planHealthWeight', 'isOddWeight']);
  const at = new Date(2026, 11, 27, 7, 30).getTime();
  const day = (kg, date = '2026-12-27') => ({ date, weight: { kg, at, app: 'x' } });
  const typed = (date, weight) => ({ id: 1, date, time: '08:00', weight, waist: 80, note: 'n' });
  const p = planHealthWeight([typed('2026-12-26', 72)], day(72.4));
  assert.deepStrictEqual([p.entry.id, p.entry.weight, p.entry.src, p.ask], [at, 72.4, 'hc', undefined]);
  assert.strictEqual(planHealthWeight([typed('2026-12-27', 72)], day(72.4)), null, 'typed today');
  const own = { ...typed('2026-12-27', 72.4), src: 'hc' };
  assert.strictEqual(planHealthWeight([own], day(72.4)), null, 'already imported');
  const moved = planHealthWeight([own], day(72.1)).entry;
  assert.deepStrictEqual([moved.id, moved.weight, moved.waist], [1, 72.1, 80], 'follows the scale in place');
  assert.strictEqual(planHealthWeight([], day(72.4), 72.4), null, 'refused before');
  assert.strictEqual(planHealthWeight([typed('2026-12-26', 72)], day(85)).ask.weight, 72);
  assert.strictEqual(planHealthWeight([], day(5)), null);
  assert.strictEqual(planHealthWeight([], { date: '2026-12-27', rhr: { bpm: 58 } }), null);
  assert.deepStrictEqual([isOddWeight(74.1, 72, 1), isOddWeight(73.9, 72, 1), isOddWeight(75, 72, 14), isOddWeight(78, 72, 90)],
    [true, false, false, true]);
});

test('an automatic RHR fills blanks only and is compared with its own kind', () => {
  const { mergeHealthRhr, rhrKind } = load(['mergeHealthRhr', 'rhrKind']);
  const row = { date: '2026-12-27', hours: 7 };
  const auto = mergeHealthRhr(row, { bpm: 57.6 });
  assert.deepStrictEqual([auto.rhr, auto.rhrAuto, rhrKind(auto)], [58, 58, 'auto']);
  assert.strictEqual(mergeHealthRhr(auto, { bpm: 58 }), null);
  assert.strictEqual(mergeHealthRhr(auto, { bpm: 60 }).rhr, 60);
  assert.strictEqual(mergeHealthRhr({ ...row, rhr: 50 }, { bpm: 60 }), null, 'typed');
  assert.strictEqual(mergeHealthRhr({ ...auto, rhr: 50 }, { bpm: 60 }), null, 'edited by the user');
  assert.strictEqual(mergeHealthRhr(null, { bpm: 60 }), null, 'no night to attach it to');
  assert.strictEqual(mergeHealthRhr(row, { bpm: 20 }), null);
});

test("a Samsung night fills only what Polar and the user left empty, and gives way to Polar's", () => {
  const { mergeHealthNight, dropHealthNight, mergePolarNight } = load(['mergeHealthNight', 'dropHealthNight', 'mergePolarNight']);
  const { sleep } = require('./fixtures/watch/health.json'), date = '2026-12-24';
  const night = mergeHealthNight(undefined, sleep, date);
  for (const k of Object.keys(sleep)) assert.strictEqual(night[k], sleep[k], k);
  assert.strictEqual(mergeHealthNight(night, sleep, date), null, 'the same again');
  assert.strictEqual(mergeHealthNight(night, { ...sleep, hours: 3.4 }, date).hours, 3.4, 'refreshed');
  assert.strictEqual(mergeHealthNight({ date, hours: 5 }, sleep, date), null, 'typed');
  assert.strictEqual(mergeHealthNight(mergePolarNight(null, POLAR_NIGHT), sleep, date), null, "Polar's");
  assert.strictEqual(mergeHealthNight({ ...night, hours: 5 }, sleep, date), null, 'edited');
  assert.strictEqual(mergeHealthNight(undefined, { ...sleep, hours: 0.5 }, date), null);
  assert.strictEqual(mergeHealthNight(undefined, { ...sleep, deepSleep: 200 }, date).deepSleep, undefined);
  const taken = mergePolarNight(dropHealthNight({ ...night, rhr: 55 }), POLAR_NIGHT);
  for (const k of ['hours', 'deepSleep', 'remSleep', 'bedtime', 'wakeTime']) assert.strictEqual(taken[k], POLAR_NIGHT[k], k);
  assert.strictEqual(taken.rhr, 55);
  assert.strictEqual(mergePolarNight(dropHealthNight(taken), POLAR_NIGHT), null, 'settled');
  assert.strictEqual(mergeHealthNight(taken, sleep, date), null);
});

const json = (v) => JSON.parse(JSON.stringify(v));   // arrays from the sandbox have another prototype

test('reminders learn meal times from meals logged on the day, and need enough days', () => {
  const { mealHabits } = load(['mealHabits', 'localDateStr']);
  const meal = (d, h, m, date) => ({ id: new Date(2026, 11, d, h, m).getTime(), date: date || `2026-12-${d}` });
  const days = [20, 21, 22, 23, 24, 25];
  const lunch = days.map((d, i) => meal(d, 12, i * 10));
  const got = mealHabits([...lunch, ...days.slice(0, 3).map((d) => meal(d, 8, 0)), ...days.map((d) => meal(d, 19, 30)),
    meal(26, 7, 0, '2026-12-25')], '2026-12-29');
  assert.deepStrictEqual(json(got), [{ name: 'มื้อเที่ยง', from: '11:00', at: '12:30' }, { name: 'มื้อเย็น', from: '17:00', at: '19:30' }]);
  assert.deepStrictEqual(json(mealHabits(lunch.slice(0, 4), '2026-12-29')), []);
});

test('a weight stall needs two weeks of weigh-ins that do not move', () => {
  const { isWeightStalled } = load(['isWeightStalled', 'weeklyWeightSlope', '_linReg', 'localDateStr']);
  const log = (n, f, step = 1) => Array.from({ length: n }, (_, i) => ({ date: `2026-12-${15 + i * step}`, weight: f(i) }));
  assert.strictEqual(isWeightStalled(log(14, (i) => 72 + (i % 2) * 0.2), '2026-12-29'), true);
  assert.strictEqual(isWeightStalled(log(14, (i) => 72 - i * 0.07), '2026-12-29'), false, 'half a kilo a week');
  assert.strictEqual(isWeightStalled(log(7, () => 72, 2), '2026-12-29'), false, 'too few');
  assert.strictEqual(isWeightStalled(log(9, () => 72), '2026-12-29'), false, 'nine days only');
});

test('an automatic resting HR is not scored until it has its own baseline', () => {
  const fns = ['calculateSleepScoreFromData', 'scorePhysio', 'scoreDuration', 'scoreEfficiency', 'scoreStages', 'rhrKind'];
  const night = { date: '2026-12-29', hours: 4.2 };
  const physio = (base, sd) => load(fns, { prelude: `function computeAutoRHRBaseline(){ return ${JSON.stringify(base)}; }` }).calculateSleepScoreFromData({ ...night, ...sd }).pillars.physio;
  assert.strictEqual(physio(null, { rhr: 80, rhrAuto: 80 }), null, 'awake value against bands meant for the night');
  assert.strictEqual(physio({ value: 80 }, { rhr: 80, rhrAuto: 80 }), 85);
  assert.strictEqual(physio(null, { rhr: 80 }), 35, 'a typed one still uses the bands');
});

test('heart rate zones and the check-in average leave out awake readings of the other kind', () => {
  const log = [{ date: '2026-12-27', hours: 7, rhr: 50 }, { date: '2026-12-28', hours: 7, rhr: 80, rhrAuto: 80 }];
  const zone = (l) => load(['getLatestRHR', 'rhrKind'], { prelude: `var S = { sleepData: ${JSON.stringify(l[l.length - 1])} };
    var localStorage = { getItem: function(){ return ${JSON.stringify(JSON.stringify(l))}; } };` }).getLatestRHR();
  assert.strictEqual(zone(log), 50);
  assert.strictEqual(zone(log.slice(1)), 60, 'the default, as before there was an automatic value');

  const { computeDailyCheckin } = load(['computeDailyCheckin', 'localDateStr', 'rhrKind'], { consts: ['CHECKIN_WINDOW_DAYS', 'CHECKIN_MIN_NIGHTS'] });
  const nights = (last) => Array.from({ length: 12 }, (_, i) => ({ date: `2026-12-${17 + i}`, hours: 7, rhr: 50 })).concat({ date: '2026-12-29', hours: 7, ...last });
  const rhr = (last) => computeDailyCheckin(nights(last), '2026-12-29', () => null).metrics.find((m) => m.key === 'rhr');
  assert.strictEqual(rhr({ rhr: 53 }).diff, 3);
  assert.deepStrictEqual([rhr({ rhr: 80, rhrAuto: 80 }).value, rhr({ rhr: 80, rhrAuto: 80 }).diff], [80, null]);
});

// ── Dashboard: what is missing today, and consistency ─────────────────────────
test('the macro gap shows for missing protein, and for calories only in the evening', () => {
  const ctx = load(['macroGap', 'macroGapText'], { prelude: 'var MACRO_GAP_PROTEIN_G = 20, MACRO_GAP_KCAL = 200, MACRO_GAP_EVENING_HOUR = 17;' });
  const goal = { cal: 1800, pro: 150 };
  const text = (n, cal, pro, hour) => { const g = ctx.macroGap(n, { cal, pro }, goal, hour); return g && ctx.macroGapText(g); };
  assert.strictEqual(text(0, 0, 0, 12), null, 'nothing logged');
  assert.strictEqual(text(1, 620, 42, 9), 'ขาดโปรตีน 108g · เหลือ 1180 kcal');
  assert.strictEqual(text(2, 1300, 130, 19), 'ขาดโปรตีน 20g · เหลือ 500 kcal');
  assert.strictEqual(text(2, 1300, 131, 12), null, 'protein is close and the day is long');
  assert.strictEqual(text(2, 1300, 131, 25), 'เหลือ 500 kcal', '01:00 is still the evening of the same day');
  assert.strictEqual(text(3, 1601, 140, 20), null, 'close enough on both');
  assert.strictEqual(text(3, 1900, 100, 20), 'ขาดโปรตีน 50g · เกินเป้า 100 kcal');
});

test('a day scores 0–3: calories near goal, protein reached, slept or trained', () => {
  const ctx = load(['consistencyScore'], { prelude: 'var CONSISTENCY_CAL_TOL = 0.10, CONSISTENCY_PRO_MIN = 0.90;' });
  const s = (d) => ctx.consistencyScore(Object.assign({ meals: 3, cal: 0, pro: 0 }, d), { cal: 1800, pro: 150 });
  assert.strictEqual(s({ cal: 1980, pro: 135, slept: true, trained: true }), 3);
  assert.strictEqual(s({ cal: 1981, pro: 134 }), 0);
  assert.strictEqual(s({ cal: 1620, pro: 134 }), 1);
  assert.strictEqual(s({ meals: 0, trained: true }), 1);
});

// ── Nutrition label and before/after photos ───────────────────────────────────
test('a label becomes a meal by the amount eaten, and never with a value guessed', () => {
  const { mealFromLabel, labelNum, reconcileMealMacros } = load(['mealFromLabel', 'labelNum', 'reconcileMealMacros']);
  const per = { name: 'ถั่วอบ', calories: 160, protein: 6, carbs: 12, fat: 10, fiber: 2 };
  const serving = { basis: 'serving', unit: 'g', servingAmount: 30, sodium: 95 };

  const m = mealFromLabel(serving, per, 2.5);
  assert.deepStrictEqual([m.calories, m.protein, m.carbs, m.fat, m.fiber], [400, 15, 30, 25, 5]);
  assert.match(m.description, /2\.5 หน่วยบริโภค \(75 g\).*โซเดียม 238 mg/);
  assert.strictEqual(m.sodiumFlag, 'medium');
  assert.strictEqual(reconcileMealMacros(m)._calAdjustedFrom, undefined, '405 from the macros is close enough to 400');

  const by100 = mealFromLabel({ basis: '100', unit: 'ml', servingAmount: 200, sodium: null }, per, 250);
  assert.deepStrictEqual([by100.calories, by100.protein], [400, 15], 'per 100 ml, 250 ml drunk');
  assert.match(by100.description, /^250 ml/);

  assert.strictEqual(mealFromLabel(serving, per, null), null, 'the amount is asked for');
  assert.strictEqual(mealFromLabel(serving, per, 0), null);
  assert.strictEqual(mealFromLabel(serving, { ...per, protein: null }, 1), null, 'a front label has no protein: fat alone would replace the calories');
  assert.strictEqual(mealFromLabel(serving, { ...per, fat: 0 }, 1).fat, 0, 'a printed 0 is a value');
  assert.strictEqual(reconcileMealMacros(mealFromLabel(serving, { ...per, calories: null }, 1)).calories, 162);
  assert.deepStrictEqual(['', null, '0', '1,200', 'ไม่มี', -1].map(labelNum), [null, null, 0, 1200, null, null]);
});

test('before/after takes the reading of the day or the nearest within a week, professional body fat first', () => {
  const { comparablePhotos, photoDayStats } = load(['comparablePhotos', 'photoDayStats', 'nearestReading'], { consts: ['PHOTO_ANGLES'] });
  const photo = (id, date, angle) => ({ id, date, angle, imageUrl: 'x' });
  const sets = comparablePhotos([photo(3, '2026-03-01', 'front'), photo(1, '2026-01-01', 'front'), photo(2, '2026-01-01', 'side'), { id: 4, date: '2026-03-01', angle: 'side' }]);
  assert.strictEqual(JSON.stringify(sets.map((s) => [s.angle, s.photos.map((p) => p.id)])), '[["front",[1,3]]]', 'oldest first; a side photo without its image does not count');

  const weights = [{ date: '2026-01-01', weight: 80, waist: null }, { date: '2026-01-04', weight: 79, waist: 90 }, { date: '2026-01-20', weight: 77 }];
  const comps = [{ date: '2026-01-01', source: 'eufy', bf: 20 }, { date: '2026-01-05', source: 'inbody', bf: 24 }];
  const st = photoDayStats('2026-01-01', weights, comps);
  assert.deepStrictEqual([st.weight.value, st.weight.date], [80, '2026-01-01']);
  assert.deepStrictEqual([st.waist.value, st.waist.date], [90, '2026-01-04']);
  assert.deepStrictEqual([st.bf.value, st.bf.source], [24, 'inbody']);
  assert.strictEqual(photoDayStats('2026-01-13', weights, comps).weight.value, 77, 'a week later');
  assert.strictEqual(photoDayStats('2026-02-10', weights, comps).weight, null, 'nothing near is shown as nothing');
});

test('quick log puts the menus of this time of day first', () => {
  const { rankQuickLogItems } = load(['rankQuickLogItems', 'mealClockHour', 'quickLogName', 'localDateStr'], { consts: ['QUICKLOG_NEAR_H'] });
  let id = 0;
  const meal = (foodName, time, label, extra) => ({ id: ++id, date: '2026-12-20', foodName, time, label, ...extra });
  const items = ['ปลาเผา', 'โจ๊กหมู', 'นม', 'ของใหม่'].map((foodName) => ({ foodName }));
  const order = (history, hour) => rankQuickLogItems(items, history, hour).map((r) => r.item.foodName);
  const history = [
    meal('โจ๊ก หมู ', '08:10', 'มื้อเช้า'), meal('โจ๊กหมู', '07:30', 'มื้อเช้า'), meal('ปลาเผา', '08:00', 'มื้อเช้า'),
    meal('ปลาเผา', '19:00', 'มื้อเย็น'), meal('ปลาเผา', '18:30', 'มื้อเย็น'), meal('นม', '01:30', 'ไม่ระบุมื้อ'), meal('นม', '23:30', 'ไม่ระบุมื้อ'),
  ];
  assert.deepStrictEqual(order(history, 8), ['โจ๊กหมู', 'ปลาเผา', 'นม', 'ของใหม่'], 'morning');
  assert.deepStrictEqual(order(history, 19), ['ปลาเผา', 'โจ๊กหมู', 'นม', 'ของใหม่'], 'evening');
  assert.deepStrictEqual(rankQuickLogItems(items, history, 25).map((r) => r.here), [2, 0, 0, 0], '01:00 belongs with 23:30, not with breakfast');
  assert.deepStrictEqual(rankQuickLogItems(items, [meal('โจ๊กหมู', '03:30', '')], 4.5).map((r) => r.here), [0, 0, 0, 0], 'the day turns at 04:00');
  assert.deepStrictEqual(order([], 8), items.map((i) => i.foodName), 'no history: the order it had');
  assert.deepStrictEqual(json(rankQuickLogItems([], history, 8)), []);

  // As often now: the one eaten more in all, then the later one.
  assert.deepStrictEqual(order([meal('โจ๊กหมู', '08:00', ''), meal('นม', '08:00', ''), meal('นม', '15:30', '')], 8).slice(0, 2), ['นม', 'โจ๊กหมู']);
  assert.deepStrictEqual(order([meal('โจ๊กหมู', '08:00', ''), meal('นม', '08:00', '')], 8).slice(0, 2), ['นม', 'โจ๊กหมู']);

  // Yesterday's dinner typed in this morning says nothing about mornings.
  const late = meal('ปลาเผา', '08:00', 'มื้อเย็น', { id: +new Date('2026-12-21T08:00:00') });
  assert.strictEqual(rankQuickLogItems(items, [late], 8)[0].here, 0);
  assert.strictEqual(rankQuickLogItems(items, [late], 19)[0].here, 1);
});

const VITALS = { consts: ['VITALS_KEEP_DAYS', 'SPO2_LOW', 'SKIN_HIGH'] };
test('SpO2, VO2 max and skin temperature: impossible values are dropped, 0 is kept', () => {
  const { cleanVitals } = load(['cleanVitals'], VITALS);
  assert.deepStrictEqual(json(cleanVitals(require('./fixtures/watch/health.json'))),
    { spo2: { avg: 95.4, min: 91, asleep: true }, vo2: 44.2, skin: 0.3 });
  assert.strictEqual(cleanVitals({ spo2: { avg: 0, min: 0 }, vo2Max: { value: 0 }, skinTemp: {} }), null);
  assert.strictEqual(cleanVitals({ date: '2026-12-27', weight: {} }), null);
  assert.deepStrictEqual(json(cleanVitals({ skinTemp: { delta: 0 } })), { skin: 0 });
  assert.strictEqual(cleanVitals({ spo2: { avg: 69 }, vo2Max: { value: 96 }, skinTemp: { delta: 33 } }), null);
});

test('vitals trends compare like with like, and signals need more than the watch\'s error', () => {
  const { vitalsTrend, vitalsSignals, vo2Change } = load(['vitalsTrend', 'vitalsSignals', 'vo2Change', 'localDateStr'], VITALS);
  const d = (n) => '2026-12-' + String(n).padStart(2, '0'), o2 = (avg, asleep = true) => ({ spo2: { avg, min: avg - 2, asleep } });
  const all = { [d(1)]: o2(80), [d(19)]: o2(99, false) };
  for (let n = 14; n < 19; n++) all[d(n)] = o2(96);
  const day = (x) => ({ ...all, [d(20)]: x }), none = () => null, up = () => 6;
  const t = vitalsTrend(day(o2(95)), d(20));
  assert.deepStrictEqual([t.spo2.value, t.spo2.min, t.spo2.avg, t.spo2.n, t.vo2, t.skin], [95, 93, 96, 5, null, null], 'awake and older days are left out');
  assert.strictEqual(vitalsTrend({}, d(20)).spo2, null);

  const signal = (x, rhr, today = d(20)) => { const s = vitalsSignals(day(x), today, rhr); return s && [s.found.length, s.strong]; };
  assert.strictEqual(signal(o2(94), none), null, 'two points are within the error');
  assert.deepStrictEqual(signal(o2(93), none), [1, false]);
  assert.deepStrictEqual(signal(o2(93), up), [2, true]);
  assert.strictEqual(signal(o2(96), up), null, 'a raised RHR alone has its own card');
  assert.strictEqual(signal({ skin: 0.7 }, none), null);
  assert.deepStrictEqual(signal({ skin: 0.7 }, up), [2, true]);
  assert.deepStrictEqual(signal({ skin: 1 }, none), [1, false]);
  assert.deepStrictEqual(signal({ ...o2(89), skin: 1.2 }, none), [2, true]);
  assert.deepStrictEqual(signal(o2(93), none, d(21)), [1, false], 'yesterday still counts: its RHR arrives today');
  assert.strictEqual(signal(o2(93), none, d(22)), null, 'too old');
  assert.deepStrictEqual(json(vitalsSignals({ [d(20)]: o2(89) }, d(20), none).found), ['SpO2 เฉลี่ย 89% ต่ำกว่า 90%'], 'no history needed');

  const vo2 = (a, b, from) => vo2Change(vitalsTrend({ [d(from)]: { vo2: a }, [d(20)]: { vo2: b } }, d(20)).vo2);
  assert.deepStrictEqual(json(vo2(42, 43.2, 1)), { diff: 1.2, days: 19, word: 'ดีขึ้น' });
  assert.strictEqual(vo2(43, 42.5, 1).word, 'ทรงตัว');
  assert.strictEqual(vo2(42, 45, 10), null, 'ten days say little');
});
