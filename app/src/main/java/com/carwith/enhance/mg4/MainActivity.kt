package com.carwith.enhance.mg4

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.DropdownEntry
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.SmallTopAppBar
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Back
import top.yukonga.miuix.kmp.menu.OverlayIconDropdownMenu
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.preference.SliderPreference
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.darkColorScheme
import top.yukonga.miuix.kmp.theme.lightColorScheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MiuixTheme(
                colors = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()
            ) {
                SettingsScreen()
            }
        }
    }
}
@Composable
fun SettingsScreen() {
    var dpiScale by remember { mutableStateOf(loadDpiScale()) }
    var classicCard by remember { mutableStateOf(loadClassicCard()) }
    var castFps by remember { mutableStateOf(loadCastFps()) }
    var phoneCastCard by remember { mutableStateOf(loadPhoneCastCard()) }
    var diagEnabled by remember { mutableStateOf(loadDiagEnabled()) }
    var page by remember { mutableStateOf(Page.Main) }

    // XposedService 是异步绑定的：绑定完成前 prefs() 返回 null，上面读到的是默认值。
    // 绑定完成后重新加载一次真实配置；若用户在此期间已手动改过，则以用户操作为准。
    var userEdited by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        var waited = 0
        while (CarModApplication.service == null && waited < 5000) {
            delay(50)
            waited += 50
        }
        if (CarModApplication.service != null && !userEdited) {
            try {
                dpiScale = loadDpiScale()
                classicCard = loadClassicCard()
                castFps = loadCastFps()
                phoneCastCard = loadPhoneCastCard()
                diagEnabled = loadDiagEnabled()
            } catch (t: Throwable) {
                // 框架异常时保持默认值，不崩溃
                android.util.Log.w("CarWith-MG4", "reload prefs failed: ${t.message}")
            }
        }
    }


    val context = LocalContext.current
    var hideIcon by remember { mutableStateOf(isIconHidden(context)) }

    // 子页面时拦截系统返回键，回到上一级（主页面）
    BackHandler(enabled = page != Page.Main) {
        page = Page.Main
    }

    // 页面切换动画：进子页从右滑入+淡入，返回向左滑出+淡出
    AnimatedContent(
        targetState = page,
        transitionSpec = {
            if (targetState != Page.Main) {
                // 进入子页：新页面从右滑入
                (slideInHorizontally { it / 3 } + fadeIn()) togetherWith
                    (slideOutHorizontally { -it / 3 } + fadeOut())
            } else {
                // 返回主页面：主页面从左滑入
                (slideInHorizontally { -it / 3 } + fadeIn()) togetherWith
                    (slideOutHorizontally { it / 3 } + fadeOut())
            }
        }
    ) { target ->
        when (target) {
            Page.Main -> MainPage(
                context = context,
                dpiScale = dpiScale,
                classicCard = classicCard,
                castFps = castFps,
                phoneCastCard = phoneCastCard,
                diagEnabled = diagEnabled,
                hideIcon = hideIcon,
                onDpiScaleChange = {
                    userEdited = true
                    val snapped = (Math.round(it * 10f) / 10f).coerceIn(0.5f, 3.0f)
                    dpiScale = snapped // 拖动中只更新 UI，落盘放在松手时统一 commit
                },
                onDpiScaleCommit = {
                    val snapped = (Math.round(dpiScale * 10f) / 10f).coerceIn(0.5f, 3.0f)
                    saveDpiScaleSync(snapped)
                },
                onClassicCardChange = {
                    userEdited = true
                    classicCard = it
                    saveClassicCard(it)
                    hideIcon = isIconHidden(context)
                },
                onCastFpsChange = { userEdited = true; castFps = it },
                onCastFpsCommit = { saveCastFpsSync(castFps) },
                onPhoneCastCardChange = {
                    userEdited = true
                    phoneCastCard = it
                    savePhoneCastCard(it)
                },
                onDiagChange = {
                    userEdited = true
                    diagEnabled = it
                    saveDiagEnabled(it)
                },
                onOpenDiag = { page = Page.Diag },
                onHideIconChange = {
                    hideIcon = it
                    setIconHidden(context, it)
                },
                onOpenReward = { page = Page.Reward },
                onOpenLicense = { page = Page.License }
            )
            Page.Reward -> RewardScreen(onBack = { page = Page.Main })
            Page.Diag -> DiagScreen(onBack = { page = Page.Main })
            Page.License -> LicenseScreen(onBack = { page = Page.Main })
        }
    }
}

private enum class Page { Main, Reward, Diag, License }

@Composable
private fun MainPage(
    context: android.content.Context,
    dpiScale: Float,
    classicCard: Boolean,
    castFps: Int,
    phoneCastCard: Boolean,
    diagEnabled: Boolean,
    hideIcon: Boolean,
    onDpiScaleChange: (Float) -> Unit,
    onDpiScaleCommit: () -> Unit,
    onClassicCardChange: (Boolean) -> Unit,
    onCastFpsChange: (Int) -> Unit,
    onCastFpsCommit: () -> Unit,
    onPhoneCastCardChange: (Boolean) -> Unit,
    onDiagChange: (Boolean) -> Unit,
    onOpenDiag: () -> Unit,
    onHideIconChange: (Boolean) -> Unit,
    onOpenReward: () -> Unit,
    onOpenLicense: () -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = "MG4易连·CarWith",
                actions = {
                    // 右上角汉堡菜单（miuix 官方 OverlayIconDropdownMenu）
                    OverlayIconDropdownMenu(
                        entries = listOf(
                            DropdownEntry(
                                items = listOf(
                                    DropdownItem(
                                        text = "打开 CarWith 应用信息",
                                        onClick = { openAppInfo(context, "com.miui.carlink") }
                                    )
                                )
                            )
                        )
                    ) {
                        Text(
                            text = "⋮",
                            fontSize = 22.sp,
                            color = if (isSystemInDarkTheme()) Color.White else Color.Black,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                        )
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
        ) {
            Card {
                SmallTitle(text = "功能")
                SliderPreference(
                    value = dpiScale,
                    onValueChange = { newValue ->
                        onDpiScaleChange(newValue)
                    },
                    onValueChangeFinished = {
                        onDpiScaleCommit()
                    },
                    title = "地图 DPI 缩放",
                    summary = "当前 %.1fx，默认 1.3x".format(dpiScale),
                    valueRange = 0.5f..3.0f,
                    steps = 24
                )
                SliderPreference(
                    value = castFpsToSlider(castFps),
                    onValueChange = { newPos ->
                        onCastFpsChange(sliderToCastFps(newPos))
                    },
                    onValueChangeFinished = {
                        onCastFpsCommit()
                    },
                    title = "投屏帧率（实验功能，不一定生效）",
                    summary = "当前 ${castFpsLabel(castFps)}",
                    valueRange = 0f..4f,
                    steps = 3
                )
                SwitchPreference(
                    checked = phoneCastCard,
                    onCheckedChange = { checked ->
                        onPhoneCastCardChange(checked)
                    },
                    title = "手机投屏卡片",
                    summary = "在经典卡片桌面中开启被隐藏的「手机投屏」卡片"
                )
                SwitchPreference(
                    checked = classicCard,
                    onCheckedChange = { checked ->
                        onClassicCardChange(checked)
                    },
                    title = "经典卡片桌面图标",
                    summary = "在车机应用列表里显示，一键切换到全屏界面。"
                )
                SwitchPreference(
                    checked = hideIcon,
                    onCheckedChange = { checked ->
                        onHideIconChange(checked)
                    },
                    title = "隐藏桌面图标",
                    summary = "隐藏后可从 LSPosed 管理器进入"
                )
            }

            Card {
                SmallTitle(text = "诊断（仅排障用）")
                SwitchPreference(
                    checked = diagEnabled,
                    onCheckedChange = { checked -> onDiagChange(checked) },
                    title = "诊断开关",
                    summary = if (diagEnabled) {
                        "已开启：打开后去车里点一下经典卡片，日志写在 CarWith 私有目录。改完需重启 CarWith 生效"
                    } else {
                        "关闭时不做任何记录，行为与旧版一致。开启后重启 CarWith 生效"
                    }
                )
                ArrowPreference(
                    title = "查看诊断日志",
                    summary = "最近一次记录（文件在 CarWith 私有目录 files/ 下）",
                    onClick = { onOpenDiag() }
                )
            }

            Card {
                SmallTitle(text = "关于")
                ArrowPreference(
                    title = "版本",
                    summary = try {
                        // 直接读安装包版本，避免每版都要手改这里的字符串
                        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "未知"
                    } catch (t: Throwable) {
                        "未知"
                    },
                    endActions = {}
                )
                ArrowPreference(
                    title = "适配的 CarWith 版本",
                    summary = "4.0.14 / 4.0.23（双版本自动探测）",
                    endActions = {}
                )
                ArrowPreference(
                    title = "作者",
                    summary = "酷安@蘑菇蘑菇蛋蛋",
                    endActions = {}
                )
                ArrowPreference(
                    title = "致谢开源项目",
                    summary = "miuix · libxposed · Compose 等",
                    onClick = { onOpenLicense() }
                )
            }

            // 底部打赏入口：灰色居中
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 16.dp)
                    .clickable { onOpenReward() },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "如果这个应用帮到了你，可以点击此处打赏作者",
                    color = Color.Gray,
                    fontSize = 12.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 24.dp)
                )
            }
        }
    }
}

// ========== 诊断日志页（v2.7.29）==========

/** 可能出现的诊断日志目录，按优先级排列（车机端 CarDiag.resolveFile 同序） */
private val DIAG_DIRS = listOf(
    "/storage/emulated/0/Download/MG4车机相关/车机日志",
    "/storage/emulated/0/Android/data/com.miui.carlink/files",
    "/data/data/com.miui.carlink/files",
    "/data/local/tmp"
)

/** 找出最新的那份诊断日志；找不到返回 null */
private fun latestDiagFile(): java.io.File? {
    val cands = ArrayList<java.io.File>()
    for (d in DIAG_DIRS) {
        val dir = java.io.File(d)
        val list = dir.listFiles { f -> f.isFile && f.name.startsWith("CarWith-MG4-diag-") } ?: continue
        cands.addAll(list)
    }
    return cands.maxByOrNull { it.lastModified() }
}

@Composable
fun DiagScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var reload by remember { mutableStateOf(0) }
    val file = remember(reload) { latestDiagFile() }
    val content = remember(reload, file) {
        try {
            file?.readText()?.takeLast(200_000) ?: ""
        } catch (t: Throwable) {
            "读取失败：" + t.message
        }
    }

    Scaffold(
        topBar = {
            SmallTopAppBar(
                title = "诊断日志",
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(MiuixIcons.Back, contentDescription = "返回")
                    }
                },
                actions = {
                    // 用 ArrowPreference 刷新更稳妥，这里放个纯文字按钮
                    IconButton(onClick = { reload++ }) {
                        Text(
                            text = "刷新",
                            fontSize = 14.sp,
                            color = if (isSystemInDarkTheme()) Color.White else Color.Black
                        )
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
        ) {
            Card {
                SmallTitle(text = "日志位置")
                ArrowPreference(
                    title = if (file != null) file.name else "没有找到日志",
                    summary = file?.absolutePath ?: "先打开上面的「诊断开关」并重启 CarWith，再连车机点一次经典卡片",
                    endActions = {}
                )
                if (file != null) {
                    ArrowPreference(
                        title = "复制全部日志到剪贴板",
                        summary = "共 ${content.length} 字符",
                        onClick = {
                            try {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                                cm.setPrimaryClip(android.content.ClipData.newPlainText("CarWith-MG4-diag", content))
                                Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
                            } catch (t: Throwable) {
                                Toast.makeText(context, "复制失败：" + t.message, Toast.LENGTH_SHORT).show()
                            }
                        }
                    )
                }
            }
            if (content.isNotEmpty()) {
                Card {
                    SmallTitle(text = "内容")
                    Text(
                        text = content,
                        fontSize = 11.sp,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                    )
                }
            }
        }
    }
}

// 打开指定应用的系统「应用信息」页
private fun openAppInfo(context: Context, packageName: String) {
    try {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
        intent.data = Uri.parse("package:$packageName")
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    } catch (t: Throwable) {
        Toast.makeText(context, "无法打开应用信息", Toast.LENGTH_SHORT).show()
    }
}

// 打开外部链接（浏览器）
private fun openUrl(context: Context, url: String) {
    try {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    } catch (t: Throwable) {
        Toast.makeText(context, "无法打开链接", Toast.LENGTH_SHORT).show()
    }
}

// 是否隐藏桌面图标（alias 组件被禁用 = 隐藏）
private fun isIconHidden(context: Context): Boolean {
    return try {
        val cn = ComponentName(context, "com.carwith.enhance.mg4.MainActivityLauncher")
        context.packageManager.getComponentEnabledSetting(cn) ==
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
    } catch (t: Throwable) {
        false
    }
}

private fun setIconHidden(context: Context, hidden: Boolean) {
    try {
        val cn = ComponentName(context, "com.carwith.enhance.mg4.MainActivityLauncher")
        val state = if (hidden) {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        }
        context.packageManager.setComponentEnabledSetting(cn, state, PackageManager.DONT_KILL_APP)
    } catch (t: Throwable) {
        // 忽略，避免影响其它功能
    }
}

@Composable
fun RewardScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    Scaffold(
        topBar = {
            SmallTopAppBar(
                title = "支持作者",
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            MiuixIcons.Back,
                            contentDescription = "返回"
                        )
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Image(
                painter = painterResource(R.drawable.mm_reward_qrcode),
                contentDescription = "打赏二维码",
                modifier = Modifier
                    .size(280.dp)
                    .clickable {
                        Toast.makeText(context, "~微信捐赠码~", Toast.LENGTH_SHORT).show()
                    }
            )
            Text(
                text = "插件完全免费，赞赏与否不影响插件功能",
                color = Color.Gray,
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 16.dp)
            )
        }
    }
}

@Composable
fun LicenseScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    Scaffold(
        topBar = {
            SmallTopAppBar(
                title = "致谢",
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            MiuixIcons.Back,
                            contentDescription = "返回"
                        )
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
        ) {
            // 感谢说明文字
            Text(
                text = "感谢以下开源项目让这个工具成为可能",
                fontSize = 13.sp,
                color = Color.Gray,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp)
            )
            Card {
                SmallTitle(text = "开源组件")
                ArrowPreference(
                    title = "miuix",
                    summary = "compose-miuix-ui/miuix · Apache 2.0",
                    onClick = { openUrl(context, "https://github.com/compose-miuix-ui/miuix") }
                )
                ArrowPreference(
                    title = "libxposed",
                    summary = "libxposed/api · Apache 2.0",
                    onClick = { openUrl(context, "https://github.com/libxposed/api") }
                )
                ArrowPreference(
                    title = "JetBrains Compose Multiplatform",
                    summary = "JetBrains · Apache 2.0",
                    onClick = { openUrl(context, "https://github.com/JetBrains/compose-multiplatform") }
                )
                ArrowPreference(
                    title = "AndroidX",
                    summary = "AOSP · Apache 2.0",
                    onClick = { openUrl(context, "https://developer.android.com/jetpack/androidx") }
                )
                ArrowPreference(
                    title = "Kotlin",
                    summary = "JetBrains · Apache 2.0",
                    onClick = { openUrl(context, "https://github.com/JetBrains/kotlin") }
                )
            }
        }
    }
}

// ========== 配置读写（通过 XposedService 的 RemotePreferences） ==========

// 异常保护：getRemotePreferences 是同步 IPC，框架异常时返回 null 而不是让组合崩溃
private fun prefs(): android.content.SharedPreferences? = runCatching {
    CarModApplication.service?.getRemotePreferences("default")
}.getOrNull()

private fun loadDpiScale(): Float {
    return prefs()?.getFloat(CarLinkModEntry.KEY_DPI_SCALE, CarLinkModEntry.DEFAULT_DPI_SCALE)
        ?: CarLinkModEntry.DEFAULT_DPI_SCALE
}

private fun loadClassicCard(): Boolean {
    return prefs()?.getBoolean(CarLinkModEntry.KEY_CLASSIC_CARD, CarLinkModEntry.DEFAULT_CLASSIC_CARD)
        ?: CarLinkModEntry.DEFAULT_CLASSIC_CARD
}

private fun loadDiagEnabled(): Boolean {
    return prefs()?.getBoolean(CarLinkModEntry.KEY_DIAG, CarLinkModEntry.DEFAULT_DIAG)
        ?: CarLinkModEntry.DEFAULT_DIAG
}

/** 诊断开关同步落盘：车机端要立刻读到，异步 apply 可能不生效 */
private fun saveDiagEnabled(value: Boolean) {
    CarModApplication.commitPrefs { e ->
        e.putBoolean(CarLinkModEntry.KEY_DIAG, value)
    }
}

/** 滑块松手时同步落盘，确保退出前配置已保存（apply 是异步的，可能丢） */
private fun saveDpiScaleSync(value: Float) {
    CarModApplication.commitPrefs { e ->
        e.putFloat(CarLinkModEntry.KEY_DPI_SCALE, value)
    }
}

private fun saveClassicCard(value: Boolean) {
    CarModApplication.writePrefs { p ->
        p.edit().putBoolean(CarLinkModEntry.KEY_CLASSIC_CARD, value).apply()
    }
}

private fun loadPhoneCastCard(): Boolean {
    return prefs()?.getBoolean(CarLinkModEntry.KEY_PHONE_CAST_CARD, CarLinkModEntry.DEFAULT_PHONE_CAST_CARD)
        ?: CarLinkModEntry.DEFAULT_PHONE_CAST_CARD
}

private fun savePhoneCastCard(value: Boolean) {
    CarModApplication.writePrefs { p ->
        p.edit().putBoolean(CarLinkModEntry.KEY_PHONE_CAST_CARD, value).apply()
    }
}

// ========== 投屏帧率档位（5 档） ==========
// 滑条位置 0..4 → 实际帧率（最左 25，最右跟随 CarWith）
// 位置 0 -> 25 FPS（最省电）
// 位置 1 -> 30 FPS
// 位置 2 -> 45 FPS
// 位置 3 -> 60 FPS（最流畅）
// 位置 4 -> -1（跟随 CarWith，不干预）

private val CAST_FPS_OPTIONS = intArrayOf(25, 30, 45, 60, -1)

private fun loadCastFps(): Int {
    return prefs()?.getInt(CarLinkModEntry.KEY_CAST_FPS, CarLinkModEntry.DEFAULT_CAST_FPS)
        ?: CarLinkModEntry.DEFAULT_CAST_FPS
}

/** 投屏帧率滑块松手时同步落盘 */
private fun saveCastFpsSync(value: Int) {
    CarModApplication.commitPrefs { e ->
        e.putInt(CarLinkModEntry.KEY_CAST_FPS, value)
    }
}

private fun castFpsToSlider(fps: Int): Float {
    val idx = CAST_FPS_OPTIONS.indexOfFirst { it == fps }
    return if (idx >= 0) idx.toFloat() else 4f // 未知值默认跟随（最右）
}

private fun sliderToCastFps(pos: Float): Int {
    val idx = pos.toInt().coerceIn(0, 4)
    return CAST_FPS_OPTIONS[idx]
}

private fun castFpsLabel(fps: Int): String {
    return when (fps) {
        25 -> "25 FPS · 最省电"
        30 -> "30 FPS · 标准"
        45 -> "45 FPS · 流畅"
        60 -> "60 FPS · 最流畅"
        else -> "跟随 CarWith"
    }
}