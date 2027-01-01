package nep.timeline.cirno.screen

import android.content.pm.PackageManager
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nep.timeline.cirno.CommonConstants
import nep.timeline.cirno.client.AppOptionsStore
import nep.timeline.cirno.client.AppOptionsValue
import nep.timeline.cirno.client.AppPrefs
import nep.timeline.cirno.client.ProcessCatalog
import nep.timeline.cirno.client.RuntimeClient
import nep.timeline.cirno.configs.checkers.AppConfigs
import nep.timeline.cirno.configs.settings.AppOptions
import nep.timeline.cirno.runtime.AppRuntimeState
import nep.timeline.cirno.runtime.RuntimeAction
import nep.timeline.cirno.runtime.RuntimeState
import nep.timeline.cirno.utils.PKGUtils
import nep.timeline.cirno.utils.SystemAppGuard
import java.util.LinkedHashSet
import java.util.concurrent.ConcurrentHashMap

/**
 * 单应用的冻结设置面板.
 *
 * <p>两个入口共用同一份内容:
 * - 首页长按应用 -> 底部弹出面板 ([nep.timeline.cirno.screen.MainScreen]);
 * - 首页点击应用 -> 应用详情页 ([nep.timeline.cirno.screen.ApplicationScreen]).
 *
 * <p>包含:
 * - 实时冻结状态 (已冻结 / 部分冻结 / 运行中 / 未运行);
 * - 冻结选项: 参与自动冻结、播放音频时是否冻结、保留网络 / 定位 / 录音 / VPN、
 *   保留闹钟、允许内存回收、网速豁免;
 * - 进程级规则: 全部冻结 / 只冻结选中进程 / 排除选中进程;
 * - 进程列表: 每个进程的 pid、冻结状态, 并可以手动冻结 / 解冻单个进程.
 */

/** 把界面快照写回配置对象 (由 AppOptionsStore 在写队列线程里调用, 不在主线程改共享集合). */
private fun AppOptionsValue.applyTo(options: AppOptions) {
    options.enabled = enabled
    options.keepAudio = keepAudio
    options.keepNetwork = keepNetwork
    options.keepAlarms = keepAlarms
    options.keepLocation = keepLocation
    options.keepRecording = keepRecording
    options.keepVpn = keepVpn
    options.allowNetworkSpeedExemption = allowNetworkSpeedExemption
    options.allowReclaim = allowReclaim
    options.wakeOnPush = wakeOnPush
    options.allowFreezeGoogle = allowFreezeGoogle
    options.freezeSystemApp = freezeSystemApp
    options.processMode = processMode
    options.selectedProcesses = LinkedHashSet(selected)
}

/** 读取结果: 配置文件是否已经生成 + 当前选项 + 是否白名单 + 保护规则状态. */
private data class AppSettingsLoad(
    val configReady: Boolean,
    val options: AppOptionsValue,
    val white: Boolean,
    /** 是否命中内置白名单 (CommonConstants.whiteApps). */
    val builtinProtected: Boolean = false,
    /** 用户是否强制保护了这个应用. */
    val extraProtected: Boolean = false,
    /** 用户是否手写了「强制忽略保护规则」(允许冻结). */
    val forceFreeze: Boolean = false,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppSettingsContent(
    appName: String,
    packageName: String,
    userId: Int,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var loaded by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var optionsUi by remember { mutableStateOf<AppOptionsValue?>(null) }
    var white by remember { mutableStateOf(false) }
    // 保护规则状态 (v2.0.3): 内置白名单命中 / 用户强制保护 / 手写的强制忽略规则.
    var builtinProtected by remember { mutableStateOf(false) }
    var extraProtected by remember { mutableStateOf(false) }
    var forceFreeze by remember { mutableStateOf(false) }
    // 打开「强制忽略保护规则」时的二次确认 (会连硬保护名单一起放开).
    var showForceConfirm by remember { mutableStateOf(false) }
    var runtime by remember { mutableStateOf<RuntimeState?>(null) }
    // 配置文件还没生成时仍然允许修改 (保存会创建一份新配置), 只给个提示.
    var configReady by remember { mutableStateOf(true) }
    // 配置损坏时锁住写入: 和内存设置页保持一致, 避免把还能手工修复的配置覆盖成默认值.
    var writesLocked by remember { mutableStateOf(false) }
    // 「冻结选项」折叠状态: 默认收起, rememberSaveable 保证切页面 / 旋转 / 返回后不重置.
    var freezeOptionsExpanded by rememberSaveable(packageName) { mutableStateOf(false) }

    fun toast(message: String) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }

    // 读配置 (要走 root, 放 IO 线程).
    LaunchedEffect(packageName, userId) {
        val result = withContext(Dispatchers.IO) {
            runCatching {
                if (!com.topjohnwu.superuser.Shell.getShell().isRoot) {
                    null
                } else {
                    val configReady = AppOptionsStore.load()
                    AppSettingsLoad(
                        configReady = configReady,
                        options = AppOptionsStore.read(packageName, userId),
                        white = AppOptionsStore.isWhite(packageName, userId),
                        builtinProtected = AppConfigs.isBuiltinWhitelisted(packageName),
                        extraProtected = AppConfigs.isExtraProtected(packageName, userId),
                        forceFreeze = AppConfigs.isForceFreeze(packageName, userId),
                    )
                }
            }.getOrNull()
        }
        if (result == null) {
            loadError = "读取配置失败: 需要 root 权限 (请在 Magisk / KernelSU / APatch 里授权)"
            loaded = false
        } else {
            optionsUi = result.options
            white = result.white
            builtinProtected = result.builtinProtected
            extraProtected = result.extraProtected
            forceFreeze = result.forceFreeze
            configReady = result.configReady
            writesLocked = nep.timeline.cirno.GlobalVars.configCorrupted
            loaded = true
            loadError = null
        }
    }

    // 冻结状态每 2 秒刷新一次: 手动冻结 / 自动冻结后界面都能马上看到变化.
    // 只在界面前台 (RESUMED) 时轮询: 退到后台就停, 避免持续走 root shell 耗电.
    LaunchedEffect(packageName, userId) {
        val lifecycleOwner = context as? androidx.lifecycle.LifecycleOwner ?: return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                runtime = withContext(Dispatchers.IO) {
                    runCatching { RuntimeClient.loadState() }.getOrNull()
                }
                delay(2000)
            }
        }
    }

    // 系统应用: 面板里多给一个「允许冻结此系统应用」的放行开关 (默认关闭).
    // 判断走 PKGUtils.isSystemApp: 有些 OEM 预装包只装在 /product 分区, 没有 FLAG_SYSTEM,
    // 只按 flags 判断会漏掉 (超级小爱这类就是).
    val isSystemPackage = remember(packageName) {
        runCatching {
            PKGUtils.isSystemApp(context.packageManager.getApplicationInfo(packageName, 0))
        }.getOrDefault(false)
    }

    // 硬保护名单里的系统关键组件 (SystemUI / 设置 / 电话 / 内容提供者…):
    // 默认不放行; v2.0.3 起可以在面板里用「强制忽略保护规则」显式放开 (android 自身除外).
    val systemHardBlocked = remember(packageName) {
        SystemAppGuard.isHardBlocked(packageName)
    }

    // 连强制忽略规则也放不开的包 (目前只有 android / system_server 自身).
    val neverFreezable = remember(packageName) {
        SystemAppGuard.isNeverFreezable(packageName)
    }

    val uiRunning = runtime != null

    /** 保存修改: 先更新界面快照, 修改动作交给写队列线程执行 (避免和序列化并发). */
    fun update(block: (AppOptionsValue) -> AppOptionsValue) {
        if (writesLocked) {
            toast("配置文件损坏，写入已锁定；请先到内存设置页确认覆盖")
            return
        }
        val old = optionsUi ?: return
        val new = block(old)
        if (new == old)
            return
        optionsUi = new
        // 写入队列持有的是「只有这一个字段变了」的差量: 不能用整个 new 快照覆盖,
        // 否则用户连点多个开关时, 前一个写入任务会把后面刚点到的新状态用旧值覆盖回去.
        AppOptionsStore.updateField(packageName, userId, new, old) { ok ->
            if (!ok)
                toast("保存失败: 请检查 root 权限或查看日志")
        }
    }

    /**
     * 下发一次手动操作 (冻结 / 解冻). 结果由 system_server 写回状态文件, 这里延迟刷新.
     *
     * @param startTime 进程启动时间, 用于校验 pid 没有被复用; 应用级操作传 -1
     */
    fun sendAction(type: String, pid: Int = 0, startTime: Long = -1L) {
        if (!loaded) {
            toast("配置还没有读取完成")
            return
        }
        scope.launch {
            val seq = withContext(Dispatchers.IO) {
                val action = RuntimeAction().apply {
                    this.type = type
                    this.packageName = packageName
                    this.userId = userId
                    this.pid = pid
                    this.startTime = startTime
                }
                RuntimeClient.sendActions(listOf(action), runtime?.lastActionSeq ?: 0L)
            }
            if (seq == null) {
                toast("操作发送失败: 需要 root 权限, 或模块没有在运行")
                return@launch
            }
            toast("操作已发送, 正在执行…")
            delay(2600)
            runtime = withContext(Dispatchers.IO) {
                runCatching { RuntimeClient.loadState() }.getOrNull()
            }
            val state = runtime
            val message = state?.lastActionMessage
            // 只显示「自己这一批」的执行结果, 避免别的面板的操作结果被张冠李戴.
            if (state != null && !message.isNullOrBlank() && state.lastActionAtMs > 0L &&
                state.lastActionSeq >= seq &&
                System.currentTimeMillis() - state.lastActionAtMs < 20_000L
            ) {
                toast(message)
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // ------------------------------------------------------------------
        // 标题 / 状态
        // ------------------------------------------------------------------
        Card(modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = appName,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = (if (userId == 0) "" else "$userId#") + packageName,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.size(8.dp))
                AppStatusLine(appState = RuntimeClient.findApp(runtime, packageName, userId), moduleAlive = uiRunning)
                if (!uiRunning) {
                    Spacer(Modifier.size(4.dp))
                    Text(
                        text = if (runtime == null) {
                            "读取不到运行状态: 确认 LSPosed 里已启用本模块并重启过; 状态文件: /data/misc/CirnoRecycle/RuntimeState.json"
                        } else {
                            ""
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                val state = runtime
                val message = state?.lastActionMessage
                if (state != null && !message.isNullOrBlank() && state.lastActionAtMs > 0L &&
                    System.currentTimeMillis() - state.lastActionAtMs < 20_000L
                ) {
                    Spacer(Modifier.size(6.dp))
                    Text(
                        text = "最近操作: $message",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }

        loadError?.let {
            Card(modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large) {
                Text(
                    text = it,
                    modifier = Modifier.padding(16.dp),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }

        if (writesLocked) {
            Card(modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "配置文件解析失败，写入已锁定",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.titleSmall
                    )
                    Text(
                        text = "为避免把可能还能手工修复的配置覆盖掉，这里暂时不能修改。确认要覆盖时，请先到「内存回收设置」页点「仍要写入（覆盖损坏的配置）」。",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }

        if (loaded && !configReady && !writesLocked) {
            Card(modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large) {
                Text(
                    text = "配置文件还没有生成（模块可能还没在 system_server 里运行）。现在修改会创建一份新配置。",
                    modifier = Modifier.padding(16.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        if (!loaded) {
            Card(modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(12.dp))
                    Text("正在读取配置…", style = MaterialTheme.typography.bodyMedium)
                }
            }
            return@Column
        }

        val current = optionsUi ?: return@Column
        // Google 服务未放行时, 「参与自动冻结」开关没有实际效果, 置灰避免误解.
        // 手写了「强制忽略保护规则」时 Google 保护同样被跳过, 不再置灰.
        val googleProtected = CommonConstants.isGoogleFamily(packageName) &&
            !current.allowFreezeGoogle && !forceFreeze

        /** 开关「参与自动冻结」的公共逻辑. */
        fun setAutoFreeze(value: Boolean) {
            val wasEnabled = current.enabled
            update { it.copy(enabled = value) }
            // 关掉自动冻结后, 如果应用当前正被冻着, 要主动解冻一次:
            // 否则它会一直冻着, 而 Binder / 广播唤醒路径都要等配置生效才能解冻.
            if (!value && wasEnabled)
                sendAction(RuntimeAction.TYPE_THAW_APP)
        }

        // ------------------------------------------------------------------
        // 自动冻结总开关 (始终可见, 不随「冻结选项」折叠)
        // ------------------------------------------------------------------
        AppSectionCard("自动冻结") {
            // Google 服务 (GMS / GSF / Play 商店等) 默认受保护, 否则冻结后会切断 FCM 推送.
            // 不使用 FCM 的用户可以在这里单独放行这个应用, 再用下面的开关决定是否自动冻结.
            if (CommonConstants.isGoogleFamily(packageName)) {
                AppSwitchRow(
                    title = "允许冻结 Google 服务",
                    subtitle = if (forceFreeze)
                        "已由「强制忽略保护规则」放开。"
                    else
                        "默认关闭以保护 FCM 推送。不使用谷歌推送时可以打开；打开后会解除保护并参与自动冻结，关闭时会恢复保护并解冻。",
                    checked = current.allowFreezeGoogle || forceFreeze,
                    onCheckedChange = { value ->
                        val wasAllowed = current.allowFreezeGoogle
                        update {
                            if (value) {
                                // 放行保护, 同时打开「参与自动冻结」: 这个开关本身就是要冻结它.
                                it.copy(allowFreezeGoogle = true, enabled = true)
                            } else {
                                it.copy(allowFreezeGoogle = false)
                            }
                        }
                        // 关闭保护时如果应用正被冻着, 主动解冻一次, 避免一直卡在冻结状态.
                        if (!value && wasAllowed)
                            sendAction(RuntimeAction.TYPE_THAW_APP)
                    },
                    enabled = !forceFreeze,
                )
                HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))
            }
            AppSwitchRow(
                title = "参与自动冻结",
                subtitle = if (googleProtected)
                    "Google 服务当前受保护, 先打开上面的「允许冻结 Google 服务」"
                else
                    "关闭后这个应用永远不会被冻结 (仍然可以被内存回收)",
                checked = current.enabled,
                onCheckedChange = { value -> setAutoFreeze(value) },
                enabled = !googleProtected
            )
            if (isSystemPackage && !systemHardBlocked) {
                // 普通系统应用 (非硬保护): 面板里给显式放行入口.
                // 硬保护名单里的包只能通过下面的「强制忽略保护规则」放开, 所以这里不显示.
                AppSwitchRow(
                    title = "允许冻结此系统应用（高危）",
                    subtitle = if (forceFreeze)
                        "已由「强制忽略保护规则」放开。"
                    else
                        "系统应用默认不冻结。打开后它才会参与自动冻结；" +
                            "SystemUI / 设置 / 内容提供者等关键组件仍需「强制忽略保护规则」。",
                    checked = current.freezeSystemApp || forceFreeze,
                    onCheckedChange = { value ->
                        update { if (value) it.copy(freezeSystemApp = true, enabled = true) else it.copy(freezeSystemApp = false) }
                    },
                    enabled = !forceFreeze && !neverFreezable,
                )
            }

            // ------------------------------------------------------------------
            // 保护规则 (v2.0.3 起): 装完之后也能改内置规则, 不用重编 APK.
            // 「强制忽略保护规则」= 手写 extraFreezeAllowedApps[包名] = true,
            // 打开后会连硬保护名单一起放开 (只影响冻结, 不影响内存回收).
            // ------------------------------------------------------------------
            HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))
            AppSwitchRow(
                title = "强制保护此应用",
                subtitle = "打开后永不自动 / 手动冻结, 也不参与内存回收 —— 用来保护内置规则没覆盖到的应用",
                checked = extraProtected,
                onCheckedChange = { value ->
                    extraProtected = value
                    AppOptionsStore.setExtraRule(
                        packageName, userId,
                        protect = value, forceFreeze = forceFreeze,
                    ) { ok ->
                        if (!ok) {
                            extraProtected = !value
                            toast("保存失败: 请检查 root 权限")
                        }
                    }
                    // 刚保护起来时如果它正被冻着, 主动解冻一次.
                    if (value) sendAction(RuntimeAction.TYPE_THAW_APP)
                },
            )
            AppSwitchRow(
                title = "强制忽略保护规则（允许冻结）",
                subtitle = when {
                    neverFreezable ->
                        "android 是 system_server 自身，冻住它等于把模块和系统服务一起冻死，无法放开。"
                    forceFreeze ->
                        "已跳过所有「不许冻结」规则（含硬保护名单）。只影响冻结，回收保护仍然有效。"
                    else ->
                        "打开后跳过内置白名单 / 系统应用 / Google / 代理 / 文件选择器 / 硬保护名单等" +
                            "所有保护规则；只影响冻结，不影响内存回收。"
                },
                checked = forceFreeze,
                onCheckedChange = { value ->
                    if (value) {
                        showForceConfirm = true
                    } else {
                        forceFreeze = false
                        AppOptionsStore.setExtraRule(
                            packageName, userId,
                            protect = extraProtected, forceFreeze = false,
                        ) { ok ->
                            if (!ok) {
                                forceFreeze = true
                                toast("保存失败: 请检查 root 权限")
                            }
                        }
                    }
                },
                enabled = !neverFreezable,
            )
        }

        if (showForceConfirm) {
            AlertDialog(
                onDismissRequest = { showForceConfirm = false },
                title = { Text("强制忽略所有保护规则？") },
                text = {
                    Text(
                        "这会跳过这个应用的所有「不许冻结」判断，包括内置白名单、系统应用保护、" +
                            "Google 保护、代理 / 文件选择器保护，以及硬保护名单" +
                            "（SystemUI / 设置 / 电话 / 内容提供者 / 桌面）。\n\n" +
                            "只影响冻结，不影响内存回收；但 SystemUI / 桌面这类进程被冻住后可能" +
                            "黑屏、无法切换应用，通常只能重启恢复。只有 android 自身永远不能放开。\n\n" +
                            "确定要放开吗？",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        showForceConfirm = false
                        forceFreeze = true
                        AppOptionsStore.setExtraRule(
                            packageName, userId,
                            protect = extraProtected, forceFreeze = true,
                        ) { ok ->
                            if (!ok) {
                                forceFreeze = false
                                toast("保存失败: 请检查 root 权限")
                            }
                        }
                    }) { Text("仍然放开") }
                },
                dismissButton = {
                    TextButton(onClick = { showForceConfirm = false }) { Text("取消") }
                },
            )
        }

        // 其余豁免类开关收进可折叠的「冻结选项」: 默认收起, 标题右侧显示「已启用 N 项」,
        // 折叠状态下也能看出配置有没有生效 (非默认项在摘要里点名).
        AppCollapsibleSectionCard(
            title = "冻结选项",
            summary = freezeOptionsSummary(current, white),
            expanded = freezeOptionsExpanded,
            onToggle = { freezeOptionsExpanded = !freezeOptionsExpanded },
        ) {
            AppSwitchRow(
                title = "后台播放音频时不冻结",
                subtitle = "默认关闭. 打开后正在放歌 / 放视频时不会被冻结, 关着时正在播放也可能被冻结",
                checked = current.keepAudio,
                onCheckedChange = { value -> update { it.copy(keepAudio = value) } }
            )
            AppSwitchRow(
                title = "正在使用定位时不冻结",
                subtitle = "默认关闭. 打开后导航 / 轨迹记录 / 运动类应用在使用定位时不会被冻结",
                checked = current.keepLocation,
                onCheckedChange = { value -> update { it.copy(keepLocation = value) } }
            )
            AppSwitchRow(
                title = "正在录音时不冻结",
                subtitle = "默认关闭. 打开后录音机 / 通话录音在录音时不会被冻结",
                checked = current.keepRecording,
                onCheckedChange = { value -> update { it.copy(keepRecording = value) } }
            )
            AppSwitchRow(
                title = "正在使用 VPN 时不冻结",
                subtitle = "默认关闭. 打开后正在提供 VPN 服务的应用不会被冻结",
                checked = current.keepVpn,
                onCheckedChange = { value -> update { it.copy(keepVpn = value) } }
            )
            AppSwitchRow(
                title = "冻结时保留网络连接",
                subtitle = "默认关闭. Android 15 及以下冻结时会断掉该应用的网络; 打开后跳过, 代理 / 长连接类应用建议打开",
                checked = current.keepNetwork,
                onCheckedChange = { value -> update { it.copy(keepNetwork = value) } }
            )
            AppSwitchRow(
                title = "冻结时保留闹钟",
                subtitle = "默认会移除冻结应用的闹钟; 推送类应用可以打开保留",
                checked = current.keepAlarms,
                onCheckedChange = { value -> update { it.copy(keepAlarms = value) } }
            )
            AppSwitchRow(
                title = "后台网速高时不冻结",
                subtitle = "默认关闭. 打开后后台下载 / 上传速度超过设置页的全局阈值时跳过冻结; 阈值设为 0 等于关闭",
                checked = current.allowNetworkSpeedExemption,
                onCheckedChange = { value -> update { it.copy(allowNetworkSpeedExemption = value) } }
            )
            AppSwitchRow(
                title = "允许内存回收",
                subtitle = "关闭后内存回收模块不会回收这个应用的内存",
                checked = current.allowReclaim,
                onCheckedChange = { value -> update { it.copy(allowReclaim = value) } }
            )
            AppSwitchRow(
                title = "收到推送时解冻",
                subtitle = "收到 FCM / 厂商推送广播时先解冻这个应用 15 秒处理消息，之后再冻结",
                checked = current.wakeOnPush,
                onCheckedChange = { value -> update { it.copy(wakeOnPush = value) } }
            )
            AppSwitchRow(
                title = "ReKernel-X 网络包唤醒（实验）",
                subtitle = "需要同时打开「收到推送时解冻」和 ReKernel-X 内核模块。开启后该应用被冻结时，只要收到入站网络包（含心跳 / ACK）就解冻 15 秒；默认关，只给确实靠长连接收消息的应用开",
                checked = current.wakeOnKernelNet,
                onCheckedChange = { value -> update { it.copy(wakeOnKernelNet = value) } }
            )
            AppSwitchRow(
                title = "白名单",
                subtitle = "v1.2.3 起白名单是绝对保护：整个应用（含所有子进程）都不会被自动或手动冻结，也不参与内存回收。",
                checked = white,
                onCheckedChange = { value ->
                    if (writesLocked) {
                        toast("配置文件损坏，写入已锁定；请先到内存设置页确认覆盖")
                    } else {
                        white = value
                        AppOptionsStore.setWhite(packageName, userId, value) { changed, saved ->
                            if (!changed && white == value)
                                white = !value
                            if (!saved)
                                toast("保存失败: 请检查 root 权限")
                            else if (!changed)
                                toast("白名单没有变化")
                            else if (value)
                                sendAction(RuntimeAction.TYPE_THAW_APP)
                        }
                    }
                }
            )
        }

        // ------------------------------------------------------------------
        // 进程级规则 + 进程列表
        // ------------------------------------------------------------------
        val appState = RuntimeClient.findApp(runtime, packageName, userId)

        // 进程列表 = 「PackageManager 里声明的进程」∪「当前活着的进程」:
        // 用户经常需要给一个还没启动的子进程 (例如微信 :push) 预先设规则, 只列运行中的进程不够用.
        // 查询 PackageManager 可能在低端机上卡主线程, 放到 IO 线程做; 先显示主进程.
        val packageManager = context.packageManager
        var declaredProcesses by remember(packageName) {
            mutableStateOf(listOf(packageName))
        }
        LaunchedEffect(packageName) {
            declaredProcesses = withContext(Dispatchers.IO) {
                runCatching { ProcessCatalog.declaredProcesses(packageManager, packageName) }
                    .getOrDefault(listOf(packageName))
            }
        }
        val showInactive = AppPrefs.showInactiveProcesses
        val processRows = remember(appState, declaredProcesses, showInactive) {
            buildProcessRows(appState, declaredProcesses, showInactive, packageName)
        }

        AppSectionCard("自定义进程冻结") {
            Text(
                text = "自动冻结这个应用时冻结哪些进程. 手动冻结 / 解冻在下面的进程列表里点.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (white) {
                Spacer(Modifier.size(6.dp))
                Text(
                    text = "白名单是绝对保护：整个应用（含所有子进程）都不会被自动或手动冻结，也不参与内存回收。下面的进程规则暂时不生效。",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFF4CAF50)
                )
            }
            Spacer(Modifier.size(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = current.processMode == AppOptions.PROCESS_MODE_ALL,
                    onClick = { update { it.copy(processMode = AppOptions.PROCESS_MODE_ALL) } },
                    label = { Text("全部进程") },
                    enabled = !white
                )
                FilterChip(
                    selected = current.processMode == AppOptions.PROCESS_MODE_ONLY,
                    onClick = { update { it.copy(processMode = AppOptions.PROCESS_MODE_ONLY) } },
                    label = { Text("只冻选中") },
                    enabled = !white
                )
                FilterChip(
                    selected = current.processMode == AppOptions.PROCESS_MODE_EXCEPT,
                    onClick = { update { it.copy(processMode = AppOptions.PROCESS_MODE_EXCEPT) } },
                    label = { Text("排除选中") },
                    enabled = !white
                )
            }
            Spacer(Modifier.size(4.dp))
            Text(
                text = when (current.processMode) {
                    AppOptions.PROCESS_MODE_ONLY -> "只冻结下面勾选的进程, 其余进程保持运行."
                    AppOptions.PROCESS_MODE_EXCEPT -> "冻结除下面勾选以外的所有进程."
                    else -> "冻结该应用的全部进程."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = if (showInactive) "进程列表（含未运行）" else "进程列表（仅运行中）",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = {
                    scope.launch {
                        runtime = withContext(Dispatchers.IO) {
                            runCatching { RuntimeClient.loadState() }.getOrNull()
                        }
                    }
                }) {
                    Text("刷新")
                }
            }
            Text(
                text = if (showInactive) {
                    "列出应用声明的全部进程; 没运行的进程也能勾选规则, 等它启动后按规则冻结."
                } else {
                    "只显示当前运行的进程. 可以在设置页打开「显示未运行进程」."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (runtime == null) {
                Spacer(Modifier.size(4.dp))
                Text(
                    text = "读取不到运行状态 (模块没有在运行), 下面只显示已声明的进程, 无法手动冻结.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Spacer(Modifier.size(6.dp))
            if (processRows.isEmpty()) {
                Text(
                    text = "没有可显示的进程",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    processRows.forEach { row ->
                        AppProcessRow(
                            packageName = packageName,
                            row = row,
                            selected = current.selected.contains(row.name),
                            canManualFreeze = row.running && appState?.visible != true && !white,
                            isWhiteApp = white,
                            onSelectedChange = { checked ->
                                update {
                                    val set = if (checked) it.selected + row.name else it.selected - row.name
                                    it.copy(selected = set)
                                }
                            },
                            onFreeze = {
                                if (row.running)
                                    sendAction(
                                        RuntimeAction.TYPE_FREEZE_PID,
                                        row.pid,
                                        startTimeOf(appState, row.name)
                                    )
                            },
                            onThaw = {
                                if (row.running)
                                    sendAction(
                                        RuntimeAction.TYPE_THAW_PID,
                                        row.pid,
                                        startTimeOf(appState, row.name)
                                    )
                            }
                        )
                    }
                }
                if (appState?.visible == true) {
                    Spacer(Modifier.size(4.dp))
                    Text(
                        text = "应用正在前台, 手动冻结已禁用 (避免卡住当前界面).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(
                    onClick = { sendAction(RuntimeAction.TYPE_FREEZE_APP) },
                    enabled = appState != null && !appState.visible && !white
                ) {
                    Text("冻结整个应用")
                }
                TextButton(
                    onClick = { sendAction(RuntimeAction.TYPE_THAW_APP) },
                    enabled = appState != null
                ) {
                    Text("解冻整个应用")
                }
            }
            if (white) {
                Text(
                    text = "白名单应用不能冻结整个应用: 请用上面的进程规则或单个进程的「冻结」按钮.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Text(
                text = "手动操作会立刻生效, 但系统有 Binder / 广播等唤醒时仍可能自动解冻再重新冻结, 属于正常现象.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun AppStatusLine(appState: AppRuntimeState?, moduleAlive: Boolean) {
    val (text, color) = when {
        appState == null -> (if (moduleAlive) "未运行" else "状态未知") to Color.Gray
        appState.frozenProcesses > 0 && appState.frozenProcesses >= appState.liveProcesses ->
            "已冻结 (${appState.frozenProcesses}/${appState.liveProcesses} 进程)" to Color(0xFF4CAF50)
        appState.frozenProcesses > 0 ->
            "部分冻结 (${appState.frozenProcesses}/${appState.liveProcesses} 进程)" to Color(0xFFFFA000)
        appState.visible -> "前台运行中 (${appState.liveProcesses} 进程)" to Color(0xFF2196F3)
        appState.bubble -> "气泡小窗中 (${appState.liveProcesses} 进程)" to Color(0xFF9C27B0)
        appState.audio -> "后台播放音频中 (${appState.liveProcesses} 进程)" to Color(0xFF9C27B0)
        else -> "后台运行中 (${appState.liveProcesses} 进程)" to Color(0xFF757575)
    }
    Text(text = text, style = MaterialTheme.typography.bodyMedium, color = color)
}

/** 进程列表里的一行: 已声明但没运行的进程和正在运行的进程统一成一种数据结构. */
private data class ProcessRowUi(
    val name: String,
    val pid: Int,
    val frozen: Boolean,
    val manuallyFrozen: Boolean,
    val running: Boolean,
)

/**
 * 合并「已声明进程」和「运行中进程」.
 *
 * <p>运行中的进程优先显示, 主进程优先, 其余按名字排序; 打开「显示未运行进程」时
 * 把声明了但当前没启动的进程也列出来 (可以提前配置进程规则).
 */
private fun buildProcessRows(
    appState: AppRuntimeState?,
    declared: List<String>,
    showInactive: Boolean,
    packageName: String,
): List<ProcessRowUi> {
    val running = appState?.processes.orEmpty()
    val runningByName = running.mapNotNull { process ->
        process.name?.let { it to process }
    }.toMap()

    val names = LinkedHashSet<String>()
    names.addAll(declared)
    names.addAll(runningByName.keys)

    return names
        .filter { showInactive || runningByName.containsKey(it) }
        .map { name ->
            val process = runningByName[name]
            ProcessRowUi(
                name = name,
                pid = process?.pid ?: 0,
                frozen = process?.frozen == true,
                manuallyFrozen = process?.manuallyFrozen == true,
                running = process != null
            )
        }
        .sortedWith(
            compareByDescending<ProcessRowUi> { it.running }
                .thenBy { it.name != packageName }
                .thenBy { it.name }
        )
}

/** 手动冻结 / 解冻时取进程启动时间 (校验 pid 没被复用). */
private fun startTimeOf(appState: AppRuntimeState?, processName: String): Long =
    appState?.processes?.firstOrNull { it.name == processName }?.startTime ?: -1L

@Composable
private fun AppProcessRow(
    packageName: String,
    row: ProcessRowUi,
    selected: Boolean,
    canManualFreeze: Boolean,
    isWhiteApp: Boolean,
    onSelectedChange: (Boolean) -> Unit,
    onFreeze: () -> Unit,
    onThaw: () -> Unit
) {
    val displayName = row.name.takeIf { it.isNotBlank() } ?: "(未知进程)"
    val isMainProcess = row.name == packageName
    // v1.2.3: 白名单是绝对保护, 所有进程的勾选都禁用.
    val selectable = !isWhiteApp

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Checkbox(checked = selected, onCheckedChange = onSelectedChange, enabled = selectable)
        Column(modifier = Modifier.weight(1f)) {
            // 进程名可能很长 (例如 com.xxx:push:remote)。这里不再 maxLines=1 + 省略号,
            // 允许换行显示完整名称; SelectionContainer 方便用户长按复制排查.
            SelectionContainer {
                Text(
                    text = if (isMainProcess) "主进程" else displayName,
                    style = MaterialTheme.typography.bodyMedium,
                    fontFamily = FontFamily.Monospace,
                    softWrap = true,
                )
            }
            if (isMainProcess) {
                SelectionContainer {
                    Text(
                        text = displayName,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        softWrap = true,
                    )
                }
            }
            val detail = buildString {
                if (row.running) {
                    append("pid ")
                    append(row.pid)
                    if (row.frozen)
                        append(if (row.manuallyFrozen) " · 已冻结(手动)" else " · 已冻结")
                } else {
                    append("未运行")
                }
            }
            Text(
                text = detail,
                style = MaterialTheme.typography.labelSmall,
                color = when {
                    row.frozen -> Color(0xFF4CAF50)
                    !row.running -> MaterialTheme.colorScheme.onSurfaceVariant
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                }
            )
            if (isWhiteApp) {
                Text(
                    text = "白名单应用：整个应用（含子进程）都不会被冻结",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        if (row.running) {
            if (row.frozen) {
                TextButton(onClick = onThaw) { Text("解冻") }
            } else {
                TextButton(onClick = onFreeze, enabled = canManualFreeze) { Text("冻结") }
            }
        }
    }
}

@Composable
private fun AppSectionCard(title: String, content: @Composable ColumnScope.() -> Unit) {
    Card(modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
            content()
        }
    }
}

/**
 * 可折叠的分区卡片: 点标题行展开 / 收起.
 *
 * <p>收起时在标题右侧显示 [summary], 让「被折叠但确实生效」的设置仍然可见 —— 否则用户会以为
 * 设置没生效。展开状态由调用方用 `rememberSaveable` 保存, 切到别的应用再回来不会重置.
 */
@Composable
private fun AppCollapsibleSectionCard(
    title: String,
    summary: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onToggle)
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(modifier = Modifier.weight(1f))
                Text(
                    text = summary,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    modifier = Modifier.padding(end = 4.dp)
                )
                Icon(
                    imageVector = if (expanded) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                    contentDescription = if (expanded) "收起" else "展开",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp)
                )
            }
            if (expanded) {
                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                content()
            }
        }
    }
}

/** 「冻结选项」收起时的摘要: 白名单标记 + 当前生效的豁免项数量, 让折叠状态也有信息量. */
private fun freezeOptionsSummary(options: AppOptionsValue, whitelisted: Boolean): String {
    var count = 0
    if (options.keepAudio) count++
    if (options.keepNetwork) count++
    if (options.keepLocation) count++
    if (options.keepRecording) count++
    if (options.keepVpn) count++
    if (options.allowNetworkSpeedExemption) count++
    if (options.keepAlarms) count++
    if (options.allowReclaim) count++
    if (options.wakeOnPush) count++
    val base = if (whitelisted) "白名单 · 已启用 $count 项" else "已启用 $count 项"
    return base
}

@Composable
private fun AppSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
    }
}
