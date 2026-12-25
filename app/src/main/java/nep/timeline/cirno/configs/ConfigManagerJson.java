package nep.timeline.cirno.configs;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.topjohnwu.superuser.io.SuFile;

import java.io.File;
import java.io.IOException;

import nep.timeline.cirno.GlobalVars;
import nep.timeline.cirno.configs.settings.ApplicationSettings;
import nep.timeline.cirno.configs.settings.GlobalSettings;
import nep.timeline.cirno.log.Log;
import nep.timeline.cirno.utils.RWUtils;

public class ConfigManagerJson {
    private final Gson gson = new GsonBuilder().setPrettyPrinting().serializeNulls().create();
    private final String globalSettingsName = "GlobalSettings.json";
    private final String applicationSettingsName = "ApplicationSettings.json";

    /**
     * 读写锁: App 进程里「读配置」和「写配置」可能在不同线程同时发生
     * (界面打开时读、用户改开关时写队列在另一线程写). 不加锁的话, 读线程可能读到
     * 排队中的旧文件, 并用旧对象替换掉 GlobalVars, 导致刚修改的设置被下一次保存写回旧值.
     * 这里把两个方向的入口串行化; 读操作本身很快, 不会明显卡界面.
     */
    private final Object ioLock = new Object();

    /**
     * 上一次看到的配置文件 mtime.
     *
     * <p>FileObserver 在某些 ROM / root 写文件方式下会漏事件 (App 通过 root shell 写
     * /data/misc 时尤其容易漏). RuntimeStateService 每 2 秒调用
     * {@link #reloadIfChanged()} 做一次 mtime 兜底, 保证白名单 / Google 允许冻结等
     * 设置改完后 system_server 一定能重载配置.
     */
    private long lastGlobalModified = Long.MIN_VALUE;
    private long lastApplicationModified = Long.MIN_VALUE;
    private long lastGlobalLength = Long.MIN_VALUE;
    private long lastApplicationLength = Long.MIN_VALUE;
    private long lastGlobalObservedModified = Long.MIN_VALUE;
    private long lastApplicationObservedModified = Long.MIN_VALUE;
    private long lastGlobalObservedLength = Long.MIN_VALUE;
    private long lastApplicationObservedLength = Long.MIN_VALUE;

    private long modified(String name) {
        File file = new File(GlobalVars.CONFIG_DIR, name);
        return file.exists() ? file.lastModified() : 0L;
    }

    private void rememberModified() {
        File globalFile = new File(GlobalVars.CONFIG_DIR, globalSettingsName);
        File applicationFile = new File(GlobalVars.CONFIG_DIR, applicationSettingsName);
        lastGlobalModified = modified(globalSettingsName);
        lastApplicationModified = modified(applicationSettingsName);
        lastGlobalLength = globalFile.exists() ? globalFile.length() : 0L;
        lastApplicationLength = applicationFile.exists() ? applicationFile.length() : 0L;
    }

    /**
     * 每 2 秒由 RuntimeStateService 调用: 文件 mtime 变了就重读一次.
     *
     * <p>这是 FileObserver 的兜底, 不依赖文件系统事件是否送达.
     */
    public void reloadIfChanged() {
        synchronized (ioLock) {
            long globalModified = modified(globalSettingsName);
            long applicationModified = modified(applicationSettingsName);
            File globalFile = new File(GlobalVars.CONFIG_DIR, globalSettingsName);
            File applicationFile = new File(GlobalVars.CONFIG_DIR, applicationSettingsName);
            long globalLength = globalFile.exists() ? globalFile.length() : 0L;
            long applicationLength = applicationFile.exists() ? applicationFile.length() : 0L;
            if (globalModified == lastGlobalModified && applicationModified == lastApplicationModified
                    && globalLength == lastGlobalLength && applicationLength == lastApplicationLength)
                return;

            boolean sameFailedSnapshot = globalModified == lastGlobalObservedModified
                    && applicationModified == lastApplicationObservedModified
                    && globalLength == lastGlobalObservedLength
                    && applicationLength == lastApplicationObservedLength;
            if (sameFailedSnapshot)
                return;
            lastGlobalObservedModified = globalModified;
            lastApplicationObservedModified = applicationModified;
            lastGlobalObservedLength = globalLength;
            lastApplicationObservedLength = applicationLength;

            Log.i("检测到配置文件变化 (mtime), 重新加载");
            if (readConfigInternal())
                rememberModified();
        }
    }

    /**
     * system_server 侧读取配置 (以 root 直接读写文件).
     *
     * <p>关键约定: 文件存在但内容不完整 / 解析失败时, **保留内存里上一次的配置**,
     * 绝不把默认值写回去. App 用 root 写 JSON 是截断后重写, 不是原子替换, 读到半截
     * 文件是很正常的, 直接重置会把用户配置冲掉.
     */
    public void readConfig() {
        synchronized (ioLock) {
            if (readConfigInternal())
                rememberModified();
        }
    }

    private boolean readConfigInternal() {
        boolean success = true;
        boolean globalMissing = false;
        boolean applicationMissing = false;
        try {
            File globalFile = new File(GlobalVars.CONFIG_DIR, globalSettingsName);
            if (!globalFile.exists()) {
                globalMissing = true;
                if (GlobalVars.globalSettings == null)
                    GlobalVars.globalSettings = new GlobalSettings();
            } else if (!applyGlobalSettings(RWUtils.readConfig(globalFile.getAbsolutePath()))) {
                Log.w("GlobalSettings.json 读取失败或内容不完整, 保留上一次的配置");
                success = false;
            }

            File applicationFile = new File(GlobalVars.CONFIG_DIR, applicationSettingsName);
            if (!applicationFile.exists()) {
                applicationMissing = true;
                if (GlobalVars.applicationSettings == null)
                    GlobalVars.applicationSettings = new ApplicationSettings();
            } else if (!applyApplicationSettings(RWUtils.readConfig(applicationFile.getAbsolutePath()))) {
                Log.w("ApplicationSettings.json 读取失败或内容不完整, 保留上一次的配置");
                success = false;
            }
        } catch (RuntimeException e) {
            Log.w("读取配置异常, 保留上一次的配置: " + e);
            success = false;
        }

        // 极端情况下 (首次启动且文件都读失败) 也要保证非 null, 避免调用方 NPE.
        if (GlobalVars.globalSettings == null)
            GlobalVars.globalSettings = new GlobalSettings();
        if (GlobalVars.applicationSettings == null)
            GlobalVars.applicationSettings = new ApplicationSettings();
        if (success && (globalMissing || applicationMissing)) {
            try {
                saveConfigInternal();
            } catch (RuntimeException e) {
                Log.w("创建默认配置文件失败: " + e);
                success = false;
            }
        }
        return success;
    }

    private boolean applyGlobalSettings(String json) {
        if (json == null)
            return false;
        try {
            GlobalSettings parsed = gson.fromJson(json, GlobalSettings.class);
            if (parsed == null)
                return false;
            GlobalVars.globalSettings = parsed;
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private boolean applyApplicationSettings(String json) {
        if (json == null)
            return false;
        try {
            ApplicationSettings parsed = gson.fromJson(json, ApplicationSettings.class);
            if (parsed == null)
                return false;
            GlobalVars.applicationSettings = parsed;
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    public void saveConfig() {
        synchronized (ioLock) {
            saveConfigInternal();
            if (new File(GlobalVars.CONFIG_DIR, globalSettingsName).exists()
                    && new File(GlobalVars.CONFIG_DIR, applicationSettingsName).exists())
                rememberModified();
        }
    }

    private void saveConfigInternal() {
        try {
            GlobalSettings globalSettings = GlobalVars.globalSettings;
            if (globalSettings != null) {
                String globalConfigStr = gson.toJson(GlobalVars.globalSettings);
                RWUtils.writeStringToFile(new File(GlobalVars.CONFIG_DIR, globalSettingsName), globalConfigStr);
            }
            ApplicationSettings applicationSettings = GlobalVars.applicationSettings;
            if (applicationSettings != null) {
                String applicationConfigStr = gson.toJson(GlobalVars.applicationSettings);
                RWUtils.writeStringToFile(new File(GlobalVars.CONFIG_DIR, applicationSettingsName), applicationConfigStr);
            }
        } catch (IOException e) {
            Log.e("Save Config", e);
        }
    }

    /**
     * App 进程侧读取配置 (通过 root shell 读).
     *
     * @return true 表示两个配置文件都存在且成功解析 (或至少成功读取到可用配置);
     * false 表示首次运行 (文件还没生成), 界面可以用默认值, 但应提示用户.
     */
    public boolean readConfigSU() {
        synchronized (ioLock) {
            return readConfigSUInternal();
        }
    }

    private boolean readConfigSUInternal() {
        boolean filesPresent = true;
        GlobalVars.configCorrupted = false;

        try {
            SuFile globalFile = new SuFile(GlobalVars.CONFIG_DIR, globalSettingsName);
            if (!globalFile.exists()) {
                filesPresent = false;
                if (GlobalVars.globalSettings == null)
                    GlobalVars.globalSettings = new GlobalSettings();
            } else if (!applyGlobalSettings(RWUtils.readConfig(globalFile))) {
                GlobalVars.configCorrupted = true;
                Log.w("App 读取 GlobalSettings.json 失败, 保留上一次的配置");
                if (GlobalVars.globalSettings == null) {
                    GlobalVars.globalSettings = new GlobalSettings();
                    filesPresent = false;
                }
            }

            SuFile applicationFile = new SuFile(GlobalVars.CONFIG_DIR, applicationSettingsName);
            if (!applicationFile.exists()) {
                filesPresent = false;
                if (GlobalVars.applicationSettings == null)
                    GlobalVars.applicationSettings = new ApplicationSettings();
            } else if (!applyApplicationSettings(RWUtils.readConfig(applicationFile))) {
                GlobalVars.configCorrupted = true;
                Log.w("App 读取 ApplicationSettings.json 失败, 保留上一次的配置");
                if (GlobalVars.applicationSettings == null) {
                    GlobalVars.applicationSettings = new ApplicationSettings();
                    filesPresent = false;
                }
            }
        } catch (RuntimeException e) {
            GlobalVars.configCorrupted = true;
            Log.w("App 读取配置异常, 保留上一次的配置: " + e);
        }

        if (GlobalVars.globalSettings == null) {
            GlobalVars.globalSettings = new GlobalSettings();
            filesPresent = false;
        }
        if (GlobalVars.applicationSettings == null) {
            GlobalVars.applicationSettings = new ApplicationSettings();
            filesPresent = false;
        }

        return filesPresent;
    }

    /**
     * App 进程侧保存配置 (root shell, 临时文件 + 原子替换).
     *
     * @return true 表示两个文件都写入并读回校验成功; false 表示写入失败 (调用方必须提示用户).
     */
    public boolean saveConfigSU() {
        synchronized (ioLock) {
            return saveConfigSUInternal();
        }
    }

    private boolean saveConfigSUInternal() {
        try {
            GlobalSettings globalSettings = GlobalVars.globalSettings;
            if (globalSettings != null) {
                String globalConfigStr = gson.toJson(GlobalVars.globalSettings);
                RWUtils.writeStringToFileSUAtomic(new SuFile(GlobalVars.CONFIG_DIR, globalSettingsName), globalConfigStr);
            }
            ApplicationSettings applicationSettings = GlobalVars.applicationSettings;
            if (applicationSettings != null) {
                String applicationConfigStr = gson.toJson(GlobalVars.applicationSettings);
                RWUtils.writeStringToFileSUAtomic(new SuFile(GlobalVars.CONFIG_DIR, applicationSettingsName), applicationConfigStr);
            }
            // 写入并读回校验成功后才清掉「损坏」标记.
            GlobalVars.configCorrupted = false;
            return true;
        } catch (IOException e) {
            Log.e("Save Config", e);
            return false;
        }
    }
}
