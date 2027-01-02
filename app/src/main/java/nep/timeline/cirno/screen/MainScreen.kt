package nep.timeline.cirno.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material3.Button
import androidx.compose.ui.text.style.TextAlign

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.material3.ripple
import androidx.compose.ui.draw.clip
import nep.timeline.cirno.ui.CirnoMotion

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.text.format.Formatter
import android.util.Log
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.List
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarDefaults
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nep.timeline.cirno.CommonConstants
import nep.timeline.cirno.client.AppIconCache
import nep.timeline.cirno.client.AppListLoader
import nep.timeline.cirno.client.AppPrefs
import nep.timeline.cirno.client.RuntimeClient
import nep.timeline.cirno.configs.ConfigManager
import nep.timeline.cirno.configs.checkers.AppConfigs
import nep.timeline.cirno.runtime.AppRuntimeState
import nep.timeline.cirno.runtime.RuntimeState
import nep.timeline.cirno.utils.PKGUtils
import nep.timeline.cirno.utils.SystemAppGuard

/**
 * 底栏三个页面.
 *
 * <p>选中时用 filled 图标, 未选中时用同名 outlined 图标. 项目只依赖 material-icons-core,
 * 图标集有限, 所以这里只用 Home / List / Settings 三个基础图标 (没有 Pets 之类的图标).
 */
@Suppress("DEPRECATION")
private enum class MainTab(
    val label: String,
    val icon: ImageVector,
    val outlinedIcon: ImageVector,
) {
    HOME("首页", Icons.Filled.Home, Icons.Outlined.Home),

    // material-icons-core 1.7.x 里 List 的 filled 版标记为 deprecated (推荐 AutoMirrored),
    // 但需求明确要求用 Icons.Filled.List; 只有 warning, 不影响编译.
    APPS("软件列表", Icons.Filled.List, Icons.Outlined.List),
    SETTINGS("设置", Icons.Filled.Settings, Icons.Outlined.Settings),
}

/** 应用详情页的入参；详情页不再是独立 Activity，返回动画由 AnimatedContent 统一处理. */
private data class AppDetailTarget(
    val appName: String,
    val packageName: String,
    val userId: Int,
)

private fun runtimeKey(packageName: String, userId: Int): String = packageName + "#" + userId

/**
 * 列表中的一个条目: 同一个包在不同安卓用户 (主用户 / 工作资料 / 双开) 下各是一条,
 * 用 (appInfo, userId) 区分; 配置 key 是包名#userId.
 */
private data class AppEntry(
    val appInfo: ApplicationInfo,
    val userId: Int,
) {
    val packageName: String get() = appInfo.packageName
}

/** 把 pm list packages 的输出解析成包名集合 (每行 "package:xxx"). */
private fun parsePmPackages(out: List<String>): Set<String> {
    val result = LinkedHashSet<String>()
    for (line in out) {
        val trimmed = line.trim()
        if (trimmed.startsWith("package:")) {
            val name = trimmed.substring("package:".length)
            if (name.isNotEmpty()) result.add(name)
        }
    }
    return result
}

/** 解析 `pm list users` 输出, 返回 [userId to 名字] (名字取 UserInfo{11:DualApps:...} 中间那段). */
private fun parsePmUsers(out: List<String>): List<Pair<Int, String>> {
    val result = ArrayList<Pair<Int, String>>()
    val regex = Regex("""UserInfo\{(\d+):([^:}]*):""")
    for (line in out) {
        val m = regex.find(line) ?: continue
        val id = m.groupValues[1].toIntOrNull() ?: continue
        result.add(id to m.groupValues[2])
    }
    return result
}


@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun MainScreen() {
    val handler = remember { Handler(Looper.getMainLooper()) }
    val context = LocalContext.current
    val packageManager = context.packageManager
    val tabsStateHolder = rememberSaveableStateHolder()
    val scope = rememberCoroutineScope()
    // 切页时用来收掉焦点和输入法: 设置页开着搜索切到别的页面, 键盘要跟着消失.
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current

    /**
     * 读取「当前用户 + 其它安卓用户 (工作资料 / 双开 / 访客)」里安装的应用.
     *
     * <p>当前用户直接走 PackageManager (有完整 ApplicationInfo / 图标 / label); 其它用户
     * 公开 API 拿不到列表 (getInstalledApplicationsAsUser 是隐藏 API, 普通 app 不能调),
     * 所以用 root shell 的 `pm list packages --user <id>` 拿包名, 再用
     * `PackageManager.getApplicationInfo(pkg, ...)` 拿主用户下同名的 ApplicationInfo 复用
     * 图标和 label. 同一包在别的用户里可能是另一个版本 (较少见), 图标/名字一样, 配置按
     * 包名#userId 独立保存, 不影响功能.
     */
    suspend fun getInstalledApps(context: Context, hasRoot: Boolean): Triple<List<AppEntry>, String?, String?> {
        val pm = context.packageManager
        // 「显示系统软件」打开时列出全部已安装的包 (SystemUI / 设置 / 桌面 / 相册 / 超级小爱…),
        // 一个都不藏: 关键组件只是显示出来, 冻结仍然被硬保护名单挡住.
        // 关着的时候只列用户应用, Google 全家桶例外 (需要在面板里单独放行后才会冻结).
        val showSystemApps = AppPrefs.showSystemApps
        val showOtherUsers = AppPrefs.showOtherUsers
        // 上游 v2.2 多级兜底: getInstalledApplications 异常/为空时退回
        // getInstalledPackages、launcher 查询, 失败原因交给界面显示重试.
        val primaryResult = nep.timeline.cirno.client.AppListLoader.load(context, showSystemApps)
        val primary = primaryResult.apps
        fun visible(info: ApplicationInfo): Boolean =
            showSystemApps || CommonConstants.isGoogleFamily(info.packageName) || !PKGUtils.isSystemApp(info)

        val result = ArrayList<AppEntry>()
        val seen = HashSet<String>()
        for (info in primary) {
            if (!visible(info)) continue
            val uid = info.uid
            val userId = PKGUtils.getUserId(uid)
            val key = info.packageName + "#" + userId
            if (seen.add(key)) result.add(AppEntry(info, userId))
        }
        if (!showOtherUsers || !hasRoot)
            return Triple(result, primaryResult.error, primaryResult.notice)

        // 其它用户: 先问系统有哪些用户 (pm list users), 再逐用户问包名.
        val usersOut = runCatching {
            Shell.cmd("pm list users 2>/dev/null").exec().out
        }.getOrDefault(emptyList())
        val users = parsePmUsers(usersOut)
        val primaryPkgs = primary.associateBy { it.packageName }
        val pmInfoCache = HashMap<String, ApplicationInfo?>()
        for ((userId, _) in users) {
            if (userId == PKGUtils.getUserId(android.os.Process.myUid())) continue
            val pkgOut = runCatching {
                Shell.cmd("pm list packages --user $userId 2>/dev/null").exec().out
            }.getOrDefault(emptyList())
            val pkgs = parsePmPackages(pkgOut)
            for (pkg in pkgs) {
                val key = pkg + "#" + userId
                if (!seen.add(key)) continue
                // 优先复用主用户同包名的 ApplicationInfo (图标/label/系统标记都一致).
                var info = primaryPkgs[pkg]
                if (info == null) {
                    info = pmInfoCache.getOrPut(pkg) {
                        runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull()
                    }
                }
                if (info == null) continue
                if (!visible(info)) continue
                result.add(AppEntry(info, userId))
            }
        }
        return Triple(result, primaryResult.error, primaryResult.notice)
    }

    val rootOk = remember { mutableStateOf(false) }
    val configOk = remember { mutableStateOf(false) }
    val apps = remember { mutableStateOf<List<AppEntry>>(emptyList()) }
    var appLabels by remember { mutableStateOf<Map<String, String>>(emptyMap()) }

    var searchQuery by remember { mutableStateOf("") }
    // 默认落在「首页」.
    var tab by remember { mutableStateOf(MainTab.HOME) }
    var detail by remember { mutableStateOf<AppDetailTarget?>(null) }
    var sheetApp by remember { mutableStateOf<AppEntry?>(null) }

    var runtime by remember { mutableStateOf<RuntimeState?>(null) }
    // 日志页是否打开: 首页「查看日志」按钮把 detail 置空并打开它.
    var showLogs by remember { mutableStateOf(false) }
    // 是否至少完成过一次运行状态读取, 用来区分「还在首次读取」和「模块确实没注入」.
    var runtimeChecked by remember { mutableStateOf(false) }
    var backProgress by remember { mutableFloatStateOf(0f) }
    // 应用列表是否正在读取: 用来区分「还在读」和「读完了但确实没有」, 后者要给重试入口.
    var appsLoading by remember { mutableStateOf(true) }
    // 读取失败的简短原因; 以及「用了备用来源 / 被系统软件过滤」等提示.
    var appsError by remember { mutableStateOf<String?>(null) }
    var appsNotice by remember { mutableStateOf<String?>(null) }

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    /**
     * 读取 root 权限 + 模块配置 + 应用列表 (首页状态、软件列表、设置页都依赖它).
     *
     * <p>抽成函数是因为「没有拿到应用列表」时用户可以点重试: 初次启动 root 授权慢 /
     * 用户第一次拒绝了 su / 包可见性还没生效, 都需要能重新来一次, 而不是一直转圈.
     */
    suspend fun reloadPermissionsAndApps() {
        appsLoading = true
        appsError = null
        appsNotice = null
        try {
            val hasRoot = withContext(Dispatchers.IO) {
                runCatching { Shell.getShell().isRoot }.getOrDefault(false)
            }
            rootOk.value = hasRoot
            if (hasRoot) {
                configOk.value = withContext(Dispatchers.IO) {
                    runCatching {
                        synchronized(nep.timeline.cirno.configs.ConfigWriter.LOCK) {
                            ConfigManager.manager.readConfigSU()
                        }
                    }.getOrDefault(false)
                }
            }
            val loaded = withContext(Dispatchers.IO) {
                val (list, error, notice) = getInstalledApps(context, hasRoot)
                val pm = context.packageManager
                // label 按包名缓存 (同包不同用户一样); 键是 包名#userId 让查找不用关心用户.
                val labels = HashMap<String, String>()
                val byPkg = HashMap<String, String>()
                for (entry in list) {
                    val pkg = entry.packageName
                    val label = byPkg.getOrPut(pkg) {
                        runCatching { entry.appInfo.loadLabel(pm).toString() }.getOrDefault(pkg)
                    }
                    labels[pkg + "#" + entry.userId] = label
                    labels.putIfAbsent(pkg, label)
                }
                Triple(list, labels, error to notice)
            }
            apps.value = loaded.first
            appLabels = loaded.second
            appsError = loaded.third.first
            appsNotice = loaded.third.second
        } catch (t: Throwable) {
            // 任何意外都不能让列表永远停在加载中: 记录原因并展示重试入口.
            Log.e("CirnoAppList", "刷新软件列表失败", t)
            apps.value = emptyList()
            appLabels = emptyMap()
            appsError = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
        } finally {
            appsLoading = false
        }
    }

    // 首次加载; 以及在设置里切换「显示系统软件」后自动重读列表 (开关本身是 snapshot state).
    LaunchedEffect(AppPrefs.showSystemApps, AppPrefs.showOtherUsers) {
        reloadPermissionsAndApps()
    }

    // 首页 / 底栏共用的运行时状态轮询. 打开详情页或长按面板时停掉，
    // 详情页自己有轮询，避免同时开多个 root shell.
    LaunchedEffect(rootOk.value, sheetApp, detail) {
        if (!rootOk.value) {
            runtimeChecked = true
            return@LaunchedEffect
        }
        if (sheetApp != null || detail != null)
            return@LaunchedEffect
        val lifecycleOwner = context as? LifecycleOwner ?: return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                runtime = withContext(Dispatchers.IO) {
                    runCatching { RuntimeClient.loadState() }.getOrNull()
                }
                runtimeChecked = true
                delay(2000)
            }
        }
    }

    // 返回手势: 详情页会跟着手指进度往右移动 (Android 13+ 的预测性返回)，
    // 松手取消就弹回，完成才真正切回上一页；设置 / 软件列表页返回首页.
    PredictiveBackHandler(enabled = detail != null || showLogs || tab != MainTab.HOME) { progress ->
        var completed = false
        try {
            progress.collect { backProgress = it.progress.coerceIn(0f, 1f) }
            completed = true
            when {
                detail != null -> detail = null
                showLogs -> showLogs = false
                tab != MainTab.HOME -> {
                    tab = MainTab.HOME
                    backProgress = 0f
                }
            }
        } finally {
            // 手势取消: 位移立刻归零, 详情页弹回原位.
            // 手势完成: 保留跟手位移不动, 让详情页在 AnimatedContent 的淡出过渡里停在手指
            // 松开的位置, 不会再叠加第二次位移; 下次点开应用时会把 backProgress 归零.
            if (!completed)
                backProgress = 0f
        }
    }

    AnimatedContent(
        targetState = detail,
        transitionSpec = {
            if (targetState != null) {
                (slideInHorizontally { it } + fadeIn()) togetherWith
                    (slideOutHorizontally { -it / 4 } + fadeOut())
            } else {
                // 返回时详情页已经跟着手势位移过了 (PredictiveBackHandler -> backProgress),
                // 这里再 slideOut 会叠加成两段位移. 所以退出只淡出、不再做水平位移.
                (slideInHorizontally { -it / 4 } + fadeIn()) togetherWith fadeOut()
            }
        },
        label = "detail"
    ) { target ->
        if (target == null) {
            // 用 SaveableStateHolder 保留三个 Tab 和详情的滚动位置:
            // AnimatedContent 会把离屏页面从 composition 移除, 不包一层的话滚回顶部.
            tabsStateHolder.SaveableStateProvider("main-tabs") {
                MainTabs(
                    context = context,
                    packageManager = packageManager,
                    apps = apps.value,
                    appLabels = appLabels,
                    searchQuery = searchQuery,
                    onSearchQueryChange = { searchQuery = it },
                    tab = tab,
                    onTabChange = { newTab ->
                        if (newTab != tab) {
                            // 离开当前页面前先清焦点 + 收键盘: 否则停在设置页搜索框里的输入法
                            // 会跟着切到别的页面, 切回来也不会自动收起.
                            focusManager.clearFocus(force = true)
                            keyboardController?.hide()
                            tab = newTab
                        }
                    },
                    runtime = runtime,
                    runtimeChecked = runtimeChecked,
                    rootOk = rootOk.value,
                    configOk = configOk.value,
                    onOpenLogs = { detail = null; showLogs = true },
                    stateHolder = tabsStateHolder,
                    onOpenApp = { entry ->
                        // 上一次返回手势留下的 backProgress 必须归零, 否则新详情页一进来就是偏移状态.
                        backProgress = 0f
                        detail = AppDetailTarget(
                            appName = appLabels[entry.packageName + "#" + entry.userId]
                                ?: appLabels[entry.packageName] ?: entry.packageName,
                            packageName = entry.packageName,
                            userId = entry.userId,
                        )
                        tab = MainTab.APPS
                    },
                    onLongPressApp = { sheetApp = it },
                    appsLoading = appsLoading,
                    appsError = appsError,
                    appsNotice = appsNotice,
                    onReloadApps = { scope.launch { reloadPermissionsAndApps() } },
                )
            }
        } else {
            tabsStateHolder.SaveableStateProvider("detail-${target.packageName}#${target.userId}") {
                AppDetailPage(
                    target = target,
                    onBack = { detail = null },
                    backProgress = backProgress,
                )
            }
        }
    }

    // 日志页: 全屏覆盖在主界面之上 (和详情页 / 在线图库一样, 不单独开 Activity).
    if (showLogs) {
        LogScreen(onBack = { showLogs = false })
    }

    sheetApp?.let { app ->
        val appLabel = appLabels[app.packageName + "#" + app.userId]
            ?: appLabels[app.packageName] ?: app.packageName
        ModalBottomSheet(
            onDismissRequest = { sheetApp = null },
            sheetState = sheetState,
        ) {
            AppSettingsContent(
                appName = appLabel,
                packageName = app.packageName,
                userId = app.userId,
            )
        }
    }

}

/** 三页主界面：顶部（软件列表 / 设置）标题或搜索框，底部三个 Tab. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MainTabs(
    context: Context,
    packageManager: PackageManager,
    apps: List<AppEntry>,
    appLabels: Map<String, String>,
    searchQuery: String,
    onSearchQueryChange: (String) -> Unit,
    tab: MainTab,
    onTabChange: (MainTab) -> Unit,
    runtime: RuntimeState?,
    runtimeChecked: Boolean,
    rootOk: Boolean,
    configOk: Boolean,
    onOpenLogs: () -> Unit,
    stateHolder: SaveableStateHolder,
    onOpenApp: (AppEntry) -> Unit,
    onLongPressApp: (AppEntry) -> Unit,
    appsLoading: Boolean,
    appsError: String?,
    appsNotice: String?,
    onReloadApps: () -> Unit,
) {
    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .imePadding(),
        containerColor = Color.Transparent,
        // 顶栏 / 底栏各自处理系统栏 inset, 这里清零避免重复: 首页没有顶栏,
        // 由 HomeScreen 自己加 statusBarsPadding; 底栏是 NavigationBar 自带导航栏 inset.
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            // 首页自带大标题, 设置页自带 TopAppBar, 只有软件列表页需要这里的搜索框.
            if (tab == MainTab.APPS) {
                MainHeader(
                    tab = tab,
                    searchQuery = searchQuery,
                    onSearchQueryChange = onSearchQueryChange,
                )
            }
        },
        bottomBar = {
            MainBottomBar(
                tab = tab,
                onTabChange = onTabChange,
            )
        },
    ) { padding ->
        AnimatedContent(
            targetState = tab,
            // tab 之间只做淡入淡出 (230ms); 左右滑动留给详情页的返回 / 进入动画.
            transitionSpec = {
                fadeIn(animationSpec = tween(230)) togetherWith fadeOut(animationSpec = tween(230))
            },
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            label = "tab"
        ) { target ->
            stateHolder.SaveableStateProvider("tab-${target.name}") {
                when (target) {
                    MainTab.HOME -> HomeScreen(
                        rootOk = rootOk,
                        configOk = configOk,
                        runtime = runtime,
                        onOpenLogs = onOpenLogs,
                    )

                    MainTab.APPS -> AppsTab(
                        context = context,
                        packageManager = packageManager,
                        apps = apps,
                        appLabels = appLabels,
                        searchQuery = searchQuery,
                        runtime = runtime,
                        runtimeChecked = runtimeChecked,
                        appsLoading = appsLoading,
                        appsError = appsError,
                        appsNotice = appsNotice,
                        rootOk = rootOk,
                        onReload = onReloadApps,
                        onOpenApp = onOpenApp,
                        onLongPressApp = onLongPressApp,
                    )

                    MainTab.SETTINGS -> SettingsScreen(
                        runtime = runtime,
                        rootOk = rootOk,
                        configOk = configOk,
                    )
                }
            }
        }
    }
}

/** 底部导航栏: 三个 Tab, 选中 filled 图标 + secondaryContainer 指示器, 未选中 outlined. */
@Composable
private fun MainBottomBar(
    tab: MainTab,
    onTabChange: (MainTab) -> Unit,
) {
    NavigationBar(
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        tonalElevation = 0.dp,
        // 让底栏背景延伸到手势导航区域, 而不是在导航栏上方多出一条背景色.
        windowInsets = NavigationBarDefaults.windowInsets,
    ) {
        MainTab.entries.forEach { item ->
            val selected = tab == item
            NavigationBarItem(
                selected = selected,
                onClick = { onTabChange(item) },
                icon = {
                    Icon(
                        imageVector = if (selected) item.icon else item.outlinedIcon,
                        contentDescription = item.label,
                    )
                },
                label = {
                    Text(
                        text = item.label,
                        style = MaterialTheme.typography.labelMedium,
                    )
                },
                colors = NavigationBarItemDefaults.colors(
                    selectedIconColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    selectedTextColor = MaterialTheme.colorScheme.onSurface,
                    indicatorColor = MaterialTheme.colorScheme.secondaryContainer,
                    unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                ),
            )
        }
    }
}

/** 顶部：软件列表页是搜索框，设置页是标题；切换时做淡入淡出. */
@Composable
private fun MainHeader(
    tab: MainTab,
    searchQuery: String,
    onSearchQueryChange: (String) -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.background,
        modifier = Modifier.fillMaxWidth()
    ) {
        AnimatedContent(
            targetState = tab,
            transitionSpec = { fadeIn() togetherWith fadeOut() },
            label = "header"
        ) { target ->
            Column(
                modifier = Modifier
                    .statusBarsPadding()
                    .padding(horizontal = 12.dp, vertical = 6.dp)
            ) {
                when (target) {
                    // 首页不显示顶栏, 这里只是保证 when 完整.
                    MainTab.HOME -> Unit
                    MainTab.APPS -> {
                        OutlinedTextField(
                            value = searchQuery,
                            onValueChange = onSearchQueryChange,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(56.dp),
                            placeholder = { Text("搜索应用名 / 包名") },
                            leadingIcon = {
                                Icon(Icons.Default.Search, contentDescription = null)
                            },
                            trailingIcon = {
                                if (searchQuery.isNotEmpty()) {
                                    IconButton(onClick = { onSearchQueryChange("") }) {
                                        Icon(Icons.Default.Close, contentDescription = "清空搜索")
                                    }
                                }
                            },
                            singleLine = true,
                            shape = RoundedCornerShape(28.dp),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.92f),
                                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.86f),
                            )
                        )
                    }

                    MainTab.SETTINGS -> {
                        Column(modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp)) {
                            Text(
                                text = "设置",
                                style = MaterialTheme.typography.headlineSmall,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = "外观 / 背景 / 通用 / 内存回收 / 关于",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 软件列表页. */
@Composable
private fun AppsTab(
    context: Context,
    packageManager: PackageManager,
    apps: List<AppEntry>,
    appLabels: Map<String, String>,
    searchQuery: String,
    runtime: RuntimeState?,
    runtimeChecked: Boolean,
    appsLoading: Boolean,
    appsError: String?,
    appsNotice: String?,
    rootOk: Boolean,
    onReload: () -> Unit,
    onOpenApp: (AppEntry) -> Unit,
    onLongPressApp: (AppEntry) -> Unit,
) {
    if (apps.isEmpty()) {
        // 读完了还是空: 多半是 root 没授权 / 包可见性没生效, 给一个能重试的空状态,
        // 而不是一直转圈让用户以为卡死.
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 32.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (appsLoading) {
                CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    text = "正在读取应用列表…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Text(
                    text = if (appsError != null) "读取应用列表失败" else "没有读取到应用列表",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = when {
                        appsError != null ->
                            "系统接口返回错误：$appsError\n可以点下面的按钮重试；若一直失败，请把这段错误发给开发者。"
                        appsNotice != null -> appsNotice
                        rootOk ->
                            "可能是应用的「包可见性」限制，点下面的按钮重新读取。"
                        else ->
                            "需要先授予 root 权限（KernelSU / Magisk / APatch），授权后点下面的按钮重新检测。"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Spacer(modifier = Modifier.height(20.dp))
                Button(
                    onClick = onReload,
                    shape = MaterialTheme.shapes.extraLarge,
                ) {
                    Text("重新检测权限并加载")
                }
            }
        }
        return
    }

    val filteredApps = remember(apps, appLabels, searchQuery) {
        val query = searchQuery.trim()
        if (query.isEmpty()) {
            apps
        } else {
            apps.filter { entry ->
                val label = appLabels[entry.packageName + "#" + entry.userId]
                    ?: appLabels[entry.packageName] ?: entry.packageName
                val userKey = (if (entry.userId == 0) "" else entry.userId.toString() + "#") + entry.packageName
                label.contains(query, ignoreCase = true) ||
                    entry.packageName.contains(query, ignoreCase = true) ||
                    userKey.contains(query, ignoreCase = true)
            }
        }
    }

    // 每次 runtime 更新只建一次索引; 排序 / 列表项查状态都是 O(1), 避免在比较器里
    // 反复 RuntimeClient.findApp (原来 500 个应用时会做几十万次线性查找).
    val runtimeIndex = remember(runtime) {
        runtime?.apps?.associateBy { runtimeKey(it.packageName, it.userId) } ?: emptyMap()
    }

    val sortedApps = remember(filteredApps, runtimeIndex, AppPrefs.sortBackgroundFirst) {
        val backgroundFirst = AppPrefs.sortBackgroundFirst
        filteredApps.sortedWith(
            compareBy<AppEntry> { entry ->
                if (!backgroundFirst) {
                    0
                } else {
                    val state = runtimeIndex[runtimeKey(entry.packageName, entry.userId)]
                    if (state != null && state.liveProcesses > 0 && !state.visible) 0 else 1
                }
            }.thenByDescending { entry ->
                if (!backgroundFirst) {
                    0
                } else {
                    runtimeIndex[runtimeKey(entry.packageName, entry.userId)]?.liveProcesses ?: 0
                }
            }.thenByDescending { entry ->
                AppConfigs.isWhiteApp(entry.packageName, entry.userId)
            }.thenBy { entry ->
                (appLabels[entry.packageName + "#" + entry.userId]
                    ?: appLabels[entry.packageName] ?: entry.packageName).lowercase()
            }
        )
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        if (sortedApps.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "没有匹配的应用",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
            ) {
                if (rootOk && runtimeChecked && runtime == null) {
                    item(key = "runtime-hint") {
                        Text(
                            text = "system_server 尚未注入，暂时无法读取运行状态和内存占用。请到首页查看「框架检测」。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                        )
                    }
                }
                if (!appsNotice.isNullOrBlank()) {
                    item(key = "apps-notice") {
                        Text(
                            text = appsNotice,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                        )
                    }
                }
                items(
                    items = sortedApps,
                    key = { entry -> entry.userId.toString() + "#" + entry.packageName }
                ) { entry ->
                    AppItem(
                        appInfo = entry.appInfo,
                        userId = entry.userId,
                        appName = appLabels[entry.packageName + "#" + entry.userId]
                            ?: appLabels[entry.packageName] ?: entry.packageName,
                        packageManager = packageManager,
                        runtimeAvailable = runtime != null,
                        appState = runtimeIndex[runtimeKey(entry.packageName, entry.userId)],
                        onOpen = { onOpenApp(entry) },
                        onLongPress = { onLongPressApp(entry) },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AppItem(
    appInfo: ApplicationInfo,
    /** 该条目所属的安卓用户 (主用户 / 工作资料 / 双开); 不能用 appInfo.uid 算, 其它用户的
     * ApplicationInfo 是复用主用户的那份, uid 是主用户的. */
    userId: Int,
    appName: String,
    packageManager: PackageManager,
    runtimeAvailable: Boolean,
    appState: AppRuntimeState?,
    onOpen: () -> Unit,
    onLongPress: () -> Unit,
) {
    var appIcon by remember(appInfo.packageName) {
        mutableStateOf(AppIconCache.get(appInfo.packageName))
    }
    LaunchedEffect(appInfo.packageName) {
        if (appIcon == null) {
            appIcon = withContext(Dispatchers.IO) {
                AppIconCache.load(packageManager, appInfo)
            }
        }
    }

    val context = LocalContext.current
    val white = AppConfigs.isWhiteApp(appInfo.packageName, userId)
    // 用户自己开的「强制保护」: 列表里标出来, 免得以为它还能被冻.
    val extraProtected = AppConfigs.isExtraProtected(appInfo.packageName, userId)
    val googleProtected = CommonConstants.isGoogleFamily(appInfo.packageName) &&
        !AppConfigs.getOptions(appInfo.packageName, userId).allowFreezeGoogle

    // 内存: system_server 约 15 秒采样一次并量化到 1 MB.
    // 每个应用后面都给出一个状态: 运行中显示实际占用, 未运行显示「未运行」, 读不到显示「未知」.
    val isSystemApp = PKGUtils.isSystemApp(appInfo)
    // 硬保护名单里的系统关键组件 (SystemUI / 设置 / 电话 / 内容提供者…): 默认不能冻结.
    val hardBlocked = SystemAppGuard.isHardBlocked(appInfo.packageName)
    // 手写的「强制忽略保护规则」: 命中后连硬保护名单都放开 (android 自身除外).
    val forceFreeze = AppConfigs.isForceFreeze(appInfo.packageName, userId)
    val neverFreezable = SystemAppGuard.isNeverFreezable(appInfo.packageName)

    val memoryBytes = appState?.memoryBytes ?: 0L
    val memoryApprox = appState?.memoryApprox == true
    val memoryLabel = remember(memoryBytes, memoryApprox, appState, runtimeAvailable) {
        when {
            memoryBytes > 0 ->
                (if (memoryApprox) "≈ " else "") + Formatter.formatShortFileSize(context, memoryBytes)
            appState != null -> "内存未知"
            runtimeAvailable -> "未运行"
            else -> null
        }
    }

    // 按下时轻微缩小 + 涟漪: 列表项整块是一张 32dp 圆角的卡片.
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.975f else 1f,
        animationSpec = CirnoMotion.spatial(),
        label = "appItemScale",
    )

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            },
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(
                    interactionSource = interactionSource,
                    indication = ripple(),
                    onClick = onOpen,
                    onLongClick = onLongPress,
                )
                .padding(horizontal = 14.dp, vertical = 12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(MaterialTheme.shapes.medium)
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                contentAlignment = Alignment.Center
            ) {
                val icon = appIcon
                if (icon != null) {
                    Image(
                        bitmap = icon,
                        contentDescription = null,
                        modifier = Modifier.size(48.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = (if (white) "(白名单) " else "") +
                            (if (extraProtected) "(受保护) " else "") +
                            (if (forceFreeze) "(强制放开) " else "") +
                            (if (googleProtected) "(Google 保护) " else "") + appName,
                        style = MaterialTheme.typography.titleMedium,
                        color = when {
                            white -> MaterialTheme.colorScheme.primary
                            googleProtected -> MaterialTheme.colorScheme.error
                            else -> MaterialTheme.colorScheme.onSurface
                        },
                        modifier = Modifier.weight(1f, fill = false),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    // 名字后追加内存占用; 长名字会先省略号截断, 内存数字始终可见.
                    memoryLabel?.let { label ->
                        Text(
                            text = "· $label",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 6.dp),
                            maxLines = 1
                        )
                    }
                    if (neverFreezable || (hardBlocked && !forceFreeze)) {
                        // 硬保护名单: 默认不能冻; 只有在手写了「强制忽略保护规则」后才放开.
                        Text(
                            text = "不可冻结",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier
                                .padding(start = 6.dp)
                                .background(
                                    MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.6f),
                                    RoundedCornerShape(6.dp),
                                )
                                .padding(horizontal = 5.dp, vertical = 1.dp),
                        )
                    } else if (isSystemApp || hardBlocked) {
                        // 系统应用标记: 提醒这是系统包, 冻结需要在面板里单独放行.
                        Text(
                            text = "系统",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.tertiary,
                            modifier = Modifier
                                .padding(start = 6.dp)
                                .background(
                                    MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.6f),
                                    RoundedCornerShape(6.dp),
                                )
                                .padding(horizontal = 5.dp, vertical = 1.dp),
                        )
                    }
                }
                Text(
                    text = (if (userId == 0) "" else "$userId#") + appInfo.packageName,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                AppStatusBadge(
                    appState = appState,
                    runtimeAvailable = runtimeAvailable,
                )
            }
        }
    }
}

/** 应用列表里的冻结状态徽章. */
@Composable
private fun AppStatusBadge(appState: AppRuntimeState?, runtimeAvailable: Boolean) {
    // 未运行时标题后面已经显示「未运行」, 这里不再重复一遍.
    if (!runtimeAvailable || appState == null)
        return

    val scheme = MaterialTheme.colorScheme
    val (text, color) = when {
        appState.frozenProcesses > 0 && appState.frozenProcesses >= appState.liveProcesses ->
            "❄ 已冻结" to scheme.primary

        appState.frozenProcesses > 0 -> "部分冻结" to scheme.tertiary
        appState.visible -> "前台运行" to scheme.primary
        appState.bubble -> "气泡中" to scheme.tertiary
        appState.audio -> "后台播放" to scheme.tertiary
        else -> "后台运行 · ${appState.liveProcesses} 进程" to scheme.onSurfaceVariant
    }

    Row(
        modifier = Modifier.padding(top = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .background(color, CircleShape)
        )
        Spacer(modifier = Modifier.width(4.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = color
        )
    }
}

/** 应用详情页（原独立 Activity 改为内部页面，返回键和手势都能触发动画）. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AppDetailPage(
    target: AppDetailTarget,
    onBack: () -> Unit,
    backProgress: Float,
) {
    Scaffold(
        modifier = Modifier.graphicsLayer {
            translationX = backProgress * size.width * 0.32f
            alpha = 1f - backProgress * 0.12f
        },
        containerColor = Color.Transparent,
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
                title = {
                    Column {
                        Text(
                            text = target.appName + (if (target.userId == 0) "" else "#${target.userId}"),
                            style = MaterialTheme.typography.titleLarge,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = target.packageName,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            )
        }
    ) { padding ->
        AppSettingsContent(
            appName = target.appName,
            packageName = target.packageName,
            userId = target.userId,
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        )
    }
}
