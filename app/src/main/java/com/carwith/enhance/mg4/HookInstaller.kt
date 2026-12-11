package com.carwith.enhance.mg4

import android.content.SharedPreferences
import android.util.Log
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hook 安装器：移植自 LSPilot v2.5.0 脚本的全部 hook 点。
 *
 * 核心机制（两条铁律）：
 * 1. v() 全局强制 true（已证伪无副作用）
 * 2. 过滤判断只在「标志位窗口」内强制 false，绝不全局 hook
 *
 * 双标志位：
 * - cardFilterFlag：卡片过滤/应用列表期间 true，此时过滤判断 -> false
 * - mirrFilterFlag：filterMirrCastMode 期间 true，此时过滤判断保持真实（保切换）
 *
 * ===== v2.7.0 双版本适配（2026-12-10）=====
 * CarWith 从 4.0.14 升到 4.0.23 后，混淆类名整体位移，部分方法名也变了。
 * 因此每个 hook 点都写成「候选列表」：先试 4.0.23 的位置，失败再试 4.0.14 的位置。
 * 命中哪个就打 [v4.0.23] / [v4.0.14] 日志，方便 logcat 判断当前跑的是哪套。
 *
 * 4.0.14 -> 4.0.23 实测映射（用 dex 静态分析逐类核对得出）：
 *   a3.q()                       -> i3.i() / i3.p() / i3.q() / i3.r()（拆成多个判断）
 *   a3.m()                       -> 未找到等价物（4.0.23 通知构建路径已无此开关）
 *   CustomCardViewModel.d()      -> CustomCardViewModel.e()（d 变成了静态资源映射表）
 *   d4.j.b()                     -> c4.j.b(List)   （混淆包 d4 -> c4）
 *   u1.j0(String,String)         -> CastController.setSystemProperty(String,String)Int
 *   t5.f.i(J)/j(II)/h()          -> s5.f.i(J)/j(II)/h()（混淆包 t5 -> s5）
 *   e4.a.g()/f()                 -> d4.a.g()/f()  （混淆包 e4 -> d4）
 *   其余（MinWindowsUtils.v / AddCardFragment.g0 / ControlChannel 两方法 /
 *         MapConfigManager.m / f0$a.run）类名方法名均未变。
 */
object HookInstaller {

    private const val TAG = "CarWith-MG4"

    // 三个 AtomicBoolean 标志位（核心机制，照搬 v2.5.0）
    private val cardFilterFlag = AtomicBoolean(false)
    private val mirrFilterFlag = AtomicBoolean(false)
    private val captureScreenFlag = AtomicBoolean(false)

    /**
     * 一个 hook 目标的候选描述。
     * paramCount 用来区分同名重载；ret 用来确认返回类型（Z=boolean, I=int, V=void）。
     */
    private data class Target(
        val cls: String,
        val meth: String,
        val paramCount: Int,
        val ret: String? = null,
        val tag: String = ""
    )

    fun install(module: XposedModule, classLoader: ClassLoader, prefs: SharedPreferences?) {
        // 读取配置（DPI 倍数 + 经典卡片图标开关 + 投屏帧率档位 + 手机投屏卡片开关）
        val dpiScale = prefs?.getFloat(CarLinkModEntry.KEY_DPI_SCALE, CarLinkModEntry.DEFAULT_DPI_SCALE)
            ?: CarLinkModEntry.DEFAULT_DPI_SCALE
        val classicCardEnabled = prefs?.getBoolean(CarLinkModEntry.KEY_CLASSIC_CARD, CarLinkModEntry.DEFAULT_CLASSIC_CARD)
            ?: CarLinkModEntry.DEFAULT_CLASSIC_CARD
        val castFps = prefs?.getInt(CarLinkModEntry.KEY_CAST_FPS, CarLinkModEntry.DEFAULT_CAST_FPS)
            ?: CarLinkModEntry.DEFAULT_CAST_FPS
        val phoneCastCardEnabled = prefs?.getBoolean(CarLinkModEntry.KEY_PHONE_CAST_CARD, CarLinkModEntry.DEFAULT_PHONE_CAST_CARD)
            ?: CarLinkModEntry.DEFAULT_PHONE_CAST_CARD

        log("install start dpi=$dpiScale classicCard=$classicCardEnabled castFps=$castFps phoneCastCard=$phoneCastCardEnabled")

        if (phoneCastCardEnabled) {
            hookMinWindowsUtilsV(module, classLoader)
        } else {
            log("phone_cast_card disabled, skip MinWindowsUtils.v hook")
        }
        hookCardFilterBool(module, classLoader)
        hookCaptureScreenBool(module, classLoader)
        hookCardFilterFlags(module, classLoader)
        if (classicCardEnabled) {
            hookControlChannel(module, classLoader)
        } else {
            log("classic_card disabled, skip ControlChannel hooks")
        }
        hookMapDpi(module, classLoader, dpiScale)
        hookCaptureScreen(module, classLoader)
        hookCastFps(module, classLoader, castFps)
        hookScreenshotFix(module, classLoader)
        hookFullscreenV3(module, classLoader)

        log("install done")
    }

    // ========== 1. MinWindowsUtils.v() -> 强制 true（全局） ==========
    private fun hookMinWindowsUtilsV(module: XposedModule, cl: ClassLoader) {
        val clazz = findClass(cl, "com.carwith.launcher.minwindows.MinWindowsUtils") ?: run {
            log("FAIL MinWindowsUtils not found")
            return
        }
        val method = findMethod(clazz, "v", 0, "Z") ?: run {
            log("FAIL MinWindowsUtils.v not found")
            return
        }
        module.hook(method)
            .setExceptionMode(XposedInterface.ExceptionMode.DEFAULT)
            .intercept { chain ->
                // before：强制返回 true，不调用原方法
                log("hook v() -> true")
                true
            }
        log("OK hooked MinWindowsUtils.v() -> true")
    }

    // ========== 2. 卡片/应用过滤判断 -> 窗口内 false ==========
    // 4.0.14: a3.q()
    // 4.0.23: i3.i() / i3.p() / i3.q() / i3.r()（一个开关被拆成四个维度）
    private fun hookCardFilterBool(module: XposedModule, cl: ClassLoader) {
        var hooked = 0

        // 4.0.23 候选：i3 的四个无参 boolean
        // 特征校验：i3 是单例类（e() 返回自身）且同时有 i()Z / q()Z，
        // 这样即使 4.0.14 里恰好也有个叫 i3 的无关类，也不会被误 hook。
        val i3 = findClassByFeature(cl, listOf("com.carwith.common.utils.i3")) { c ->
            hasMethod(c, "e", 0, c.name) &&
                hasMethod(c, "i", 0, "Z") &&
                hasMethod(c, "q", 0, "Z")
        }
        if (i3 != null) {
            // 2026-12-10 修正：只改 q()，不要改 i/p/r。
            // 依据：4.0.14 的 a3.q() 被 CustomCardViewModel.d() 调用，
            //       4.0.23 的 i3.q() 被 CustomCardViewModel.e() 调用，位置一一对应。
            // i() 被 MiuiEmbeddingDisplay / UCarActivityManagerService 调用（全屏/嵌入显示），
            // p() 被 BeforeThirdAppEmptyActivity 调用（启动前处理），
            // r() 是 q() 的下层基础开关（46 处调用）。
            // 把 i/p/r 一起改 false 会导致「卡片能显示但点击进不了全屏」。
            for (name in listOf("q")) {
                val m = findMethod(i3, name, 0, "Z") ?: continue
                module.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.DEFAULT)
                    .intercept { chain ->
                        if (cardFilterFlag.get() && !mirrFilterFlag.get()) {
                            log("hook i3.$name() -> false (filter window)")
                            false
                        } else {
                            chain.proceed()
                        }
                    }
                log("OK hooked i3.$name() conditional [v4.0.23]")
                hooked++
            }
        }

        // 4.0.14 候选：a3.q()
        val a3 = findClass(cl, "com.carwith.common.utils.a3")
        if (a3 != null) {
            val m = findMethod(a3, "q", 0, "Z")
            if (m != null) {
                module.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.DEFAULT)
                    .intercept { chain ->
                        if (cardFilterFlag.get() && !mirrFilterFlag.get()) {
                            log("hook a3.q() -> false (filter window)")
                            false
                        } else {
                            chain.proceed()
                        }
                    }
                log("OK hooked a3.q() conditional [v4.0.14]")
                hooked++
            }
        }

        if (hooked == 0) log("FAIL card filter bool not found (tried i3.i/p/q/r, a3.q)")
    }

    // ========== 2b. 截屏按钮开关 -> 窗口内 true ==========
    // 4.0.14: a3.m()
    // 4.0.23: 未找到等价物（通知构建路径 l0.h 已不再查询该开关），保留旧版兜底
    private fun hookCaptureScreenBool(module: XposedModule, cl: ClassLoader) {
        val a3 = findClass(cl, "com.carwith.common.utils.a3") ?: run {
            log("a3 not found, skip capture-screen bool (4.0.23 通知构建已无此开关)")
            return
        }
        val m = findMethod(a3, "m", 0, "Z") ?: run {
            log("a3.m not found, skip capture-screen bool [v4.0.23 无对应]")
            return
        }
        module.hook(m)
            .setExceptionMode(XposedInterface.ExceptionMode.DEFAULT)
            .intercept { chain ->
                if (captureScreenFlag.get()) {
                    log("hook a3.m() -> true (capture window)")
                    true
                } else {
                    chain.proceed()
                }
            }
        log("OK hooked a3.m() capture conditional [v4.0.14]")
    }

    // ========== 3. 卡片过滤三处设置 cardFilterFlag ==========
    private fun hookCardFilterFlags(module: XposedModule, cl: ClassLoader) {
        // 3a. AddCardFragment.g0 —— 两个版本都在，签名由 ()V 变为 (CustomCardViewModel)V
        flagWindowByCandidates(
            module, cl,
            listOf(
                Target("com.carwith.launcher.settings.car.fragment.AddCardFragment", "g0", 1, null, "v4.0.23"),
                Target("com.carwith.launcher.settings.car.fragment.AddCardFragment", "g0", 0, null, "v4.0.14")
            ),
            "AddCardFragment.g0"
        )

        // 3b. CustomCardViewModel：4.0.23 用 e()（d 已变成静态资源映射表），4.0.14 用 d()
        flagWindowByCandidates(
            module, cl,
            listOf(
                Target("com.carwith.launcher.settings.car.activity.bean.viewmodel.CustomCardViewModel", "e", 0, null, "v4.0.23"),
                Target("com.carwith.launcher.settings.car.activity.bean.viewmodel.CustomCardViewModel", "d", 0, null, "v4.0.14")
            ),
            "CustomCardViewModel"
        )

        // 3c. 混淆类：4.0.23 = c4.j.b(List)V，4.0.14 = d4.j.b()
        // 特征校验：卡片过滤类同时持有 a(List)List（过滤）与 b(List)V（回写），缺一不可。
        flagWindowByCandidates(
            module, cl,
            listOf(
                Target("c4.j", "b", 1, null, "v4.0.23"),
                Target("d4.j", "b", 0, null, "v4.0.14")
            ),
            "cardFilterFlag 混淆点"
        ) { c ->
            // 只对 4.0.23 的 c4.j 做严格校验；4.0.14 的 d4.j 维持原样（旧版已在实机验证过）
            if (c.name == "c4.j") {
                hasMethod(c, "a", 1, null) && hasMethod(c, "b", 1, null) && hasMethod(c, "d", 0, "Z")
            } else {
                true
            }
        }
    }

    /** 按候选顺序尝试，命中第一个可用的就装，并打日志说明用了哪套 */
    private fun flagWindowByCandidates(
        module: XposedModule,
        cl: ClassLoader,
        targets: List<Target>,
        label: String,
        featureCheck: ((Class<*>) -> Boolean)? = null
    ) {
        for (t in targets) {
            val clazz = findClass(cl, t.cls) ?: continue
            if (featureCheck != null) {
                val ok = try {
                    featureCheck(clazz)
                } catch (e: Throwable) {
                    false
                }
                if (!ok) continue
            }
            val method = findMethod(clazz, t.meth, t.paramCount, t.ret) ?: continue
            module.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.DEFAULT)
                .intercept { chain ->
                    cardFilterFlag.set(true)
                    try {
                        chain.proceed()
                    } finally {
                        cardFilterFlag.set(false)
                    }
                }
            log("OK flag window $label -> ${t.cls}.${t.meth} [${t.tag}]")
            return
        }
        log("FAIL $label not found (tried ${targets.joinToString { it.cls + "." + it.meth }})")
    }

    // ========== 4. ControlChannel（经典卡片图标 + 覆盖标志） ==========
    private fun hookControlChannel(module: XposedModule, cl: ClassLoader) {
        val clazz = findClass(cl, "com.miui.carlink.databus.ControlChannel") ?: run {
            log("FAIL ControlChannel not found")
            return
        }

        // 4a. getAllAppData -> cardFilterFlag 窗口（图标出现）
        val getAllAppData = findMethod(clazz, "getAllAppData", 0, null)
        if (getAllAppData != null) {
            module.hook(getAllAppData)
                .setExceptionMode(XposedInterface.ExceptionMode.DEFAULT)
                .intercept { chain ->
                    cardFilterFlag.set(true)
                    try {
                        chain.proceed()
                    } finally {
                        cardFilterFlag.set(false)
                    }
                }
            log("OK flag window ControlChannel.getAllAppData")
        } else {
            log("FAIL ControlChannel.getAllAppData not found")
        }

        // 4b. filterMirrCastMode -> mirrFilterFlag 窗口（保切换）
        // 4.0.23 签名由 ()V 变为 (List)V，这里按参数个数 1 优先，回退 0
        val filterMirr = findMethod(clazz, "filterMirrCastMode", 1, null)
            ?: findMethod(clazz, "filterMirrCastMode", 0, null)
        if (filterMirr != null) {
            module.hook(filterMirr)
                .setExceptionMode(XposedInterface.ExceptionMode.DEFAULT)
                .intercept { chain ->
                    mirrFilterFlag.set(true)
                    try {
                        chain.proceed()
                    } finally {
                        mirrFilterFlag.set(false)
                    }
                }
            log("OK flag window ControlChannel.filterMirrCastMode (params=${filterMirr.parameterTypes.size})")
        } else {
            log("FAIL ControlChannel.filterMirrCastMode not found")
        }
    }

    // ========== 5. MapConfigManager.m() -> DPI 放大 ==========
    private fun hookMapDpi(module: XposedModule, cl: ClassLoader, dpiScale: Float) {
        val clazz = findClass(cl, "com.carwith.launcher.map.MapConfigManager") ?: run {
            log("FAIL MapConfigManager not found")
            return
        }
        val method = findMethod(clazz, "m", 0, "I") ?: run {
            log("FAIL MapConfigManager.m not found")
            return
        }
        module.hook(method)
            .setExceptionMode(XposedInterface.ExceptionMode.DEFAULT)
            .intercept { chain ->
                val original = chain.proceed()
                if (original is Number) {
                    val oi = original.toInt()
                    val ni = (oi * dpiScale).toInt()
                    if (ni != oi) {
                        log("DPI m()=$oi -> $ni (scale=$dpiScale)")
                        return@intercept ni
                    }
                }
                original
            }
        log("OK hooked MapConfigManager.m() dpi x$dpiScale")
    }

    // ========== 6. 车机截屏按钮（通知构建期间放行开关） ==========
    // 4.0.14: castfwk.b0.a(Context,Builder) / castfwk.l0.m()
    // 4.0.23: b0 已无方法、l0 重构为 FocusNotificationHelper（h(String)V 发通知），
    //         通知构建里不再查询截屏开关，故本项在 4.0.23 上按「无需 hook」处理。
    private fun hookCaptureScreen(module: XposedModule, cl: ClassLoader) {
        var hooked = 0

        // 4.0.14 候选：b0.a(Context, Notification.Builder)
        val b0 = findClass(cl, "com.miui.carlink.castfwk.b0")
        if (b0 != null) {
            val method = findMethod(b0, "a", 2, null)
            if (method != null) {
                module.hook(method)
                    .setExceptionMode(XposedInterface.ExceptionMode.DEFAULT)
                    .intercept { chain ->
                        captureScreenFlag.set(true)
                        try {
                            chain.proceed()
                        } finally {
                            captureScreenFlag.set(false)
                        }
                    }
                log("OK flag window b0.a (capture) [v4.0.14]")
                hooked++
            }
        }

        // 4.0.14 候选：l0.m()
        val l0 = findClass(cl, "com.miui.carlink.castfwk.l0")
        if (l0 != null) {
            val method = findMethod(l0, "m", 0, null)
            if (method != null) {
                module.hook(method)
                    .setExceptionMode(XposedInterface.ExceptionMode.DEFAULT)
                    .intercept { chain ->
                        captureScreenFlag.set(true)
                        try {
                            chain.proceed()
                        } finally {
                            captureScreenFlag.set(false)
                        }
                    }
                log("OK flag window l0.m (capture) [v4.0.14]")
                hooked++
            }
        }

        if (hooked == 0) {
            log("capture button hooks skipped (v4.0.23 通知构建路径已无对应开关，功能依赖官方实现)")
        }
    }

    // ========== 7. CastFrameRateLimiter.run() -> 投屏帧率档位 ==========
    // 逆向结论（2026-09-28 MCP）：
    //   f0$a.run() = CastFrameRateLimiter.run()，投屏时把 persist.sys.carlink.fps 写为 120
    // 方案：hook run() 只打日志当观察点；真正改值见 hookSystemPropertyFps。
    private fun hookCastFps(module: XposedModule, cl: ClassLoader, castFps: Int) {
        if (castFps <= 0) {
            log("cast_fps follow mode (-1), skip hook")
            return
        }
        val clazz = findClass(cl, "com.carwith.common.utils.f0\$a") ?: run {
            log("FAIL f0\$a (CastFrameRateLimiter) not found")
            return
        }
        val method = findMethod(clazz, "run", 0, "V") ?: run {
            log("FAIL f0\$a.run not found")
            return
        }
        module.hook(method)
            .setExceptionMode(XposedInterface.ExceptionMode.DEFAULT)
            .intercept { chain ->
                log("cast_fps: f0\$a.run() called, mode=$castFps")
                chain.proceed()
            }
        log("OK hooked f0\$a.run() fps=$castFps (log only)")
        // 真正改值的 hook
        hookSystemPropertyFps(module, cl, castFps)
    }

    // ========== 7b. 写 persist.sys.carlink.fps 时替换值 ==========
    // 4.0.14: u1.j0(String key, String value)  —— SystemProperties.set 的反射封装
    // 4.0.23: CastController.setSystemProperty(String key, String value) -> int（方法名未混淆）
    private fun hookSystemPropertyFps(module: XposedModule, cl: ClassLoader, castFps: Int) {
        var hooked = false

        // 4.0.23 优先
        val cc = findClass(cl, "com.miui.carlink.castfwk.CastController")
        if (cc != null) {
            val m = findMethod(cc, "setSystemProperty", 2, null)
            if (m != null) {
                hookPropWriter(module, m, castFps, "CastController.setSystemProperty", "v4.0.23")
                hooked = true
            }
        }

        // 4.0.14 兜底
        if (!hooked) {
            val u1 = findClass(cl, "com.carwith.common.utils.u1")
            if (u1 != null) {
                val m = findMethod(u1, "j0", 2, null)
                if (m != null) {
                    hookPropWriter(module, m, castFps, "u1.j0", "v4.0.14")
                    hooked = true
                }
            }
        }

        if (!hooked) log("FAIL fps property writer not found (tried CastController.setSystemProperty, u1.j0)")
    }

    private fun hookPropWriter(
        module: XposedModule,
        method: Method,
        castFps: Int,
        label: String,
        ver: String
    ) {
        module.hook(method)
            .setExceptionMode(XposedInterface.ExceptionMode.DEFAULT)
            .intercept { chain ->
                val args = chain.args
                if (args != null && args.size >= 2) {
                    val key = args[0] as? String
                    if (key == "persist.sys.carlink.fps") {
                        val oldVal = args[1] as? String ?: ""
                        log("cast_fps: set $key=$oldVal -> $castFps")
                        // 直接改 args 数组（libxposed args 是可写数组），再原样 proceed
                        args[1] = castFps.toString()
                    }
                }
                chain.proceed()
            }
        log("OK hooked $label() fps rewrite -> $castFps [$ver]")
    }

    // ========== 8. 截屏修复：全屏经典卡片模式下 PixelCopy 截 Surface 不可靠 ==========
    // 截图链路（4.0.14）：CaptureScreenReceiver.a() -> t5/f.m() -> 按 SDK 分流
    //     SDK==34 -> j(宽,高) -> u1.b0() -> ScreenCapture.captureDisplay（官方，可靠）
    //     SDK!=34 -> i(1000) -> d2/b PixelCopy.request(Surface)（全屏经典卡片下错位）
    // 4.0.23 实测：t5/f -> s5/f（方法名 i/j/h 未变），e4/a -> d4/a（g() 单例、f() 取 Display 未变）
    private fun hookScreenshotFix(module: XposedModule, cl: ClassLoader) {
        // 目标类：截屏管理。4.0.23=s5.f，4.0.14=t5.f。
        // 混淆包名会位移，所以这里用「方法特征」校验，避免 4.0.14 里恰好也叫 s5.f 的无关类被误 hook。
        val bitmap = "android.graphics.Bitmap"
        val clazz = findClassByFeature(
            cl,
            listOf("s5.f", "t5.f")
        ) { c ->
            hasMethod(c, "i", 1, bitmap) && hasMethod(c, "j", 2, bitmap) && hasMethod(c, "h", 0, null)
        } ?: run {
            log("FAIL screenshot manager (s5.f / t5.f) not found by feature")
            return
        }
        val clsName = clazz.name

        // i(J)Bitmap —— PixelCopy 截图（被 hook 目标）
        val methodI = findMethod(clazz, "i", 1, bitmap) ?: run {
            log("FAIL $clsName.i not found")
            return
        }
        // j(II)Bitmap —— ScreenCapture 官方截图
        val methodJ = findMethod(clazz, "j", 2, bitmap) ?: run {
            log("FAIL $clsName.j not found")
            return
        }
        // h()Self —— 静态单例方法（不依赖 thisObject，稳定）
        val methodH = findMethod(clazz, "h", 0, null) ?: run {
            log("FAIL $clsName.h (singleton) not found")
            return
        }
        // CarlinkServiceConnector 单例（4.0.23=d4.a，4.0.14=e4.a）
        // 特征：g() 返回自身（单例），f() 返回 Display
        val connectorClazz = findClassByFeature(
            cl,
            listOf("d4.a", "e4.a")
        ) { c ->
            hasMethod(c, "g", 0, null) && hasMethod(c, "f", 0, "android.view.Display")
        } ?: run {
            log("FAIL connector (d4.a / e4.a) not found by feature")
            return
        }
        val methodG = findMethod(connectorClazz, "g", 0, null) ?: run {
            log("FAIL ${connectorClazz.name}.g not found")
            return
        }
        val methodF = findMethod(connectorClazz, "f", 0, null) ?: run {
            log("FAIL ${connectorClazz.name}.f (getDisplay) not found")
            return
        }

        module.hook(methodI)
            .setExceptionMode(XposedInterface.ExceptionMode.DEFAULT)
            .intercept { chain ->
                try {
                    // 拿截屏管理单例（h() 静态方法），避免依赖 thisObject
                    val singleton = methodH.invoke(null)
                    if (singleton == null) return@intercept chain.proceed()

                    // 拿 Connector 单例 -> Display -> 真实尺寸（横屏完整画面）
                    val connector = methodG.invoke(null)
                    if (connector == null) return@intercept chain.proceed()
                    val display = methodF.invoke(connector) as? android.view.Display
                    if (display == null) return@intercept chain.proceed()

                    val realSize = android.graphics.Point()
                    display.getRealSize(realSize)
                    val w = realSize.x
                    val h = realSize.y
                    if (w <= 0 || h <= 0) return@intercept chain.proceed()
                    log("screenshot_fix: try ScreenCapture path ${w}x$h (display realSize) [$clsName]")
                    // 调 j(w, h) 走官方截屏
                    val bmp = methodJ.invoke(singleton, w, h)
                    if (bmp != null) {
                        log("screenshot_fix: ScreenCapture OK")
                        return@intercept bmp
                    }
                    log("screenshot_fix: ScreenCapture returned null, fallback")
                } catch (t: Throwable) {
                    log("screenshot_fix: exception, fallback -> ${t.message}")
                }
                chain.proceed()
            }
        log("OK hooked $clsName.i() screenshot fix (display realSize) [${connectorClazz.name}]")
    }

    // ========== 工具方法 ==========
    private fun findClass(cl: ClassLoader, name: String): Class<*>? {
        return try {
            cl.loadClass(name)
        } catch (t: Throwable) {
            null
        }
    }

    /** 按候选类名逐个尝试，并用 check 校验「方法特征」，命中才返回（防止混淆包位移后误匹配同名无关类） */
    private fun findClassByFeature(
        cl: ClassLoader,
        names: List<String>,
        check: (Class<*>) -> Boolean
    ): Class<*>? {
        for (n in names) {
            val c = findClass(cl, n) ?: continue
            val ok = try {
                check(c)
            } catch (t: Throwable) {
                false
            }
            if (ok) return c
        }
        return null
    }

    // ========== 9. v2.7.3 诊断包：经典卡片桌面 -> 全屏（只读探测） ==========
    // v2.7.2 强制 displayMode=3 实车无效。2026-12-11 两个子代理 dex 分析结论：
    //   displayMode 在真正 manager(d.X/a.e0) 里只判 0/1，从不判 2/3，不是布局决定项。
    //   1) 上行能力位：negotiator.a.<init> 里 mSupportWorkModes=1805(0x70D=1|4|8|256|512|1024)，
    //      经 negotiator.a.h(a)I -> ClientKeyNegotiator.A -> UCarProto$AuthRequest.setWorkModes 上报。
    //   2) 本地降级：com.carwith.launcher.surface.d.X 读 m2/a.i:Z(isRestartSimpleLauncher)，
    //      为真时 "simple-fullscreen -> simple-window" 降级成小窗。
    //   3) appId: 10 -> c.S(MirrWindCastMgr)，11 -> d.X(PrivacyWindCastMgr)。
    // 本版不改任何行为，只把真实值落到 Download/CarWith-MG4-diag.txt，等装车实测后
    // 再精确 hook，避免默认极简小窗被一起改掉。
    private fun hookFullscreenV3(module: XposedModule, cl: ClassLoader) {
        // --- 1. G(II)：点卡片/连车机时进哪个 appId、传什么 displayMode ---
        val fw = findClass(cl, "com.carwith.launcher.surface.FloatingWindCastWrapper")
        val g = fw?.let { findMethod(it, "G", 2, "V") }
        if (g != null) {
            module.hook(g)
                .setExceptionMode(XposedInterface.ExceptionMode.DEFAULT)
                .intercept { chain ->
                    val a = chain.args
                    if (a != null && a.size >= 2) diag("G(II): appId=${a[0]} displayMode=${a[1]}")
                    chain.proceed()
                }
            log("OK hook G(II) [diag]")
        } else {
            log("FAIL FloatingWindCastWrapper.G(II) not found")
        }

        // --- 2. d.X(II)：PrivacyWindCastMgr 分派，看 displayMode 真实取值 ---
        val surf = findClass(cl, "com.carwith.launcher.surface.d")
        val dx = surf?.let { findMethod(it, "X", 2, "V") }
        if (dx != null) {
            module.hook(dx)
                .setExceptionMode(XposedInterface.ExceptionMode.DEFAULT)
                .intercept { chain ->
                    val a = chain.args
                    if (a != null && a.size >= 2) diag("d.X(II): appId=${a[0]} displayMode=${a[1]}")
                    chain.proceed()
                }
            log("OK hook d.X(II) [diag]")
        } else {
            log("FAIL surface.d.X(II) not found")
        }

        // --- 3. 上行能力位：negotiator.a.h(a)I 真实值 ---
        val neg = findClass(cl, "com.miui.carlink.castfwk.negotiator.a")
        val h = neg?.let { findMethod(it, "h", 1, "I") }
        if (h != null) {
            module.hook(h)
                .setExceptionMode(XposedInterface.ExceptionMode.DEFAULT)
                .intercept { chain ->
                    val r = chain.proceed()
                    if (r is Int) diag("negotiator.a.h: workModes=$r (0x${Integer.toHexString(r)})")
                    r
                }
            log("OK hook negotiator.a.h [diag]")
        } else {
            log("FAIL negotiator.a.h not found")
        }

        // --- 4. i3 能力位（4.0.23 才有；4.0.9 类名不同，找不到就跳过）---
        val i3 = findClassByFeature(cl, listOf("com.carwith.common.utils.i3")) { c ->
            hasMethod(c, "e", 0, c.name) && hasMethod(c, "p", 0, "Z") && hasMethod(c, "r", 0, "Z")
        }
        if (i3 != null) {
            for (n in listOf("p", "r", "o", "q")) {
                val m = findMethod(i3, n, 0, "Z") ?: continue
                module.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.DEFAULT)
                    .intercept { chain ->
                        val v = chain.proceed()
                        diag("i3.$n()=$v")
                        v
                    }
            }
            log("OK hook i3.p/r/o/q [diag]")
        } else {
            log("i3 not found (diag) - 4.0.9 或无此开关，跳过")
        }

        // --- 5. m2/a.d()Z：isRestartSimpleLauncher 真实值 ---
        val m2 = findClass(cl, "m2.a")
        val d = m2?.let { findMethod(it, "d", 0, "Z") }
        if (d != null) {
            module.hook(d)
                .setExceptionMode(XposedInterface.ExceptionMode.DEFAULT)
                .intercept { chain ->
                    val v = chain.proceed()
                    diag("m2/a.d()(isRestartSimpleLauncher)=$v")
                    v
                }
            log("OK hook m2.a.d [diag]")
        } else {
            log("FAIL m2.a.d not found")
        }
    }

    // 诊断文件：/sdcard/Download/CarWith-MG4-diag.txt（每次启动截断重写）
    private val diagInit = AtomicBoolean(false)

    private fun diag(msg: String) {
        log("DIAG $msg")
        try {
            val f = java.io.File("/sdcard/Download/CarWith-MG4-diag.txt")
            if (diagInit.compareAndSet(false, true)) {
                f.parentFile?.mkdirs()
                f.writeText("CarWith-MG4 diag ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())}\n", Charsets.UTF_8)
            }
            f.appendText(java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date()) + "  " + msg + "\n", Charsets.UTF_8)
        } catch (t: Throwable) {
            log("diag write fail: $t")
        }
    }

    private fun hasMethod(clazz: Class<*>, name: String, paramCount: Int, ret: String?): Boolean {
        return findMethod(clazz, name, paramCount, ret) != null
    }

    /**
     * 按 名字 + 参数个数 + 返回类型 精确查找方法。
     * CarWith 混淆后同一个类里常有多个同名重载（如 i3 同时有 i()Z 和 i(Context)I），
     * 只按名字取第一个会取错，必须加上参数个数与返回类型。
     */
    private fun findMethod(clazz: Class<*>, name: String, paramCount: Int, ret: String?): Method? {
        return try {
            clazz.declaredMethods.firstOrNull { m ->
                m.name == name &&
                    m.parameterTypes.size == paramCount &&
                    (ret == null || typeCode(m.returnType) == ret)
            }?.also { it.isAccessible = true }
        } catch (t: Throwable) {
            null
        }
    }

    private fun typeCode(c: Class<*>): String = when (c.name) {
        "boolean" -> "Z"
        "byte" -> "B"
        "char" -> "C"
        "short" -> "S"
        "int" -> "I"
        "long" -> "J"
        "float" -> "F"
        "double" -> "D"
        "void" -> "V"
        else -> c.name
    }

    private fun log(msg: String) {
        Log.println(Log.INFO, TAG, "[CarMod] $msg")
    }
}
