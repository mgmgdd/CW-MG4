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
        val diagEnabled = prefs?.getBoolean(CarLinkModEntry.KEY_DIAG, CarLinkModEntry.DEFAULT_DIAG)
            ?: CarLinkModEntry.DEFAULT_DIAG

        log("install start dpi=$dpiScale classicCard=$classicCardEnabled castFps=$castFps phoneCastCard=$phoneCastCardEnabled diag=$diagEnabled")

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
        hookClassicFullscreen(module, classLoader)

        // v2.7.29 诊断 hook：纯只读，开关关着一条都不挂
        CarDiag.start(diagEnabled)
        if (diagEnabled) {
            hookDiag(module, classLoader)
        }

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

    // ========== 9b. v2.7.29 诊断（纯只读，不改任何参数与返回值） ==========
    // 只回答三个问题：
    //   ① 车机应用列表里到底推了哪些条目（id / label / category），「经典卡片桌面」是哪一条；
    //   ② 点它之后车机给的是什么 appId / displayMode，走了哪条分支；
    //   ③ 手机端四个开关位（i3.i/p/q/r/t）与三个池（一个池多少条）当时是什么状态。
    // 全部答案落到 /storage/emulated/0/Android/data/com.miui.carlink/files/CarWith-MG4-diag-*.txt
    // 车机端源码依据（CarWith 4.0.23）：
    //   ControlChannel.getAllAppData() 返回 List<UCarProto$AppGeneralInfoMessage>，只含 id/label/category
    //   sendAppList() 把它塞进 GetAppListResponse 推给车机
    //   FWW.G(II) 是车机点应用的入口；d.X(II) 是最终出窗口/全屏的出口
    private fun hookDiag(module: XposedModule, cl: ClassLoader) {
        CarDiag.append("=== 诊断开始（v2.7.33，d.X改参驱动全屏 + 壁纸重解码）===")

        // ---- ① 应用列表上报内容 ----
        try {
            val cc = findClass(cl, "com.miui.carlink.databus.ControlChannel")
            if (cc != null) {
                val m = findMethod(cc, "getAllAppData", 0, "java.util.List")
                if (m != null) {
                    module.hook(m).intercept { chain ->
                        val ret = chain.proceed()
                        try {
                            CarDiag.append(CarDiag.dumpList("getAllAppData() 返回池", ret))
                        } catch (_: Throwable) {
                        }
                        ret
                    }
                    CarDiag.append("OK 已挂 getAllAppData()")
                } else {
                    CarDiag.append("FAIL 没找到 getAllAppData()")
                }
                // 池大小 + 开关位（d0 是应用池管理器）
                val d0 = findClass(cl, "com.carwith.common.utils.d0")
                if (d0 != null) {
                    val vm = findMethod(d0, "v", 0, "java.util.List")
                    if (vm != null) {
                        module.hook(vm).intercept { chain ->
                            val ret = chain.proceed()
                            try {
                                CarDiag.append(CarDiag.dumpItems("应用池 d0.v()", ret))
                            } catch (_: Throwable) {
                            }
                            ret
                        }
                        CarDiag.append("OK 已挂 d0.v()")
                    } else {
                        CarDiag.append("FAIL 没找到 d0.v()")
                    }
                }
            } else {
                CarDiag.append("FAIL 没找到 ControlChannel")
            }
        } catch (t: Throwable) {
            CarDiag.append("hook getAllAppData 抛异常: ${t.message}")
        }

        // ---- ② 点应用：入口 G / 出口 d.X / 显示模式 c.S ----
        try {
            val fww = findClassByFeature(
                cl,
                listOf(
                    "com.carwith.launcher.floating.FloatingWindCastWrapper",
                    "com.carwith.launcher.pub.floating.FloatingWindCastWrapper"
                )
            ) { c -> hasMethod(c, "G", 2, null) }
            if (fww != null) {
                val g = findMethod(fww, "G", 2, null)
                if (g != null) {
                    module.hook(g).setExceptionMode(XposedInterface.ExceptionMode.DEFAULT).intercept { chain ->
                        val a = chain.args
                        try {
                            val id = (a?.getOrNull(0) as? Int) ?: -1
                            val dm = (a?.getOrNull(1) as? Int) ?: -1
                            CarDiag.append(">>> 车机点应用 FWW.G(appId=$id, displayMode=$dm) 包名=${pkgOf(cl, id)}")
                            CarDiag.append(
                                CarDiag.dumpSwitchSingleton(
                                    cl, "com.carwith.common.utils.i3",
                                    listOf("i", "p", "q", "r", "t", "o", "j", "k", "s")
                                )
                            )
                        } catch (_: Throwable) {
                        }
                        chain.proceed()
                    }
                    CarDiag.append("OK 已挂 FWW.G(II)")
                } else {
                    CarDiag.append("FAIL 没找到 FWW.G(II)")
                }
            } else {
                CarDiag.append("FAIL 没找到 FloatingWindCastWrapper（类名又漂了）")
            }
            // 注意：d.X(II) 的钩子统一放到 hookPrivacyWindDisplayMode 里（记录+强制同一钩子），
            // 这里不再重复挂，否则两个钩子挂同一方法会互相覆盖，导致改参数不生效（v2.7.29 踩过）。
            val c = findClass(cl, "com.carwith.launcher.surface.c")
            val s = if (c != null) findMethod(c, "S", 2, null) else null
            if (s != null) {
                module.hook(s).setExceptionMode(XposedInterface.ExceptionMode.DEFAULT).intercept { chain ->
                    try {
                        val a = chain.args
                        CarDiag.append("c.S(appId=${a?.getOrNull(0)}, mode=${a?.getOrNull(1)}) 进入全屏/镜像")
                    } catch (_: Throwable) {
                    }
                    chain.proceed()
                }
                CarDiag.append("OK 已挂 c.S(II)")
            }
        } catch (t: Throwable) {
            CarDiag.append("hook FWW/d/c 抛异常: ${t.message}")
        }

        // ---- ③ 可写探测 ----
        CarDiag.probeWritable()
        CarDiag.append("诊断 hook 安装完毕")
    }

    // ========== 9. v2.7.4 经典卡片桌面 -> 全屏（只对 appId==12 生效） ==========
    // 根因（2026-12-11 装车日志实测 + dex 静态实测，CarWith 4.0.23）：
    //   连车机默认极简小窗时 G(11,0) 会调 i3.x(0x200)，把本地能力位从 0x70D 覆盖成只剩 512，
    //   丢失全屏位 bit4/bit8。用户点「经典卡片桌面」= G(12,1)：G 对 appId==12 既不刷新能力位、
    //   也不重置 mCurMode（仍=11），于是 i3.i()(a&4)==false 不走全屏通道 b.T，又因 o1/j.a(经典)==true
    //   把 displayMode 1->0，最终落到 d.X(12,0) 隐私小窗，表现为「点了进不去全屏只剩小窗」。
    // 修复：只对 appId==12 直接调用全屏通道 b.T(12,displayMode)（public static；实测其内部只启动
    //   全屏 app surface，经 carwith.launcher.ams.a.Z / p6.e.m，不触发手机镜像），
    //   其余 appId 10(镜像)/11(默认小窗) 原样放行，默认极简小窗完全不受影响。
    // 点「经典卡片桌面」(appId=12) 出全屏经典桌面。
    // 实测反馈：v2.7.4 走 b.T 会闪「应用流转加载中」后失败退回；而手动点车机卡片「全屏」按钮能全屏，
    // 且 displayMode=0 时 d.X 走 PORTRAIT_WINDOW（经典桌面竖着塞进小窗，比例错）。
    // 结论：正确出口是让 d.X(12) 用 displayMode=1 的 LANDSCAPE_FULLSCREEN(mode3) 横屏全屏，
    //   G(12,1) 内部会把 displayMode 清成 0，所以改在最终出口 d.X 上兜底。
    // 修复：hook d.X(II)：appId==12 时把 displayMode 强制为 1 再 proceed；
    //   不介入 G（避免「应用流转加载中」闪退），appId 10/11 一律放行，默认极简小窗不受影响。
    //   实测线索：字段 a = windCastModeID（由 m2.a.v(I) 写、j() 读），d.X 里非 10/11 会被判 invalid appId。
    /**
     * v2.7.27：只保留「阻止 G(II) 把 displayMode 清成 0」这一条行为改动。
     * 不写任何日志文件；撤掉 v2.7.19~v2.7.24 已证无效的绕过补丁与死代码，保证单变量实测。
     */
    private fun hookClassicFullscreen(module: XposedModule, cl: ClassLoader) {
        hookDisplayModeReset(module, cl)
        hookPrivacyWindDisplayMode(module, cl)
        hookFinalDisplayMode(module, cl)
        hookWallpaperResize(module, cl)
    }

    // ========== v2.7.33：全屏后壁纸横向拉伸修复 ==========
    //
    // 【真因（4.0.23 静态分析 + 两次逆向确认）】
    // 1) 数据层：f3.c.f(Context, boolean blur, String) = 壁纸解码入口，
    //    用 q2.v()/q2.t()（当前窗宽高）做 CENTER_CROP 裁剪，再包成 BitmapDrawable。
    // 2) 渲染层：HomeActivity.F2(Lf3/m) 与 MapPreBg.c(Lf3/m) 都是直接
    //    view.setBackground(BitmapDrawable)，没设 gravity；
    //    BitmapDrawable 默认 getGravity()==Gravity.FILL，按 view 尺寸非等比拉伸。
    // 3) 缺口：小窗→全屏时 q2.d/q2.e 被 PrivacyWindDispController.G/H 更新了，
    //    但没有任何逻辑触发壁纸重解码。于是全屏 view 上铺着旧的小窗尺寸 bitmap，
    //    FILL 把它横向拉长 → 肉眼看就是「几间小窗拉伸出来的」。
    //
    // 【修法】只挂一个 hook，改数据层不改渲染层：
    //    监听 q2.U(int)/T(int)（窗宽/窗高写入），前后尺寸一变就触发
    //    f3.l.A()（内部日志固定是 "handleReload"，走 N(true) 强制重解码）。
    //    bitmap 尺寸与 view 尺寸对齐后，FILL 退化为等比铺满，拉伸消失。
    //
    // 风险控制：
    // - 只在尺寸「真的变了」时触发，小窗内部重复写同值不触发。
    // - 重解码走 CarWith 自己的 ExecutorService（异步），不阻塞调用线程。
    // - 反射失败只打日志，绝不影响原逻辑（q2 的写入照常执行）。
    @Volatile
    private var lastWallW: Int = -1

    @Volatile
    private var lastWallH: Int = -1

    private fun hookWallpaperResize(module: XposedModule, cl: ClassLoader) {
        try {
            val q2 = cl.loadClass("com.carwith.common.utils.q2")
            val setW = q2.getDeclaredMethod("U", Int::class.javaPrimitiveType).also { it.isAccessible = true }
            val setH = q2.getDeclaredMethod("T", Int::class.javaPrimitiveType).also { it.isAccessible = true }
            val getW = q2.getDeclaredMethod("v").also { it.isAccessible = true }
            val getH = q2.getDeclaredMethod("t").also { it.isAccessible = true }

            // slot[0] = f3.l.A()（重解码方法），slot[1] = f3.l 单例；懒加载，避开启动早期类未就绪
            val slot = arrayOfNulls<Any>(2)
            val lastFire = java.util.concurrent.atomic.AtomicLong(0L)

            fun triggerReload(reason: String) {
                try {
                    val w = (getW.invoke(null) as? Int) ?: return
                    val h = (getH.invoke(null) as? Int) ?: return
                    if (w <= 0 || h <= 0) return
                    if (w == lastWallW && h == lastWallH) return
                    val ow = lastWallW
                    val oh = lastWallH
                    lastWallW = w
                    lastWallH = h
                    CarDiag.append("壁纸尺寸变化 $ow x $oh -> $w x $h（$reason）")
                    // 节流 500ms：一次尺寸变化 F2 与 MapPreBg 会连打两枪，只放第一枪过去
                    val now = System.currentTimeMillis()
                    if (now - lastFire.get() < 500) return
                    lastFire.set(now)
                    var m = slot[0] as? Method
                    if (m == null) {
                        val lm = cl.loadClass("f3.l")
                        val v = lm.getDeclaredMethod("v").also { it.isAccessible = true }
                        val inst = v.invoke(null) ?: return
                        m = inst.javaClass.getDeclaredMethod("A").also { it.isAccessible = true }
                        slot[0] = m
                        slot[1] = inst
                    }
                    m.invoke(slot[1])
                    CarDiag.append("已触发壁纸重解码（handleReload）")
                } catch (t: Throwable) {
                    try { CarDiag.append("壁纸重解码失败: " + t.message) } catch (_: Throwable) {}
                }
            }

            module.hook(setW).intercept { chain ->
                val ret = chain.proceed()
                triggerReload("q2.U")
                ret
            }
            module.hook(setH).intercept { chain ->
                val ret = chain.proceed()
                triggerReload("q2.T")
                ret
            }
            CarDiag.append("OK 已挂 q2.U/T（壁纸尺寸变化重解码）")
        } catch (t: Throwable) {
            try { CarDiag.append("FAIL hook q2.U/T: " + t.message) } catch (_: Throwable) {}
        }
    }

    // 最近一次进入 d.X 的 appId（仅日志用）。
    @Volatile
    private var lastAppId: Int = -1

    /**
     * v2.7.32：唯一一处 d.X(II) 钩子。
     * 真因：只强改 d.V 的 mode 只换了枚举、没动虚拟屏尺寸，所以窗口变大但画面被拉伸成小窗放大。
     * 正确做法：让 d.X 以 displayMode=1 进入（原生全屏分支），这样
     * PrivacyWindDispController.H(1)、CastController.setCurDisplayMode(1) 与 VD metrics 全部按全屏跑。
     * chain.args 只读，必须用 chain.proceed(Object[]) 传新参数。
     */
    private fun hookPrivacyWindDisplayMode(module: XposedModule, cl: ClassLoader) {
        try {
            val dCls = cl.loadClass("com.carwith.launcher.surface.d")
            val x = dCls.getDeclaredMethod(
                "X", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType
            ).also { it.isAccessible = true }
            module.hook(x).intercept { chain ->
                val a = chain.args
                if (a != null && a.size >= 2) {
                    val id = a[0] as Int
                    val dm = a[1] as Int
                    lastAppId = id
                    CarDiag.append("d.X 进入 appId=" + id + " dm=" + dm)
                    if (id == 12 && dm == 0) {
                        CarDiag.append("d.X appId=12 改参 dm 0->1（原生全屏分支）")
                        return@intercept chain.proceed(arrayOf<Any?>(id, 1))
                    }
                }
                chain.proceed()
            }
            CarDiag.append("OK 已挂 d.X(II)（12→全屏）")
        } catch (t: Throwable) {
            try { CarDiag.append("FAIL hook d.X: " + t.message) } catch (_: Throwable) {}
        }
    }

    /** v2.7.32：d.V 只做观察记录，不再强制改参（全屏由 d.X 改参驱动）。 */
    private fun hookFinalDisplayMode(module: XposedModule, cl: ClassLoader) {
        try {
            val dCls = cl.loadClass("com.carwith.launcher.surface.d")
            val v = dCls.getDeclaredMethod("V", Int::class.javaPrimitiveType).also { it.isAccessible = true }
            module.hook(v).intercept { chain ->
                val a = chain.args
                if (a != null && a.size >= 1) {
                    CarDiag.append("d.V 进入 mode=" + (a[0] as Int) + "（lastAppId=" + lastAppId + "）")
                }
                chain.proceed()
            }
            CarDiag.append("OK 已挂 d.V(I)（观察）")
        } catch (t: Throwable) {
            try { CarDiag.append("FAIL hook d.V: " + t.message) } catch (_: Throwable) {}
        }
    }

    /**
     * v2.7.25：hook o1.j.a(String)，对 com.miui.carlink 返回 false。
     * 新版 G(II) 新增：if (o1.j.a(FWW.i(appId))) displayMode = 0
     * 这导致点经典(12)时 displayMode 从 1 被清成 0，最终只给窗口不给全屏。
     * 旧版 4.0.14 没有这段清零逻辑。这里阻止它对 carlink 生效。
     */
    private fun hookDisplayModeReset(module: XposedModule, cl: ClassLoader) {
        try {
            val o1j = cl.loadClass("o1.j")
            val am = o1j.getDeclaredMethod("a", String::class.java).also { it.isAccessible = true }
            module.hook(am).intercept { chain ->
                val pkg = chain.args?.getOrNull(0) as? String ?: ""
                if (pkg == "com.miui.carlink") false else chain.proceed()
            }
        } catch (_: Throwable) {
        }
    }

    /** 诊断用：把 appId 反查成包名（只读，失败返回 "?"） */
    private fun pkgOf(cl: ClassLoader, appId: Int): String {
        return try {
            val fww = findClass(cl, "com.carwith.launcher.floating.FloatingWindCastWrapper") ?: return "?"
            val i = findMethod(fww, "i", 1, "java.lang.String") ?: return "?"
            i.invoke(null, appId) as? String ?: "?"
        } catch (_: Throwable) {
            "?"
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
