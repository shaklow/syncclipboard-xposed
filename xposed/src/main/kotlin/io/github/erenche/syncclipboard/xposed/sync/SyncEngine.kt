package io.github.erenche.syncclipboard.xposed.sync

import android.content.Context
import android.os.Bundle
import io.github.erenche.syncclipboard.bridge.BridgeKeys
import io.github.erenche.syncclipboard.bridge.SyncClipboardBridge
import io.github.erenche.syncclipboard.common.Prefs
import io.github.erenche.syncclipboard.common.model.AppConfig
import io.github.erenche.syncclipboard.common.util.Logger
import io.github.erenche.syncclipboard.xposed.BuildConfig
import io.github.erenche.syncclipboard.xposed.api.forClipboardBridge
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*

/** Owns the hook lifetime. A mode switch closes the old session before installing new handlers. */
class SyncEngine private constructor() {
    companion object {
        private const val TAG = "SyncEngine"

        @Volatile
        private var instance: SyncEngine? = null

        fun getInstance(): SyncEngine = instance ?: synchronized(this) {
            instance ?: SyncEngine().also { instance = it }
        }

        /** 引擎是否已初始化（仅 SystemUI 进程为 true） */
        fun isInitialized(): Boolean = instance?.appContext != null
    }

    @Volatile private var appContext: Context? = null
    @Volatile private var active: ClipboardBridge? = null
    private val applying = Mutex()
    private val config get() = checkNotNull(active).config

    @Synchronized
    fun initialize(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext
        // Debug 构建开启严格模式：主线程磁盘/网络违规与资源泄露（含 PFD）告警到 logcat
        if (BuildConfig.DEBUG) {
            android.os.StrictMode.setThreadPolicy(
                android.os.StrictMode.ThreadPolicy.Builder()
                    .detectDiskReads()
                    .detectDiskWrites()
                    .detectNetwork()
                    .penaltyLog()
                    .build()
            )
            android.os.StrictMode.setVmPolicy(
                android.os.StrictMode.VmPolicy.Builder()
                    .detectLeakedClosableObjects()
                    .detectLeakedSqlLiteObjects()
                    .penaltyLog()
                    .build()
            )
        }

        val saved = Prefs.loadConfig(context)
        val projected = saved.forClipboardBridge()
        if (saved != projected) Prefs.saveConfig(context, projected)
        onConfigChanged(projected)
        setupBridgeRouting(context)
    }

    @Synchronized
    private fun onConfigChanged(next: AppConfig) {
        val context = checkNotNull(appContext)
        Logger.enabled = next.enableLogging
        Logger.logLevel = next.logLevel
        Logger.maxBufferSize = next.logBufferSize
        val old = active
        if (old != null && old.config.useRootNetworkModule == next.useRootNetworkModule) {
            if (next != old.config) old.update(next)
            return
        }
        active = null
        old?.close()
        val session = if (next.useRootNetworkModule) RootIpcClient(context, next)
            else LegacySyncEngine(context, next)
        try {
            session.start()
            active = session
        } catch (e: Exception) {
            session.close()
            throw e
        }
    }

    @Synchronized
    fun shutdown() {
        appContext = null
        active?.close()
        active = null
        SyncClipboardBridge.teardown()
        synchronized(Companion) { instance = null }
    }

    private fun applyAppConfig(context: Context, data: Bundle): Bundle {
        val revision = data.getLong("revision", 0)
        val prefs = Prefs.getPrefs(context)
        val applied = prefs.getLong("applied_app_revision", 0)
        return try {
            check(io.github.erenche.syncclipboard.bridge.ConfigRevisionPolicy.accepts(revision, applied))
            val raw = requireNotNull(data.getString("config"))
            val next = Json.decodeFromString(AppConfig.serializer(), raw).forClipboardBridge()
            check(revision != applied || next == active?.config) { "Config revision conflict" }
            if (next != active?.config || revision != applied) {
                Prefs.saveConfig(context, next)
                onConfigChanged(next)
                check(prefs.edit().putLong("applied_app_revision", revision).commit())
            }
            Bundle().apply {
                putBoolean("applied", true)
                putLong("revision", revision)
            }
        } catch (e: Exception) {
            Logger.warn(TAG, "Config not applied: ${e.javaClass.simpleName}")
            Bundle().apply {
                putBoolean("applied", false)
                putLong("revision", applied)
                if (Prefs.configStorageError) putString("error", "storage_unavailable")
            }
        }
    }
    private fun setupBridgeRouting(context: Context) {
        SyncClipboardBridge.routing(context) {
            onQuery(BridgeKeys.GET_CONFIG) {
                val configJson = Json.encodeToString(AppConfig.serializer(), config)
                reply(Bundle().apply { putString("config", configJson) })
            }

            onCommand(BridgeKeys.PUSH_CONFIG) { data ->
                applying.withLock {
                    // 已启用版本协议后，忽略旧版单向更新，避免重排覆盖。
                    if (Prefs.getPrefs(context).getLong("applied_app_revision", 0) > 0) return@onCommand
                    val configJson = data.getString("config") ?: return@onCommand
                    try {
                        val newConfig = Json.decodeFromString(AppConfig.serializer(), configJson).forClipboardBridge()
                        Prefs.saveConfig(context, newConfig)
                        onConfigChanged(newConfig)
                    } catch (e: Exception) {
                        Logger.warn(TAG, "Config update failed: ${e.javaClass.simpleName}")
                    }
                }
            }

            onQuery(BridgeKeys.APPLY_CONFIG) {
                reply(applying.withLock {
                    val result = applyAppConfig(context, data)
                    if (result.getBoolean("applied")) {
                        try {
                            withTimeout(2_500) { checkNotNull(active).confirmSettings() }
                        } catch (_: Exception) {
                            result.putBoolean("applied", false)
                        }
                    }
                    result
                })
            }
            onQuery(BridgeKeys.GET_LOGS) {
                val logs = Logger.getLogs()
                reply(Bundle().apply {
                    putString("logs", logs)
                    putString("capture", if (Logger.enabled) Logger.logLevel.name else "Off")
                })
            }

            onQuery(BridgeKeys.CLEAR_LOGS) {
                Logger.clear()
                reply(Bundle().apply { putBoolean("success", true) })
            }
        }
    }
}
