package nep.timeline.cirno.hooks.android.activity;

import android.content.Context;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;

import java.lang.reflect.Method;

import nep.timeline.cirno.log.Log;
import nep.timeline.cirno.reflect.CakeHooker;
import nep.timeline.cirno.reflect.CakeReflection;
import nep.timeline.cirno.services.ActivityManagerService;
import nep.timeline.cirno.services.FreezerService;

/**
 * ContentProvider 查询前解冻提供方.
 *
 * <p>很多文件选择器 / 分享面板在打开后会立刻 query 调用方的 ContentProvider.
 * 如果提供方进程已经被冻结, 这个同步 Binder 查询会一直阻塞, 文件管理器界面看起来
 * 就是「刚打开就卡住」. 这里在 ActivityManagerService / ContentProviderHelper
 * 获取 provider 前, 按 authority 反查包名并先解冻.
 */
public class ContentProviderThawHook {
    private static final String[] TARGET_CLASSES = {
            "com.android.server.am.ContentProviderHelper",
            "com.android.server.am.ActivityManagerService"
    };

    private static final String[] TARGET_METHODS = {
            "getContentProvider",
            "getContentProviderExternal",
            "getContentProviderImpl"
    };

    public ContentProviderThawHook(ClassLoader classLoader) {
        int count = 0;
        for (String className : TARGET_CLASSES) {
            try {
                Class<?> clazz = CakeReflection.findClassIfExists(className, classLoader);
                if (clazz == null)
                    continue;

                for (Method method : clazz.getDeclaredMethods()) {
                    if (!isTargetMethod(method) || !hasStringParameter(method))
                        continue;
                    CakeHooker.hookBefore(method, callback -> handle(callback.getArgs(), method));
                    count++;
                }
            } catch (Throwable throwable) {
                Log.w("安装 ContentProvider 解冻 Hook 失败: " + className, throwable);
            }
        }

        if (count > 0)
            Log.i("ContentProvider 查询前解冻 Hook 安装成功: " + count + " 个方法");
        else
            Log.w("没有找到 ContentProvider 获取方法, 查询前解冻 Hook 未安装");
    }

    private static boolean isTargetMethod(Method method) {
        String name = method.getName();
        for (String target : TARGET_METHODS) {
            if (target.equals(name))
                return true;
        }
        return false;
    }

    private static boolean hasStringParameter(Method method) {
        for (Class<?> type : method.getParameterTypes()) {
            if (type == String.class)
                return true;
        }
        return false;
    }

    private static void handle(Object[] args, Method method) {
        try {
            String authority = authorityFromSignature(args);
            if (authority == null)
                return;
            String packageName = resolveProviderPackage(authority);
            if (packageName != null && !packageName.isEmpty())
                FreezerService.temporaryUnfreezeIfFrozenByPackage(packageName, userIdFromArgs(args, method), "查询 ContentProvider " + authority, 15_000);
        } catch (Throwable ignored) {
            // Hook 回调里的异常不能抛回 system_server.
        }
    }

    /** AOSP getContentProvider 的第二个 String 是 callingPackage，第三个才是 authority。 */
    private static String authorityFromSignature(Object[] args) {
        if (args == null)
            return null;
        int stringIndex = 0;
        for (Object arg : args) {
            if (arg instanceof String value) {
                stringIndex++;
                if (stringIndex == 2 && !value.isEmpty())
                    return value;
            }
        }
        // OEM external/impl 重载可能省略 callingPackage；这时最后一个非空 String 通常是 authority。
        for (int index = args.length - 1; index >= 0; index--) {
            if (args[index] instanceof String value && !value.isEmpty())
                return value;
        }
        return null;
    }

    private static final java.util.LinkedHashMap<String, CacheEntry> AUTHORITY_CACHE = new java.util.LinkedHashMap<>(16, .75f, true);
    private static final int AUTHORITY_CACHE_MAX = 512;
    private static final long CACHE_TTL_MS = 60_000L;
    private static final class CacheEntry {
        final String packageName;
        final long until;
        CacheEntry(String packageName, long until) { this.packageName = packageName; this.until = until; }
    }

    private static String resolveProviderPackage(String authority) {
        if (authority == null || authority.isEmpty())
            return null;
        long now = android.os.SystemClock.elapsedRealtime();
        synchronized (AUTHORITY_CACHE) {
            CacheEntry entry = AUTHORITY_CACHE.get(authority);
            if (entry != null && entry.until >= now) return entry.packageName;
            AUTHORITY_CACHE.remove(authority);
        }
        try {
            Context context = ActivityManagerService.getContext();
            if (context == null) return null;
            PackageManager packageManager = context.getPackageManager();
            if (packageManager == null) return null;
            ProviderInfo info = packageManager.resolveContentProvider(authority, 0);
            String packageName = info == null ? null : info.packageName;
            synchronized (AUTHORITY_CACHE) {
                if (packageName != null) AUTHORITY_CACHE.put(authority, new CacheEntry(packageName, now + CACHE_TTL_MS));
                while (AUTHORITY_CACHE.size() > AUTHORITY_CACHE_MAX)
                    AUTHORITY_CACHE.remove(AUTHORITY_CACHE.keySet().iterator().next());
            }
            return packageName;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * 从 getContentProvider* 的参数里取 userId (拿不到返回 -1, 调用方按包名兜底).
     *
     * <p>签名核对 (AOSP 16 dexdump):
     * <ul>
     *     <li>{@code getContentProviderImpl(IApplicationThread, String, IBinder, int, String,
     *         String, boolean, int userId)}: 最后一个参数;</li>
     *     <li>{@code getContentProviderExternal(String name, int userId, IBinder, String)}:
     *         紧跟 name 之后的 int.</li>
     * </ul>
     */
    private static int userIdFromArgs(Object[] args, Method method) {
        try {
            if (args == null || method == null || args.length == 0)
                return -1;
            Class<?>[] types = method.getParameterTypes();
            if (types.length != args.length)
                return -1;
            int last = types.length - 1;
            if (types[last] == int.class && args[last] instanceof Integer) {
                int v = (Integer) args[last];
                if (v >= 0) return v;
            }
            // getContentProviderExternal(String, int, IBinder, String)
            if (types.length >= 2 && types[0] == String.class && types[1] == int.class
                    && args[1] instanceof Integer) {
                int v = (Integer) args[1];
                if (v >= 0) return v;
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }
}
