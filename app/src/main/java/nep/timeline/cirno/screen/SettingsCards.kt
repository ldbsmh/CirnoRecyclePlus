package nep.timeline.cirno.screen

import android.graphics.Color as AndroidColor
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nep.timeline.cirno.GlobalVars
import nep.timeline.cirno.client.AppOptionsStore
import nep.timeline.cirno.client.AppPrefs
import nep.timeline.cirno.client.MilletControl
import nep.timeline.cirno.configs.ConfigManager
import nep.timeline.cirno.configs.ConfigWriter
import nep.timeline.cirno.configs.settings.GlobalSettings
import nep.timeline.cirno.ui.ThemeMode
import kotlin.math.roundToInt

/** 网速豁免阈值滑条上限 (KB/s). 更大阈值基本等于「有流量就不冻结」, 没有实际意义. */
private const val MAX_NETWORK_SPEED_THRESHOLD_KBPS = 2048

/** 自定义主题色的预设色块 (ARGB). */
private val THEME_COLORS = listOf(
    0xFF4A90D9.toInt() to "雪蓝",
    0xFF35B5A9.toInt() to "冰青",
    0xFF7C5CD6.toInt() to "淡紫",
    0xFFD6679B.toInt() to "樱粉",
    0xFFE08A3C.toInt() to "暖橙",
    0xFF43A047.toInt() to "草绿",
)

/**
 * 外观设置: 主题模式 / 莫奈取色 / 自定义主题色.
 *
 * <p>所有修改立即生效并持久化到 SharedPreferences (见 [AppPrefs]), 不需要重启 App.
 */
@Composable
fun AppearanceSettingsCard() {
    var showCustomDialog by remember { mutableStateOf(false) }
    var hexInput by remember { mutableStateOf(seedToHex(AppPrefs.themeSeed)) }

    SettingsCard("外观 / 主题") {
        Text(text = "主题模式", style = MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.size(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ThemeMode.entries.forEach { mode ->
                FilterChip(
                    selected = AppPrefs.themeMode == mode,
                    onClick = { AppPrefs.updateThemeMode(mode) },
                    label = { Text(themeModeLabel(mode)) }
                )
            }
        }
        Spacer(Modifier.size(4.dp))
        Text(
            text = "「跟随系统」会跟着手机的深色模式开关自动切换.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))

        SettingsSwitchRow(
            title = "莫奈取色 (Material You)",
            subtitle = "从系统壁纸取色, 需要 Android 12+; 打开后自定义主题色不生效",
            checked = AppPrefs.monetEnabled,
            onCheckedChange = { AppPrefs.updateMonetEnabled(it) }
        )

        HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))

        Text(text = "主题色", style = MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.size(8.dp))
        if (AppPrefs.monetEnabled) {
            Text(
                text = "当前正在使用系统壁纸取色; 关闭「莫奈取色」后可以选下面的颜色.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                THEME_COLORS.forEach { (argb, name) ->
                    ColorDot(
                        argb = argb,
                        selected = AppPrefs.themeSeed == argb,
                        onClick = { AppPrefs.updateThemeSeed(argb) }
                    )
                }
                TextButton(onClick = {
                    hexInput = seedToHex(AppPrefs.themeSeed)
                    showCustomDialog = true
                }) {
                    Text("自定义")
                }
            }
            Spacer(Modifier.size(4.dp))
            Text(
                text = "当前主题色 ${seedToHex(AppPrefs.themeSeed)} · 点色块立即生效",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }

    if (showCustomDialog) {
        var error by remember { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { showCustomDialog = false },
            title = { Text("自定义主题色") },
            text = {
                Column {
                    Text(
                        text = "输入 #RRGGBB 格式的颜色值, 例如 #4A90D9 (雪蓝).",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Spacer(Modifier.size(8.dp))
                    OutlinedTextField(
                        value = hexInput,
                        onValueChange = {
                            hexInput = it
                            error = null
                        },
                        label = { Text("颜色值") },
                        singleLine = true,
                        isError = error != null
                    )
                    error?.let {
                        Spacer(Modifier.size(4.dp))
                        Text(
                            text = it,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Spacer(Modifier.size(8.dp))
                    parseHexColor(hexInput)?.let { argb ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(24.dp)
                                    .clip(CircleShape)
                                    .background(Color(argb))
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "预览 ${seedToHex(argb)}",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val argb = parseHexColor(hexInput)
                    if (argb == null) {
                        error = "格式不对, 示例: #4A90D9"
                    } else {
                        AppPrefs.updateThemeSeed(argb)
                        showCustomDialog = false
                    }
                }) {
                    Text("应用")
                }
            },
            dismissButton = {
                TextButton(onClick = { showCustomDialog = false }) {
                    Text("取消")
                }
            }
        )
    }
}

/**
 * 通用设置: 调试日志 / 首页排序 / 进程列表显示范围.
 */
@Composable
fun GeneralSettingsCard() {
    SettingsCard("通用设置") {
        BubbleNoFreezeSwitchRow()

        HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))

        DebugLogSwitchRow()

        HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))

        SettingsSwitchRow(
            title = "后台应用优先排序",
            subtitle = "首页把正在后台运行的应用排到最前面, 一眼看到哪些应用还占着内存",
            checked = AppPrefs.sortBackgroundFirst,
            onCheckedChange = { AppPrefs.updateSortBackgroundFirst(it) }
        )
        SettingsSwitchRow(
            title = "进程列表显示未运行进程",
            subtitle = "应用面板里列出已声明但当前没启动的进程, 方便提前给子进程设规则",
            checked = AppPrefs.showInactiveProcesses,
            onCheckedChange = { AppPrefs.updateShowInactiveProcesses(it) }
        )

        // 其它安卓用户 (工作资料 / 双开 / 访客) 里安装的应用: 同一包名在不同用户下是
        // 独立的 AppRecord 和配置 (key 为 包名#userId), 列表里以 `11#包名` 区分.
        SettingsSwitchRow(
            title = "显示其它用户的应用",
            subtitle = "列出工作资料 / 双开 / 访客等其它安卓用户里安装的应用（以 `11#包名` 后缀区分，" +
                "每个用户独立配置）。关闭后只列出当前用户的应用。",
            checked = AppPrefs.showOtherUsers,
            onCheckedChange = { AppPrefs.updateShowOtherUsers(it) }
        )

        var showSystemConfirm by remember { mutableStateOf(false) }
        SettingsSwitchRow(
            title = "显示系统软件（高危）",
            subtitle = "打开后软件列表会列出全部已安装应用（含系统应用，如小爱 / 超级小爱、相册、天气、" +
                "甚至 SystemUI / 设置 / 桌面）。系统应用默认不冻结，需要在应用面板里逐个放行；" +
                "关键组件会标「不可冻结」。切换后列表会自动重读。",
            checked = AppPrefs.showSystemApps,
            onCheckedChange = { value ->
                if (value) showSystemConfirm = true else AppPrefs.updateShowSystemApps(false)
            }
        )
        if (showSystemConfirm) {
            AlertDialog(
                onDismissRequest = { showSystemConfirm = false },
                title = { Text("显示系统软件？") },
                text = {
                    Text(
                        "这是高危选项：冻结系统应用可能导致系统界面崩溃、输入法失效、通知异常，" +
                            "严重时甚至无法正常开机。\n\n" +
                            "开启后系统应用默认不参与冻结，需要你在每个应用的面板里单独打开" +
                            "「允许冻结此系统应用」。确定开启吗？",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        showSystemConfirm = false
                        AppPrefs.updateShowSystemApps(true)
                    }) { Text("仍然开启") }
                },
                dismissButton = {
                    TextButton(onClick = { showSystemConfirm = false }) { Text("取消") }
                },
            )
        }

        HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))

        ProtectionRulesSection()

        HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))

        NetworkSpeedThresholdSection()
    }
}

/**
 * 「内置保护规则」说明 (v2.0.3).
 *
 * <p>内置名单编译在模块里, 装完之后在**应用面板**里逐个放行 / 强制保护; 这里只显示数量,
 * 并提供一键清除自定义规则的入口.
 */
@Composable
private fun ProtectionRulesSection() {
    val context = LocalContext.current
    var refresh by remember { mutableStateOf(0) }
    var confirmClear by remember { mutableStateOf(false) }
    val stats = remember(refresh) { AppOptionsStore.extraRuleStats() }

    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            "内置保护规则",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            "内置名单（SystemUI / 设置 / 桌面 / 相册 / 天气 / Magisk 等）编译在模块里。" +
                "装完之后在应用面板里改：打开「强制忽略保护规则」会跳过这个应用的所有「不许冻结」判断" +
                "（连硬保护名单一起放开，只影响冻结、不影响回收；android 自身例外）；" +
                "打开「强制保护此应用」可以反过来保护任意应用。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp),
        )
        Text(
            "当前自定义：强制保护 ${stats.first} 个 · 强制忽略保护规则 ${stats.second} 个",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(top = 6.dp),
        )
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(top = 8.dp),
        ) {
            OutlinedButton(onClick = { refresh++ }) { Text("刷新") }
            OutlinedButton(
                onClick = { confirmClear = true },
                enabled = stats.first > 0 || stats.second > 0,
            ) { Text("清除自定义规则") }
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("清除自定义保护规则？") },
            text = {
                Text(
                    "会清空「强制保护」和「强制忽略保护规则」两个列表，回到模块内置的默认行为。",
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    AppOptionsStore.clearExtraRules { ok ->
                        refresh++
                        Toast.makeText(
                            context,
                            if (ok) "已清除自定义保护规则" else "清除失败：请检查 root 权限",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }) { Text("清除") }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text("取消") }
            },
        )
    }
}

/**
 * 网速豁免的全局阈值 (KB/s): 后台速率 >= 阈值时跳过这一次冻结, 0 = 关闭.
 *
 * <p>写在 `GlobalSettings.networkSpeedThresholdKbps` 里, 写入通道和内存设置页完全一致:
 * [ConfigWriter] 单线程写队列 + [ConfigWriter.LOCK] 读写锁, 不会和 system_server 的配置
 * 热重载或其他页面的写入互相覆盖. 读不到配置 (没有 root) 时控件置灰, 不影响其他卡片.
 */
@Composable
private fun NetworkSpeedThresholdSection() {
    var loaded by remember { mutableStateOf(false) }
    var rootOk by remember { mutableStateOf(false) }
    var writesLocked by remember { mutableStateOf(false) }
    var threshold by remember { mutableStateOf(GlobalSettings.DEFAULT_NETWORK_SPEED_THRESHOLD_KBPS) }
    // 滑条拖动时用 Float 状态, 松手才量化成 10 的倍数并落盘, 避免拖动过程疯狂写文件.
    var sliderValue by remember { mutableStateOf(threshold.toFloat()) }
    var message by remember { mutableStateOf<String?>(null) }
    var messageIsError by remember { mutableStateOf(false) }

    fun quantize(value: Float): Int =
        ((value / 10f).roundToInt() * 10).coerceIn(0, MAX_NETWORK_SPEED_THRESHOLD_KBPS)

    LaunchedEffect(Unit) {
        val result = withContext(Dispatchers.IO) {
            runCatching {
                if (!Shell.getShell().isRoot) {
                    null
                } else {
                    // 和写队列 / 内存设置页拿同一把锁, 避免读到「已经排队但还没落盘」的旧配置.
                    synchronized(ConfigWriter.LOCK) { ConfigManager.manager.readConfigSU() }
                    GlobalVars.globalSettings?.networkSpeedThresholdKbps
                        ?: GlobalSettings.DEFAULT_NETWORK_SPEED_THRESHOLD_KBPS
                }
            }.getOrNull()
        }
        if (result == null) {
            rootOk = false
            message = "读取网速阈值失败：需要 root 权限"
            messageIsError = true
        } else {
            rootOk = true
            writesLocked = GlobalVars.configCorrupted
            threshold = result.coerceIn(0, MAX_NETWORK_SPEED_THRESHOLD_KBPS)
            sliderValue = threshold.toFloat()
            loaded = true
            if (writesLocked) {
                message = "配置文件损坏，写入已锁定；请先到「内存回收设置」页确认覆盖"
                messageIsError = true
            }
        }
    }

    fun persist(value: Int) {
        message = null
        ConfigWriter.submit {
            val ok = runCatching {
                synchronized(ConfigWriter.LOCK) {
                    val global = GlobalVars.globalSettings
                        ?: GlobalSettings().also { GlobalVars.globalSettings = it }
                    global.networkSpeedThresholdKbps = value
                    ConfigManager.manager.saveConfigSU()
                }
            }.getOrDefault(false)
            if (ok) {
                message = if (value <= 0) "已关闭网速豁免" else "阈值已保存：$value KB/s"
                messageIsError = false
            } else {
                message = "保存阈值失败: 请检查 root 权限或查看日志"
                messageIsError = true
            }
        }
    }

    Text(text = "网速豁免阈值", style = MaterialTheme.typography.bodyLarge)
    Text(
        text = "应用后台网速 ≥ 该值时跳过这一次冻结，避免打断下载 / 上传。单位 KB/s，0 = 关闭；" +
            "每个应用还要在应用面板里打开「后台网速高时不冻结」才会生效。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    Spacer(Modifier.size(6.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = when {
                !loaded -> "读取中…"
                threshold <= 0 -> "已关闭"
                else -> "$threshold KB/s"
            },
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.weight(1f)
        )
        if (!loaded) {
            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
        }
    }
    Slider(
        value = sliderValue,
        onValueChange = { sliderValue = it },
        onValueChangeFinished = {
            val value = quantize(sliderValue)
            sliderValue = value.toFloat()
            if (value != threshold) {
                threshold = value
                persist(value)
            }
        },
        valueRange = 0f..MAX_NETWORK_SPEED_THRESHOLD_KBPS.toFloat(),
        enabled = rootOk && !writesLocked
    )
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        listOf(0 to "关闭", 100 to "100", 500 to "500", 1000 to "1000").forEach { (value, label) ->
            TextButton(
                onClick = {
                    if (value != threshold) {
                        threshold = value
                        sliderValue = value.toFloat()
                        persist(value)
                    }
                },
                enabled = rootOk && !writesLocked
            ) {
                Text(label)
            }
        }
    }
    message?.let {
        Text(
            text = it,
            style = MaterialTheme.typography.bodySmall,
            color = if (messageIsError) MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.primary
        )
    }
}

/**
 * 小米 / Redmi / POCO 的 millet（Greeze）兼容卡片.
 *
 * <p>真正的检测 / 禁用 / 恢复在 Magisk 模块的 `millet_ctl.sh` 里；这里只负责
 * 调脚本、展示状态和提供一键按钮。刷入模块时也会自动调用同一脚本，所以
 * 安装完就已经处理过，这里主要用于查看和恢复.
 */
@Composable
fun XiaomiCompatCard() {
    val isXiaomi = listOf(Build.MANUFACTURER, Build.BRAND).any { value ->
        value.contains("xiaomi", ignoreCase = true) ||
            value.contains("redmi", ignoreCase = true) ||
            value.contains("poco", ignoreCase = true)
    }
    if (!isXiaomi)
        return

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf<MilletControl.Status?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var messageIsError by remember { mutableStateOf(false) }

    fun refresh() {
        scope.launch {
            status = withContext(Dispatchers.IO) { MilletControl.status() }
        }
    }

    fun apply(disable: Boolean) {
        if (busy)
            return
        busy = true
        message = null
        messageIsError = false
        scope.launch {
            val result = if (disable) MilletControl.disable() else MilletControl.enable()
            busy = false
            when {
                result.ok && disable && result.effective == false -> {
                    // 脚本执行成功, 但本机没有任何可用的禁用手段: 不能说「已禁用」.
                    val text = "本机没有可用的 millet 禁用手段（无 persist 属性、分区里也没有 .ko），已记录禁用状态"
                    message = text
                    messageIsError = true
                    Toast.makeText(context, text, Toast.LENGTH_LONG).show()
                }
                result.ok -> {
                    val text = if (disable) disableSuccessText(result) else "已恢复系统 millet，重启后完全生效"
                    message = text
                    messageIsError = false
                    Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
                }
                result.partial -> {
                    val text = when {
                        disable -> "属性已处理，但覆盖文件没有写全；重启时会再试"
                        outputValue(result.output, "PROPS_RESTORED") == "0" ->
                            "覆盖文件和标记已清理，但没有属性备份，persist 属性未能还原"
                        else -> "属性已恢复，但部分覆盖文件没有删干净；建议重启后重试"
                    }
                    message = text
                    messageIsError = true
                    Toast.makeText(context, text, Toast.LENGTH_LONG).show()
                }
                else -> {
                    // 脚本输出里有 "- " 开头的说明行, 不要整段贴到 Toast; 压成一行并截断.
                    val text = "操作失败: " + result.output.replace('\n', ' ').take(120)
                    message = text
                    messageIsError = true
                    Toast.makeText(context, text, Toast.LENGTH_LONG).show()
                }
            }
            status = withContext(Dispatchers.IO) { MilletControl.status() }
        }
    }

    LaunchedEffect(Unit) { refresh() }

    // 展示规则 (2026-12-05):
    //   1. 先看 ROM 里到底有没有 millet 组件 (文件 / 属性 / 服务 / 内核模块);
    //      没有就整张卡不出现 —— 很多第三方 ROM 只是复用了原厂内核, 用户看到「小米兼容」
    //      会以为需要处理, 实际 ROM 里根本没有这套东西.
    //   2. 有组件时再看 millet 是否**真实激活** (用户态 Greeze 服务在跑 / persist 属性为真);
    //      只加载了 permanent 内核模块不算激活, 这时卡片也不出现, 避免误报冲突.
    //   3. 检测还没返回时同样不占位, 避免卡片一闪而过.
    val currentStatus = status ?: return
    if (!currentStatus.present || !currentStatus.active)
        return

    SettingsCard("小米 millet 兼容") {
        Text(
            text = "检测到本机 ROM 带 millet（Greeze）并且正在运行，它和本模块会互相抢后台进程，" +
                "表现为反复冻结 / 解冻、功耗升高。默认走和上游 Cirno 一样的「共存」方案：" +
                "不强行卸载内核模块，而是在 millet 的 Binder 转发 / 网络 / 信号上报路径上解冻，" +
                "让两边不打架；只有 persist 属性或分区里的 .ko 真正可控时才尝试禁用。",
            style = MaterialTheme.typography.bodySmall
        )

        Spacer(Modifier.size(8.dp))
        val current = status
        when {
            current == null -> {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text("正在检测系统 millet ...", style = MaterialTheme.typography.bodySmall)
                }
            }
            !current.root -> {
                Text(
                    text = "需要 root 权限才能检测 / 切换系统 millet。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
            !current.moduleInstalled -> {
                Text(
                    text = "配套 Magisk 模块未安装，无法一键切换。刷入模块 zip 后再回来即可。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
            else -> {
                Text(
                    text = when {
                        !current.present -> "系统 millet：未检测到"
                        current.active -> "系统 millet：已检测到，正在运行"
                        else -> "系统 millet：检测到文件 / 属性，当前未运行"
                    },
                    style = MaterialTheme.typography.bodyMedium
                )
                Text(
                    text = when {
                        current.disabled && current.kernelPermanent ->
                            "当前状态：已记录禁用意图；millet_core 由 ramdisk 加载（permanent），内核模块无法卸载"
                        current.disabled && current.overlayPresent ->
                            "当前状态：已禁用属性并生成 millet_core.ko 覆盖文件（重启后生效）"
                        current.disabled ->
                            "当前状态：已记录禁用意图，但本机没有可改的属性 / 可覆盖的 .ko"
                        current.conflict -> "冲突判定：会与本模块抢后台进程"
                        current.present -> "冲突判定：当前未运行，暂不判定为冲突"
                        else -> "当前状态：未禁用"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = when {
                        // 只有「属性已改 / 覆盖文件已生成」才算成功态; 其余用警告色, 避免虚假成功.
                        current.disabled && current.overlayPresent && !current.kernelPermanent ->
                            MaterialTheme.colorScheme.primary
                        current.disabled -> Color(0xFFFFA000)
                        current.conflict -> MaterialTheme.colorScheme.error
                        else -> Color.Unspecified
                    }
                )
                if (current.kernelLoaded) {
                    Text(
                        text = if (current.kernelPermanent) {
                            "millet_core 由 ramdisk 加载（permanent），内核模块无法卸载，覆盖文件也不适用。"
                        } else {
                            "millet_core 内核模块当前已加载；禁用后开机会尝试卸载，若被系统占用则重启后再试。"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (current.otherModule) {
                    Text(
                        text = "检测到其他 millet 相关模块，自动处理已跳过；如果你确定要接管，仍可手动禁用。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (current.backup) {
                    Text(
                        text = "已保存原始属性，恢复时会按备份还原；恢复失败会保留备份。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Spacer(Modifier.size(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = { apply(true) },
                        enabled = !busy && !current.disabled && current.present,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(if (busy) "处理中…" else "一键禁用 millet")
                    }
                    OutlinedButton(
                        onClick = { apply(false) },
                        enabled = !busy && current.disabled,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("恢复 millet")
                    }
                }
            }
        }

        message?.let {
            Spacer(Modifier.size(6.dp))
            Text(
                text = it,
                style = MaterialTheme.typography.bodySmall,
                color = if (messageIsError) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.primary
            )
        }

        Spacer(Modifier.size(6.dp))
        Text(
            text = "禁用 / 恢复只改 persist 属性和模块目录里的覆盖文件，不写 system 分区；" +
                "由 ramdisk 加载的 millet_core（permanent）无法卸载，覆盖文件对它也不适用。" +
                "所有改动都要重启后才完全生效；恢复会还原安装时保存的原值。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun ColorDot(    argb: Int,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(36.dp)
            .clip(CircleShape)
            .background(Color(argb))
            .border(
                width = if (selected) 3.dp else 1.dp,
                color = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outlineVariant,
                shape = CircleShape
            )
            .clickable(onClick = onClick)
    )
}

@Composable
internal fun SettingsCard(
    title: String,
    content: @Composable ColumnScope.() -> Unit,
) {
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
 * 气泡小窗不冻结开关: 控制 GlobalSettings.keepBubbleAppsUnfrozen.
 *
 * <p>默认关, 需用户手动开启: 开启后气泡 (含收起贴边) 存在期间不冻结该应用,
 * 点气泡图标展开不用等解冻; 关闭时气泡收起按普通后台应用冻结, 与旧版行为一致.
 * 写配置走 ConfigWriter + saveConfigSU, system_server 2 秒内热重载, 不用重启.
 */
@Composable
private fun BubbleNoFreezeSwitchRow() {
    var enabled by remember {
        mutableStateOf(GlobalVars.globalSettings?.keepBubbleAppsUnfrozen ?: false)
    }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    LaunchedEffect(GlobalVars.globalSettings?.keepBubbleAppsUnfrozen) {
        enabled = GlobalVars.globalSettings?.keepBubbleAppsUnfrozen ?: false
    }

    val toggle: (Boolean) -> Unit = { value -> toggleBubbleNoFreeze(value, enabled, busy, scope) { ok ->
        if (ok) enabled = value
        busy = false
        if (!ok) Toast.makeText(context, "保存气泡小窗开关失败", Toast.LENGTH_SHORT).show()
    } }

    SettingsSwitchRow(
        title = "气泡小窗不冻结",
        subtitle = "应用有气泡小窗（含收起贴边）时不冻结它，点气泡图标展开即用；" +
            "气泡划掉后恢复冻结。关闭后气泡收起按普通后台应用冻结",
        checked = enabled,
        onCheckedChange = toggle
    )
}

private fun toggleBubbleNoFreeze(
    value: Boolean,
    previous: Boolean,
    busy: Boolean,
    scope: CoroutineScope,
    onDone: (Boolean) -> Unit,
) {
    if (busy)
        return
    scope.launch {
        val ok = withContext(Dispatchers.IO) {
            runCatching {
                synchronized(ConfigWriter.LOCK) {
                    val global = GlobalVars.globalSettings
                        ?: GlobalSettings().also { GlobalVars.globalSettings = it }
                    global.keepBubbleAppsUnfrozen = value
                    if (!ConfigManager.manager.saveConfigSU()) {
                        global.keepBubbleAppsUnfrozen = previous
                        throw IllegalStateException("配置文件写入失败 (可能是 root 权限或磁盘问题)")
                    }
                }
            }.isSuccess
        }
        onDone(ok)
    }
}

/**
 * 调试日志开关: 控制 GlobalSettings.debugLogEnabled.
 *
 * <p>默认关, 只写信息日志 (current.log); 打开后 Log.d 的调试行写 current.debug.log,
 * 日志页切到「调试」即可查看. 写配置走 ConfigWriter + saveConfigSU (和内存设置页同一套),
 * system_server 2 秒内热重载配置, 不用重启.
 */
@Composable
private fun DebugLogSwitchRow() {
    var enabled by remember { mutableStateOf(GlobalVars.globalSettings?.debugLogEnabled ?: false) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    // 配置被别的入口 (导入备份 / 其它页面) 改过时跟一下.
    LaunchedEffect(GlobalVars.globalSettings?.debugLogEnabled) {
        enabled = GlobalVars.globalSettings?.debugLogEnabled ?: false
    }

    val toggle: (Boolean) -> Unit = { value -> toggleDebugLog(value, enabled, busy, scope) { ok ->
        if (ok) enabled = value
        busy = false
        if (!ok) Toast.makeText(context, "保存调试日志开关失败", Toast.LENGTH_SHORT).show()
    } }

    SettingsSwitchRow(
        title = "记录调试日志",
        subtitle = "关闭时只记录信息 / 警告 / 错误；打开后额外把调试输出写入 current.debug.log，" +
            "可在首页「查看日志」→「调试」查看。排查问题后再打开即可",
        checked = enabled,
        onCheckedChange = toggle
    )
}

/**
 * 写 GlobalSettings.debugLogEnabled 并保存配置; 结果在回调里返回 (true = 已保存).
 *
 * <p>抽成普通函数是为了让 [DebugLogSwitchRow] 的 composable 体保持简单, 也方便以后复用.
 */
private fun toggleDebugLog(
    value: Boolean,
    previous: Boolean,
    busy: Boolean,
    scope: CoroutineScope,
    onDone: (Boolean) -> Unit,
) {
    if (busy)
        return
    scope.launch {
        val ok = withContext(Dispatchers.IO) {
            runCatching {
                synchronized(ConfigWriter.LOCK) {
                    val global = GlobalVars.globalSettings
                        ?: GlobalSettings().also { GlobalVars.globalSettings = it }
                    global.debugLogEnabled = value
                    if (!ConfigManager.manager.saveConfigSU()) {
                        global.debugLogEnabled = previous
                        throw IllegalStateException("配置文件写入失败 (可能是 root 权限或磁盘问题)")
                    }
                }
            }.isSuccess
        }
        onDone(ok)
    }
}

@Composable
internal fun SettingsSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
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
        Spacer(Modifier.width(8.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

private fun themeModeLabel(mode: ThemeMode): String = when (mode) {
    ThemeMode.SYSTEM -> "跟随系统"
    ThemeMode.LIGHT -> "浅色"
    ThemeMode.DARK -> "深色"
}

/** 从 millet_ctl.sh 的 KEY=VALUE 输出里取一个值; 找不到返回 null. */
private fun outputValue(output: String, key: String): String? {
    output.lineSequence().forEach { line ->
        val index = line.indexOf('=')
        if (index > 0 && line.substring(0, index) == key)
            return line.substring(index + 1)
    }
    return null
}

/**
 * 「一键禁用 millet」成功后的诚实文案.
 *
 * <p>只有真的改了 persist 属性或生成了 .ko 覆盖文件才说「已禁用」; ramdisk 加载
 * (permanent) 的机型不能覆盖内核模块, 文案里必须写明, 不能笼统说「已禁用，重启后完全生效」.
 */
private fun disableSuccessText(result: MilletControl.ActionResult): String {
    val kernelPermanent = outputValue(result.output, "KERNEL_PERMANENT") == "1"
    return when (outputValue(result.output, "OVERLAY")) {
        "1" -> "已关闭 persist 属性并生成 millet_core.ko 覆盖文件，重启后生效"
        "-1" -> if (kernelPermanent)
            "已关闭 persist 属性；millet_core 由 ramdisk 加载（permanent），覆盖文件不适用"
        else
            "已关闭 persist 属性；本机没有可覆盖的 millet_core.ko，覆盖文件不适用"
        "0" -> "已关闭 persist 属性并写入禁用标记，但覆盖文件写入不完整（开机会再试）"
        else -> if (kernelPermanent)
            "已关闭 persist 属性；millet_core 由 ramdisk 加载（permanent），无法用覆盖文件禁用"
        else
            "已处理 millet 禁用标记，重启后生效"
    }
}

private fun seedToHex(argb: Int): String = String.format("#%06X", argb and 0xFFFFFF)

private fun parseHexColor(text: String): Int? {
    val value = text.trim()
    if (!value.startsWith("#"))
        return null
    return runCatching { AndroidColor.parseColor(value) }.getOrNull()
}
