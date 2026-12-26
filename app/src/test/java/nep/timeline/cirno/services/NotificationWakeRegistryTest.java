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

    @Test
    public void frozenWakeSurvivesLaterNonFrozenRecord() {
        // v1 真机场景: 19:20:11 网络包唤醒冻结中的微信, 6 秒后 ContentProvider
        // 查询解冻 (已非冻结) 覆盖登记, 19:20:29 通知日志丢了网络唤醒来源.
        long networkWakeMs = 1_000_000L;
        NotificationWakeRegistry.record("com.tencent.mm", 0,
                "内核网络(IPv4, 0B) 来源可能推送", 15_000L, true, networkWakeMs);
        NotificationWakeRegistry.record("com.tencent.mm", 0,
                "查询_ContentProvider_com.tencent.mm.AppForegroundDelegate.Provider",
                15_000L, false, networkWakeMs + 6_000L);

        long notifyMs = networkWakeMs + 18_000L;
        // last 是最近一次解冻请求 (provider 查询).
        NotificationWakeRegistry.WakeInfo last =
                NotificationWakeRegistry.recent("com.tencent.mm", 0, notifyMs);
        assertNotNull(last);
        assertFalse(last.wasFrozen);
        // frozen 仍是网络包唤醒, 年龄 18 秒 (已超 15 秒窗口).
        NotificationWakeRegistry.WakeInfo frozen =
                NotificationWakeRegistry.recentFrozen("com.tencent.mm", 0, notifyMs);
        assertNotNull(frozen);
        assertTrue(frozen.wasFrozen);
        assertEquals(networkWakeMs, frozen.atMs);
        assertEquals("内核网络(IPv4, 0B) 来源可能推送", frozen.reason);
        assertEquals(15_000L, frozen.windowMs);
    }

    @Test
    public void newerFrozenWakeReplacesFrozen() {
        NotificationWakeRegistry.record("com.example.app", 0, "Binder",
                3_000L, true, 1000L);
        NotificationWakeRegistry.record("com.example.app", 0, "MESSAGE PUSH",
                15_000L, true, 5000L);
        NotificationWakeRegistry.WakeInfo frozen =
                NotificationWakeRegistry.recentFrozen("com.example.app", 0, 6000L);
        assertNotNull(frozen);
        assertEquals("MESSAGE PUSH", frozen.reason);
        assertEquals(5000L, frozen.atMs);
    }

    @Test
    public void frozenExpiresIndependentlyOfLast() {
        NotificationWakeRegistry.record("com.example.app", 0, "Binder",
                3_000L, true, 0L);
        NotificationWakeRegistry.record("com.example.app", 0, "Intent",
                15_000L, false, NotificationWakeRegistry.RETENTION_MS);
        long now = NotificationWakeRegistry.RETENTION_MS + 1L;
        assertNull(NotificationWakeRegistry.recentFrozen("com.example.app", 0, now));
        assertNotNull(NotificationWakeRegistry.recent("com.example.app", 0, now));
    }
}
