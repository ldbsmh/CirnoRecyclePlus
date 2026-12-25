package nep.timeline.cirno.services;

import android.content.pm.ApplicationInfo;
import android.os.Process;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import nep.timeline.cirno.entity.AppRecord;
import nep.timeline.cirno.utils.PKGUtils;

public class AppService {
    private static final Map<Integer, Map<String, AppRecord>> APP_RECORD_MAP = new ConcurrentHashMap<>();
    private static final Map<Integer, List<AppRecord>> UID_RECORD_MAP = new ConcurrentHashMap<>();
    private static final Map<Integer, Boolean> EMPTY_UIDS = new ConcurrentHashMap<>();

    public static AppRecord get(String packageName, int userId) {
        if (packageName == null || packageName.equals("android"))
            return null;

        Map<String, AppRecord> appRecords = APP_RECORD_MAP.computeIfAbsent(userId, k -> new ConcurrentHashMap<>());

        AppRecord cached = appRecords.get(packageName);
        if (cached != null)
            return cached;

        ApplicationInfo applicationInfo = ActivityManagerService.getApplicationInfo(packageName, userId);
        if (applicationInfo == null) {
            Map<String, AppRecord> records = APP_RECORD_MAP.get(userId);
            if (records != null) {
                AppRecord stale = records.remove(packageName);
                if (stale != null) {
                    invalidateIdleUidReferences(stale);
                    if (records.isEmpty())
                        APP_RECORD_MAP.remove(userId, records);
                }
            }
            return null;
        }

        // 注意: ConcurrentHashMap.put 返回的是「旧值」, 不是刚插入的值.
        // 这里必须用 computeIfAbsent, 保证第一次查询也能拿到新创建的 AppRecord.
        return appRecords.computeIfAbsent(packageName, key -> new AppRecord(applicationInfo));
    }

    /**
     * 返回当前所有已知的应用记录 (只包含最近创建过进程的应用).
     * 内存回收模块用它来遍历候选应用.
     */
    public static List<AppRecord> getAll() {
        List<AppRecord> appRecords = new ArrayList<>();
        for (Map<String, AppRecord> records : APP_RECORD_MAP.values()) {
            if (records == null)
                continue;
            for (AppRecord appRecord : records.values()) {
                if (appRecord != null && appRecord.getProcessRecords().isEmpty() && !appRecord.isFrozen()) {
                    dropIfIdle(appRecord);
                } else if (appRecord != null) {
                    appRecords.add(appRecord);
                }
            }
        }
        return appRecords;
    }

    public static List<AppRecord> getByUid(int uid) {
        try {
            if (EMPTY_UIDS.containsKey(uid))
                return new ArrayList<>();
            List<AppRecord> cached = UID_RECORD_MAP.get(uid);
            if (cached != null)
                return cached;
            synchronized (UID_RECORD_MAP) {
                if (EMPTY_UIDS.containsKey(uid))
                    return new ArrayList<>();
                cached = UID_RECORD_MAP.get(uid);
                if (cached != null)
                    return cached;
                List<AppRecord> loaded = loadByUid(uid);
                if (loaded.isEmpty())
                    EMPTY_UIDS.put(uid, Boolean.TRUE);
                else
                    UID_RECORD_MAP.put(uid, loaded);
                return loaded;
            }
        } catch (Throwable ignored) {
            return new ArrayList<>();
        }
    }

    /** 清除可能因应用卸载、重装或 uid 复用而过期的 uid 查询结果. */
    public static void invalidateUid(int uid) {
        UID_RECORD_MAP.remove(uid);
        EMPTY_UIDS.remove(uid);
    }

    private static void invalidateIdleUidReferences(AppRecord appRecord) {
        EMPTY_UIDS.clear();
        for (Map.Entry<Integer, List<AppRecord>> entry : UID_RECORD_MAP.entrySet()) {
            List<AppRecord> cachedRecords = entry.getValue();
            if (cachedRecords != null && cachedRecords.contains(appRecord))
                invalidateUid(entry.getKey());
        }
    }

    /** 空闲应用记录不再被任何进程引用时移除, 防止长期持有 ApplicationInfo. */
    public static void dropIfIdle(AppRecord appRecord) {
        if (appRecord == null || !appRecord.getProcessRecords().isEmpty() || appRecord.isFrozen())
            return;
        Map<String, AppRecord> records = APP_RECORD_MAP.get(appRecord.getUserId());
        boolean removed = records != null && records.remove(appRecord.getPackageName(), appRecord);
        if (removed || records == null) {
            invalidateIdleUidReferences(appRecord);
            if (records != null && records.isEmpty())
                APP_RECORD_MAP.remove(appRecord.getUserId(), records);
        }
    }

    private static List<AppRecord> loadByUid(int uid) {
        // 上游的 lookup 只缓存存在的进程；Uid 为 1000 的共享 UID 仍需要查 AppRecord。
        if (uid < 0) {
            return new ArrayList<>();
        }

        String[] keys = ActivityManagerService.getPackagesForUid(uid);
        if (keys == null || keys.length == 0) {
            return new ArrayList<>();
        }

        List<AppRecord> appRecords = new ArrayList<>();
        for (String key : keys) {
            if (key == null || key.isEmpty())
                continue;
            String[] split = key.split(":", 2);
            int userId;
            try {
                userId = split.length == 1 ? PKGUtils.getUserId(uid) : Integer.parseInt(split[1].trim());
            } catch (NumberFormatException ignored) {
                continue;
            }
            AppRecord appRecord = get(split[0], userId);
            // 应用可能刚被卸载 / 当前用户没有安装, get() 会返回 null.
            // 不要把 null 缓存进 UID 列表, 否则这一整个开机周期都会拿到带 null 的列表.
            if (appRecord != null)
                appRecords.add(appRecord);
        }

        return appRecords;
    }
}
