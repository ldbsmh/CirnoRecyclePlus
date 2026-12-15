package nep.timeline.cirno.utils;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class FreezerRetryStateTest {
    @Test
    public void retriesUseBoundedExponentialBackoff() {
        FreezerRetryState state = new FreezerRetryState();

        assertEquals(FreezerRetryState.Decision.ALLOW, state.acquire(1234, 98765L, 100L));
        assertEquals(FreezerRetryState.Decision.WAIT, state.acquire(1234, 98765L, 1099L));
        assertEquals(FreezerRetryState.Decision.ALLOW, state.acquire(1234, 98765L, 1100L));
        assertEquals(FreezerRetryState.Decision.WAIT, state.acquire(1234, 98765L, 3099L));
        assertEquals(FreezerRetryState.Decision.ALLOW, state.acquire(1234, 98765L, 3100L));
        assertEquals(3, state.getAttempts());
    }

    @Test
    public void retryBudgetIsBoundedAndEventuallyExhausts() {
        FreezerRetryState state = new FreezerRetryState();
        long now = 0L;
        for (int i = 0; i < 5; i++) {
            assertEquals(FreezerRetryState.Decision.ALLOW, state.acquire(42, 123L, now));
            now = state.getNextAllowedAtMs();
        }
        assertEquals(5, state.getAttempts());
        assertEquals(FreezerRetryState.Decision.EXHAUSTED, state.acquire(42, 123L, now));
    }

    @Test
    public void processIdentityChangeStartsFreshRetryBudget() {
        FreezerRetryState state = new FreezerRetryState();
        assertEquals(FreezerRetryState.Decision.ALLOW, state.acquire(42, 123L, 0L));
        // PID unchanged but starttime changed: this is a different process lifetime.
        assertEquals(FreezerRetryState.Decision.ALLOW, state.acquire(42, 456L, 1L));
        assertEquals(1, state.getAttempts());
    }

    @Test
    public void resetAllowsImmediateRetry() {
        FreezerRetryState state = new FreezerRetryState();
        assertEquals(FreezerRetryState.Decision.ALLOW, state.acquire(42, 123L, 0L));
        state.reset();
        assertEquals(FreezerRetryState.Decision.ALLOW, state.acquire(42, 123L, 1L));
        assertEquals(1, state.getAttempts());
    }

    @Test
    public void exhaustionLogCanOnlyBeClaimedOncePerRetryEpisode() {
        FreezerRetryState state = new FreezerRetryState();
        long now = 0L;
        for (int i = 0; i < 5; i++) {
            assertEquals(FreezerRetryState.Decision.ALLOW, state.acquire(77, 900L, now));
            now = state.getNextAllowedAtMs();
        }
        assertEquals(FreezerRetryState.Decision.EXHAUSTED, state.acquire(77, 900L, now));
        org.junit.Assert.assertTrue(state.claimExhaustionLog());
        org.junit.Assert.assertFalse(state.claimExhaustionLog());
        state.reset();
        org.junit.Assert.assertFalse(state.claimExhaustionLog());
    }

    @Test
    public void unavailableIdentityCannotConsumeRetryBudget() {
        FreezerRetryState state = new FreezerRetryState();
        assertEquals(FreezerRetryState.Decision.WAIT, state.acquire(42, -1L, 0L));
        assertEquals(0, state.getAttempts());
        assertEquals(1_000L, state.getNextAllowedAtMs());
        assertEquals(FreezerRetryState.Decision.ALLOW, state.acquire(42, 123L, 1_000L));
        assertEquals(1, state.getAttempts());
    }
}
