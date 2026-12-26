package nep.timeline.cirno.services;

import org.junit.After;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class NotificationWakeRegistryTest {

    @After
    public void tearDown() {
        NotificationWakeRegistry.resetForTests();
    }

    @Test
    public void recordAndRecent() {
        NotificationWakeRegistry.record("com.example.app", 0, "MESSAGE PUSH",
                15_000L, true, 100_000L);
        NotificationWakeRegistry.WakeInfo info =
                NotificationWakeRegistry.recent("com.example.app", 0, 160_000L);
        assertNotNull(info);
        assertEquals(100_000L, info.atMs);
        assertEquals("MESSAGE PUSH", info.reason);
        assertEquals(15_000L, info.windowMs);
        assertTrue(info.wasFrozen);
    }

    @Test
    public void recentExpiresAfterRetention() {
        NotificationWakeRegistry.record("com.example.app", 0, "Binder",
                3_000L, true, 0L);
        assertNotNull(NotificationWakeRegistry.recent("com.example.app", 0,
                NotificationWakeRegistry.RETENTION_MS));
        assertNull(NotificationWakeRegistry.recent("com.example.app", 0,
                NotificationWakeRegistry.RETENTION_MS + 1L));
    }

    @Test
    public void usersAreSeparate() {
        // 分身 / 工作资料同包名不同 userId, 唤醒记录不能串.
        NotificationWakeRegistry.record("com.example.app", 0, "MESSAGE PUSH",
                15_000L, true, 1000L);
        assertNull(NotificationWakeRegistry.recent("com.example.app", 10, 2000L));
        assertNotNull(NotificationWakeRegistry.recent("com.example.app", 0, 2000L));
    }

    @Test
    public void latestRecordWins() {
        NotificationWakeRegistry.record("com.example.app", 0, "Binder",
                3_000L, true, 1000L);
        NotificationWakeRegistry.record("com.example.app", 0, "MESSAGE PUSH",
                15_000L, false, 5000L);
        NotificationWakeRegistry.WakeInfo info =
                NotificationWakeRegistry.recent("com.example.app", 0, 6000L);
        assertNotNull(info);
        assertEquals("MESSAGE PUSH", info.reason);
        assertFalse(info.wasFrozen);
        assertEquals(1, NotificationWakeRegistry.sizeForTests());
    }

    @Test
    public void registryIsBounded() {
        for (int i = 0; i < NotificationWakeRegistry.MAX_ENTRIES + 50; i++) {
            NotificationWakeRegistry.record("com.example.app" + i, 0, "Binder",
                    3_000L, true, 1000L + i);
        }
        assertTrue(NotificationWakeRegistry.sizeForTests()
                <= NotificationWakeRegistry.MAX_ENTRIES);
    }

    @Test
    public void invalidInputIgnored() {
        NotificationWakeRegistry.record(null, 0, "Binder", 3_000L, true, 1000L);
        NotificationWakeRegistry.record("", 0, "Binder", 3_000L, true, 1000L);
        assertEquals(0, NotificationWakeRegistry.sizeForTests());
        assertNull(NotificationWakeRegistry.recent(null, 0, 1000L));
    }
}
