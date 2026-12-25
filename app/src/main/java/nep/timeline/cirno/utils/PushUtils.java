package nep.timeline.cirno.utils;

import android.content.ComponentName;
import android.content.Intent;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Binder;

import java.util.LinkedHashMap;
import java.util.Map;

import nep.timeline.cirno.services.ActivityManagerService;
import nep.timeline.cirno.services.FreezerService;

/**
 * 推送相关 action 的识别.
 *
 * <p>为什么需要单独处理: 后台应用被冻结后，FCM 广播到达时如果系统直接投递，广播会停在
 * 冻结进程的 Binder 队列里，表现为「推送收不到 / 亮屏或打开应用后才收到」。所以收到推送
 * 广播时要先把目标应用解冻，并给它一个足够长的「投递窗口」拉取正文 / 重建连接，再重新冻结。
 *
 * <p>除了 Google FCM，这里也覆盖 UnifiedPush、魅族 / 华为 / 小米 / vivo / OPPO 厂商推送，
 * 这些通道的 action 各不相同，但都走「广播唤醒应用」同一条路。
 */
public final class PushUtils {
    /**
     * 推送唤醒后的保活窗口 (毫秒).
     *
     * <p>取 15 秒: 足够应用处理广播、启动 service、拉取消息正文；又不会让后台应用长期不冻结.
     */
    public static final long PUSH_HOLD_MS = 15_000L;

    private static final String[] PUSH_ACTIONS = {
            "com.google.android.c2dm.intent.RECEIVE",
            "com.google.android.c2dm.intent.REGISTRATION",
            "com.google.android.intent.action.GCM_RECONNECT",
            "com.google.android.gms.gcm.ACTION_TASK_READY",
            "org.unifiedpush.android.connector.MESSAGE",
            "com.meizu.flyme.push.intent.MESSAGE",
            "com.huawei.android.push.intent.RECEIVE",
            "com.huawei.intent.action.PUSH",
            "com.xiaomi.mipush.RECEIVE_MESSAGE",
            "com.xiaomi.mipush.MESSAGE_ARRIVED",
            "com.vivo.pushclient.action.RECEIVE",
            "com.oppo.push.intent.MESSAGE",
            "com.igexin.sdk.action.pushmanager",
    };

    /**
     * 安装校验相关 action.
     *
     * <p>为什么需要它们: PackageManager 在提交安装会话后, 会用
     * {@code PACKAGE_NEEDS_VERIFICATION} 广播通知已注册的 verifier (Play 商店的
     * {@code PackageVerificationReceiver}). 如果 verifier 的进程被冻结, 这条广播会被系统跳过
     * (冻结 uid 的静态接收器收不到), 没人回包, 于是 PackageManager 只能等
     * {@code verifier_timeout} (默认 17s) 超时后才继续安装 —— 表现为「装 APK 卡十几秒」.
     *
     * <p>和推送广播同一条处理路径: 先临时解冻目标应用并给足投递窗口, 再让系统正常派发.
     */
    private static final String[] WAKE_ACTIONS = {
            "android.intent.action.PACKAGE_NEEDS_VERIFICATION",
            "android.intent.action.INTENT_FILTER_NEEDS_VERIFICATION",
            "android.intent.action.PACKAGE_VERIFIED",
    };

    private PushUtils() {
    }

    /** 安装校验广播不是应用推送，单独放行。 */
    public static boolean isVerificationAction(String action) {
        if (action == null) return false;
        for (String wake : WAKE_ACTIONS) if (wake.equals(action)) return true;
        return false;
    }

    public static boolean isWakeAction(String action) {
        return isPushAction(action) || isVerificationAction(action);
    }

    private static final int SENDER_CACHE_MAX = 128;
    private static final long SENDER_CACHE_MS = 300_000L;
    private static final java.util.Set<String> KNOWN_SENDERS = java.util.Set.of(
            "com.google.android.gms", "com.google.android.gsf", "com.huawei.hwid",
            "com.xiaomi.xmsf", "com.vivo.vms", "com.oppo.rom");
    private static final Map<String, Long> TRUSTED_SENDERS = new LinkedHashMap<>(16, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) { return size() > SENDER_CACHE_MAX; }
    };

    /** 已知发信方、同用户安装的其他应用或系统共享 UID；不能按一个应用的身份替代另一个应用。 */
    public static boolean isTrustedPush(Object source, Intent intent) {
        if (source == null || intent == null || !isPushAction(intent.getAction())) return false;
        String sender = stringField(source, "callerPackage");
        if (sender == null) sender = stringField(source, "callingPackage");
        Object recordedUid = field(source, "callingUid");
        if (!(recordedUid instanceof Integer)) recordedUid = field(source, "callerUid");
        if (sender == null || !(recordedUid instanceof Integer)) return false;
        int callerUid = (Integer) recordedUid;
        if (callerUid <= 0) return false;
        int senderUser = PKGUtils.getUserId(callerUid);
        int targetUser = userIdOfBroadcastRecord(source);
        if (targetUser >= 0 && targetUser != senderUser) return false;
        if (KNOWN_SENDERS.contains(sender) && callerUid != 1000) return true;
        long now = android.os.SystemClock.elapsedRealtime();
        String cacheKey = sender + "#" + callerUid;
        synchronized (TRUSTED_SENDERS) {
            Long until = TRUSTED_SENDERS.get(cacheKey);
            if (until != null) { if (until >= now) return true; TRUSTED_SENDERS.remove(cacheKey); }
        }
        Context context = ActivityManagerService.getContext();
        if (context == null) return false;
        try {
            PackageManager pm = context.getPackageManager();
            ApplicationInfo app = pm.getApplicationInfo(sender, 0);
            String[] packages = pm.getPackagesForUid(callerUid);
            // Compare app ID from the caller UID; a work-profile sender has a non-zero user offset.
            int senderAppId = callerUid % 100000;
            boolean trusted = senderUser == PKGUtils.getUserId(app.uid) && callerUid != app.uid
                    && (senderAppId == 1000 || (packages != null && java.util.Arrays.asList(packages).contains(sender)));
            if (trusted) synchronized (TRUSTED_SENDERS) { TRUSTED_SENDERS.put(cacheKey, now + SENDER_CACHE_MS); }
            return trusted;
        } catch (Throwable ignored) { return false; }
    }

    private static String stringField(Object source, String field) {
        try { Object value = field(source, field); return value instanceof String ? (String) value : null; }
        catch (Throwable ignored) { return null; }
    }

    private static Object field(Object source, String field) {
        try { return nep.timeline.cirno.reflect.CakeReflection.getObjectField(source, field); }
        catch (Throwable ignored) { return null; }
    }

    public static boolean isTrustedPush(Object[] args, Intent intent) {
        if (args == null) return false;
        for (Object arg : args) {
            if (arg == null || arg instanceof Intent) continue;
            String name = arg.getClass().getName();
            if (name.endsWith("BroadcastRecord") || name.endsWith("ReferrerIntent"))
                return isTrustedPush(arg, intent);
        }
        return false;
    }

    /** 是否是推送类 action. */
    public static boolean isPushAction(String action) {
        if (action == null || action.isEmpty())
            return false;

        // FCM / 旧版 GCM 的 action 以 ".android.c2dm.intent.RECEIVE" 结尾,
        // 不同应用前缀不一样 (com.google.android.c2dm / com.example.android.c2dm 等).
        if (action.endsWith(".android.c2dm.intent.RECEIVE"))
            return true;

        for (String pushAction : PUSH_ACTIONS) {
            if (pushAction.equals(action))
                return true;
        }

        return action.startsWith("com.google.android.c2dm.intent.")
                || action.startsWith("com.google.firebase.messaging.");
    }

    /** 取广播 / 服务的目标包名 (显式组件优先, 其次 setPackage). */
    public static String packageOf(Intent intent) {
        if (intent == null)
            return null;
        ComponentName component = intent.getComponent();
        if (component != null)
            return component.getPackageName();
        return intent.getPackage();
    }

    /**
     * 安装校验广播 (PACKAGE_NEEDS_VERIFICATION 等) 的目标包名.
     *
     * <p>这条广播没有显式 component / setPackage: 它是 PackageManager 广播给「已注册的
     * verifier」的 (recipient 由 PackageManager 自己选出). 这里先尝试从 intent 的 data
     * URI 里找线索 (package: 或 file: 的包名不一定可靠), 拿不到就按 Android 上最常见的
     * 校验器 —— Play 商店 (com.android.vending) 兜底. 非 Play 的校验器 (厂商自己的)
     * 也会在它的包进程里被唤醒, 但实践中能引起「装 APK 卡十几秒」的只有 Play 校验器.
     */
    public static String packageNameOfVerificationIntent(Intent intent) {
        if (intent == null)
            return null;
        try {
            // 有的 ROM 会把被校验的包名放在 extra/数据里; 能取到就用, 但不作为唯一依据.
            String pkg = intent.getStringExtra("android.content.pm.extra.PACKAGE_NAME");
            if (pkg != null && !pkg.isEmpty())
                return pkg;
        } catch (Throwable ignored) {
        }
        try {
            if (intent.getData() != null && intent.getData().getScheme() != null
                    && "package".equals(intent.getData().getScheme()))
                return intent.getData().getSchemeSpecificPart();
        } catch (Throwable ignored) {
        }
        return "com.android.vending";
    }

    /**
     * 从广播记录里尽量解析目标用户 ID; 拿不到返回 -1 (调用方退回按包名处理).
     *
     * <p>AOSP 的 BroadcastRecord 没有公开的 userId 字段, 不同版本字段名也不一样;
     * 这里按常见候选依次尝试: 整数 `userId`/`mUserId`, 或带 `userId` 的 UserHandle 对象.
     * 任何一步失败都返回 -1, 不影响推送解冻的兜底路径.
     *
     * <p>只用 java.lang.reflect, 不依赖 Android 类 / CakeReflection, 纯 JVM 单测也能加载.
     */
    public static int userIdOfBroadcastRecord(Object record) {
        if (record == null)
            return -1;
        for (String field : new String[]{"userId", "mUserId"}) {
            int value = tryIntField(record, field);
            if (value >= 0)
                return value;
        }
        for (String field : new String[]{"user", "mUser"}) {
            try {
                Object handle = tryGetField(record, field);
                if (handle != null) {
                    java.lang.reflect.Method id = handle.getClass().getMethod("getIdentifier");
                    Object result = id.invoke(handle);
                    if (result instanceof Integer && (Integer) result >= 0)
                        return (Integer) result;
                }
            } catch (Throwable ignored) {
            }
        }
        return -1;
    }

    private static int tryIntField(Object obj, String field) {
        try {
            Object value = tryGetField(obj, field);
            return value instanceof Integer ? (Integer) value : -1;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static Object tryGetField(Object obj, String field) {
        Class<?> type = obj.getClass();
        while (type != null) {
            try {
                java.lang.reflect.Field f = type.getDeclaredField(field);
                f.setAccessible(true);
                return f.get(obj);
            } catch (NoSuchFieldException ignored) {
                type = type.getSuperclass();
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }
}