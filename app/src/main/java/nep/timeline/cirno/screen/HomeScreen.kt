package nep.timeline.cirno.screen

import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.ui.graphics.Color

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import nep.timeline.cirno.BuildConfig
import nep.timeline.cirno.R
import nep.timeline.cirno.client.UpdateChecker
import nep.timeline.cirno.runtime.RuntimeState

/**
 * 首页: 大标题 + 模块状态 + 两个统计卡 + 两个胶囊按钮 + 版本号.
 *
 * <p>数据全部来自 MainScreen 传下来的状态 (`rootOk` / `configOk` / `runtime`);
 * 首页自己不做 root 读取和轮询, 避免和列表页重复开 root shell.
 *
 * @param updateInfo 更新信息; 首页不展示 (对话框在 MainScreen 上层统一弹), 保留参数方便以后加提示
 */
@Suppress("UNUSED_PARAMETER")
@Composable
fun HomeScreen(
    rootOk: Boolean,
    configOk: Boolean,
    runtime: RuntimeState?,
    updateInfo: UpdateChecker.UpdateInfo?,
    checkingUpdate: Boolean,
    onOpenAppList: () -> Unit,
    onCheckUpdate: () -> Unit,
) {
    // 三态: 已激活 / 等待模块加载 (有 root 但模块还没写状态文件) / 未激活 (没有 root).
    val active = rootOk && configOk && runtime != null
    val statusText = when {
        active -> "已激活"
        rootOk -> "等待模块加载"
        else -> "未激活"
    }
    val statusHint = if (active) "LSPosed 作用域：系统" else "需要重启后生效"
    val statusColor = when {
        active -> MaterialTheme.colorScheme.primary
        rootOk -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.error
    }
    val statusIcon = when {
        active -> Icons.Filled.Check
        rootOk -> Icons.Filled.Info
        else -> Icons.Filled.Warning
    }

    // 统计只依赖运行时状态文件; 读不到状态 (runtime == null) 时显示 --, 不显示成 0.
    val frozenProcesses = runtime?.let { state -> state.apps.orEmpty().sumOf { it.frozenProcesses } }
    val runningApps = runtime?.let { state -> state.apps.orEmpty().count { it.liveProcesses > 0 } }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.Start,
    ) {
        // 1. 大标题 + 一行说明.
        Text(
            text = stringResource(R.string.app_name),
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = "后台冻结 · 内存回收",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Spacer(modifier = Modifier.height(24.dp))

        // 2. 模块状态卡片: 左侧图标 + 文字, 右侧状态点.
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            ),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .background(statusColor.copy(alpha = 0.14f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = statusIcon,
                        contentDescription = null,
                        tint = statusColor,
                        modifier = Modifier.size(22.dp),
                    )
                }
                Spacer(modifier = Modifier.width(14.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = statusHint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .background(statusColor, CircleShape)
                )
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        // 2.6 ReKernel-X 内核通道: 连上了才说明内核模块加载成功、网络包唤醒可用.
        RekernelXStatusCard(runtime)

        Spacer(modifier = Modifier.height(12.dp))

        // 2.5 LSPosed 框架检测: 框架是否安装 / 模块是否启用 / system_server 是否已注入.
        FrameworkCheckCard(
            rootOk = rootOk,
            injected = runtime != null,
        )

        Spacer(modifier = Modifier.height(12.dp))

        // 3. 两列统计卡: 第一张用 primaryContainer 做强调.
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            HomeStatCard(
                label = "已冻结进程",
                value = frozenProcesses,
                modifier = Modifier.weight(1f),
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                labelColor = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.72f),
            )
            HomeStatCard(
                label = "运行中应用",
                value = runningApps,
                modifier = Modifier.weight(1f),
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                contentColor = MaterialTheme.colorScheme.onSurface,
                labelColor = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Spacer(modifier = Modifier.height(24.dp))

        // 4. 主按钮: 打开软件列表.
        Button(
            onClick = onOpenAppList,
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp),
            shape = MaterialTheme.shapes.extraLarge,
        ) {
            Text("打开软件列表")
        }

        Spacer(modifier = Modifier.height(10.dp))

        // 次按钮: 检查更新; 检查中显示进度圈 + 文案. 用 secondaryContainer 和主按钮区分层级.
        Button(
            onClick = onCheckUpdate,
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp),
            shape = MaterialTheme.shapes.extraLarge,
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            ),
        ) {
            if (checkingUpdate) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text("检查中…")
            } else {
                Text("检查更新")
            }
        }

        Spacer(modifier = Modifier.height(24.dp))

        // 5. 版本号.
        Text(
            text = "v" + BuildConfig.VERSION_NAME,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** 首页的单个统计卡: 小标签 + 大数字 (读不到数据时显示 --). */
@Composable
private fun HomeStatCard(
    label: String,
    value: Int?,
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
    labelColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    Card(
        modifier = modifier,
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(
            containerColor = containerColor,
            contentColor = contentColor,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 18.dp)
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = labelColor,
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = value?.toString() ?: "--",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

/** LSPosed 框架检测结果. */
private data class FrameworkStatus(
    val lsposedInstalled: Boolean = false,
    val moduleInstalled: Boolean = false,
    val moduleEnabled: Boolean = false,
    val checked: Boolean = false,
)

/**
 * ReKernel-X 内核通道状态卡片.
 *
 * <p>数据来自 system_server 写的 RuntimeState.json: `rekernelXConnected` 表示 rekernel_x2
 * Generic Netlink 是否已连接 (内核模块是否加载成功), `rekernelXMonitoredUids` 是当前
 * 开启「ReKernel-X 网络包唤醒」且被注册监控的 UID 数.
 */
@Composable
private fun RekernelXStatusCard(runtime: RuntimeState?) {
    val connected = runtime?.rekernelXConnected == true
    val monitored = runtime?.rekernelXMonitoredUids ?: 0
    val color = if (connected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    val text = when {
        runtime == null -> "等待模块加载"
        connected -> "已连接"
        else -> "未连接"
    }
    val hint = when {
        runtime == null -> "需要模块在 system_server 中运行"
        connected -> "Generic Netlink rekernel_x2 · 网络监控 UID " + monitored + " 个"
        else -> "未检测到 ReKernel-X 内核模块，或内核不支持；Binder 解冻回退到旧 ReKernel 通道"
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .background(color, CircleShape)
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "ReKernel-X 内核通道",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = hint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                color = color,
            )
        }
    }
}

/**
 * LSPosed 框架 / 模块启用 / system_server 注入状态.
 *
 * <p>为什么要在首页显示: 模块「装了但没启用」「启用了但重启前没注入」这两种状态从界面上
 * 看不出来, 用户只会觉得「功能不生效」. 这里把三层分开显示, 并给一个重新检测的入口.
 */
@Composable
private fun FrameworkCheckCard(rootOk: Boolean, injected: Boolean) {
    var status by remember { mutableStateOf(FrameworkStatus()) }
    var refreshTick by remember { mutableIntStateOf(0) }

    LaunchedEffect(rootOk, refreshTick) {
        if (!rootOk) {
            status = FrameworkStatus(checked = true)
            return@LaunchedEffect
        }
        status = withContext(Dispatchers.IO) {
            runCatching {
                val command = buildString {
                    append("for p in /data/adb/lspd /data/adb/modules/zygisk_lsposed /data/adb/modules/lsposed; ")
                    append("do [ -e \"\$p\" ] && echo LSP=1; done; ")
                    append("[ -d /data/adb/modules/cirno_recycle_plus ] && echo MODULE=1; ")
                    append("[ -f /data/adb/modules/cirno_recycle_plus/disable ] && echo DISABLED=1; ")
                    append("[ -f /data/adb/modules/cirno_recycle_plus/remove ] && echo REMOVE=1; true")
                }
                val out = Shell.cmd(command).exec().out
                val installed = out.any { it.trim() == "LSP=1" }
                val module = out.any { it.trim() == "MODULE=1" } && !out.any { it.trim() == "REMOVE=1" }
                val enabled = module && !out.any { it.trim() == "DISABLED=1" }
                FrameworkStatus(
                    lsposedInstalled = installed,
                    moduleInstalled = module,
                    moduleEnabled = enabled,
                    checked = true,
                )
            }.getOrDefault(FrameworkStatus(checked = true))
        }
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Column(modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "框架检测",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { refreshTick++ }) {
                    Text("重新检测")
                }
            }
            Spacer(modifier = Modifier.height(4.dp))
            if (!status.checked) {
                Text(
                    text = "检测中…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                FrameworkRow(
                    label = "LSPosed 框架",
                    value = if (status.lsposedInstalled) "已安装" else "未检测到",
                    ok = status.lsposedInstalled,
                )
                FrameworkRow(
                    label = "模块状态",
                    value = when {
                        status.moduleEnabled -> "已启用"
                        status.moduleInstalled -> "已停用"
                        else -> "未安装"
                    },
                    ok = status.moduleEnabled,
                )
                FrameworkRow(
                    label = "system_server 注入",
                    value = if (injected) "已注入" else "未注入",
                    ok = injected,
                )
                if (!rootOk) {
                    Text(
                        text = "需要 root 权限才能检测",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else if (!injected && status.moduleEnabled && status.lsposedInstalled) {
                    Text(
                        text = "已安装但还没生效：在 LSPosed 里启用模块后重启。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/** 框架检测里的一行: 状态图标 + 名称 + 右侧结果. */
@Composable
private fun FrameworkRow(label: String, value: String, ok: Boolean) {
    val color = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = if (ok) Icons.Filled.Check else Icons.Filled.Close,
            contentDescription = null,
            tint = color,
            modifier = Modifier.size(18.dp),
        )
        Spacer(modifier = Modifier.width(10.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            color = color,
        )
    }
}