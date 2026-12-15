package nep.timeline.cirno.utils;

/**
 * Per-process freezer operation ledger.
 *
 * <p>Tracks the latest requested state separately from the last kernel-confirmed state.
 * A confirmation is accepted only for the current operation sequence and matching state.
 * This class is deliberately independent of Android APIs so its transitions can be unit-tested.
 */
public final class FreezerOperationState {
    public static final int UNKNOWN = -1;
    public static final int THAWED = 0;
    public static final int FROZEN = 1;

    private long sequence;
    private int requestedState = UNKNOWN;
    private int confirmedState = UNKNOWN;
    private long confirmedSequence = -1L;
    private boolean verificationPending;
    private int coalescedRequestCount;

    /** Begin a new FREEZE (1) or THAW (0) request and invalidate older confirmations. */
    public synchronized long begin(int state) {
        if (state != FROZEN && state != THAWED)
            throw new IllegalArgumentException("state must be FROZEN or THAWED");
        sequence++;
        requestedState = state;
        verificationPending = true;
        coalescedRequestCount = 0;
        return sequence;
    }

    public synchronized boolean isCurrent(long token) {
        return token > 0L && sequence == token;
    }

    /** Accept a kernel observation only when both sequence and expected state still match. */
    public synchronized boolean confirm(long token, int observedState) {
        if (!isCurrent(token) || requestedState != observedState)
            return false;
        confirmedState = observedState;
        confirmedSequence = token;
        verificationPending = false;
        return true;
    }

    /** Mark the latest write as failed; preserve the last known kernel state for recovery logic. */
    public synchronized boolean writeFailed(long token) {
        if (!isCurrent(token))
            return false;
        // Keep the requested direction: a failed THAW still needs recovery, while a failed
        // FREEZE must not be misclassified as a THAW merely because the previous state was frozen.
        verificationPending = false;
        return true;
    }

    /** Finish the bounded verification window without claiming that the kernel changed state. */
    public synchronized boolean verificationExhausted(long token) {
        if (!isCurrent(token))
            return false;
        verificationPending = false;
        return true;
    }

    /** Invalidate all outstanding work when the ProcessRecord leaves the live process map. */
    public synchronized void invalidate() {
        sequence++;
        requestedState = UNKNOWN;
        confirmedState = UNKNOWN;
        confirmedSequence = -1L;
        verificationPending = false;
    }

    /** A THAW is still required if the latest THAW has not been kernel-confirmed. */
    public synchronized boolean needsThaw() {
        if (requestedState == FROZEN)
            return false;
        if (requestedState == THAWED)
            return confirmedSequence != sequence || confirmedState != THAWED;
        return confirmedState == FROZEN;
    }

    /**
     * Merge an identical request into the active verification window.
     *
     * @return the number of duplicate requests merged into the current operation, or 0 if
     *         this request cannot be merged.
     */
    public synchronized int coalesceSamePendingOperation(int state) {
        if (!verificationPending || requestedState != state)
            return 0;
        return ++coalescedRequestCount;
    }

    public synchronized int getCoalescedRequestCount() {
        return coalescedRequestCount;
    }

    public synchronized boolean isVerificationPending() {
        return verificationPending;
    }

    public synchronized int getRequestedState() {
        return requestedState;
    }

    public synchronized int getConfirmedState() {
        return confirmedState;
    }

    /**
     * Last kernel-confirmed state, deliberately independent of the latest requested state.
     * A pending/failed THAW must remain frozen for UID aggregation until the kernel confirms
     * THAWED; a pending FREEZE must not be reported as frozen before confirmation.
     */
    public synchronized boolean isKernelFrozenConfirmed() {
        return confirmedState == FROZEN;
    }

    public synchronized long getSequence() {
        return sequence;
    }

    public synchronized long getConfirmedSequence() {
        return confirmedSequence;
    }
}
