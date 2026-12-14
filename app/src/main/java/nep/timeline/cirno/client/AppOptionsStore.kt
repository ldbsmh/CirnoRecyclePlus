package nep.timeline.cirno.client

import android.os.Handler
import android.os.Looper
import nep.timeline.cirno.GlobalVars
import nep.timeline.cirno.configs.ConfigManager
import nep.timeline.cirno.configs.ConfigWriter
import nep.timeline.cirno.configs.checkers.AppConfigs
import nep.timeline.cirno.configs.settings.AppOptions
import nep.timeline.cirno.configs.settings.ApplicationSettings
import java.util.LinkedHashSet

/**
 * 单应用冻结选项的不可变快照 (Compose 只有不可变对象才能可靠触发重组).
 *
 * <p>默认值和 [AppOptions] 必须保持一致: 「冻结豁免」类开关默认关闭, 由用户自己在面板里打开.
 */
data class AppOptionsValue(
    val enabled: Boolean = true,
    val keepAudio: Boolean = false,
    val keepNetwork: Boolean = false,
    val keepAlarms: Boolean = false,
    val keepLocation: Boolean = false,
    val keepRecording: Boolean = false,
    val keepVpn: Boolean = false,
    val allowNetworkSpeedExemption: Boolean = false,
    val allowReclaim: Boolean = true,
    val wakeOnPush: Boolean = true,
    val wakeOnKernelNet: Boolean = false,
    val allowFreezeGoogle: Boolean = false,
    val freezeSystemApp: Boolean = false,
    val processMode: Int = AppOptions.PROCESS_MODE_ALL,
    val selected: Set<String> = emptySet(),
)

/**
 * App 侧的「单应用冻结选项」读写.
 *
 * <p>选项存在 `ApplicationSettings.json` 的 `appOptions` 字段里, 和主进程的配置热重载共用
 * 同一套机制 (写文件 -> system_server 的 ConfigFileObserver 2 秒内重载).
 *
 * <p>线程约定:
 * - 读: [read] 内部会拿 [ConfigWriter.LOCK], 保证不会和写线程的 Gson 序列化并发;
 * - 写: 一律通过 [ConfigWriter] 的单线程队列, 并且「修改内存对象」也放在队列里做,
 *   不在主线程直接改 `GlobalVars.applicationSettings` 里的集合 (否则会和序列化线程抢集合).
 */
object AppOptionsStore {
    private val mainHandler = Handler(Looper.getMainLooper())

    /** 从磁盘重新读一次配置 (走 root). 必须在 IO 线程调用. */
    fun load(): Boolean {
        return try {
            // 和写队列拿同一把锁: 队列里可能已经改了内存、正等着落盘, 这里读旧文件会把它覆盖掉.
            synchronized(ConfigWriter.LOCK) {
                ConfigManager.manager.readConfigSU()
            }
        } catch (t: Throwable) {
            false
        }
    }

    /** 读取应用选项快照; 没有配置时返回默认值 (不会写入). */
    fun read(packageName: String, userId: Int): AppOptionsValue {
        synchronized(ConfigWriter.LOCK) {
            val options = getOrCreate(packageName, userId)
            options.sanitize()
            return AppOptionsValue(
                enabled = options.enabled,
                keepAudio = options.keepAudio,
                keepNetwork = options.keepNetwork,
                keepAlarms = options.keepAlarms,
                keepLocation = options.keepLocation,
                keepRecording = options.keepRecording,
                keepVpn = options.keepVpn,
                allowNetworkSpeedExemption = options.allowNetworkSpeedExemption,
                allowReclaim = options.allowReclaim,
                wakeOnPush = options.wakeOnPush,
                wakeOnKernelNet = options.wakeOnKernelNet,
                allowFreezeGoogle = options.allowFreezeGoogle,
                freezeSystemApp = options.freezeSystemApp,
                processMode = options.processMode,
                selected = options.selected().toSet(),
            )
        }
    }

    /** 是否白名单 (白名单应用完全不冻结、也不参与内存回收). */
    fun isWhite(packageName: String, userId: Int): Boolean = AppConfigs.isWhiteApp(packageName, userId)

    /**
     * 修改应用选项并保存.
     *
     * <p>修改动作在写队列线程里执行, 不会和序列化并发; [onResult] 在主线程回调.
     */
    fun update(
        packageName: String,
        userId: Int,
        block: (AppOptions) -> Unit,
        onResult: ((Boolean) -> Unit)? = null,
    ) {
        ConfigWriter.submit {
            val ok = try {
                val options = getOrCreate(packageName, userId)
                block(options)
                options.sanitize()
                ConfigManager.manager.saveConfigSU()
            } catch (t: Throwable) {
                false
            }
            if (onResult != null)
                mainHandler.post { onResult(ok) }
        }
    }

    /**
     * 只把 [new] 相比 [old] 真正变化的字段写回配置 (差量写入).
     *
     * <p>为什么不用 [update] 的整份快照覆盖: 用户快速连点多个开关时, 写队列里可能有多个
     * 排队任务; 后入队的任务若把「点击那一刻的整份快照」写回, 会把中间已保存的其它字段
     * 改回旧值. 差量写入只改这一个字段, 与队列顺序无关, 不会互相覆盖.
     */
    fun updateField(
        packageName: String,
        userId: Int,
        new: AppOptionsValue,
        old: AppOptionsValue,
        onResult: ((Boolean) -> Unit)? = null,
    ) {
        ConfigWriter.submit {
            val ok = try {
                val options = getOrCreate(packageName, userId)
                if (new.enabled != old.enabled) options.enabled = new.enabled
                if (new.keepAudio != old.keepAudio) options.keepAudio = new.keepAudio
                if (new.keepNetwork != old.keepNetwork) options.keepNetwork = new.keepNetwork
                if (new.keepAlarms != old.keepAlarms) options.keepAlarms = new.keepAlarms
                if (new.keepLocation != old.keepLocation) options.keepLocation = new.keepLocation
                if (new.keepRecording != old.keepRecording) options.keepRecording = new.keepRecording
                if (new.keepVpn != old.keepVpn) options.keepVpn = new.keepVpn
                if (new.allowNetworkSpeedExemption != old.allowNetworkSpeedExemption) options.allowNetworkSpeedExemption = new.allowNetworkSpeedExemption
                if (new.allowReclaim != old.allowReclaim) options.allowReclaim = new.allowReclaim
                if (new.wakeOnPush != old.wakeOnPush) options.wakeOnPush = new.wakeOnPush
                if (new.wakeOnKernelNet != old.wakeOnKernelNet) options.wakeOnKernelNet = new.wakeOnKernelNet
                if (new.allowFreezeGoogle != old.allowFreezeGoogle) options.allowFreezeGoogle = new.allowFreezeGoogle
                if (new.freezeSystemApp != old.freezeSystemApp) options.freezeSystemApp = new.freezeSystemApp
                if (new.processMode != old.processMode) options.processMode = new.processMode
                if (new.selected != old.selected) options.selectedProcesses = LinkedHashSet(new.selected)
                options.sanitize()
                ConfigManager.manager.saveConfigSU()
            } catch (t: Throwable) {
                false
            }
            if (onResult != null)
                mainHandler.post { onResult(ok) }
        }
    }

    /** 修改白名单并保存.
     *
     * @param onResult (是否有变化, 是否保存成功), 在主线程回调
     */
    fun setWhite(
        packageName: String,
        userId: Int,
        white: Boolean,
        onResult: ((changed: Boolean, saved: Boolean) -> Unit)? = null,
    ) {
        ConfigWriter.submit {
            var changed = false
            val ok = try {
                val settings = GlobalVars.applicationSettings
                    ?: ApplicationSettings().also { GlobalVars.applicationSettings = it }
                if (settings.whiteApps == null)
                    settings.whiteApps = LinkedHashSet()

                val key = AppConfigs.key(packageName, userId)
                if (white) {
                    // 精确项优先; 同时去掉可能存在的「单用户排除」标记.
                    val a = settings.whiteApps.add(key)
                    val b = settings.whiteApps.remove("#!" + key)
                    changed = a || b
                } else {
                    val removed = settings.whiteApps.remove(key)
                    // 裸包名白名单 (`pkg`) 对所有用户生效: 手写 JSON 配了全局白名单时,
                    // 给单个用户关掉不能删裸包名 (会连其它用户一起关), 所以保留裸包名,
                    // 另写一条 `#!pkg#userId` 排除标记, AppConfigs.isWhiteApp 里优先识别它.
                    val bare = settings.whiteApps.contains(packageName)
                    if (bare) {
                        val exclude = "#!" + key
                        changed = settings.whiteApps.add(exclude) || removed
                    } else {
                        changed = removed
                    }
                }
                if (changed) ConfigManager.manager.saveConfigSU() else true
            } catch (t: Throwable) {
                false
            }
            if (onResult != null)
                mainHandler.post { onResult(changed, ok) }
        }
    }

    /**
     * 修改「强制保护 / 强制忽略保护规则」并保存.
     *
     * <p>两个列表共用同一条写队列; key 统一用 `packageName#userId` (读取时也兼容只写包名).
     * 「强制忽略」是 map 布尔: 写 true 才生效, 删掉这条 = 恢复默认保护.
     *
     * @param onResult 是否保存成功, 在主线程回调
     */
    fun setExtraRule(
        packageName: String,
        userId: Int,
        protect: Boolean,
        forceFreeze: Boolean,
        onResult: ((Boolean) -> Unit)? = null,
    ) {
        ConfigWriter.submit {
            val ok = try {
                val settings = GlobalVars.applicationSettings
                    ?: ApplicationSettings().also { GlobalVars.applicationSettings = it }
                if (settings.extraProtectedApps == null)
                    settings.extraProtectedApps = LinkedHashSet()
                if (settings.extraFreezeAllowedApps == null)
                    settings.extraFreezeAllowedApps = LinkedHashMap()

                val key = AppConfigs.key(packageName, userId)
                if (protect) settings.extraProtectedApps.add(key) else settings.extraProtectedApps.remove(key)
                if (forceFreeze)
                    settings.extraFreezeAllowedApps[key] = true
                else
                    settings.extraFreezeAllowedApps.remove(key)
                ConfigManager.manager.saveConfigSU()
            } catch (t: Throwable) {
                false
            }
            if (onResult != null)
                mainHandler.post { onResult(ok) }
        }
    }

    /** 清空所有「强制保护 / 强制忽略保护规则」自定义规则 (回到纯内置规则). */
    fun clearExtraRules(onResult: ((Boolean) -> Unit)? = null) {
        ConfigWriter.submit {
            val ok = try {
                val settings = GlobalVars.applicationSettings
                    ?: ApplicationSettings().also { GlobalVars.applicationSettings = it }
                settings.extraProtectedApps = LinkedHashSet()
                settings.extraFreezeAllowedApps = LinkedHashMap()
                ConfigManager.manager.saveConfigSU()
            } catch (t: Throwable) {
                false
            }
            if (onResult != null)
                mainHandler.post { onResult(ok) }
        }
    }

    /** 当前自定义规则数量: (强制保护, 强制忽略保护规则). */
    fun extraRuleStats(): Pair<Int, Int> {
        val settings = GlobalVars.applicationSettings ?: return 0 to 0
        return (settings.extraProtectedApps?.size ?: 0) to (settings.extraFreezeAllowedApps?.size ?: 0)
    }

    /**
     * 取应用选项对象 (只在写队列线程 / 持锁读时使用).
     *
     * <p>没有配置时会创建一份默认选项放进 map; 直接调用会修改共享配置对象, 必须持锁.
     */
    private fun getOrCreate(packageName: String, userId: Int): AppOptions {
        val settings = GlobalVars.applicationSettings
            ?: ApplicationSettings().also { GlobalVars.applicationSettings = it }

        if (settings.appOptions == null)
            settings.appOptions = LinkedHashMap()

        // 精确的 `包名#userId` 优先; 没有时再看裸 `包名` 的统一配置 (手写 JSON 对所有用户生效,
        // 和 AppConfigs.getOptions 的「精确优先于裸包名」一致), 都没有才新建默认项.
        val key = AppConfigs.key(packageName, userId)
        settings.appOptions[key]?.let { return it }
        settings.appOptions[packageName]?.let { return it }
        return settings.appOptions.getOrPut(key) { AppOptions() }
    }
}
