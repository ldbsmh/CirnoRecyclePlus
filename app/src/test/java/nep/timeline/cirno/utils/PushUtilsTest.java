package nep.timeline.cirno.utils;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 推送 action 识别测试 (纯字符串逻辑, 不依赖 Android 运行时).
 */
public class PushUtilsTest {
    @Test
    public void recognizesFcmActions() {
        assertTrue(PushUtils.isPushAction("com.google.android.c2dm.intent.RECEIVE"));
        assertTrue(PushUtils.isPushAction("com.example.android.c2dm.intent.RECEIVE"));
        assertTrue(PushUtils.isPushAction("com.google.android.c2dm.intent.REGISTRATION"));
    }

    @Test
    public void recognizesVendorAndUnifiedPush() {
        assertTrue(PushUtils.isPushAction("org.unifiedpush.android.connector.MESSAGE"));
        assertTrue(PushUtils.isPushAction("com.meizu.flyme.push.intent.MESSAGE"));
        assertTrue(PushUtils.isPushAction("com.huawei.android.push.intent.RECEIVE"));
        assertTrue(PushUtils.isPushAction("com.xiaomi.mipush.RECEIVE_MESSAGE"));
        assertTrue(PushUtils.isPushAction("com.vivo.pushclient.action.RECEIVE"));
        assertTrue(PushUtils.isPushAction("com.oppo.push.intent.MESSAGE"));
    }

    /** 假的 BroadcastRecord: 有 userId 字段 → 应该解析出来; 没有 → -1 (调用方按包名兜底). */
    private static final class FakeRecord {
        private final int userId;
        FakeRecord(int userId) { this.userId = userId; }
    }

    private static final class NoUserRecord {
        private final String packageName = "com.example";
    }

    private static final class FakeUserHandle {
        private final int id;
        FakeUserHandle(int id) { this.id = id; }
        public int getIdentifier() { return id; }
    }

    private static final class UserObjectRecord {
        private final FakeUserHandle user = new FakeUserHandle(11);
    }

    @Test
    public void userIdOfBroadcastRecord() {
        org.junit.Assert.assertEquals(11, PushUtils.userIdOfBroadcastRecord(new FakeRecord(11)));
        org.junit.Assert.assertEquals(0, PushUtils.userIdOfBroadcastRecord(new FakeRecord(0)));
        org.junit.Assert.assertEquals("没有 userId 字段时返回 -1", -1, PushUtils.userIdOfBroadcastRecord(new NoUserRecord()));
        org.junit.Assert.assertEquals(-1, PushUtils.userIdOfBroadcastRecord(null));
        org.junit.Assert.assertEquals("UserHandle.getIdentifier 兜底",
                11, PushUtils.userIdOfBroadcastRecord(new UserObjectRecord()));
    }

    @Test
    public void ignoresNormalBroadcasts() {
        assertFalse(PushUtils.isPushAction(null));
        assertFalse(PushUtils.isPushAction(""));
        assertFalse(PushUtils.isPushAction("android.intent.action.BOOT_COMPLETED"));
        assertFalse(PushUtils.isPushAction("com.example.NORMAL_BROADCAST"));
    }
}
