package nep.timeline.cirno.log;

import android.os.Build;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.LinkedBlockingQueue;

import nep.timeline.cirno.GlobalVars;
import nep.timeline.cirno.configs.settings.GlobalSettings;
import nep.timeline.cirno.utils.RWUtils;

/**
 * 模块运行日志.
 *
 * <p>每条日志写两份: logcat (tag {@code CirnoRecycle}, 方便 adb logcat 直接看) 和
 * {@code /data/misc/CirnoRecycle/log/} 下的文本文件 (App 的「查看日志」页读的就是它们).
 *
 * <p>写文件不再依赖 {@code Handlers} 里的 HandlerThread: 那个 Handler 是在类加载时创建的,
 * 而模块作用域里 zygote / app 等进程没有 Looper, 创建 HandlerThread 会直接抛异常,
 * 把整个 {@code Log} 类的静态初始化带崩. 这里改成一个独立的后台线程 (第一次写文件时
 * 才启动, 只存在于 system_server 进程), 线程起不来就只写 logcat, 不影响调用方.
 *
 * <p>日志分两档, 分别写两个文件, 日志页可以切换查看:
 * <ul>
 *     <li>信息档 (默认看到的就是它): 信息 / 警告 / 错误 写 current.log (超过 2MB 轮转到 last.log);</li>
 *     <li>调试档: {@link #d(String)} 这类 DEBUG 行写单独的 current.debug.log (轮转到 last.debug.log),
 *         不影响信息档的轮转节奏.</li>
 * </ul>
 * 调试档默认关闭 (由 {@link GlobalSettings#debugLogEnabled} 控制): 关着的时候 DEBUG 行不写文件,
 * 系统运行更省事; 在设置页打开后才开始写 current.debug.log, 日志页切到「调试」即可看到.
 * 两个文件各自有独立的失败计数和暂停时间, 一个写失败不会影响另一个.
 */
public class Log {
    private static final String LOGCAT_TAG = "CirnoRecycle";

    private final static SimpleDateFormat simpleDateFormat = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.JAPAN);
    private final static File currentLog = new File(GlobalVars.LOG_DIR, "current.log");
    /** 调试档 (DEBUG 行) 写这里, 与信息档 current.log 分开, 日志页「调试 / 信息」直接对应这两个文件. */
    private final static File currentDebugLog = new File(GlobalVars.LOG_DIR, "current.debug.log");
    /** LAST_ROTATE_CHECK_MS 的下标: 0 = 信息档 (current.log), 1 = 调试档 (current.debug.log). */
    private static final int SLOT_INFO = 0;
    private static final int SLOT_DEBUG = 1;
    /** 日志级别: 回调时取级别名, 便于判断是否属于调试档. */
    private static final String LEVEL_DEBUG = "调试";
    private static final String LEVEL_INFO = "信息";
    private static final String LEVEL_WARN = "警告";
    private static final String LEVEL_ERROR = "错误";

    /** 信息档 current.log 写失败次数; 连续失败后暂停写文件, 过一段时间再重试. */
    private static int fileLogFailures = 0;
    /** 信息档暂停写入的截止时间; 0 表示没有暂停. */
    private static volatile long fileLogDisabledUntilMs = 0L;
    /** 调试档 current.debug.log 写失败次数 / 暂停截止时间 (与信息档互相独立). */
    private static int debugLogFailures = 0;
    private static volatile long debugLogDisabledUntilMs = 0L;

    /** current.log 超过该大小时轮转到 last.log, 防止长期运行把日志写满. */
    private static final long MAX_LOG_BYTES = 2L * 1024 * 1024;
    /** 上两次轮转检查时间 (信息档 / 调试档), 60 秒检查一次, 不用每条日志都 stat 文件. */
    private static final long[] LAST_ROTATE_CHECK_MS = new long[2];

    /** 待写入文件的行队列; 队列满时直接丢弃 (日志不能把 system_server 拖慢). */
    private static final LinkedBlockingQueue<String> PENDING_LINES = new LinkedBlockingQueue<>(4096);

    /** 写文件的线程: 第一次写文件时才启动; 启动失败 (极少见) 后不再重试, 只写 logcat. */
    private static volatile Thread writerThread;

    static {
        i("设备Android SDK: " + Build.VERSION.SDK_INT);
    }

    public static void d(String msg) {
        execute(LEVEL_DEBUG, msg);
    }

    public static void d(String msg, Throwable throwable) {
        d(msg + " 失败: " + throwable.getMessage());
    }

    public static void i(String msg) {
        execute(LEVEL_INFO, msg);
    }

    public static void w(String msg) {
        execute(LEVEL_WARN, msg);
    }

    public static void w(String msg, Throwable throwable) {
        w(msg + " 失败: " + throwable.getMessage());
    }

    public static void e(String msg) {
        execute(LEVEL_ERROR, msg);
    }

    public static void e(String msg, Throwable throwable) {
        e(msg + " 失败: " + throwable.getMessage());
    }

    /**
     * 调试日志开关是否打开 (来自 GlobalSettings.debugLogEnabled, 默认关闭).
     *
     * <p>读的是内存里的配置快照: 配置热重载 (FileObserver / 2 秒 mtime 兜底) 更新 GlobalVars
     * 后下一次日志调用就生效, 不需要重启. 读不到时按默认 (关闭) 处理.
     */
    public static boolean isDebugLogEnabled() {
        GlobalSettings settings = GlobalVars.globalSettings;
        return settings != null && settings.debugLogEnabled;
    }

    public static void execute(String level, String msg) {
        // logcat 里也留一份, 方便 adb logcat -s CirnoRecycle 直接看.
        android.util.Log.println(android.util.Log.INFO, LOGCAT_TAG, level + " -> " + msg);

        // 调试档: 只有配置里打开才写, 默认完全不写 (包括不占队列).
        // 调试档写 current.debug.log, 走独立的失败计数/暂停, 不会把信息档的写入也一起暂停掉.
        boolean debug = LEVEL_DEBUG.equals(level);
        if (debug && !isDebugLogEnabled())
            return;

        if (!debug && System.currentTimeMillis() < fileLogDisabledUntilMs)
            return;

        String line = simpleDateFormat.format(new Date()) + " " + level.toUpperCase() + " -> " + msg;

        // 装新版后第一次写日志时, 把 current.log 里旧版留下的调试行挪到 current.debug.log.
        // 必须在把这一行放进队列之前做, 且和写线程串行 (见 ensureWriter 注释), 否则写线程可能先
        // 追加新行、迁移再把整份文件重写一遍, 新行就丢了.
        migrateLegacyDebugLines();

        if (!ensureWriter())
            return;

        // 队列满了就丢弃: 写文件慢 / 失败时不能阻塞调用方 (很多调用在 system_server 的关键路径上).
        PENDING_LINES.offer(line);
    }

    /**
     * 确保写文件的线程已经启动.
     *
     * <p>模块作用域里的 zygote / app 进程没有 root, 写不了 /data/misc, 也没必要为它们起线程:
     * 第一次写入失败后会进入 60 秒暂停, 不会一直刷. 这里只负责起线程, 失败返回 false.
     */
    private static boolean ensureWriter() {
        Thread thread = writerThread;
        if (thread != null)
            return true;

        synchronized (Log.class) {
            if (writerThread != null)
                return true;
            try {
                Thread created = new Thread(Log::writerLoop, GlobalVars.TAG + "-Log");
                created.setDaemon(true);
                created.setPriority(Thread.MIN_PRIORITY);
                created.start();
                writerThread = created;
                return true;
            } catch (Throwable throwable) {
                // 线程都起不来 (极端情况): 只留 logcat, 不影响调用方.
                android.util.Log.w(LOGCAT_TAG, "无法启动日志写入线程, 运行日志只输出到 logcat: " + throwable);
                return false;
            }
        }
    }

    private static void writerLoop() {
        while (true) {
            String line;
            try {
                line = PENDING_LINES.take();
            } catch (InterruptedException e) {
                return;
            }
            try {
                // 调试档写 current.debug.log, 信息档 (信息/警告/错误) 写 current.log.
                boolean debug = isDebugLine(line);
                if (debug) {
                    writeLine(currentDebugLog, "current.debug.log", "last.debug.log", SLOT_DEBUG, line);
                } else {
                    writeLine(currentLog, "current.log", "last.log", SLOT_INFO, line);
                }
            } catch (Throwable throwable) {
                android.util.Log.e(LOGCAT_TAG, "写入运行日志异常", throwable);
            }
        }
    }

    /** 行内容是否属于调试档 (格式: "yyyy-MM-dd HH:mm:ss 调试 -> ..."). */
    private static boolean isDebugLine(String line) {
        return line.contains(" " + LEVEL_DEBUG + " -> ");
    }

    private static boolean debugLinesMigrated = false;

    /**
     * 把 current.log 里残留的调试行挪到 current.debug.log (一次性迁移).
     *
     * <p>为什么需要: 调试行在加上日志分档之前就写进了 current.log (旧版只有这一个文件).
     * 装新版后 current.log 里还留着那些「调试 -> ...」的旧行, 信息页读的又是 current.log,
     * 于是信息页里还能看到调试内容. 这里在第一次写日志前扫一遍, 把调试行摘到
     * current.debug.log, 信息档只留信息 / 警告 / 错误.
     *
     * <p>逐行按内容判断, 只做一次 (静态标志); 失败时会清掉标志, 下次写入再试.
     */
    private static void migrateLegacyDebugLines() {
        if (debugLinesMigrated)
            return;

        // 和 ensureWriter 用同一把锁: 保证迁移一定发生在写线程开始往 current.log 追加之前.
        synchronized (Log.class) {
            if (debugLinesMigrated)
                return;
            migrateLegacyDebugLinesLocked();
        }
    }

    private static void migrateLegacyDebugLinesLocked() {
        debugLinesMigrated = true;

        try {
            // 调试行在日志页上可以单独查看; 信息档也过滤掉了, 所以这里不依赖 debugLogEnabled 开关.
            if (!currentLog.exists())
                return;
            List<String> lines = Files.readAllLines(currentLog.toPath(), StandardCharsets.UTF_8);
            boolean hasDebug = false;
            for (String line : lines) {
                if (isDebugLine(line)) {
                    hasDebug = true;
                    break;
                }
            }
            if (!hasDebug)
                return;

            StringBuilder infoLines = new StringBuilder();
            StringBuilder debugLines = new StringBuilder();
            for (String line : lines) {
                if (isDebugLine(line)) {
                    debugLines.append(line).append('\n');
                } else {
                    infoLines.append(line).append('\n');
                }
            }

            // 先写调试文件 (追加), 再把信息文件改写成只剩信息行: 就算中途失败, 也只是留下旧内容.
            if (debugLines.length() > 0) {
                RWUtils.writeStringToFile(currentDebugLog, debugLines.toString(), true);
                // 迁移进来的调试行使 current.debug.log 变大了; 记一下轮转检查时间, 让它之后
                // 和正常的调试日志一样按 2MB 轮转 (否则上次检查时间还是 0, 会立刻触发一次检查).
                LAST_ROTATE_CHECK_MS[SLOT_DEBUG] = System.currentTimeMillis();
            }
            RWUtils.writeStringToFile(currentLog, infoLines.toString(), false);
        } catch (IOException | RuntimeException ignored) {
            // 迁移失败不致命: 信息页最多继续多显示几条旧调试行, 下次写入再迁移.
            debugLinesMigrated = false;
        }
    }

    /**
     * 写一行日志到指定文件; 失败时计数并在连续失败 3 次后暂停 60 秒 (不永久关闭).
     *
     * @param current 当前文件 (current.log / current.debug.log)
     * @param currentName 当前文件名 (日志文案用)
     * @param lastName 轮转目标文件名 (last.log / last.debug.log)
     */
    private static void writeLine(File current, String currentName, String lastName, int slot, String msg) {
        boolean debug = slot == SLOT_DEBUG;
        if (System.currentTimeMillis() < (debug ? debugLogDisabledUntilMs : fileLogDisabledUntilMs))
            return;

        rotateIfNeeded(current, currentName, lastName, slot);

        try {
            RWUtils.writeStringToFile(current, msg, true);
            if (debug)
                debugLogFailures = 0;
            else
                fileLogFailures = 0;
        } catch (IOException | RuntimeException e) {
            // 注意: 这里绝对不能再调用 Log.e(), 否则会再次进入写文件流程,
            // 在 App 进程没有 root 权限写 /data/misc 时形成无限循环.
            android.util.Log.e(LOGCAT_TAG, "写入运行日志失败: " + msg, e);

            if (debug) {
                if (++debugLogFailures >= 3) {
                    debugLogFailures = 0;
                    debugLogDisabledUntilMs = System.currentTimeMillis() + 60_000L;
                    android.util.Log.w(LOGCAT_TAG, "调试日志连续失败 3 次, 暂停 60 秒后重试");
                }
            } else if (++fileLogFailures >= 3) {
                fileLogFailures = 0;
                // 暂停 60 秒后重试, 而不是整个开机周期永久关闭文件日志.
                fileLogDisabledUntilMs = System.currentTimeMillis() + 60_000L;
                android.util.Log.w(LOGCAT_TAG, "文件日志连续失败 3 次, 暂停 60 秒后重试");
            }
        }
    }

    public static void fileLog(String msg) {
        if (isDebugLine(msg))
            writeLine(currentDebugLog, "current.debug.log", "last.debug.log", SLOT_DEBUG, msg);
        else
            writeLine(currentLog, "current.log", "last.log", SLOT_INFO, msg);
    }

    private static void rotateIfNeeded(File current, String currentName, String lastName, int slot) {
        long now = System.currentTimeMillis();
        if (now - LAST_ROTATE_CHECK_MS[slot] < 60_000L)
            return;
        LAST_ROTATE_CHECK_MS[slot] = now;

        try {
            if (!current.exists() || current.length() < MAX_LOG_BYTES)
                return;

            File lastLog = new File(GlobalVars.LOG_DIR, lastName);
            if (lastLog.exists() && !lastLog.delete())
                return;
            if (!current.renameTo(lastLog))
                return;

            android.util.Log.i(LOGCAT_TAG, currentName + " 超过 2MB, 已轮转为 " + lastName);
        } catch (Throwable ignored) {
            // 轮转失败不影响写日志.
        }
    }
}
