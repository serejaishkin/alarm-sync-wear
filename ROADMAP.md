# WakeSync Roadmap

Actionable work only. Historical and completed roadmap material is archived in CHANGELOG.md; blocked work is kept in Roadmap_Blocked.md.

## Actionable Items

### Recently completed (Wear OS reliability)

| # | Item | Source | Effort | Status |
|---|------|--------|--------|--------|
| L-W1 | Wear OS: remove useless full-screen permission banner/button on Galaxy Watch R850 | Commit `6698131` | S | Done |
| L-W2 | Wear OS: replace direct `startActivity()` from services with `setFullScreenIntent` notification (Background Activity Launch-safe alarm UI) | Commit `797437e` | S | Done |
| L-W3 | Wear OS: reschedule repeating alarms after snooze so they fire again on next day | Commit `797437e` | S | Done |
| L-W4 | Wear OS: handle `ACTION_TIMEZONE_CHANGED` by re-scheduling all enabled alarms | Commit `797437e` | S | Done |
| L-W5 | Wear OS: log `sendRawMessage` failures (no connected nodes, per-node send errors) | Commit `797437e` | S | Done |

---


| # | Item | Source | Effort |
|---|------|--------|--------|

| # | Item | Source | Effort |
|---|------|--------|--------|

| # | Item | Source | Effort |
|---|------|--------|--------|
| L-A3 | Voice-memo ringtone (in-app 30 s recorder). | iOS-native pattern | S |
| L-A10 | Pre-alarm low-volume gentle wake — separate alarm 30 min before main alarm, designed to lift you out of deep sleep. **NEW.** | [yuriykulikov/AlarmClock](https://github.com/yuriykulikov/AlarmClock) signature feature | M |

| # | Item | Source | Effort |
|---|------|--------|--------|
| L-D4 | Birthday auto-alarm from Contacts. | Android Contacts provider | S |
| L-D7 | Calendar OOO-aware "skip tomorrow?" suggestion. **NEW.** | inferred from existing CalendarRepository + holiday skip patterns | S |

| # | Item | Source | Effort |
|---|------|--------|--------|
| L-P7 | Charging-only alarm variant. | — | S |

| # | Item | Source | Effort |
|---|------|--------|--------|

| # | Item | Source | Effort |
|---|------|--------|--------|

| # | Item | Source | Effort |
|---|------|--------|--------|
| L-U8 | Roman-numeral / additional analog Night Clock face styles. **NEW.** | [BlackyHawky Clock 2.29](https://github.com/BlackyHawky/Clock/releases) | S |

| # | Item | Source | Effort |
|---|------|--------|--------|
| L-X4 | Pure-black / mono-color WCAG AAA high-contrast theme. | [WCAG 2.2 / 2.1 AAA](https://www.w3.org/WAI/WCAG22/quickref/) | S |

---

| # | Item | Source | Effort |
|---|------|--------|--------|
| L-W6 | Wear OS: consolidate `WearAlarmDataListenerService` + `WakeSyncMessageService` into a single `WearableListenerService` — both listen on `/wakesync/alarm/state/` and risk duplicate mutation processing | Code analysis | M |
| L-W7 | Wear OS: persist `activeSyncId` in `SharedPreferences` instead of `@Volatile` static field so it survives process death while alarm is firing | Code analysis | S |
| L-W8 | Wear OS: add per-alarm vibration pattern and ringtone selection in the watch alarm editor | Code analysis | M |
