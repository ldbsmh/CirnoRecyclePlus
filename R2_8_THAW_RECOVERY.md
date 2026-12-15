# R2.8 THAW failure recovery

## Baseline evidence

`current.log` (2026-12-15 21:48:58–21:50:54, 499 lines / 44,641 bytes) identifies
`R2.7-20261215-E`, APK `2.6-beta`, versionCode 25. It records 92 cgroup requests,
80 kernel confirmations, 12 stale verification callbacks discarded, 2 Binder wake
dispatches, and one pending-THAW reconcile retry. Most successful transitions completed
on verification attempt 1. The log therefore validates the R2.7 sequence ledger on-device,
but does not demonstrate persistent cgroup write failures or exhausted recovery.

## R2.8 changes

- Added `FreezerRetryState`, a pure-Java bounded retry ledger keyed by PID and process
  starttime. It deliberately does not key by operation sequence because each retry creates
  a new operation sequence.
- Periodic reconcile retries a pending THAW with 1s, 2s, 4s, 8s and 15s backoff, up to
  five attempts. It then stops periodic retries and logs exhaustion once per process
  lifetime rather than retrying or repeating the same warning every two seconds.
- A kernel-confirmed THAWED resets the retry ledger. PID/starttime replacement and
  ProcessRecord invalidation also reset it.
- Explicit foreground wake/manual thaw resets the periodic budget and can make a fresh
  attempt immediately.
- Reconcile synchronizes the app-level reported frozen state after recovery attempts.
- Added JVM tests for backoff, exhaustion, process identity replacement, reset and invalid
  identity.

## Acceptance criteria for device validation

1. Install APK whose startup log includes `CIRNO_BUILD_MARKER=R2.8-20261215-F` and
   `CIRNO_R2_8_BUILD_MARKER`.
2. Normal app switching should continue to show `cgroup 内核状态已确认` for both FREEZE
   and THAW, with stale operations discarded where requests overlap.
3. If a THAW write or verification remains unsuccessful, logs should show
   `THAW 恢复退避中`, then at most five `THAW 恢复请求已提交` / `THAW 恢复写入失败`
   attempts for the same PID + starttime, followed by one `THAW 恢复重试耗尽`.
4. After an exhausted budget, explicitly foreground the app or manually thaw it. A new
   THAW request should be allowed immediately; a confirmed THAWED must clear the retry
   budget.
5. Kill/restart the process and confirm a new PID/starttime gets a fresh retry budget;
   stale callbacks from the old ProcessRecord must not affect it.
6. Verify the app UI is responsive after repeated freeze/thaw cycles; collect full
   `current.log` and, if a failure occurs, `dumpsys activity exit-info` plus kernel
   cgroup.events evidence.

## Build status

The source-level changes and pure-Java tests are added. Full Gradle/JUnit and APK builds
must be run in an Android SDK + JDK 25 environment; this execution environment previously
lacked the configured Android SDK and cached Gradle 9.3.1 distribution. No APK build is
claimed by this change.
