# R2.9 — Startup and retry hardening

## Evidence from the R2.8 device log

The supplied log reports build marker `R2.8-20261215-F`, 136 cgroup state requests,
125 kernel confirmations, 11 stale-operation drops, and 7 Binder wake dispatches.
Two periodic THAW recovery requests entered the backoff/verification path. No retry
exhaustion or cgroup write failure is present in this capture, so it does not validate
the exhausted-retry path.

The same boot capture repeatedly reports `读取当前输入法失败`, including
`Cannot access system provider: 'settings' before system providers are installed!`.
This is consistent with the existing bounded startup retry running before Settings
provider initialization, not proof of a freezer failure.

## Changes

1. `FreezerRetryState.acquire()` no longer treats a temporarily unreadable
   `/proc/<pid>/stat` starttime as an exhausted retry budget. It returns `WAIT`,
   schedules the next eligibility one second later, and does not consume attempts.
   A valid PID with a readable starttime can then begin its bounded retry episode.
2. Input method boot recovery calls a quiet refresh overload. Expected Settings-provider
   initialization races no longer emit a stack trace every second. If all 60 attempts
   fail, one actionable warning is emitted. Explicit refresh calls keep their existing
   warning behavior.
3. UID-wide frozen aggregation now uses the last kernel-confirmed state, not merely an
   accepted Java-side intent. A pending THAW remains frozen for system reporting until
   `cgroup.events` confirms THAWED; a pending FREEZE is not reported as frozen early.
   Kernel confirmation triggers asynchronous UID-state reconciliation on FreezerHandler.
4. Added regression coverage for the pending THAW / pending FREEZE aggregation semantics,
   plus identity-unavailable waiting.

## Acceptance still required on device

- Capture a boot where Settings provider is delayed and verify there is no per-second
  warning storm; at most one terminal warning after the configured retry limit.
- Exercise a transient `/proc/<pid>/stat` read failure and verify the retry budget remains
  at zero until PID + starttime are available.
- Force a genuine cgroup write failure to validate bounded attempts and explicit wake
  bypass. The current log does not contain such a failure.
- Verify a real foreground thaw completes and the application becomes responsive.
