package nep.timeline.cirno.screen

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nep.timeline.cirno.client.RuntimeClient

/**
 * 信息页读取 current.log 时, 兜底把「调试 ->」行滤掉.
 *
 * <p>调试行正常只写 current.debug.log, 但旧版本 (或升级前的 current.log 残留) 里可能还有
 * 「日期 调试 -> ...」这样的行; 这里再按内容过滤一次, 保证信息档界面只显示信息档日志.
 */
private fun filterInfoLines(text: String): String {
    if (!text.contains(" 调试 -> "))
        return text
    return text.lineSequence().filterNot { it.contains(" 调试 -> ") }.joinToString("\n")
}

/** 当前显示的日志文件名: 信息档 current.log / last.log, 调试档 current.debug.log / last.debug.log. */
private fun logFileName(debug: Boolean, last: Boolean): String = when {
    debug && last -> "last.debug.log"
    debug -> "current.debug.log"
    last -> "last.log"
    else -> "current.log"
}

/**
 * 日志页: 查看模块写在 /data/misc/CirnoRecycle/log/ 下的运行日志.
 *
 * <p>参考 freezeitApp 的日志页:
 * <ul>
 *     <li>打开时读一次, 之后每 5 秒自动刷新 (和 freezeit 的定时拉日志一致);</li>
 *     <li>顶部可切换日志档位「信息 / 调试」, 默认是信息 (current.log);
 *         调试档对应 current.debug.log, 需要先在 设置 → 通用设置 里打开「记录调试日志」;</li>
 *     <li>可切换「本次开机 / 上次开机」(current / last 两份, 信息档和调试档各有各的 last 文件);</li>
 *     <li>右上角「清空」清掉日志; 左上角返回回到首页.</li>
 * </ul>
 *
 * <p>日志在 /data/misc 下, 读取 / 清空都要 root (走 RuntimeClient 里的 SuFile, 和状态轮询同一套).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LogScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // 日志档位: false = 信息 (默认), true = 调试.
    var showDebug by remember { mutableStateOf(false) }
    var showLast by remember { mutableStateOf(false) }
    var content by remember { mutableStateOf<String?>(null) }
    // 是否还没读到过日志: 只有第一次显示「正在读取日志…」, 之后刷新不再闪加载态.
    var loadedOnce by remember { mutableStateOf(false) }
    val scrollState = rememberScrollState()

    // 日志内容: 首次进入 / 切换日志档位或 本次-上次 开机时立即读一次; 之后每 5 秒自动刷新.
    // repeatOnLifecycle(RESUMED) 保证只在页面处于前台时轮询, 切到后台就停 (避免后台一直开
    // root shell), 回到前台会重新启动并立刻读一次 —— 和 freezeit 的定时拉日志行为一致.
    // 切换时先把旧内容清掉, 避免短暂显示上一份日志; 轮询重启后马上会读到新的.
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(showDebug, showLast, lifecycleOwner) {
        content = null
        loadedOnce = false
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                val text = withContext(Dispatchers.IO) {
                    runCatching { RuntimeClient.loadLog(lastLog = showLast, debug = showDebug) }.getOrNull()
                }
                content = if (showDebug || text == null) text else filterInfoLines(text)
                loadedOnce = true
                delay(5000)
            }
        }
    }

    // 返回手势: 日志页是主界面上的一层, 返回直接关掉它.
    BackHandler(onBack = onBack)

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            topBar = {
                TopAppBar(
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.background
                    ),
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                        }
                    },
                    title = { Text("运行日志") },
                    actions = {
                        TextButton(onClick = {
                            scope.launch {
                                val ok = withContext(Dispatchers.IO) {
                                    runCatching { RuntimeClient.clearLog() }.getOrDefault(false)
                                }
                                if (ok) {
                                    Toast.makeText(context, "日志已清空", Toast.LENGTH_SHORT).show()
                                    content = ""
                                } else {
                                    Toast.makeText(context, "清空日志失败", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }) {
                            Text("清空")
                        }
                    }
                )
            }
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = !showDebug,
                        onClick = { showDebug = false },
                        label = { Text("信息") }
                    )
                    FilterChip(
                        selected = showDebug,
                        onClick = { showDebug = true },
                        label = { Text("调试") }
                    )
                    Spacer(modifier = Modifier.weight(1f))
                    TextButton(onClick = {
                        scope.launch {
                            val text = withContext(Dispatchers.IO) {
                                runCatching { RuntimeClient.loadLog(lastLog = showLast, debug = showDebug) }.getOrNull()
                            }
                            content = if (showDebug || text == null) text else filterInfoLines(text)
                            loadedOnce = true
                        }
                    }) {
                        Text("刷新")
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = !showLast,
                        onClick = { showLast = false },
                        label = { Text("本次开机") }
                    )
                    FilterChip(
                        selected = showLast,
                        onClick = { showLast = true },
                        label = { Text("上次开机") }
                    )
                    if (showDebug) {
                        // 调试档开着时给个提示, 免得用户以为「怎么一直空」.
                        Text(
                            text = "调试日志由「设置 → 通用设置 → 记录调试日志」控制",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    shape = MaterialTheme.shapes.large,
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                    )
                ) {
                    val text = content
                    when {
                        !loadedOnce -> {
                            Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(16.dp),
                                verticalArrangement = Arrangement.Center,
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Text(
                                    text = "正在读取日志…",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        text == null -> {
                            Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(16.dp),
                                verticalArrangement = Arrangement.Center,
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Text(
                                    text = "读取日志失败",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = "需要 root 权限才能读取 /data/misc/CirnoRecycle/log。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        text.isBlank() -> {
                            Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(16.dp),
                                verticalArrangement = Arrangement.Center,
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Text(
                                    text = when {
                                        showDebug -> "暂无调试日志"
                                        showLast -> "没有上次开机的日志"
                                        else -> "暂无日志"
                                    },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                if (showDebug) {
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Text(
                                        text = "需要先在 设置 → 通用设置 里打开「记录调试日志」",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }

                        else -> {
                            // 用 SelectionContainer 让日志可以长按选中复制; verticalScroll 放在外层 Box 上,
                            // 避免 SelectionContainer 包着 scrollable 时手势冲突.
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .verticalScroll(scrollState)
                            ) {
                                SelectionContainer {
                                    Text(
                                        text = text,
                                        style = MaterialTheme.typography.bodySmall.copy(
                                            fontFamily = FontFamily.Monospace,
                                            lineHeight = MaterialTheme.typography.bodySmall.lineHeight * 1.2f
                                        ),
                                        color = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(12.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                Text(
                    text = "日志路径: /data/misc/CirnoRecycle/log/" +
                        logFileName(showDebug, showLast) + " · 每 5 秒自动刷新",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 8.dp)
                )
            }
        }
    }
}
