package nep.timeline.cirno.services;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import nep.timeline.cirno.entity.AppRecord;
import nep.timeline.cirno.log.Log;
import nep.timeline.cirno.reflect.CakeReflection;
import nep.timeline.cirno.threads.FreezerHandler;
import nep.timeline.cirno.utils.FrozenRW;
import nep.timeline.cirno.virtuals.ProcessRecord;

public class ProcessService {
    private static final Map<String, Map<Integer, ProcessRecord>> PROCESS_NAME_MAP = new ConcurrentHashMap<>();
    private static final Object lock = new Object();

    static {
        // 用于真机日志确认实际加载的源码版本，避免把旧 APK 的日志误判为新补丁失效。
        Log.i("CIRNO_R3_0_BUILD_MARKER: same-direction pending freezer requests coalesced to prevent verification supersession storms");
    }

    public static ProcessRecord addProcessRecord(Object record) {
        return addProcessRecord(record, true);
    }

    private static ProcessRecord addProcessRecord(Object record, boolean scheduleFreeze) {
        if (record == null)
            return null;

        ProcessRecord processRecord = new ProcessRecord(record);
        AppRecord appRecord = processRecord.getAppRecord();
        if (appRecord == null)
            return null;

        ProcessRecord oldRecord;
        synchronized (lock) {
            Map<Integer, ProcessRecord> records = PROCESS_NAME_MAP.computeIfAbsent(
                    processRecord.getProcessName(), k -> new ConcurrentHashMap<>());
            oldRecord = records.put(processRecord.getRunningUid(), processRecord);
            if (oldRecord != null) {
                // 新进程替换旧记录时，使旧记录上的延迟 cgroup 核验立即失效。
                oldRecord.invalidateFreezerOperations();
                AppRecord oldAppRecord = oldRecord.getAppRecord();
                if (oldAppRecord != null)
                    oldAppRecord.getProcessRecords().remove(oldRecord);
            }
            appRecord.getProcessRecords().add(processRecord);
        }

        // 同名同 uid 的进程被新 pid 替换 (进程死亡后立刻重启) 时, 旧记录可能还带着「已冻结」标记.
        // 旧 pid 已经被内核回收, 甚至可能复用给其它进程; 必须把旧 pid 解冻掉, 否则会误伤新进程.
        if (oldRecord != null && oldRecord.isFrozen()) {
            int oldPid = oldRecord.getPid();
            if (oldPid > 0 && oldPid != processRecord.getPid()) {
                FrozenRW.OperationResult result = FrozenRW.thaw(oldRecord);
                Log.d(oldRecord.getPackageName() + " 旧进程 pid=" + oldPid
                        + " 替换清理结果=" + result);
            }
        }

        // 新进程可能正是被 Activity 启动起来的. 3 秒太短, 冷启动 / 低内存时 Activity
        // 还没 RESUMED 就被冻住, 会直接卡在启动窗口. 给 15 秒让 Activity/Provider 先就绪;
        // 真正退到后台时 ActivityStatsHook 还会重新安排一次冻结.
        if (scheduleFreeze)
            FreezerHandler.sendFreezeMessage(appRecord, 15_000);

        // 新应用上线: 若开启了「收到推送时解冻」, 让 ReKernel-X 开始监控这个 UID 的入站网络包
        // (增量调用, 没连上 / 不需要时是空操作).
        RekernelXService.onAppUidChanged(appRecord.getUid());

        return processRecord;
    }

    public static void removeProcessRecord(ProcessRecord processRecord) {
        removeProcessRecord(processRecord == null ? null : processRecord.getProcessName(),
                processRecord == null ? -1 : processRecord.getRunningUid(), null, null, null, true);
    }

    public static void removeProcessRecord(String name, int uid) {
        removeProcessRecord(name, uid, null, null, null, true);
    }

    /**
     * 进程死亡 / 被杀路径: 只移除模块记录，不再写 cgroup.freeze。
     *
     * <p>进程退出后内核会清理其 cgroup 成员关系；在 SIGKILL 或死亡回调中额外写解冻没有收益，
     * 还会增加 PID 生命周期竞态和误导性的 WRITE_ACCEPTED 日志。
     */
    public static void removeProcessRecordWithoutThaw(ProcessRecord processRecord, String path) {
        removeProcessRecord(processRecord == null ? null : processRecord.getProcessName(),
                processRecord == null ? -1 : processRecord.getRunningUid(), path, null, null, false);
    }

    /** 只移除「仍是当前记录」的那一条；进程退出 / SIGKILL 路径不执行额外解冻。 */
    public static void removeProcessRecordWithoutThawIfCurrent(ProcessRecord processRecord, String path) {
        removeProcessRecord(processRecord == null ? null : processRecord.getProcessName(),
                processRecord == null ? -1 : processRecord.getRunningUid(), path, processRecord, null, false);
    }

    /**
     * 按 AMS 的 ProcessRecord 原始对象移除记录 (ProcessList.removeProcessNameLocked 的 args[2]).
     *
     * <p>用底层实例做身份校验: 同 name/uid 的新进程可能已经注册, 只按 name/uid 删除会把新记录
     * 误删。该回调对应进程退出清理，不执行额外解冻。
     */
    public static void removeProcessRecordIfCurrent(Object systemProcessRecord) {
        if (systemProcessRecord == null)
            return;
        ProcessRecord processRecord;
        try {
            processRecord = new ProcessRecord(systemProcessRecord);
        } catch (Throwable throwable) {
            return;
        }
        removeProcessRecord(processRecord.getProcessName(), processRecord.getRunningUid(),
                null, null, systemProcessRecord, false);
    }

    private static AppRecord removeProcessRecord(String name, int uid, String path,
                                                 ProcessRecord expected,
                                                 Object expectedSystemRecord,
                                                 boolean thawOnRemoval) {
        if (name == null || uid < 0)
            return null;

        ProcessRecord processRecord;
        AppRecord appRecord;
        int thawPid;
        String processName;
        boolean appEmpty = false;
        synchronized (lock) {
            Map<Integer, ProcessRecord> records = PROCESS_NAME_MAP.get(name);
            if (records == null)
                return null;
            processRecord = records.remove(uid);
            if (processRecord == null)
                return null;
            if (expected != null && processRecord != expected) {
                // 同名新进程已经注册, 不能把新记录删掉; 把旧记录放回也不会被使用, 直接放弃本次删除.
                records.put(uid, processRecord);
                return null;
            }
            if (expectedSystemRecord != null && processRecord.getInstance() != expectedSystemRecord) {
                records.put(uid, processRecord);
                return null;
            }
            // 记录确实从当前进程表移除后，取消所有尚未完成的内核状态核验任务。
            processRecord.invalidateFreezerOperations();
            if (records.isEmpty())
                PROCESS_NAME_MAP.remove(name, records);

            thawPid = processRecord.getPid();
            processName = processRecord.getProcessName();
            appRecord = processRecord.getAppRecord();
            if (appRecord != null) {
                appRecord.getProcessRecords().remove(processRecord);
                if (appRecord.getProcessRecords().isEmpty()) {
                    // 先不 reset: 还要根据 reportedFrozen 给系统补一次 unfrozen 上报,
                    // reset 会把 reportedFrozen 清掉, 系统会一直以为这个 uid 还冻着.
                    appEmpty = true;
                } else {
                    appRecord.setFrozen(allProcessesFrozen(appRecord));
                }
                AppService.invalidateUid(uid);
            }
        }

        // cgroup 读写放到锁外: PROCESS_NAME_MAP 的锁会被 ProcessAdd/Remove 热路径使用,
        // 在里面做文件 I/O 会阻塞 AMS 的进程管理线程.
        if (thawPid > 0 && processRecord != null && processRecord.isFrozen()) {
            if (thawOnRemoval) {
                // 仅用于显式的管理记录移除；冻结时已缓存 starttime，可阻止误操作复用 PID。
                FrozenRW.OperationResult result = FrozenRW.thaw(processRecord);
                Log.d("进程移除解冻清理: uid=" + uid + " pid=" + thawPid + " result=" + result);
            } else {
                // 进程死亡 / SIGKILL 路径不再写 cgroup.freeze=0：进程退出后内核会清理其 cgroup
                // 成员关系；此时额外解冻既无必要，也会制造“写入成功但进程仍被杀”的误导日志。
                Log.d("进程移除跳过解冻: uid=" + uid + " pid=" + thawPid
                        + " reason=PROCESS_EXIT_OR_KILL");
            }
        }

        if (path != null) {
            String label = appRecord == null || appRecord.getPackageName() == null
                    ? name : appRecord.getPackageNameWithUser();
            Log.d(label + " 进程 " + processName + "(pid=" + thawPid + ") 被取消管理, 路径: " + path);
        }

        // 进程自然退出 / 被杀后重新对齐「整应用冻结标记 + 系统上报状态」:
        // 否则最后一个冻结进程死亡时 reportedFrozen 会一直为 true, 下次冻结的上报会被去重逻辑跳过,
        // frozenSinceMs 也会停留在旧值 (深度回收会用到它).
        //
        // 必须在 Freezer 锁之外做: 这条路径通常由 AMS 在持锁状态下调用
        // (handleAppDiedLocked -> removeProcessNameLocked), 直接 updateReportedState 会去抢
        // Freezer 全局锁, 和 WMS 锁里 ActivityRecord.setState 的解冻路径互相等待 (v2.0.2 死锁).
        if (appRecord != null) {
            final AppRecord target = appRecord;
            final boolean resetAfter = appEmpty;
            FreezerHandler.handler.post(() -> {
                try {
                    FreezerService.updateReportedState(target);
                } catch (Throwable throwable) {
                    Log.w("更新应用冻结状态失败: " + throwable);
                }
                if (resetAfter) {
                    boolean idle;
                    synchronized (lock) {
                        idle = target.getProcessRecords().isEmpty();
                        if (idle)
                            target.reset();
                    }
                    if (idle)
                        AppService.dropIfIdle(target);
                }
            });
        }

        return appRecord;
    }

    private static boolean allProcessesFrozen(AppRecord appRecord) {
        boolean hasLive = false;
        for (ProcessRecord processRecord : appRecord.getProcessRecords()) {
            if (processRecord == null || processRecord.isDeathProcess())
                continue;
            hasLive = true;
            if (!processRecord.isFrozen())
                return false;
        }
        return hasLive;
    }

    public static ProcessRecord getProcessRecord(Object record) {
        if (record == null)
            return null;
        // 广播分发等热路径高频调用: 直接读两个字段做 map 查询, 不构造完整 ProcessRecord 包装.
        try {
            String processName = (String) CakeReflection.getObjectField(record, "processName");
            int uid = CakeReflection.getIntField(record, "uid");
            return getProcessRecord(processName, uid);
        } catch (Throwable ignored) {
            // 字段名在个别 ROM 上可能不同: 退回完整包装 (更慢, 但至少不丢事件).
        }
        try {
            ProcessRecord processRecord = new ProcessRecord(record);
            return getProcessRecord(processRecord.getProcessName(), processRecord.getRunningUid());
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static ProcessRecord getProcessRecord(String processName, int uid) {
        if (processName == null || processName.isEmpty())
            return null;
        Map<Integer, ProcessRecord> map = PROCESS_NAME_MAP.get(processName);
        if (map == null)
            return null;
        return map.get(uid);
    }

    public static ProcessRecord getProcessRecordByPid(int pid) {
        if (pid <= 0)
            return null;
        try {
            Object mPidsSelfLocked = ActivityManagerService.getPidsSelfLocked();
            if (mPidsSelfLocked == null)
                return null;
            synchronized (mPidsSelfLocked) {
                Object record = CakeReflection.callMethod(mPidsSelfLocked, "get", pid);
                return record == null ? null : getProcessRecord(record);
            }
        } catch (Throwable ignored) {
            // AMS 还没初始化 / 该 ROM 的 pid map 不可读时，不影响系统原始 kill 路径。
            return null;
        }
    }
}
