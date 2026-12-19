package com.carwith.enhance.mg4

import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * v2.7.29 诊断开关（纯只读，不改任何行为）
 *
 * 目的：把「车机应用列表到底推了哪些条目、经典卡片是哪一条、点下去走了哪条分支」
 * 全部落到一个文本文件里，主人连一次车机、点一下卡片，就能把文件拿出来。
 *
 * 铁律：
 * 1. 只读——所有诊断 hook 都只 chain.proceed() 后读返回值/参数，绝不改参数、绝不改返回值。
 * 2. 默认关闭——开关关闭时一个 hook 都不挂，行为与 v2.7.28 完全一致。
 * 3. 不刷盘——内存攒够 32 条或每 3 秒才写一次，避免车机端 I/O 抖动。
 */
object CarDiag {

    const val TAG = "CarWith-MG4"

    /** 车机端进程工作目录能写的地方：优先主人指定的 Download 目录，其次 App 外部 files */
    private const val DIR_DOWNLOAD = "/storage/emulated/0/Download/MG4车机相关/车机日志"
    private const val DIR_EXTERNAL = "/storage/emulated/0/Android/data/com.miui.carlink/files"
    private const val DIR_INTERNAL = "/data/data/com.miui.carlink/files"
    private const val DIR_FALLBACK = "/data/local/tmp"

    /** 所有候选目录，按优先级：Download > 外部files > 内部 > tmp */
    private val DIRS = listOf(DIR_DOWNLOAD, DIR_EXTERNAL, DIR_INTERNAL, DIR_FALLBACK)

    private const val MAX_LINES = 200_000

    @Volatile
    var enabled: Boolean = false
        private set

    private val lock = Any()
    private val buffer = ArrayList<String>(64)
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    private var file: File? = null
    private var started = false
    private var lineCount = 0
    private var lastFlush = 0L

    /** 由 install() 在读取 prefs 后调用；enabled=false 时什么都不做 */
    fun start(enable: Boolean) {
        enabled = enable
        if (!enable) {
            Log.println(Log.INFO, TAG, "[CarMod][diag] disabled (no hooks installed)")
            return
        }
        if (started) return
        started = true
        val target = resolveFile()
        file = target
        val header = buildString {
            appendLine("================ CarWith-MG4 诊断日志 v2.7.31 ================")
            appendLine("生成时间: ${fmt.format(Date())}")
            appendLine("进程: ${android.os.Process.myPid()}")
            append("日志文件: ${target.absolutePath}")
        }
        append(header)
        flush()
        Log.println(Log.INFO, TAG, "[CarMod][diag] log file = ${target.absolutePath}")
    }

    private fun resolveFile(): File {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        for (dir in DIRS) {
            try {
                val d = File(dir)
                if (!d.exists()) d.mkdirs()
                val f = File(d, "CarWith-MG4-diag-$stamp.txt")
                f.writeText("")   // 先探一次可写
                return f
            } catch (_: Throwable) {
                // 换下一个目录
            }
        }
        // 全挂就退回内部目录，再失败只能靠 logcat
        return File(DIR_INTERNAL, "CarWith-MG4-diag-$stamp.txt")
    }

    /** 记一条。会同时打到 logcat，主人在哪都能捞 */
    fun append(line: String) {
        if (!enabled) return
        val text = "[" + fmt.format(Date()) + "] " + line
        Log.println(Log.INFO, TAG, "[CarMod][diag] " + line)
        var needFlush = false
        synchronized(lock) {
            buffer.add(text)
            lineCount++
            val now = System.currentTimeMillis()
            if (buffer.size >= 32 || now - lastFlush >= 3000) {
                needFlush = true
                lastFlush = now
            }
        }
        if (needFlush) flush()
    }

    private fun flush() {
        val f = file ?: return
        val lines: List<String>
        synchronized(lock) {
            if (buffer.isEmpty()) return
            lines = ArrayList(buffer)
            buffer.clear()
        }
        try {
            if (lineCount > MAX_LINES) {
                f.writeText("")
                f.appendText("---- 超过 $MAX_LINES 行，已截断重写 ----\n")
                lineCount = 0
            }
            f.appendText(lines.joinToString("\n", postfix = "\n"))
        } catch (t: Throwable) {
            Log.println(Log.WARN, TAG, "[CarMod][diag] write failed: ${t.message}")
        }
    }

    // ================= 各种格式化工具（都做 try/catch，诊断自身绝不抛） =================

    /** List 里每个对象的 toString，逐条换行；车机端 proto 的 toString 会带 id/label/category */
    fun dumpList(label: String, list: Any?): String = try {
        val l = list as? List<*>
        if (l == null) "$label = null"
        else "$label (size=${l.size}) = [" + l.joinToString(" ||| ") { it.toString() } + "]"
    } catch (t: Throwable) {
        "$label <dump failed: ${t.message}>"
    }

    /**
     * 把 List<AppWhiteItem> 逐条打成人看的格式：id | 包名 | 名称 | category | appMode。
     * 这一行是判断「经典卡片是不是 appId=2」的关键证据。
     */
    fun dumpItems(label: String, list: Any?): String = try {
        val l = list as? List<*>
        if (l == null) {
            "$label = null"
        } else {
            val sb = StringBuilder("$label (size=${l.size}) 逐条:\n")
            l.forEachIndexed { i, item ->
                if (item == null) {
                    sb.append("  [$i] null\n")
                } else {
                    sb.append("  [").append(i).append("] id=").append(call(item, "getAppId"))
                        .append(" pkg=").append(call(item, "getPackageName"))
                        .append(" name=").append(call(item, "getAppName"))
                        .append(" cat=").append(call(item, "getAppCategory"))
                        .append(" mode=").append(call(item, "getAppMode"))
                        .append('\n')
                }
            }
            sb.toString()
        }
    } catch (t: Throwable) {
        "$label <dump failed: ${t.message}>"
    }

    /** 反射调无参方法，失败返回 "?" */
    fun call(obj: Any?, name: String): Any? = try {
        if (obj == null) null
        else {
            val m = obj.javaClass.methods.firstOrNull { it.name == name && it.parameterTypes.isEmpty() }
            m?.isAccessible = true
            m?.invoke(obj)
        }
    } catch (_: Throwable) {
        null
    }

    /** 单例类（com.carwith.common.utils.xxx）的静态开关逐个打印：i3.i/p/q/r/t 等 */
    fun dumpSwitchSingleton(cl: ClassLoader, className: String, names: List<String>): String {
        val sb = StringBuilder()
        sb.append("$className.{\n")
        val c = try { cl.loadClass(className) } catch (_: Throwable) { null }
        if (c == null) {
            sb.append("    <class not found>\n}")
            return sb.toString()
        }
        for (n in names) {
            val v = try {
                val m = c.declaredMethods.firstOrNull {
                    it.name == n && it.parameterTypes.isEmpty() &&
                        it.modifiers and java.lang.reflect.Modifier.STATIC != 0
                }
                m?.isAccessible = true
                m?.invoke(null)?.toString() ?: "略"
            } catch (t: Throwable) {
                "err:${t.javaClass.simpleName}"
            }
            sb.append("    ").append(n).append("()=").append(v).append('\n')
        }
        sb.append("}")
        return sb.toString()
    }

    /** 三个候选目录逐个探测可写性并记一行（只读为主，失败不影响任何功能） */
    fun probeWritable() {
        for (dir in DIRS) {
            val r = try {
                val d = File(dir)
                if (!d.exists()) d.mkdirs()
                val probe = File(d, ".cw_diag_write_test")
                probe.writeText("1")
                probe.delete()
                "可写"
            } catch (t: Throwable) {
                "不可写(${t.javaClass.simpleName})"
            }
            append("可写探测 $dir = $r")
        }
    }
}
