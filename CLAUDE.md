# Working on Kindee

Context for anyone — human or agent — changing this codebase. The rules below are not
style preferences; each one is here because ignoring it has already shipped a bug.

## What this is

`index.html` is the entire app: ~12,000 lines, one file, no build step, no modules, no
framework. Everything shares one global scope at runtime across a few `<script>` blocks.
`worker/worker.js` is a Cloudflare Worker that proxies Gemini and holds the API keys.
`android/` is the Wear OS app and a small phone app for Health Connect (Kotlin), built separately; `android/README.md` has the setup.

State lives in `localStorage` under `gd_*` keys, mirrored to Firebase when signed in.

## Before you push

```bash
npm test        # lint + the unit and browser suites (~100 tests), ~3 min
npm run lint    # ~1 s — run this constantly while editing
```

Do not push without a green run. Both production bugs listed below would have been caught
by these, and both were instead found by the user in the running app.

## The failure modes that have actually happened

**1. Changing a class of thing and only fixing what was on screen.**

This caused both production bugs.

- `todayD` was deleted while refactoring date handling. A reference ~130 lines below
  survived, `renderTargetDashboard` threw before painting, and the Fitness Target tab fell
  back to its empty state — it looked like the app had lost the user's data.
- Cache invalidation was added to `saveGoals` and `handleSaveWeight` but not to
  `saveFitnessTarget` or `resetTargetStartDate`, so editing the target and refreshing kept
  showing the old analysis.

**Rule: when a change is of the form "everywhere that does X", enumerate every site with
grep first, list them, then fix the list.** Do not work outward from the code you happen to
have open. `npm run lint` now catches the deleted-variable half of this in a second; the
enumeration habit is what catches the rest.

**2. Asserting state instead of checking it.**

Claimed twice that a PR still contained unpushed work when it had already been merged.
Checking costs one API call. Check.

**3. Shipping configuration that was never executed.**

The first CI config set `cache: npm` while `.gitignore` excluded `package-lock.json`. It
failed in six seconds. Run it before committing it.

## Invariants worth knowing

**Dates.** `localDateStr()` uses an **04:00 local** day boundary, not midnight. Anything
comparing dates must go through it. `new Date('YYYY-MM-DD')` parses as **UTC midnight**
while `new Date()` is local — mixing them made the program week roll over at 07:00 in
Bangkok. Anchor at local noon (`new Date(str + 'T12:00:00')`) or use `elapsedDaysSince()`.

**One goal, many readers.** `getEffectiveGoalToday()` is the single source of truth for
*today's* target (recovery adjustment > rest-day carb cut > saved goal). The dashboard
ring, the over-goal alert, the AI daily coach and the chat context must all read it.
`getOfficialCalorieContext()` is the engine's view, for Settings and AI prompts.

**Wake time is a constraint, not an outcome.** The target bedtime is solved as
`habitual wake − need − debt repayment`. The anchor is `computeTypicalWakeAnchor()` — a
median bucketed weekday vs weekend — *never* last night's raw reading, which ratchets the
schedule later every time the user sleeps in. Two bucket rules that are easy to invert: a
sleep record dated D holds the night that **ended** on the morning of D, so the record's
own date is the wake morning; and tonight's sleep ends **tomorrow**, so tonight's anchor
comes from `forDate + 1`'s bucket — a Sunday night is a weekday night. The weekend anchor
is clamped to `WEEKEND_WAKE_MAX_LAG_MIN` past the weekday one, or the app prescribes the
social jetlag it warns about two rows below.

**The 20-minute cap moves a phase; it does not move you back onto one you already have.**
`BEDTIME_SHIFT_CAP_MIN` steps away from the *anchor*, and on the two bucket-crossing
nights a week (Friday and Sunday) last night's bedtime is not that anchor — the habitual
bedtime for **tonight's** bucket is. Crawling from a 02:00 Saturday prescribes 01:40
before a 07:00 Monday and needs eight nights to arrive, so it never converges before the
next weekend. Same reasoning as the outlier rule; they share a branch. With 6 h of sleep debt or
more the step is `BEDTIME_SHIFT_CAP_DEBT_MIN` (60), earlier only. Bedtimes already moved toward the goal are
progress, never outliers: the 28-day median lags, and returning to it would undo them.

**Gross vs net calories.** The calorie goal is `TDEE − deficit` where TDEE already contains
workouts and NEAT. **Never compare `netCal` (intake − burn − NEAT) against the goal** —
that double-counts activity and invents a deficit. Compare gross intake against the goal;
Net Cal is informational only.

**Macros must reconcile.** Every stored meal satisfies `P×4 + C×4 + F×9 ≈ kcal` within 10%,
enforced by `reconcileMealMacros()`. Any new logging path must call it.

**Cached analysis.** `gd_wt_analysis`, `gd_wt_analysis_data`, `gd_daily_summary`,
`gd_weekly_summary` and `gd_wt_ai_result` are keyed by date and must be cleared whenever the
goal, the weight log, the workout plan or the Fitness Target changes. Call
`clearGoalDependentCaches()` — never hand-roll a `removeItem` list (several drifted out of
step and left the AI Deep-Dive quoting old data). Only two places clear a subset on purpose:
the `APP_LOGIC_VERSION` bump and `saveAnalyzerCalorieContext` (called *by* the weight analyzer,
so it must not delete the analysis it just drew). A test pins the single `gd_wt_analysis` clear.

**Firestore writes go through `fbWrite()`.** `FB_OK` is `true` on an *offline* launch (that is
deliberate — see `checkUserAllowed`), and with no persistence an offline `set()` neither
resolves nor rejects and does not survive a reload. So never write
`if (FB_OK) FB.saveX(...) else queueFBWrite(...)`: use `fbWrite(type, op, data)` (queue first,
drop the entry only when Firestore confirms) or `fbSaveSettingOrQueue(key, value)` for settings.
A test fails if a direct `window.FB.save…/del…` call reappears outside the queue plumbing. A
setting that `loadRemoteData()` loads remote-wins must also be guarded with
`hasPendingFBSetting(key)` so a queued local edit isn't overwritten by the older cloud copy.
`loadSetting('goals')` has no `.catch` on purpose: offline it rejects, which aborts the whole
load and leaves `gd_meals` alone — `collection.get()` offline instead resolves *empty*, so
catching that rejection would let an empty remote overwrite local meals.

**Firestore reads are limited to 50,000 a day, and running out takes sync and the AI down.** Meals, workouts,
weights, sets and nights are read through `withReadCheck()`: again only when another device wrote to them
(`settings/revs`) or on the first load of the app day. A new writer of these collections must go through
`buildFB()`'s save/del functions, and code that merges such a load must call `FB.markMerged()` after storing it.
Anything that polls must ask for a few days (`syncWindow()`), never a whole collection.

**Per-date synced collections (steps, sleep log, goal history).** Remote wins unless this
device edited the date since its last upload. Anything that changes such a collection locally —
including a recomputation like `rescoreSleepLog()` — must `markSyncDirty(kind, date)`, or the
next load silently reverts it.

**Water is one record per drink, not a daily total.** The watch and the phone both log it, and a
total makes each overwrite the other. Read it with `getWaterForDate()`; `gd_water_log` holds only
the totals from before and must not be written. Any local change must bump `_waterRev`.

**An automatic RHR is only compared with automatic ones.** The phone app estimates it awake; typed values
come from a wearable's night. They differ by several bpm, so baselines and trends must filter by
`rhrKind()`, or switching source reads as a fever.

**SpO2, VO2 max and skin temperature are context, never a score.** They may not enter the Sleep Score, the calorie goal or a
bedtime. SpO2 asleep and awake are never averaged together, and a missing value stays missing: a skin temperature of 0 is real.

**The phone's reminders decide on the phone, from numbers the web app published.** `buildNotifyPlan()` must call
the same functions as the screen (goal, bedtime), never a second formula. After changing the phone app, raise
`versionCode` and `versionName` in `android/phone/build.gradle.kts`, or `release.yml` publishes no update.

**The phone's widget never guesses a goal.** It shows one only when `notifyPlan.date` is today, and reads Firestore only
through `PhoneApp.readToday()`, which does nothing when the reminders have just read the same.

**A nutrition label is copied by the AI and multiplied here.** `scanLabel()` asks only for what is printed; the servings
eaten are asked of the user, and a missing protein, carb or fat stays empty (never 0), or `reconcileMealMacros()` would
replace correct calories.

**The watch sends raw sets; this app does the maths.** Sessions arrive in `watchSessions` and are
imported by `applyWatchSession()` with ids derived from the session id, so importing twice is
harmless. Call `publishWatchPlan()` after anything that changes the plan or the strength log.
Document shapes are in `WATCH.md`; change it together with the code
and `test/fixtures/watch/`, which both sides' tests read. The watch app is tested with
`cd android && ./gradlew :core:test :wear:testDebugUnitTest :phone:testDebugUnitTest`.

**An edited Polar session keeps its `id` and `polar_id`.** They are what stops the next sync from adding it again. Polar's own
calories stay in `polar_kcal`. Edits go to the Google Sheet as `updateWorkout`, never as a second `addWorkout`, which adds a row in older scripts.

**AI output is never trusted for numbers the app can compute.** The sleep score is
recomputed and overwrites whatever the model returned. Prompts must not ask the model to
re-derive a figure the app already produces deterministically, or two contradicting numbers
end up on one screen.

**Physiology has references, not vibes.** Protein scales with lean mass (2.3–3.1 g/kg FFM
in a deficit), MET burn is `MET × 3.5 × kg / 200 × min`, step NEAT is net of the resting
1 MET. If you change one of these, change the test that cites the formula too.

## Testing

See `test/README.md`. Two things to preserve:

- Unit tests extract the real function bodies out of `index.html` rather than copying
  formulas, so they cannot drift from the implementation.
- A regression test must be shown to **fail** against the broken code before it counts.

## Docs

`AUDIT-2026-07-25.md` is a full calculation-consistency audit of the app — every finding
traced to source with a worked numeric example, plus what was checked and found correct.
Read the relevant section before changing a calculation engine.
