# Watch ↔ Kindee data contract

The Wear OS app (`android/`) reads and writes Firestore directly under `users/{uid}/`, with
the same Google account. The current `firestore.rules` already allow this. The web side is the
`WATCH` section of `index.html`. `test/fixtures/watch/*.json` are samples that both sides' tests
check, so a change of shape has to be made in both.

"Day" always means the app's day, which starts at **04:00 local**, not midnight.

## Watch reads: `settings/watchPlan`

`{ v: "<JSON string>" }`, like every other settings doc. Parsed:

```json
{ "v": 1, "waterGoalMl": 2700,
  "days": [{ "dow": 0, "theme": "Push", "exercises": [
    { "exerciseId": "bench-press", "name": "Bench Press", "sets": 3, "reps": 8,
      "restSec": 120, "lastWeight": 60, "lastReps": 8 }] }],
  "library": [{ "exerciseId": "bench-press", "name": "Bench Press", "group": "push", "muscle": "Chest",
    "reps": 8, "restSec": 120, "lastWeight": 60, "lastReps": 8 }] }
```

- `dow` 0 = Sunday. An empty `exercises` is a rest or cardio-only day. `days` is empty with no plan.
- `exerciseId`, `lastWeight` (kg) and `lastReps` are null when unknown. `lastWeight` 0 = bodyweight.
- `library` is every exercise the app's picker shows, for swapping or adding one mid-workout.
  `group` is push, pull, legs, core or custom. The watch cannot create exercises. It may be
  missing in a plan published before it existed.
- Re-uploaded when the plan, a last weight, the exercise list or the water goal changes.

## Both write: `waterEvents/{id}`

One doc per drink. Never store a daily total: two devices would overwrite each other's.

```json
{ "id": "1798521600000-a1b2c3", "date": "2026-12-29", "ml": 250, "at": 1798521600000, "src": "watch" }
```

- `src` is `watch`, `app` (the web app) or `phone` (the buttons on the phone's water reminder and its widget).
- `id` is a **string** equal to the doc id. `ml` is a number, 1–5000. `at` is epoch ms.
- Undo = delete the doc.
- Today's total = the sum of today's docs + `settings/waterLog` (`v` parsed)`[date]`, which holds
  totals from before this format.

## Watch writes: `watchSessions/{id}`

Written once, when the user finishes. The web app turns it into `strengthLog` rows and one
workout, then deletes it. The watch must not write those collections itself: exercise matching,
e1RM, PRs and burn live in the web app only.

```json
{ "id": 1798521600000, "startedAt": 1798521600000, "endedAt": 1798524600000,
  "exercises": [{ "exerciseId": "bench-press", "name": "Bench Press",
    "sets": [{ "weight": 60, "reps": 8, "rir": 2 }] }] }
```

- `id` is an **integer** (epoch ms at the start) and the doc id is the same number as text.
- Only completed sets. `weight` in kg, 0 = bodyweight. `reps` integer ≥ 1. `rir` 0–9 or null.
- Always send `name`; it is the fallback when `exerciseId` is null or unknown.
- With Polar connected the workout waits for the Polar session to supply its duration.
- A session the app cannot read stays in the collection and a message is shown.

## `healthDays/{date}` (phone app → web app)

Written by the phone app from Health Connect, one document per app day (04:00), merged, only when changed.

| field | meaning |
|---|---|
| `date` | `YYYY-MM-DD`, also the id |
| `weight` | `{ kg, at, app }`: the first weighing of the day from the one scale app chosen on the phone. `at` is epoch ms |
| `rhr` | `{ bpm, minutes }`: resting heart rate estimated from Samsung Health readings taken awake and still (`core/Health.kt`), and how many minutes it rests on. Finished days only |
| `sleep` | `{ hours, timeInBed, deepSleep, remSleep, bedtime, wakeTime }`: the night that ended that morning, from Samsung Health, in sleep-log units (hours; minutes for stages, missing when none were recorded). Naps are left out |
| `spo2` | `{ avg, min, asleep }`, %: of the night (`asleep: true`), or without one of the day until 22:00. Asleep runs lower, so the two are never compared |
| `vo2Max` | `{ value }`, ml/kg/min: the last of the day |
| `skinTemp` | `{ delta }`, °C from the watch's own baseline, averaged over the night. 0 is a real value |
| `weightNo` | written by the web app: a weight the user refused or deleted, not offered again |

Every field but `date` may be missing, and a value that was not measured is left out, never sent as 0. The web app decides what to use:
- a typed weight wins; an imported one (`src: 'hc'` in the weight log) follows the scale; an odd jump is asked about
- `rhr` fills an empty field of an existing sleep row and is marked `rhrAuto`. It is measured awake, so it is
  only compared with other automatic values, never with typed ones (`rhrKind`)
- `sleep` is used only for a night that neither Polar nor the user filled (Polar needs about 4 hours), marked
  `hcNight`. If Polar delivers the night later, it replaces all of it

- `spo2`, `vo2Max` and `skinTemp` are trends and AI context (`gd_vitals`, a local copy). They never touch the
  Sleep Score or the calorie goal

They are read from Health Connect, written by Samsung Health, each with its own optional permission. Samsung
documents oxygen and VO2 max there (VO2 max only from exercise recorded on the watch). It does not list skin
temperature, so `skinTemp` may never arrive. Only its own Data SDK has that, an `.aar` downloaded by hand which
CI could not build.

## `settings/notifyPlan` (web app → phone app)

`{ v: "<JSON string>" }`. What the phone's reminders need and only the web app computes. Sample: `notify.json`.

| field | meaning |
|---|---|
| `date` | the app day it was computed on. `cal` and `pro` are valid for that day only |
| `cal`, `pro` | today's goal from `getEffectiveGoalToday()` |
| `bedtime` | tonight's recommended bedtime as the sleep card shows it, `HH:MM`, or null |
| `meals` | `{ name, from, at }`: when each main meal is usually logged (median of 14 days), and when its slot starts |
| `stall` | weight has not moved for two weeks while the goal is to lose or gain, outside a diet break |
| `bodyCompDate` | date of the last body composition, or null |

Everything else (`meals`, `waterEvents`, `weightLog`, `sleepLog`, `strengthLog`, `watchSessions`, `healthDays`,
`watchPlan`) the phone reads itself, from the server, just before deciding. When to say what is `core/Reminders.kt`.

The home screen widget shows `cal` and `pro` only when `date` is today, and otherwise what was eaten without a goal.
It draws the last reading kept on the phone (`core/Glimpse.kt`): the reminders' own, or when that is over 10 minutes
old at the hourly sync, three settings and the day's meals and drinks (`loadEaten`). Without a widget nothing extra is read.

## Links from the phone's reminders

Tapping a reminder or the widget opens the web app at `https://nattapatkatun-cmd.github.io/Kindee/#go=<page>`. The pages are
`DEEP_LINKS` in `index.html`; which reminder opens which is `Rule.page` in `core/Reminders.kt`. Sample: `links.json`.
The web app removes the hash once read. It is not in the query, which is Polar's (`?code=…&state=polar-…`).
