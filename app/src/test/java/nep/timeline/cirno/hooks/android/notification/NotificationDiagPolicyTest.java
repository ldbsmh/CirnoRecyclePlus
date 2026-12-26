package nep.timeline.cirno.hooks.android.notification;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class NotificationDiagPolicyTest {

    // ------------------------------------------------------------ 参数形状

    @Test
    public void parseBinderServiceShape() {
        NotificationDiagPolicy.ArgShape shape = NotificationDiagPolicy.parseArgShape(new String[]{
                "java.lang.String", "java.lang.String", "java.lang.String", "int",
                "android.app.Notification", "int"});
        assertNotNull(shape);
        assertEquals(0, shape.pkgIdx);
        assertEquals(1, shape.opPkgIdx);
        assertEquals(2, shape.tagIdx);
        assertEquals(3, shape.idIdx);
        assertEquals(4, shape.notificationIdx);
        assertEquals(5, shape.userIdx);
        assertEquals(-1, shape.callingUidIdx);
        assertEquals(-1, shape.callingPidIdx);
    }

    @Test
    public void parseLegacyShapeWithoutOpPkg() {
        NotificationDiagPolicy.ArgShape shape = NotificationDiagPolicy.parseArgShape(new String[]{
                "java.lang.String", "java.lang.String", "int",
                "android.app.Notification", "int"});
        assertNotNull(shape);
        assertEquals(0, shape.pkgIdx);
        assertEquals(-1, shape.opPkgIdx);
        assertEquals(1, shape.tagIdx);
        assertEquals(2, shape.idIdx);
        assertEquals(4, shape.userIdx);
    }

    @Test
    public void parseEnqueueInternalShape() {
        NotificationDiagPolicy.ArgShape shape = NotificationDiagPolicy.parseArgShape(new String[]{
                "java.lang.String", "java.lang.String", "int", "int", "java.lang.String",
                "int", "android.app.Notification", "int", "boolean", "boolean"});
        assertNotNull(shape);
        assertEquals(0, shape.pkgIdx);
        assertEquals(1, shape.opPkgIdx);
        assertEquals(2, shape.callingUidIdx);
        assertEquals(3, shape.callingPidIdx);
        assertEquals(4, shape.tagIdx);
        assertEquals(5, shape.idIdx);
        assertEquals(6, shape.notificationIdx);
        assertEquals(7, shape.userIdx);
    }

    @Test
    public void parseShapeWithoutNotificationReturnsNull() {
        assertNull(NotificationDiagPolicy.parseArgShape(new String[]{
                "java.lang.String", "int"}));
        assertNull(NotificationDiagPolicy.parseArgShape(null));
    }

    // ------------------------------------------------------------ 相关性

    @Test
    public void relevanceRequiresFreezeEnabledAndWakeOrFrozen() {
        assertTrue(NotificationDiagPolicy.isRelevant(true, true, false));
        assertTrue(NotificationDiagPolicy.isRelevant(true, false, true));
        assertFalse(NotificationDiagPolicy.isRelevant(true, false, false));
        assertFalse(NotificationDiagPolicy.isRelevant(false, true, true));
    }

    // ------------------------------------------------------------ 横幅门推测

    private String guess(boolean silentKnown, boolean silent, boolean onlyAlertOnce,
                         boolean seenBefore, boolean groupSummary, boolean suppressGrouping,
                         boolean foregroundService, int channelImportance,
                         long whenAgeSec, int prior60s) {
        return NotificationDiagPolicy.guessGates(silentKnown, silent, onlyAlertOnce, seenBefore,
                groupSummary, suppressGrouping, foregroundService, channelImportance,
                whenAgeSec, prior60s);
    }

    @Test
    public void cleanNotificationHasNoObviousGate() {
        assertEquals("none-obvious",
                guess(true, false, false, false, false, false, false, 4, 3, 0));
    }

    @Test
    public void silentFlagIsGate() {
        assertEquals("silent-flag",
                guess(true, true, false, false, false, false, false, 4, 3, 0));
        // silent 读不到时不能瞎猜.
        assertEquals("none-obvious",
                guess(false, true, false, false, false, false, false, 4, 3, 0));
    }

    @Test
    public void onlyAlertOnceNeedsSeenBefore() {
        assertEquals("only-alert-once-update",
                guess(true, false, true, true, false, false, false, 4, 3, 0));
        // 首次发布带 onlyAlertOnce 不静默 (系统只对更新生效).
        assertEquals("none-obvious",
                guess(true, false, true, false, false, false, false, 4, 3, 0));
    }

    @Test
    public void groupGates() {
        assertEquals("group-summary",
                guess(true, false, false, false, true, false, false, 4, 3, 0));
        assertEquals("group-suppress",
                guess(true, false, false, false, false, true, false, 4, 3, 0));
    }

    @Test
    public void channelImportanceGate() {
        assertEquals("channel-importance-low",
                guess(true, false, false, false, false, false, false, 3, 3, 0));
        assertEquals("channel-importance-low",
                guess(true, false, false, false, false, false, false, 0, 3, 0));
        // 重要性未知不猜; HIGH 及以上不命中.
        assertEquals("none-obvious",
                guess(true, false, false, false, false, false, false,
                        NotificationDiagPolicy.IMPORTANCE_UNKNOWN, 3, 0));
        assertEquals("none-obvious",
                guess(true, false, false, false, false, false, false, 5, 3, 0));
    }

    @Test
    public void whenStaleAndBurstGates() {
        assertEquals("when-stale",
                guess(true, false, false, false, false, false, false, 4, 180, 0));
        assertEquals("none-obvious",
                guess(true, false, false, false, false, false, false, 4, 30, 0));
        // when 未知 (负数) 不猜.
        assertEquals("none-obvious",
                guess(true, false, false, false, false, false, false, 4, -1, 0));
        assertEquals("burst-cooldown",
                guess(true, false, false, false, false, false, false, 4, 3, 2));
        assertEquals("none-obvious",
                guess(true, false, false, false, false, false, false, 4, 3, 1));
    }

    @Test
    public void multipleGatesAreListedTogether() {
        assertEquals("silent-flag,only-alert-once-update,channel-importance-low,when-stale",
                guess(true, true, true, true, false, false, false, 2, 300, 0));
    }

    @Test
    public void foregroundServiceGate() {
        assertEquals("foreground-service",
                guess(true, false, false, false, false, false, true, 4, 3, 0));
    }

    @Test
    public void suppressGroupingEquivalent() {
        // GROUP_ALERT_SUMMARY: 子通知被静默, 摘要不被静默.
        assertTrue(NotificationDiagPolicy.suppressAlertingDueToGrouping(
                "g", NotificationDiagPolicy.GROUP_ALERT_SUMMARY, false));
        assertFalse(NotificationDiagPolicy.suppressAlertingDueToGrouping(
                "g", NotificationDiagPolicy.GROUP_ALERT_SUMMARY, true));
        // GROUP_ALERT_CHILDREN: 摘要被静默, 子通知不被静默.
        assertTrue(NotificationDiagPolicy.suppressAlertingDueToGrouping(
                "g", NotificationDiagPolicy.GROUP_ALERT_CHILDREN, true));
        assertFalse(NotificationDiagPolicy.suppressAlertingDueToGrouping(
                "g", NotificationDiagPolicy.GROUP_ALERT_CHILDREN, false));
        // 无分组 / GROUP_ALERT_ALL 不静默.
        assertFalse(NotificationDiagPolicy.suppressAlertingDueToGrouping(
                null, NotificationDiagPolicy.GROUP_ALERT_SUMMARY, false));
        assertFalse(NotificationDiagPolicy.suppressAlertingDueToGrouping(
                "g", NotificationDiagPolicy.GROUP_ALERT_ALL, false));
    }

    // ------------------------------------------------------------ 登记表

    @Test
    public void seenRegistryFirstThenAge() {
        NotificationDiagPolicy.SeenRegistry registry = new NotificationDiagPolicy.SeenRegistry();
        assertEquals(-1L, registry.markSeen("pkg#0|null|1", 10_000L));
        assertEquals(5_000L, registry.markSeen("pkg#0|null|1", 15_000L));
        // 不同 user / id 是不同通知 (分身不串).
        assertEquals(-1L, registry.markSeen("pkg#10|null|1", 15_000L));
        assertEquals(-1L, registry.markSeen("pkg#0|null|2", 15_000L));
    }

    @Test
    public void seenRegistryExpiresAfterRetention() {
        NotificationDiagPolicy.SeenRegistry registry = new NotificationDiagPolicy.SeenRegistry();
        assertEquals(-1L, registry.markSeen("pkg#0|null|1", 0L));
        long after = NotificationDiagPolicy.SeenRegistry.RETENTION_MS + 1L;
        assertEquals(-1L, registry.markSeen("pkg#0|null|1", after));
    }

    @Test
    public void seenRegistryIsBounded() {
        NotificationDiagPolicy.SeenRegistry registry = new NotificationDiagPolicy.SeenRegistry();
        for (int i = 0; i < NotificationDiagPolicy.SeenRegistry.MAX_ENTRIES + 50; i++)
            registry.markSeen("pkg#0|null|" + i, 1000L + i);
        assertTrue(registry.sizeForTests()
                <= NotificationDiagPolicy.SeenRegistry.MAX_ENTRIES);
    }

    @Test
    public void burstRegistryCountsPriorWithinWindow() {
        NotificationDiagPolicy.BurstRegistry registry = new NotificationDiagPolicy.BurstRegistry();
        assertEquals(0, registry.markAndCountPrior("pkg#0", 0L));
        assertEquals(1, registry.markAndCountPrior("pkg#0", 10_000L));
        assertEquals(2, registry.markAndCountPrior("pkg#0", 20_000L));
        // 60 秒窗口外的不算.
        assertEquals(0, registry.markAndCountPrior("pkg#0", 200_000L));
        // 不同用户分开算.
        assertEquals(0, registry.markAndCountPrior("pkg#10", 200_000L));
    }

    // ------------------------------------------------------------ 目标 uid 选择

    @Test
    public void chooseTargetUidSelfPostUsesCallingUid() {
        // 微信自发: opPkg == pkg, callingUid 即目标 uid (查渠道传这个, 不是 userId).
        assertEquals(10338, NotificationDiagPolicy.chooseTargetUid(
                "com.tencent.mm", "com.tencent.mm", 10338, 10338));
        // 旧签名无 opPkg: 同样按自发处理.
        assertEquals(10338, NotificationDiagPolicy.chooseTargetUid(
                "com.tencent.mm", null, 10338, -1));
    }

    @Test
    public void chooseTargetUidProxyPostUsesAppRecordUid() {
        // 推送代发: callingUid 是推送服务的, 必须用 AppRecord 的应用 uid.
        assertEquals(10338, NotificationDiagPolicy.chooseTargetUid(
                "com.tencent.mm", "com.xiaomi.xmsf", 10200, 10338));
    }

    @Test
    public void chooseTargetUidUnknownWhenNothingAvailable() {
        assertEquals(-1, NotificationDiagPolicy.chooseTargetUid(
                "com.tencent.mm", "com.xiaomi.xmsf", 10200, -1));
        assertEquals(-1, NotificationDiagPolicy.chooseTargetUid(
                "com.tencent.mm", "com.tencent.mm", -1, -1));
        // 自发但 callingUid 拿不到时退回 AppRecord uid.
        assertEquals(10338, NotificationDiagPolicy.chooseTargetUid(
                "com.tencent.mm", "com.tencent.mm", -1, 10338));
    }

    @Test
    public void wechatLogFieldsHitChannelImportanceGate() {
        // v1 真机微信首条: silent=false/onlyAlertOnce=false/无分组/whenAge=0/
        // prior60s=0, 唯一未知是渠道重要性; 修好后若 importance<4 应命中该门.
        assertEquals("channel-importance-low", NotificationDiagPolicy.guessGates(
                true, false, false, false, false, false, false, 3, 0L, 0));
        assertEquals("none-obvious", NotificationDiagPolicy.guessGates(
                true, false, false, false, false, false, false, 4, 0L, 0));
    }
}
