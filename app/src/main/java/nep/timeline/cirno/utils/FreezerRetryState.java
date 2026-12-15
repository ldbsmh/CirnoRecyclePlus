package nep.timeline.cirno.utils;

/**
 * Bounded retry/backoff ledger for a single process identity.
 *
 * <p>The key is PID + /proc starttime, not operation sequence: every retry creates a new
 * freezer operation sequence, but retries must still share one finite budget for the same
 * process lifetime.
 */
public final class FreezerRetryState {
    public enum Decision { ALLOW, WAIT, EXHAUSTED }

    private static final long[] BACKOFF_MS = { 1_000L, 2_000L, 4_000L, 8_000L, 15_000L };
    private int pid = -1;
    private long startTime = -1L;
    private int attempts;
    private long nextAllowedAtMs;
    private boolean exhaustionLogged;

    public synchronized Decision acquire(int currentPid, long currentStartTime, long nowMs) {
        if (currentPid <= 0)
            return Decision.EXHAUSTED;
        // /proc may be temporarily unreadable during process startup/teardown. Do not burn the
        // bounded retry budget until the process identity can actually be established.
        if (currentStartTime <= 0L) {
            nextAllowedAtMs = nowMs + 1_000L;
            return Decision.WAIT;
        }

        if (pid != currentPid || startTime != currentStartTime) {
            resetLocked();
            pid = currentPid;
            startTime = currentStartTime;
        }

        if (nowMs < nextAllowedAtMs)
            return Decision.WAIT;
        if (attempts >= BACKOFF_MS.length)
            return Decision.EXHAUSTED;

        long delay = BACKOFF_MS[attempts];
        attempts++;
        nextAllowedAtMs = nowMs + delay;
        return Decision.ALLOW;
    }

    /** A kernel-confirmed THAW or process-lifecycle invalidation ends this retry episode. */
    public synchronized void reset() {
        resetLocked();
    }

    /** Prevent the 2-second reconcile loop from emitting the same exhausted warning forever. */
    public synchronized boolean claimExhaustionLog() {
        if (attempts < BACKOFF_MS.length || exhaustionLogged)
            return false;
        exhaustionLogged = true;
        return true;
    }

    private void resetLocked() {
        pid = -1;
        startTime = -1L;
        attempts = 0;
        nextAllowedAtMs = 0L;
        exhaustionLogged = false;
    }

    public synchronized int getAttempts() {
        return attempts;
    }

    public synchronized long getNextAllowedAtMs() {
        return nextAllowedAtMs;
    }
}
