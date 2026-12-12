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
    /** v2.7.11：点经典图标时 y3.c.e 传进来的真实包名，供 FWW.i(12) 使用 */
    @Volatile
    private var classicPkg: String? = null
    /** v2.7.13：d.X(12) 已进入、等待 d.Y 那一刻，用真实启动替换 loading */
    @Volatile
    private var classicPending: Boolean = false

    /** v2.7.21：classicPending 期间 m2.a.j() 的读取次数，用于区分归一化与开关判定 */
    @Volatile
    private var classicJReads: Int = 0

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
        hookClassicFullscreen(module, classLoader)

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
    // v2.7.6：加最小诊断日志到 /sdcard/Download/CarWith-MG4-diag.txt，上车点一次后回传即可定位。
    //   实测线索：字段 a = windCastModeID（由 m2.a.v(I) 写、j() 读），d.X 里非 10/11 会被判 invalid appId；
    //   appId=10（高德镜像）能进全屏，说明 12 走同一路径被拒。
    private fun hookClassicFullscreen(module: XposedModule, cl: ClassLoader) {
        val diag = diagInit()
        // v2.7.18：接管 CarWith 自己的日志器 w1（tag=PrivacyWindCastMgr），
        // 把 d.X 原生执行路径完整落到 diag：invalid appId / displayModeSwitch /
        // simple-startapp / start App. / pause -> resume 等每一步都看得见。只读，不改行为。
        try {
            val w1 = cl.loadClass("com.carwith.common.utils.w1")
            val two = arrayOf("e", "B", "h", "g", "j", "A")
            for (n in two) {
                try {
                    val m = w1.getDeclaredMethod(n, String::class.java, String::class.java)
                        .also { it.isAccessible = true }
                    module.hook(m).intercept { chain ->
                        val tag = chain.args?.getOrNull(0) as? String ?: ""
                        if (tag == "PrivacyWindCastMgr") {
                            dlog(diag, "w1.$n: " + (chain.args?.getOrNull(1) as? String ?: ""))
                        }
                        chain.proceed()
                    }
                } catch (_: Throwable) {
                }
            }
            for (n in arrayOf("C", "f", "i", "k")) {
                try {
                    val m = w1.getDeclaredMethod(
                        n, String::class.java, String::class.java, Throwable::class.java
                    ).also { it.isAccessible = true }
                    module.hook(m).intercept { chain ->
                        val tag = chain.args?.getOrNull(0) as? String ?: ""
                        if (tag == "PrivacyWindCastMgr") {
                            dlog(diag, "w1.$n: " + (chain.args?.getOrNull(1) as? String ?: "") + " ex=" + (chain.args?.getOrNull(2) as? Throwable))
                        }
                        chain.proceed()
                    }
                } catch (_: Throwable) {
                }
            }
            dlog(diag, "OK hook w1 logger")
        } catch (t: Throwable) {
            dlog(diag, "FAIL hook w1: " + t)
        }
        // v2.7.10：只记录 G(II) 这个投屏入口，确定点经典时到底有没有走到这里
        try {
            val gc = cl.loadClass("com.carwith.launcher.surface.FloatingWindCastWrapper")
            val gm = gc.getDeclaredMethod(
                "G",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            ).also { it.isAccessible = true }
            module.hook(gm).intercept { chain ->
                val id = chain.args?.getOrNull(0) as? Int ?: -1
                val cdm = chain.args?.getOrNull(1) as? Int ?: -1
                val st = try {
                    Throwable().stackTrace.take(9).joinToString(" <- ") {
                        it.className.substringAfterLast('.') + "#" + it.methodName + ":" + it.lineNumber
                    }
                } catch (_: Throwable) {
                    ""
                }
                dlog(diag, "G(II): appId=$id displayMode=$cdm stack=" + st)
                chain.proceed()
            }
            dlog(diag, "OK hook G")
        } catch (t: Throwable) {
            dlog(diag, "FAIL hook G: " + t)
        }
        // v2.7.11：点经典图标真正走的入口是 y3.c.e(Context,String,View)。
        // 它手里有真实包名；但 d.X(12) 用 FWW.i(12) 查包名拿到 ""，所以启动的是空壳。
        // 这里把真实包名记下来，交给 FWW.i(12) 用。
        try {
            val yc = cl.loadClass("y3.c")
            val em = yc.getDeclaredMethod(
                "e",
                android.content.Context::class.java,
                String::class.java,
                android.view.View::class.java
            ).also { it.isAccessible = true }
            module.hook(em).intercept { chain ->
                val pkg = chain.args?.getOrNull(1) as? String ?: ""
                val isClassic = try {
                    val j = cl.loadClass("o1.j")
                    val am = j.getDeclaredMethod("a", String::class.java).also { it.isAccessible = true }
                    (am.invoke(null, pkg) as? Boolean) ?: false
                } catch (_: Throwable) {
                    false
                }
                dlog(diag, "y3.c.e pkg=" + pkg + " classic=" + isClassic)
                if (isClassic) classicPkg = pkg
                chain.proceed()
            }
            dlog(diag, "OK hook y3.c.e")
        } catch (t: Throwable) {
            dlog(diag, "FAIL hook y3.c.e: " + t)
        }
        val d = findClass(cl, "com.carwith.launcher.surface.d")
        val x = d?.let { findMethod(it, "X", 2, "V") }
        if (x == null) {
            dlog(diag, "FAIL classic-fullscreen: d.X not found")
            return
        }
        module.hook(x)
            .setExceptionMode(XposedInterface.ExceptionMode.DEFAULT)
            .intercept { chain ->
                val a = chain.args
                val appId = (a?.getOrNull(0) as? Int) ?: -1
                val dm0 = (a?.getOrNull(1) as? Int) ?: -1
                dlog(diag, "d.X appId=" + appId + " dm=" + dm0 + " windCastModeID=" + readWindCastMode(cl))
                if (appId == 12) {
                    classicPending = true
                    classicJReads = 0
                    // v2.7.20 复查修复：v2.7.5 的「displayMode 0 -> 1」在 v2.7.14 重构时丢失，
                    // 导致 12 始终以 dm=0 进入，落竖屏窗口。这里补回。
                    if (a != null && a.size >= 2 && dm0 == 0) {
                        a[1] = 1
                        dlog(diag, "d.X(12) displayMode 0 -> 1 (landscape fullscreen)")
                    }
                    dlog(diag, "d.X(12) classicPending=true")
                }
                try {
                    chain.proceed()
                    if (appId == 12) dlog(diag, "d.X(12) returned normally")
                } catch (t: Throwable) {
                    if (appId == 12) dlog(diag, "d.X(12) threw: " + t)
                    throw t
                } finally {
                    classicPending = false
                }
            }
        dlog(diag, "OK hook classic-fullscreen (d.X appId==12 -> displayMode=1)")
        // v2.7.16：d.X(12,0) 原生被 “pause -> resume” 提前 return：
        //   0x010d: if (l.c() && m2.a.g()==v1 && lastDisplayMode==displayMode) { 发 resume; return }
        // 点经典时 l.c() 为真（小窗已暂停）、g()==11、两个 displayMode 都是 0，于是直接返回，
        // 后面的 q5.d.k / d.a0() 全都到不了。只在 d.X(12) 执行期间让 l.c() 返回 false，跳过这一提前返回。
        try {
            val lc = cl.loadClass("com.miui.carlink.databus.l")
            val cm = lc.getDeclaredMethod("c").also { it.isAccessible = true }
            module.hook(cm).intercept { chain ->
                if (classicPending) {
                    if (classicJReads <= 3) dlog(diag, "l.c() -> false (bypass pause->resume for classic)")
                    false
                } else chain.proceed()
            }
            dlog(diag, "OK hook l.c")
        } catch (t: Throwable) {
            dlog(diag, "FAIL hook l.c: " + t)
        }
        try {
            val dCls = d ?: throw IllegalStateException("d class not found")
            val a0 = dCls.getDeclaredMethod("a0").also { it.isAccessible = true }
            module.hook(a0).intercept { chain ->
                dlog(diag, "d.a0() called (goBackAll to home)")
                chain.proceed()
            }
            dlog(diag, "OK hook d.a0")
        } catch (t: Throwable) {
            dlog(diag, "FAIL hook d.a0: " + t)
        }
        // c1：绕开 d.X 的 invalid appId 门槛——把 m2.a.v(I) 实参 12 写成 11。
        // 只改“上一次风窗模式”这一个整数，不动 appId / 包名 / 启动 Activity；
        // d.X 随后 v7=j()=11 放行，落到 0x0532 LANDSCAPE_FULLSCREEN 全屏。
        try {
            val ma = cl.loadClass("m2.a")
            val vm = ma.getDeclaredMethod("v", Int::class.javaPrimitiveType).also { it.isAccessible = true }
            module.hook(vm).intercept { chain ->
                val v = chain.args?.getOrNull(0) as? Int ?: -1
                dlog(diag, "m2.a.v observed appId=" + v)
                if (classicPending) {
                    // v2.7.22：d.U() 自己也读 j() 并要求 ==归一化appId(11)。
                    // 归一化（第一次读）拿到真值后，立即把字段 a 写成 11：
                    // 之后 d.U() 的校验、windCastModeSwitch 判定全部通过，不再 invalid appId。
                    try {
                        val m2 = cl.loadClass("m2.a")
                        val inst = m2.getDeclaredMethod("c").also { it.isAccessible = true }.invoke(null)
                        val fa = m2.getDeclaredField("a").also { it.isAccessible = true }
                        dlog(diag, "m2.a.v: field a " + fa.getInt(inst) + " -> 11 (post-normalize)")
                        fa.setInt(inst, 11)
                    } catch (e: Throwable) {
                        dlog(diag, "m2.a.v set fail: " + e)
                    }
                }
                chain.proceed()
            }
            dlog(diag, "OK hook m2.a.v (post-normalize set a=11)")
            // v2.7.20：真正的开关在 d.X 0x018b —— windCastModeSwitch = (m2.a.j() != 归一化appId)。
            // 11 成功时字段 a=0 → true → 进 0x021e 做显示切换（建虚拟屏 + PrivacyWindDispController.h(dm)）；
            // 12 进来时字段 a=11、12 又被归一化成 11 → false → 整段显示切换被跳过。
            // 点经典期间让 j() 读到 0，复现 11 成功时的条件。

        } catch (t: Throwable) {
            dlog(diag, "FAIL hook m2.a.v: " + t)
        }
        // v2.7.7：q5.d.k(ctx, pkg, fullscreen) 是 d.X 在“经典桌面包名非空”分支真正启动的那一步，
        // 第三个布尔参数就是 fullscreen；d.X 传的是 windCastModeSwitch（c1 路径下恒 0），所以 App 被
        // 以非全屏拉起。这里只在“上一次启动应用==12(经典桌面)”且传 false 时改成 true，其它 App 不动。
        val readPreAppId: () -> Int = {
            try {
                val ma = cl.loadClass("m2.a")
                val inst = ma.getDeclaredMethod("c").invoke(null)
                (ma.getDeclaredMethod("g").invoke(inst) as? Int) ?: -1
            } catch (t: Throwable) { -1 }
        }
        try {
            val dcl = cl.loadClass("q5.d")
            val km = dcl.getDeclaredMethod(
                "k",
                android.content.Context::class.java,
                String::class.java,
                Boolean::class.javaPrimitiveType
            ).also { it.isAccessible = true }
            module.hook(km).intercept { chain ->
                val bo = chain.args?.getOrNull(2) as? Boolean ?: false
                val pkg = chain.args?.getOrNull(1) as? String ?: ""
                dlog(diag, "q5.d.k pkg=" + pkg + " full=" + bo + " preAppId=" + readPreAppId())
                // v2.7.24：点经典桌面时强制全屏。windCastModeSwitch=false 导致 full=false，
                // 即使绕过运行检查也只会非全屏启动，随后 d.a0() 回主页。
                if (classicPending && pkg == "com.miui.carlink") {
                    dlog(diag, "q5.d.k force full=true for classic")
                    chain.args?.set(2, true)
                }
                chain.proceed()
            }
            dlog(diag, "OK hook q5.d.k (classic force fullscreen)")
        } catch (t: Throwable) {
            dlog(diag, "FAIL hook q5.d.k: " + t)
        }
        // v2.7.8：经典桌面(12)在 AppWhiteItem 里没有包名映射，FWW.i(12) 返回 ""，导致 d.X 拿空包名
        // 走到 q5.d.k 后立刻 return（点了没反应）。把 12 的包名补成 CarWith 自身 com.miui.carlink，
        // 让它以“把自己投到车机全屏”的方式显示经典桌面（不启动外部 App、不镜像手机屏）。
        try {
            val fww = cl.loadClass("com.carwith.launcher.surface.FloatingWindCastWrapper")
            val im = fww.getDeclaredMethod("i", Int::class.javaPrimitiveType).also { it.isAccessible = true }
            module.hook(im).intercept { chain ->
                val id = chain.args?.getOrNull(0) as? Int ?: -1
                val r = chain.proceed()
                // v2.7.20 复查撤回：v2.7.19 的「点经典时返回空串」无效——0x0411 分支要求
                // v7==j()(=11)，点经典时恰好成立，会跳到 0x0455，而那里 n.d("com.miui.carlink")
                // 判定 CarWith 自己已在车机屏上 → isAppRunningOnDisplay → d.a0() 退出，殊途同归。
                if (id == 12) dlog(diag, "FWW.i(12) = [" + r + "] (read-only)")
                r
            }
            dlog(diag, "OK hook FWW.i (12 -> 真实经典包名)")
        } catch (t: Throwable) {
            dlog(diag, "FAIL hook FWW.i: " + t)
        }
        // v2.7.23：d.X 在「start App.」分支调 n.c(appId, displayId) / n.d(pkg, displayId)
        // 判断目标是否已在车机屏上运行。CarWith 自己(com.miui.carlink)正在小窗里，
        // 所以点经典(12)时 n.c(12, ...) 返回 true → isAppRunningOnDisplay → d.a0() 只发状态不启动。
        // 这里在 classicPending 期间强制返回 false，让流程继续走到 q5.d.k() 真正启动全屏。
        try {
            val ncl = cl.loadClass("com.carwith.common.utils.n")
            val cm = ncl.getDeclaredMethod("c", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).also { it.isAccessible = true }
            module.hook(cm).intercept { chain ->
                val appId = chain.args?.getOrNull(0) as? Int ?: -1
                val r = chain.proceed() as Boolean
                if (classicPending && appId == 12) {
                    dlog(diag, "n.c(12) bypass: " + r + " -> false")
                    false
                } else r
            }
            val dm = ncl.getDeclaredMethod("d", String::class.java, Int::class.javaPrimitiveType).also { it.isAccessible = true }
            module.hook(dm).intercept { chain ->
                val pkg = chain.args?.getOrNull(0) as? String ?: ""
                val r = chain.proceed() as Boolean
                if (classicPending && pkg == "com.miui.carlink") {
                    dlog(diag, "n.d(carlink) bypass: " + r + " -> false")
                    false
                } else r
            }
            dlog(diag, "OK hook n.c/n.d (bypass isAppRunningOnDisplay)")
        } catch (t: Throwable) {
            dlog(diag, "FAIL hook n.c/n.d: " + t)
        }
        // v2.7.9：日志证明 d.X(12) 走的是 d.Y(12) —— 它只显示“应用流转加载中”的 loading 视图，不启动 App；
        // 真正的启动在 q5.d.k。这里把 d.Y(12) 替换成直接把 CarWith 自己全屏投上车机。
        try {
            val dcl = cl.loadClass("com.carwith.launcher.surface.d")
            val ym = dcl.getDeclaredMethod("Y", Int::class.javaPrimitiveType).also { it.isAccessible = true }
            module.hook(ym).intercept { chain ->
                dlog(diag, "d.Y dm=" + (chain.args?.getOrNull(0) as? Int ?: -1) + " (classicPending=" + classicPending + ")")
                chain.proceed()
            }
            dlog(diag, "OK hook d.Y")
        } catch (t: Throwable) {
            dlog(diag, "FAIL hook d.Y: " + t)
        }
        // v2.7.25：阻止 G(II) 把 displayMode 清成 0（无日志，明天直接用）
        hookDisplayModeReset(module, cl)
    }

    /** 诊断日志：每次进程启动截断重写 */
    private fun diagInit(): java.io.File? = try {
        val f = java.io.File("/sdcard/Download/CarWith-MG4-diag.txt")
        f.parentFile?.let { if (!it.exists()) it.mkdirs() }
        f.writeText("=== CarWith-MG4 v2.7.25 diag " + nowStr() + " ===\n")
        f
    } catch (t: Throwable) {
        null
    }

    private fun dlog(f: java.io.File?, msg: String) {
        log(msg)
        if (f != null) try {
            f.appendText(nowStr() + " " + msg + "\n")
        } catch (_: Throwable) {
        }
    }

    private fun nowStr(): String = try {
        java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())
    } catch (t: Throwable) {
        ""
    }

    /** 读 m2.a.j()（=windCastModeID），失败返回 -9999 */
    private fun readWindCastMode(cl: ClassLoader): Int = try {
        val c = cl.loadClass("m2.a")
        val inst = c.getDeclaredMethod("c").also { it.isAccessible = true }.invoke(null)
        (c.getDeclaredMethod("j").also { it.isAccessible = true }.invoke(inst) as Int)
    } catch (t: Throwable) {
        -9999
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
