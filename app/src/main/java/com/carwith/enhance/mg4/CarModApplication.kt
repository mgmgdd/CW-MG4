package com.carwith.enhance.mg4

import android.app.Application
import android.content.SharedPreferences
import android.util.Log
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper

/**
 * 模块 App 侧 Application：注册 XposedServiceHelper，用于跨进程写 RemotePreferences。
 */
class CarModApplication : Application(), XposedServiceHelper.OnServiceListener {

    override fun onCreate() {
        super.onCreate()
        XposedServiceHelper.registerListener(this)
    }

    override fun onServiceBind(service: XposedService) {
        Companion.service = service
        Log.i(TAG, "service bound: ${service.frameworkName} ${service.frameworkVersion}")
        flushPendingWrites()
    }

    override fun onServiceDied(service: XposedService) {
        Companion.service = null
        Log.w(TAG, "service died")
    }

    companion object {
        private const val TAG = "CarWith-MG4"

        @Volatile
        var service: XposedService? = null
            private set

        // 待写队列：service 未就绪时先缓存写入动作，绑定后统一补写
        private val pendingWrites = mutableListOf<(SharedPreferences) -> Unit>()

        /**
         * 安全写入 RemotePreferences：service 就绪直接写，否则排队等绑定后补写。
         */
        fun writePrefs(block: (SharedPreferences) -> Unit) {
            val svc = service
            if (svc != null) {
                runCatching { block(svc.getRemotePreferences("default")) }
                    .onFailure { Log.w(TAG, "writePrefs failed: ${it.message}") }
            } else {
                synchronized(pendingWrites) { pendingWrites.add(block) }
                flushPendingWrites() // 防竞态：入队后立即尝试补写（若 service 刚绑定）
                Log.w(TAG, "writePrefs queued (service not bound yet)")
            }
        }

        /**
         * 同步提交写入（用 commit() 立即 IPC 落盘）。
         * 用于关键时机（如滑块松手），避免 apply() 异步排队在退出时丢失。
         */
        fun commitPrefs(block: (SharedPreferences.Editor) -> Unit) {
            val svc = service
            if (svc != null) {
                runCatching {
                    val p = svc.getRemotePreferences("default")
                    val e = p.edit()
                    block(e)
                    e.commit()
                }.onFailure { Log.w(TAG, "commitPrefs failed: ${it.message}") }
            } else {
                synchronized(pendingWrites) {
                    pendingWrites.add { p ->
                        val e = p.edit()
                        block(e)
                        e.commit()
                    }
                }
                flushPendingWrites() // 防竞态：入队后立即尝试补写（若 service 刚绑定）
                Log.w(TAG, "commitPrefs queued (service not bound yet)")
            }
        }

        private fun flushPendingWrites() {
            val svc = service ?: return
            val pending: List<(SharedPreferences) -> Unit> = synchronized(pendingWrites) {
                if (pendingWrites.isEmpty()) return
                val copy = pendingWrites.toList()
                pendingWrites.clear()
                copy
            }
            runCatching {
                val p = svc.getRemotePreferences("default")
                pending.forEach { action ->
                    runCatching { action(p) }
                        .onFailure { Log.w(TAG, "flush write failed: ${it.message}") }
                }
                Log.i(TAG, "flushed ${pending.size} pending write(s)")
            }
        }
    }
}