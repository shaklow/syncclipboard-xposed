package io.github.erenche.syncclipboard.xposed.sync

import android.content.BroadcastReceiver
import android.content.Context
import io.github.erenche.syncclipboard.common.model.SyncOverview
import io.github.erenche.syncclipboard.common.util.SafeDiagnostics
import io.github.erenche.syncclipboard.xposed.api.RootEngineStatus
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.PowerManager
import io.github.erenche.syncclipboard.bridge.BridgeSecurity
import io.github.erenche.syncclipboard.bridge.BridgeKeys
import io.github.erenche.syncclipboard.bridge.SyncClipboardBridge
import io.github.erenche.syncclipboard.common.PackageNames
import io.github.erenche.syncclipboard.common.Prefs
import io.github.erenche.syncclipboard.common.model.AppConfig
import io.github.erenche.syncclipboard.common.model.ClipboardContent
import io.github.erenche.syncclipboard.common.model.ClipboardContentType
import io.github.erenche.syncclipboard.common.model.DEFAULT_APP_CONFIG
import io.github.erenche.syncclipboard.common.model.HistoryItem
import io.github.erenche.syncclipboard.common.model.HistoryRecordDto
import io.github.erenche.syncclipboard.common.model.HistorySyncStatus
import io.github.erenche.syncclipboard.common.model.ProfileDto
import io.github.erenche.syncclipboard.common.model.ServerConfig
import io.github.erenche.syncclipboard.common.model.ServerType
import io.github.erenche.syncclipboard.common.model.activeServer
import io.github.erenche.syncclipboard.common.model.storageKey
import io.github.erenche.syncclipboard.common.model.serverStorageKey
import io.github.erenche.syncclipboard.common.util.HashUtils
import io.github.erenche.syncclipboard.common.util.Logger
import io.github.erenche.syncclipboard.common.util.VerificationCodeExtractor
import io.github.erenche.syncclipboard.xposed.api.ClientFactory
import io.github.erenche.syncclipboard.xposed.api.RootNetworkException
import io.github.erenche.syncclipboard.xposed.api.RootNetworkTransport
import io.github.erenche.syncclipboard.xposed.api.RootClipboardClient
import io.github.erenche.syncclipboard.xposed.api.RootEngineSettings
import io.github.erenche.syncclipboard.xposed.api.SignalRClient
import io.github.erenche.syncclipboard.xposed.api.SyncClipboardApi
import io.github.erenche.syncclipboard.xposed.BuildConfig
import io.github.erenche.syncclipboard.xposed.history.EngineStorage
import io.github.erenche.syncclipboard.xposed.history.HistoryService
import io.github.erenche.syncclipboard.xposed.history.db.AppDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.*
import io.github.erenche.syncclipboard.xposed.api.RootArchive
import io.github.erenche.syncclipboard.xposed.api.needsDevicePolicy

/**
 * SyncEngine — 同步引擎核心。
 *
 * 运行在 com.android.systemui 进程（注入范围见 META-INF/xposed/scope.list），
 * 由 GeneralHooker 在 SystemUI 的 Application#onCreate 之后初始化。
 * 选 SystemUI 是因为它豁免 Android 10+ 的后台剪贴板访问限制。
 * 负责监听剪贴板变化、上传/下载、历史记录、IPC 路由。
 *
 * 进程分工：
 * - system_server 只承载 SystemNotificationHooker 的通知正文截获，不运行引擎
 * - app 进程只运行 UI，不直接访问数据库，一切经 SyncClipboardBridge 查询引擎
 *
 * 去重策略：
 * - 剪贴板事件唯一来源是 ClipboardManager 的 OnPrimaryClipChangedListener
 *   （registerClipListener），本模块不 hook ClipboardService
 * - onLocalClipboardChanged 的哈希 check-and-set 由 localDedupLock 保护，防止竞态
 * - 写入本地剪贴板之前先更新 lastLocalHash，避免自己的写入被回声成一次上传
 */
class SyncEngine private constructor() {

    companion object {
        private const val TAG = "SyncEngine"
        private const val VERIFICATION_CLEANUP_DELAY_MS = 60_000L
        private const val LOCAL_ECHO_DEDUP_RESET_DELAY_MS = 5_000L
        private const val PREF_KEY_VERIFICATION_CLEANUP_TASKS = "verification_cleanup_tasks"

        @Volatile
        private var instance: SyncEngine? = null

        fun getInstance(): SyncEngine = instance ?: synchronized(this) {
            instance ?: SyncEngine().also { instance = it }
        }

        /** 引擎是否已初始化（仅 SystemUI 进程为 true） */
        fun isInitialized(): Boolean = instance?.appContext != null
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var config: AppConfig = DEFAULT_APP_CONFIG
    private data class ClientSession(val serverKey: String, val client: SyncClipboardApi)
    @Volatile private var clientSession: ClientSession? = null
    private fun sessionFor(serverKey: String = config.serverStorageKey()): ClientSession? =
        clientSession?.takeIf { it.serverKey == serverKey }
    private val apiClient: SyncClipboardApi? get() = sessionFor()?.client
    @Volatile private var rootNetworkTransport: RootNetworkTransport? = null
    private val pollWake = Channel<Unit>(Channel.CONFLATED)
    private var appContext: Context? = null
    private val historyServices = mutableMapOf<String, HistoryService>()

    /** 验证码清理任务：hash → 延迟 Job。到期时间另存 SharedPreferences，热重载后可恢复。 */
    private val verificationCleanupJobs = java.util.concurrent.ConcurrentHashMap<String, Job>()
    private val verificationCleanupPrefsLock = Any()

    /** 已软删除历史的服务器重试任务，避免网络回调连续触发时重复并发。 */
    private val historyDeletes = HistoryDeleteQueue(scope, drain = ::drainHistoryDeletes)

    /** 历史服务懒加载：首次真正用到时才初始化（Room DB、目录），
     *  enableHistorySync=false 的用户不产生任何开销 */
    @Synchronized
    private fun getHistoryService(serverKey: String = config.serverStorageKey()): HistoryService? {
        val context = appContext ?: return null
        return historyServices.getOrPut(serverKey) { HistoryService(context, serverKey) }
    }
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = false }

    /** SignalR 推送客户端（仅官方服务器模式创建） */
    @Volatile
    private var signalRClient: SignalRClient? = null
    private val rootConfiguration = Mutex()
    @Volatile private var moduleOwner: SyncClipboardApi? = null
    private var migration: Job? = null
    private fun archive(key: String = config.serverStorageKey()): RootArchive? =
        (sessionFor(key)?.client as? RootClipboardClient)?.takeIf { it === moduleOwner }?.archive

    private fun adoptArchive(session: ClientSession, state: RootEngineStatus) {
        val client = session.client as? RootClipboardClient ?: return
        if (!state.native) {
            migration?.cancel()
            migration = null
            moduleOwner = null
            flushPendingHistoryDeletes()
            return
        }
        moduleOwner = client
        historyDeletes.update(null)
        if (migration != null) return
        migration = scope.launch {
            try {
                val ctx = checkNotNull(appContext)
                if (!client.archive.imported()) {
                    client.archive.migrate(checkNotNull(getHistoryService(session.serverKey)),
                        EngineStorage.historyDir(ctx, session.serverKey))
                }
                if (config.enableVerificationCodeAutoCleanup) {
                    loadVerificationCleanupTasks(session.serverKey).forEach { (hash,due) ->
                        client.archive.command("expire") { put("hash",hash);put("due",due) }
                        removeVerificationCleanupTask(hash,session.serverKey)
                    }
                    cancelVerificationCleanupTasks(clearPersisted = false)
                } else client.archive.command("cancelExpiry")
                notifyContentChanged()
                pollWake.trySend(Unit)
                val existing = EngineStorage.serverKeys(ctx)
                for (key in config.servers.map { it.storageKey() }.distinct()) {
                    if (key == session.serverKey || key !in existing) continue
                    val other = client.archiveFor(key)
                    if (!other.imported()) other.migrate(checkNotNull(getHistoryService(key)), EngineStorage.historyDir(ctx, key))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.warn(TAG, "Root history migration paused", e)
                if (client === apiClient) {
                    delay(5_000)
                    if (client === apiClient) { migration = null; pollWake.trySend(Unit) }
                }
            }
        }
    }

    private suspend fun archiveContent(store: RootArchive, content: ClipboardContent, published: Boolean,
                                       due: Long = 0) {
        val uri = content.fileUri
        val tmp = if (uri?.startsWith("content://") == true)
            copyUriToTempFile(checkNotNull(appContext), uri, content.fileName, true) else null
        try {
            store.record(if (tmp == null) content else content.copy(fileUri = tmp.path), published, due)
        } finally { tmp?.delete() }
    }

    @Volatile private var rootConfigSuspended = false
    @Volatile private var rootDaemonApplied = false
    private var rootHistoryGeneration = -1L
    private val rootDownloads = Mutex()
    private var rootDownload: Pair<ProfileDto, Job>? = null
    /** SignalR 是否已连接（连接时轮询降级为 60s 兜底） */
    @Volatile
    var isSignalRConnected: Boolean = false
        private set
    /** 历史推送事件通道：串行化处理，避免批量推送时协程堆积 */
    private data class HistoryPush(val serverKey: String, val record: HistoryRecordDto)
    private val historyPushChannel = Channel<HistoryPush>(Channel.UNLIMITED)
    /** 历史推送通道消费者协程 */
    private var historyPushConsumer: Job? = null

    private var processName: String = "unknown"

    /** 本地哈希去重 — 锁保护的原子 check-and-set */
    @Volatile
    private var lastLocalHash: String? = null

    /** 去重锁：listener 后台化后多线程并发触发，保证 check-and-set 原子性 */
    private val localDedupLock = Any()
    @Volatile
    private var lastRemoteHash: String? = null

    /** 最近一次从服务器拉取（或上传）的 ProfileDto — 供 app 端通过 IPC 查询 */
    @Volatile
    private var lastRemoteProfile: ProfileDto? = null
    /** 最近一次下载到本地的文件路径 — 供 app 端预览 */
    @Volatile
    private var lastRemoteFilePath: String? = null

    @Volatile
    private var isRunning = false

    /** 正在从服务器拉取中（防止轮询与 IPC 触发的 force fetch 并发） */
    @Volatile
    private var isFetching = false

    /** 手动刷新请求排队标志：轮询 fetch 进行中收到 force 时置位，当前拉取结束后补跑 */
    @Volatile
    private var pendingForceFetch = false

    @Volatile
    var isConnected: Boolean = false
        private set

    /** 轮询是否处于活动状态（未因省电/熄屏/不可达而停止） */
    @Volatile
    var isPollingActive: Boolean = false
        private set

    // ─── 息屏/省电/移动网络断开（SyncClipboard 模式断开 SignalR，WebDAV/S3 模式停止轮询）───
    private var powerStateReceiver: BroadcastReceiver? = null
    private var screenOffDisconnectJob: Job? = null
    /** 息屏延迟断开已触发 */
    @Volatile
    private var screenOffPaused = false
    /** 省电模式断开已触发 */
    @Volatile
    private var batterySaverPaused = false
    /** 移动网络下断开已触发（WiFi 不可用且配置了 disconnectOnMobileData） */
    @Volatile
    private var mobileDataPaused = false
    /** 是否已应用暂停（断开 SignalR + 暂停轮询） */
    @Volatile
    private var powerPauseApplied = false
    /** 网络状态监听回调 */
    private var networkCallback: android.net.ConnectivityManager.NetworkCallback? = null

    @Volatile private var uploadedAt = 0L
    @Volatile private var receivedAt = 0L
    @Volatile private var historyAt = 0L
    @Volatile private var historyError: String? = null
    @Volatile private var historyBusy = false
    @Volatile private var serverError: String? = null
    @Volatile private var rootReady: Boolean? = null
    @Volatile private var rootStatus: RootEngineStatus? = null
    @Volatile private var lastPublishedHash: String? = null

    private fun overview(): SyncOverview {
        val settings = config
        val key = settings.serverStorageKey()
        val official = settings.activeServer()?.type == ServerType.syncclipboard
        val root = settings.useRootNetworkModule
        val state = rootStatus.takeIf { root && rootReady == true }
        val local = runCatching { appContext?.let { UploadQueue.size(it, key) } }.getOrNull()
        val remote = if (root) state?.pending?.takeIf { it >= 0 } else 0
        return SyncOverview(
            running = isRunning, enabled = settings.enableAutoSync, configured = settings.activeServer() != null,
            online = networkWasAvailable, mobilePaused = mobileDataPaused,
            screenPaused = screenOffPaused || isScreenOffBlocked(),
            batteryPaused = batterySaverPaused || isPowerSaveModeBlocked(),
            root = root, rootReady = rootReady, rootVersion = state?.version,
            connected = isConnected, pushEnabled = official && settings.enableSignalRPush,
            pushConnected = isSignalRConnected, error = serverError,
            exhausted = !root && consecutiveFailures >= maxConsecutiveFailures,
            uploadError = state?.uploadFailure?.let(SafeDiagnostics::category),
            historyEnabled = official && settings.enableHistorySync, historyBusy = historyBusy,
            historyError = historyError,
            pendingUploads = if (local != null && remote != null) local + remote else null,
            pendingDeletes = if (state?.native == true && official) state.deletes else if (official) runCatching { getHistoryService(key)?.pendingDeletes() }.getOrNull() else null,
            uploadedAt = uploadedAt, receivedAt = receivedAt, historyAt = historyAt
        )
    }

    /** 历史同步互斥锁，防止并发 syncHistory 调用 */
    private val historySyncMutex = Mutex()

    /** 上次历史增量同步完成时间（基于 elapsedRealtime，不受用户改时间影响） */
    @Volatile
    private var lastHistorySyncAt = 0L

    /** SignalR 在线时历史增量同步间隔：推送已实时合并单条，轮询增量仅作兜底 */
    private val historySyncIntervalSignalRMs = 15 * 60_000L

    /** 每次同步最多 PATCH 的记录数。
     *  PATCH 只传元数据（starred/pinned/isDelete/version），无文件上传，单条很轻量；
     *  放宽到 100 以保证批量改动（如 clearAll、批量置顶）能在少数几次同步内推完。 */
    private val MAX_PATCH_PER_SYNC = 100

    /** 连续失败次数。达到 [maxConsecutiveFailures] 后停止轮询，等待手动同步恢复。
     *  失败时按 [retryBackoffMs] 退避重试。 */
    @Volatile
    private var consecutiveFailures: Int = 0

    /** 失败重试退避间隔（毫秒）：30s, 60s, 2min, 5min */
    private val retryBackoffMs = longArrayOf(
        30_000L,
        60_000L,
        120_000L,
        300_000L
    )

    /** 最大连续失败次数 = 原始失败 + 4 次退避重试全失败 */
    private val maxConsecutiveFailures: Int = retryBackoffMs.size + 1

    /** 上传重试队列单条最大重试次数，超限丢弃 */
    private val MAX_UPLOAD_RETRY = 5

    fun initialize(context: Context) {
        if (appContext != null) {
            Logger.info(TAG, "Already initialized, skipping")
            return
        }
        appContext = context.applicationContext
        processName = getProcessName(context)
        Logger.info(TAG, "initialize() process=$processName")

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

        config = Prefs.loadConfig(context)
        scope.launch { Prefs.migrateSensitiveValues(context) }
        // 加载持久化的历史同步游标（增量同步用）
        historyAt = Prefs.loadHistoryLastSyncTime(context)
        // 引擎数据统一目录 filesDir/SyncClipboard/（历史库/归档/下载暂存）
        EngineStorage.ensureDirs(context)
        EngineStorage.serverRoot(context, config.serverStorageKey())
        // 加载持久化的远程内容状态（SystemUI 重启后避免重复下载/重复历史）
        lastRemoteHash = Prefs.loadLastRemoteHash(context)
        lastRemoteFilePath = Prefs.loadLastRemoteFilePath(context)
        // 恢复缓存的最新 profile（重启后 app 无需等网络拉取即可显示上次内容）
        lastRemoteProfile = Prefs.loadLastRemoteProfile(context)
        Logger.enabled = config.enableLogging
        Logger.logLevel = config.logLevel
        Logger.maxBufferSize = config.logBufferSize
        rebuildApiClient()
        setupBridgeRouting(context)
        registerPowerStateMonitor()
        // 初始状态检查：省电模式可能在引擎启动前就已开启（广播早已发过，接收器等不到），
        // 直接评估当前状态，避免 SignalR 在省电模式下持续在线
        reevaluatePowerSaveState()
        start()
        restoreVerificationCleanupTasks()

        Logger.info(TAG, "SyncEngine initialized, servers=${config.servers.size}, activeIdx=${config.activeServerIndex}")
    }

    private fun getProcessName(context: Context): String {
        return try {
            val pid = android.os.Process.myPid()
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            am.runningAppProcesses?.find { it.pid == pid }?.processName ?: "unknown"
        } catch (e: Exception) {
            "error:${e.message}"
        }
    }

    fun start() {
        if (isRunning) return
        isRunning = true

        // 唯一剪贴板变化源：OnPrimaryClipChangedListener（系统级，捕获全局变化）
        // 不使用 ClipboardHooker / 本地轮询，避免多路径竞态导致重复上传
        registerClipListener()

        // 注册网络监听（移动网络下断开 SignalR / 停止轮询）
        registerNetworkMonitor()
        flushPendingHistoryDeletes()

        // 监听本 App 卸载：清理引擎侧数据（历史库/历史文件/下载目录/缓存）
        registerUninstallMonitor()

        // 监听 system_server 转发的通知验证码（不依赖 App 进程存活的系统级截获）
        registerNotifCaptureMonitor()

        // 启动 SignalR 推送连接（仅官方服务器模式生效；自动同步关闭或省电/息屏/移动网络暂停时不启动）
        if (config.enableAutoSync && !powerPauseApplied) signalRClient?.start()

        // 远程轮询 — 定期从服务器拉取新内容
        scope.launch {
            while (isActive && isRunning) {
                if (config.useRootNetworkModule) {
                    try {
                        syncRootDaemon()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (rootReady != false) Logger.warn(TAG, "Root IPC failed: ${SafeDiagnostics.failure(e)}")
                        rootReady = false
                        rootStatus = null
                        setConnected(false)
                        if (isSignalRConnected || isPollingActive) {
                            isSignalRConnected = false
                            isPollingActive = false
                            notifySyncStateChanged()
                        }
                    }
                    // Old modules, interrupted subscriptions and failed IPC keep the short retry.
                    val subscribed = rootStatus?.watch == true && rootNetworkTransport?.watching == true
                    withTimeoutOrNull(if (subscribed) 30_000L else 1_000L) { pollWake.receive() }
                    continue
                }
                val shouldPoll = config.enableAutoSync &&
                        !powerPauseApplied &&
                        !isPowerSaveModeBlocked() &&
                        !isScreenOffBlocked() &&
                        consecutiveFailures < maxConsecutiveFailures
                if (shouldPoll) {
                    val skipFetch = isSignalRDisconnectEnabled()
                    if (skipFetch) {
                        // isPollingActive 跟随 SignalR 连接状态，让 UI 反映断连
                        val expectedActive = isSignalRConnected
                        if (isPollingActive != expectedActive) {
                            isPollingActive = expectedActive
                            Logger.info(TAG, "Polling active = $expectedActive (SignalR mode, no fetch)")
                            notifySyncStateChanged()
                        }
                        consecutiveFailures = 0
                    } else {
                        val success = try {
                            fetchRemoteClipboard()
                        } catch (e: Exception) {
                            Logger.error(TAG, "Remote fetch error")
                            false
                        }
                    if (success) {
                        consecutiveFailures = 0
                        if (!isPollingActive) {
                            isPollingActive = true
                            Logger.info(TAG, "Polling active")
                            notifySyncStateChanged()
                        }
                            // 历史增量同步：轮询中后台增量拉取（独立协程），手动刷新走 FORCE_SYNC_HISTORY
                            // SignalR 在线时推送已实时合并单条记录，增量同步降为 15 分钟兜底；
                            // 离线时保持每轮执行。仅 SyncClipboard 官方服务器模式生效。
                            val server = config.servers.getOrNull(config.activeServerIndex)
                            if (config.enableHistorySync && server?.type == ServerType.syncclipboard) {
                                val sinceLast = android.os.SystemClock.elapsedRealtime() - lastHistorySyncAt
                                if (!isSignalRConnected || sinceLast >= historySyncIntervalSignalRMs) {
                                    scope.launch {
                                        try {
                                            syncHistory()
                                            lastHistorySyncAt = android.os.SystemClock.elapsedRealtime()
                                        } catch (e: Exception) {
                                            Logger.warn(TAG, "Polling history sync error: ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}")
                                        }
                                    }
                                }
                            }
                        } else {
                            consecutiveFailures = (consecutiveFailures + 1).coerceAtMost(maxConsecutiveFailures)
                            // 失败即停止活动标记：让状态即时反映真实连通性，
                            // 退避重试期间保持 false，成功时再恢复
                            if (isPollingActive) {
                                isPollingActive = false
                                Logger.warn(TAG, "Polling paused: $consecutiveFailures consecutive failures")
                                notifySyncStateChanged()
                            } else if (consecutiveFailures <= retryBackoffMs.size) {
                                Logger.info(TAG, "Remote fetch failed ($consecutiveFailures/${retryBackoffMs.size+1}), retry in ${retryBackoffMs[consecutiveFailures-1]}ms")
                            }
                        }
                    }
                    // 历史同步：轮询中自动增量同步（独立协程），手动刷新走 FORCE_SYNC_HISTORY
                } else {
                    // 兜底：省电模式广播丢失/时序遗漏时，由状态循环补齐暂停/恢复
                    reevaluatePowerSaveState()
                    if (isPollingActive) {
                        isPollingActive = false
                        notifySyncStateChanged()
                    }
                    if (!config.enableAutoSync) {
                        setConnected(false)
                    }
                }
                // 失败时按退避间隔重试；SignalR 模式 60s 状态检查；正常时使用配置间隔
                val delayMs = when {
                    consecutiveFailures in 1..retryBackoffMs.size ->
                        retryBackoffMs[consecutiveFailures - 1]
                    isSignalRDisconnectEnabled() ->
                        SignalRClient.PUSH_ACTIVE_POLLING_MS
                    else -> pollingIntervalMs()
                }
                withTimeoutOrNull(delayMs) { pollWake.receive() }
            }
        }

        Logger.info(TAG, "SyncEngine started, process=$processName")
    }

    private suspend fun syncRootDaemon() {
        val (session, state) = rootConfiguration.withLock {
            if (!config.useRootNetworkModule) return
            val session = sessionFor() ?: return
            val client = session.client as? RootClipboardClient ?: return
            reevaluatePowerSaveState()
            val enabled = isRunning && !rootConfigSuspended && config.enableAutoSync && !powerPauseApplied &&
                !isPowerSaveModeBlocked() && !isScreenOffBlocked()
            val settings = RootEngineSettings(enabled, config.enableBackgroundUpload, config.enableSignalRPush, pollingIntervalMs(),
                history = config.enableHistorySync, native = true, download = config.enableBackgroundDownload,
                limit = config.autoDownloadMaxSize, maxItems = config.maxHistoryItems,
                revision = appContext?.let { Prefs.getPrefs(it).getLong("applied_app_revision", 0) } ?: 0,
                policy = config.needsDevicePolicy())
            val state = client.configure(session.serverKey, settings)
            rootDaemonApplied = enabled
            session to state
        }
        if (session !== sessionFor() || !config.useRootNetworkModule) return
        if (rootReady != true) Logger.info(TAG, "Root IPC connected")
        rootReady = true
        if (rootStatus?.session != state.session) rootHistoryGeneration = -1L
        val previous = rootStatus
        rootStatus = state
        adoptArchive(session, state)
        if (state.native) {
            historyBusy = state.busy
            historyError = state.problem
            if (state.historyAt > 0) historyAt = state.historyAt
            if (state.historyRun != previous?.historyRun || state.busy != previous.busy) {
                notifySyncStateChanged()
                if (!state.busy && state.historyRun > 0) notifyContentChanged()
            }
        }
        serverError = (state.failure ?: state.downloadError)?.let(SafeDiagnostics::category)
        if (state.uploadedAt > uploadedAt) {
            uploadedAt = state.uploadedAt
            lastPublishedHash = state.uploadedHash
        }
        if (!config.enableAutoSync) return
        if (isSignalRConnected != state.pushConnected || isPollingActive != state.connected) {
            isSignalRConnected = state.pushConnected
            isPollingActive = state.connected
            notifySyncStateChanged()
        }
        setConnected(state.connected)
        if (state.connected && !powerPauseApplied && !isPowerSaveModeBlocked() && !isScreenOffBlocked()) {
            state.profile?.let {
                val ticket = state.delivery
                if (state.native && ticket != null) {
                    if (!state.ready.equals(it.hash, true) || state.ready.isNullOrBlank()) return@let
                    if (lastRemoteProfile != it) {
                        lastRemoteProfile = it
                        lastRemoteFilePath = null
                        lastRemoteHash = it.hash
                        appContext?.let { ctx ->
                            Prefs.saveLastRemoteProfile(ctx, it)
                            Prefs.saveLastRemoteFilePath(ctx, null)
                            Prefs.saveLastRemoteHash(ctx, it.hash)
                        }
                        notifyContentChanged()
                    }
                    if (ticket > 0 && ticket != lastAcknowledged) scheduleRootDownload(it, session.serverKey, false, ticket)
                    return@let
                }
                val changed = !it.hash.equals(lastRemoteHash, true)
                val needsFile = it.hasData && config.enableBackgroundDownload && lastRemoteFilePath == null &&
                    (it.size ?: 0L) <= config.autoDownloadMaxSize
                if ((!state.native || !it.hasData || state.ready.equals(it.hash, true)) && (changed || needsFile))
                    fetchRemoteClipboard(supplied = it)
            }
            appContext?.let { flushUploadQueue(it) }
            val sinceHistory = android.os.SystemClock.elapsedRealtime() - lastHistorySyncAt
            if (!state.native && config.enableHistorySync && config.activeServer()?.type == ServerType.syncclipboard &&
                (rootHistoryGeneration != state.historyChanged || (!state.watch && sinceHistory >= historySyncIntervalSignalRMs))) {
                rootHistoryGeneration = state.historyChanged
                lastHistorySyncAt = android.os.SystemClock.elapsedRealtime()
                scope.launch { syncHistory() }
            }
        }
    }

    private suspend fun stopRootDaemon() {
        rootConfiguration.withLock {
            val session = sessionFor() ?: return
            val client = session.client as? RootClipboardClient ?: return
            client.configure(session.serverKey, RootEngineSettings(false, false, false, pollingIntervalMs()))
            rootDaemonApplied = false
        }
    }

    /** 轮询间隔（毫秒）。
     *  SignalR 推送连接成功时，轮询 fetch 被跳过（由 start() 循环判断），
     *  但保留 60s 状态检查循环；断开时恢复用户配置的间隔做正常 fetch。 */
    private fun pollingIntervalMs(): Long {
        val sec = config.pollingIntervalSec
        return if (sec > 0) sec * 1000L else config.remotePollingInterval
    }

    /** 省电模式且配置了省电停止 */
    private fun isPowerSaveModeBlocked(): Boolean {
        if (!config.stopPollingOnBatterySaver) return false
        val ctx = appContext ?: return false
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        return pm?.isPowerSaveMode == true
    }

    /** 熄屏且配置了熄屏停止 */
    private fun isScreenOffBlocked(): Boolean {
        if (!config.stopPollingOnScreenOff) return false
        val ctx = appContext ?: return false
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        return pm?.isInteractive == false
    }

    // ─── 息屏/省电断开 SignalR（仅 SyncClipboard 官方服务器模式）───

    /** SignalR 断开功能是否可用：自动同步开启 + 官方服务器模式且开启 SignalR 推送。
     *  自动同步关闭时 SignalR 本就不应在线，息屏/省电断开逻辑无意义。 */
    private fun isSignalRDisconnectEnabled(): Boolean {
        if (!config.enableAutoSync) return false
        val server = config.servers.getOrNull(config.activeServerIndex)
        return server?.type == ServerType.syncclipboard && config.enableSignalRPush
    }

    /** 注册屏幕开关与省电模式广播监听 */
    private fun registerPowerStateMonitor() {
        try {
            val ctx = appContext ?: return
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    when (intent.action) {
                        Intent.ACTION_SCREEN_OFF -> onScreenOff()
                        Intent.ACTION_SCREEN_ON -> onScreenOn()
                        PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> onPowerSaveModeChanged()
                    }
                }
            }
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
            }
            ctx.registerReceiver(receiver, filter)
            powerStateReceiver = receiver
            Logger.info(TAG, "Power state monitor registered")
        } catch (e: Exception) {
            Logger.warn(TAG, "Failed to register power state monitor: ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}")
        }
    }

    /** 息屏：延迟 [AppConfig.screenOffDisconnectDelaySec] 秒后仍息屏则断开 SignalR */
    private fun onScreenOff() {
        if (config.stopPollingOnScreenOff) {
            historyDeletes.update(null)
            if (config.useRootNetworkModule) pollWake.trySend(Unit)
        }
        val delaySec = config.screenOffDisconnectDelaySec
        if (delaySec <= 0 || !isSignalRDisconnectEnabled()) return
        if (screenOffDisconnectJob?.isActive == true) return
        Logger.info(TAG, "Screen off, disconnecting SignalR in ${delaySec}s")
        screenOffDisconnectJob = scope.launch {
            delay(delaySec * 1000L)
            val pm = appContext?.getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (pm?.isInteractive == false) {
                Logger.info(TAG, "Screen still off after ${delaySec}s, pausing SignalR")
                screenOffPaused = true
                applyPowerPause()
            }
        }
    }

    /** 亮屏：取消延迟断开任务，恢复 SignalR 并补拉一次 */
    private fun onScreenOn() {
        if (config.useRootNetworkModule) pollWake.trySend(Unit)
        flushPendingHistoryDeletes()
        screenOffDisconnectJob?.cancel()
        screenOffDisconnectJob = null
        if (screenOffPaused) {
            Logger.info(TAG, "Screen on, resuming SignalR")
            screenOffPaused = false
            applyPowerPause()
        }
    }

    /** 省电模式开关广播：重新评估暂停状态 */
    private fun onPowerSaveModeChanged() {
        reevaluatePowerSaveState()
        flushPendingHistoryDeletes()
    }

    /** 重新评估省电模式暂停状态。
     *  除广播外，还需在初始启动（省电模式早已开启、广播已错过）、配置变更
     *  （用户在省电模式已开启时才打开“省电停止”开关）、轮询状态循环（广播
     *  丢失兜底）时调用，暂停与恢复两种方向都覆盖。 */
    private fun reevaluatePowerSaveState() {
        // 自动同步关闭时无暂停语义，清除残留标志后直接返回
        if (!config.enableAutoSync) {
            batterySaverPaused = false
            return
        }
        if (!isSignalRDisconnectEnabled() && !batterySaverPaused) return
        val pm = appContext?.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        val shouldPause = pm.isPowerSaveMode && config.stopPollingOnBatterySaver
        if (shouldPause && !batterySaverPaused) {
            Logger.info(TAG, "Battery saver on, pausing SignalR")
            batterySaverPaused = true
            applyPowerPause()
        } else if (batterySaverPaused && (!pm.isPowerSaveMode || !config.stopPollingOnBatterySaver)) {
            Logger.info(TAG, "Battery saver off, resuming SignalR")
            batterySaverPaused = false
            applyPowerPause()
        }
    }

    /** 根据暂停标志应用/解除暂停：断开或重连 SignalR，暂停/恢复轮询。
     *  适用于息屏/省电/移动网络三种触发条件。 */
    private fun applyPowerPause() {
        val paused = screenOffPaused || batterySaverPaused || mobileDataPaused
        if (paused && !powerPauseApplied) {
            powerPauseApplied = true
            if (config.useRootNetworkModule) pollWake.trySend(Unit)
            historyDeletes.update(null)
            signalRClient?.stop()
            if (isPollingActive) {
                isPollingActive = false
                notifySyncStateChanged()
            }
            Logger.info(TAG, "Paused (screenOff=$screenOffPaused, battery=$batterySaverPaused, mobile=$mobileDataPaused)")
        } else if (!paused && powerPauseApplied) {
            powerPauseApplied = false
            flushPendingHistoryDeletes()
            if (isRunning) {
                signalRClient?.start()
                // 补拉暂停期间错过的内容
                if (config.useRootNetworkModule) {
                    pollWake.trySend(Unit)
                } else {
                    scope.launch {
                        try {
                            if (!config.enableAutoSync) return@launch
                            Logger.info(TAG, "Catch-up fetch after resume")
                            fetchRemoteClipboard(force = true)
                        } catch (e: Exception) {
                            Logger.warn(TAG, "Catch-up fetch after resume failed: ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}")
                        }
                    }
                }
            }
            Logger.info(TAG, "Resumed")
        }
    }

    // ─── 移动网络监听 ───────────────────────────────────────────

    /** 注册默认网络监听，WiFi 不可用且配置开启时触发暂停 */
    private fun registerNetworkMonitor() {
        try {
            val ctx = appContext ?: return
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE)
                as? android.net.ConnectivityManager ?: return
            val callback = object : android.net.ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) {
                    // 网络恢复：重放上传失败队列（主要触发点，替代每轮 fetch 成功后的重放）
                    if (!networkWasAvailable) {
                        Logger.info(TAG, "Network available, flushing upload queue")
                        appContext?.let { flushUploadQueue(it) }
                    }
                    handleNetworkChange(cm)
                }
                override fun onLost(network: android.net.Network) {
                    handleNetworkChange(cm)
                }
                override fun onCapabilitiesChanged(
                    network: android.net.Network,
                    caps: android.net.NetworkCapabilities
                ) {
                    handleNetworkChange(cm)
                }
            }
            cm.registerDefaultNetworkCallback(callback)
            networkCallback = callback
            handleNetworkChange(cm) // 初始化当前状态
            Logger.info(TAG, "Network monitor registered")
        } catch (e: Exception) {
            Logger.warn(TAG, "Failed to register network monitor: ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}")
        }
    }

    /** 判断当前活动网络是否为 WiFi，更新移动网络暂停状态 */
    private fun handleNetworkChange(cm: android.net.ConnectivityManager) {
        val hasNetwork = cm.activeNetwork != null
        val isWifi = cm.activeNetwork?.let { network ->
            cm.getNetworkCapabilities(network)
                ?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true
        } ?: false
        val availabilityChanged = networkWasAvailable != hasNetwork
        networkWasAvailable = hasNetwork
        // 自动同步关闭时无在线连接可暂停，不评估移动网络暂停（标志已随总开关关闭清除）
        if (!config.enableAutoSync) return
        val shouldPause = config.disconnectOnMobileData && !isWifi
        if (shouldPause != mobileDataPaused) {
            mobileDataPaused = shouldPause
            Logger.info(TAG, "Network changed: isWifi=$isWifi, mobileDataPaused=$mobileDataPaused")
            applyPowerPause()
        }
        if (availabilityChanged) {
            if (config.useRootNetworkModule) pollWake.trySend(Unit)
            flushPendingHistoryDeletes()
        }
    }

    // ─── 卸载自清理 ─────────────────────────────────────────────

    /** 卸载监听广播接收器（仅系统发送的 PACKAGE_FULLY_REMOVED，防止第三方伪造触发清理） */
    private var uninstallReceiver: BroadcastReceiver? = null

    /** system_server 通知截获广播接收器（仅信任 system uid 发送） */
    private var notifCaptureReceiver: BroadcastReceiver? = null

    private fun registerUninstallMonitor() {
        try {
            val ctx = appContext ?: return
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    // 仅信任系统发出的卸载广播：第三方应用可伪造发送该 action，但不具备 system uid
                    if (android.os.Binder.getCallingUid() != android.os.Process.SYSTEM_UID) return
                    if (intent.data?.scheme != "package") return
                    if (intent.data?.schemeSpecificPart != PackageNames.APPLICATION) return
                    Logger.info(TAG, "App uninstalled (PACKAGE_FULLY_REMOVED), clearing engine data")
                    rootConfigSuspended = true
                    scope.launch {
                        try {
                            withTimeout(3_000) { stopRootDaemon() }
                        } catch (_: Exception) {
                            Logger.warn(TAG, "Could not stop the Root engine after App removal")
                        } finally {
                            clearEngineData()
                        }
                    }
                }
            }
            val filter = IntentFilter(Intent.ACTION_PACKAGE_FULLY_REMOVED).apply {
                addDataScheme("package")
            }
            androidx.core.content.ContextCompat.registerReceiver(
                ctx, receiver, filter, androidx.core.content.ContextCompat.RECEIVER_EXPORTED
            )
            uninstallReceiver = receiver
            Logger.info(TAG, "Uninstall monitor registered")
        } catch (e: Exception) {
            Logger.warn(TAG, "Failed to register uninstall monitor: ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}")
        }
    }

    /** 监听 system_server 转发的通知验证码广播（仅信任 system uid 发送方） */
    private fun registerNotifCaptureMonitor() {
        try {
            val ctx = appContext ?: return
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (intent.action != BridgeKeys.ACTION_NOTIF_CAPTURE) return
                    if (!BridgeSecurity.isTrustedSender(context, this, BridgeSecurity.PERMISSION_SYSTEM_EVENT)) return
                    val body = intent.getStringExtra(BridgeKeys.EXTRA_NOTIF_BODY) ?: return
                    val pkg = intent.getStringExtra(BridgeKeys.EXTRA_NOTIF_PKG) ?: "?"
                    handleCapturedBody(pkg, body)
                }
            }
            androidx.core.content.ContextCompat.registerReceiver(
                ctx, receiver,
                IntentFilter(BridgeKeys.ACTION_NOTIF_CAPTURE),
                BridgeSecurity.PERMISSION_SYSTEM_EVENT, null,
                androidx.core.content.ContextCompat.RECEIVER_EXPORTED
            )
            notifCaptureReceiver = receiver
            Logger.info(TAG, "Notif-capture monitor registered")
        } catch (e: Exception) {
            Logger.warn(TAG, "Failed to register notif capture monitor: ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}")
        }
    }

    /** system_server 截获的通知正文 → 正则提取验证码后上传（受通知上传开关门控）。
     *  正则/提取在引擎进程执行，不占用 system_server 的 NMS 热路径。 */
    private fun handleCapturedBody(pkg: String, body: String) {
        if (!config.enableNotificationUpload) return
        if (!VerificationCodeExtractor.contains(body)) return
        val code = VerificationCodeExtractor.extract(body) ?: return
        // 引擎侧短窗去重：多个来源（system_server 截获 + App 监听器）可能重复送达同一验证码
        if (!VerificationCodeExtractor.shouldForward(code)) return
        Logger.info(TAG, "Captured verification code from $pkg (length=${code.length})")
        uploadText(code, verificationCode = true)
    }

    /** 配置变更后重新评估移动网络暂停状态 */
    private fun reevaluateMobileDataState() {
        val ctx = appContext ?: return
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE)
            as? android.net.ConnectivityManager ?: return
        handleNetworkChange(cm)
    }

    private fun registerClipListener() {
        try {
            val context = appContext ?: return
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE)
                as? android.content.ClipboardManager ?: return
            cm.addPrimaryClipChangedListener(clipChangedListener)
            Logger.info(TAG, "OnPrimaryClipChangedListener registered")
        } catch (e: Exception) {
            Logger.warn(TAG, "Failed to register clip listener: ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}")
        }
    }

    private val clipChangedListener = android.content.ClipboardManager.OnPrimaryClipChangedListener {
        val ctx = appContext ?: return@OnPrimaryClipChangedListener
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE)
            as? android.content.ClipboardManager ?: return@OnPrimaryClipChangedListener
        // 主线程仅取 ClipData 快照；provider 查询（跨进程 Binder）转后台执行
        val clip = cm.primaryClip ?: return@OnPrimaryClipChangedListener
        val serverKey = config.serverStorageKey()
        scope.launch {
            val content = extractFromClip(ctx, clip) ?: return@launch
            onLocalClipboardChanged(content, serverKey = serverKey)
        }
    }

    fun stop() {
        isRunning = false
        historyDeletes.update(null)
        isConnected = false
        isPollingActive = false
        // 停止息屏/省电监听与延迟任务
        screenOffDisconnectJob?.cancel()
        screenOffDisconnectJob = null
        powerStateReceiver?.let { receiver ->
            runCatching { appContext?.unregisterReceiver(receiver) }
            powerStateReceiver = null
        }
        // 停止网络监听
        networkCallback?.let { cb ->
            runCatching {
                val cm = appContext?.getSystemService(Context.CONNECTIVITY_SERVICE)
                    as? android.net.ConnectivityManager
                cm?.unregisterNetworkCallback(cb)
            }
            networkCallback = null
        }
        // 停止卸载监听
        uninstallReceiver?.let { receiver ->
            runCatching { appContext?.unregisterReceiver(receiver) }
            uninstallReceiver = null
        }
        // 停止通知截获监听
        notifCaptureReceiver?.let { receiver ->
            runCatching { appContext?.unregisterReceiver(receiver) }
            notifCaptureReceiver = null
        }
        // 停止 SignalR 连接
        signalRClient?.stop()
        try {
            val cm = appContext?.getSystemService(Context.CLIPBOARD_SERVICE)
                as? android.content.ClipboardManager
            cm?.removePrimaryClipChangedListener(clipChangedListener)
        } catch (_: Exception) {}
        Logger.info(TAG, "SyncEngine stopped")
    }

    /**
     * 完整拆除引擎（模块热重载前调用）。
     *
     * 与 [stop] 的区别：stop 仅停止监听与轮询标志，协程与资源仍存活；
     * shutdown 额外取消全部协程、释放 SignalR/数据库连接、拆除 IPC 路由并复位单例，
     * 确保旧代模块代码不再持有任何系统引用（ClipboardManager/广播/网络回调），
     * 新代模块可通过 [initialize] 干净重建。
     */
    @Synchronized
    fun shutdown() {
        if (appContext == null) return
        stop()
        signalRClient?.dispose()
        signalRClient = null
        clientSession?.client?.close()
        clientSession = null
        rootNetworkTransport?.close()
        rootNetworkTransport = null
        rootDownload?.second?.cancel()
        rootDownload = null
        isSignalRConnected = false
        historyPushConsumer?.cancel()
        historyPushConsumer = null
        // 取消轮询循环与所有后台协程（含 delay 中的等待）
        scope.cancel()
        verificationCleanupJobs.clear()
        // 拆除 IPC 路由：反注册 receiver，防止新旧两代并存双重处理
        SyncClipboardBridge.teardown()
        // 关闭历史数据库连接（旧代 Room 实例随类加载器一起废弃）
        AppDatabase.closeInstance()
        historyServices.clear()
        appContext = null
        synchronized(Companion) { instance = null }
        Logger.info(TAG, "SyncEngine shutdown (hot reload)")
    }

    /**
     * 从 ClipData 提取统一内容 — 优先处理图片/文件（URI），再处理文本。
     *
     * 关键：必须优先检查 item.uri，因为图片剪贴板中 item.text 可能返回文件名而非 null，
     * 导致图片被误当作文本处理。
     */
    private fun extractFromClip(
        context: Context,
        clip: android.content.ClipData
    ): ClipboardContent? {
        if (clip.itemCount == 0) return null
        val item = clip.getItemAt(0)
        if (config.useRootNetworkModule && item.uri != null) {
            val uris = (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
            if (uris.any(ClipboardAttachments::isOwn)) return null
            if (uris.size > 1) {
                return runCatching { ClipboardAttachments.createGroup(context, uris) }.getOrElse {
                    Logger.warn(TAG, "Could not prepare the clipboard file group")
                    null
                }
            }
        }

        // 优先处理 URI（图片/文件）
        val uri = item.uri
        if (uri != null) {
            val isImage = isImageUri(context, clip.description, uri)
            val type = if (isImage) ClipboardContentType.Image else ClipboardContentType.File
            val fileName = ClipboardAttachments.displayName(context, uri, "file_${System.currentTimeMillis()}")
            val fileSize = queryFileSize(context, uri)

            Logger.debug(TAG, "Extracted URI content: type=$type, name=$fileName, size=$fileSize")

            return ClipboardContent(
                type = type,
                text = "",
                fileUri = uri.toString(),
                fileName = fileName,
                fileSize = fileSize,
                hasData = true,
                timestamp = System.currentTimeMillis()
            )
        }

        // 文本类型
        val text = item.text?.toString()
            ?: item.htmlText?.toString()
            ?: return null

        return ClipboardContent(
            type = ClipboardContentType.Text,
            text = text,
            hasData = false,
            timestamp = System.currentTimeMillis()
        )
    }

    /** 判断 URI 是否为图片 */
    private fun isImageUri(
        context: Context,
        desc: android.content.ClipDescription,
        uri: android.net.Uri
    ): Boolean {
        // 1. 通过 ClipDescription 的 MIME 类型判断
        if (desc.hasMimeType("image/*")) return true
        // 2. 通过 ContentResolver 查询实际 MIME 类型
        try {
            val mime = context.contentResolver.getType(uri)
            if (mime != null && mime.startsWith("image/")) return true
        } catch (_: Exception) {}
        // 3. 通过文件扩展名判断
        val path = uri.lastPathSegment ?: return false
        val lower = path.lowercase()
        return lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg") ||
               lower.endsWith(".gif") || lower.endsWith(".webp") || lower.endsWith(".bmp")
    }

    /** 查询 URI 指向文件的大小（字节） */
    private fun queryFileSize(context: Context, uri: android.net.Uri): Long? {
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(android.provider.OpenableColumns.SIZE),
                null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else null
            }
        } catch (_: Exception) { null }
    }

    /**
     * 当检测到本地剪贴板变化时由 clipChangedListener 调用（后台线程）。
     *
     * 哈希去重以 [localDedupLock] 保护 check-and-set，多线程触发不会重复上传。
     *
     * @param force 是否强制处理（跳过去重），用于手动上传
     */
    fun onLocalClipboardChanged(
        content: ClipboardContent, force: Boolean = false, serverKey: String = config.serverStorageKey()
    ) {
        // 仅在已初始化的进程（SystemUI）中处理，App 进程的未初始化实例直接跳过
        if (appContext == null) return

        // 文本用内容 hash 去重；图片/文件用 fileUri 去重（text 为空，无法区分不同文件）
        val hash = content.profileHash
            ?: if (content.hasData && content.fileUri != null) HashUtils.sha256(content.fileUri!!)
            else HashUtils.sha256(content.text)

        synchronized(localDedupLock) {
            if (serverKey == config.serverStorageKey()) {
                if (!force && hash.equals(lastLocalHash, ignoreCase = true)) {
                    if (content.type == ClipboardContentType.Group) content.fileUri?.let { java.io.File(it).delete() }
                    return
                }
                lastLocalHash = hash
            }
        }

        scope.launch {
            try {
                Logger.debug(TAG, "Local clipboard changed: type=${content.type}, hash=${hash.take(12)}, textLength=${content.text.length}, hasData=${content.hasData}")
                val store = archive(serverKey)
                val history = if (store == null) getHistoryService(serverKey)?.addLocalContent(content) else null
                if (store != null && !(config.enableAutoSync && config.enableBackgroundUpload)) {
                    archiveContent(store, content, false)
                }
                notifyContentChanged()
                val archived = history?.fileUri?.takeIf { java.io.File(it).isFile }
                val temporaryGroup = content.type == ClipboardContentType.Group && content.fileUri != null
                var keepGroup = false
                try {
                    if (config.enableAutoSync && config.enableBackgroundUpload) {
                        val pending = if (config.useRootNetworkModule && content.hasData && archived != null) {
                            content.copy(fileUri = archived, profileHash = history.profileHash)
                        } else {
                            content
                        }
                        if (!uploadContent(pending, serverKey = serverKey, background = true)) {
                            appContext?.let { ctx ->
                                UploadQueue.enqueue(ctx, serverKey, pending)
                                keepGroup = temporaryGroup && archived == null
                                flushUploadQueue(ctx)
                            }
                        }
                    }
                } finally {
                    if (temporaryGroup && !keepGroup) content.fileUri?.let { java.io.File(it).delete() }
                }
            } catch (e: Exception) {
                Logger.error(TAG, "Error handling local clipboard change")
            }
        }
    }

    @Synchronized
    fun onConfigChanged(newConfig: AppConfig) {
        // 幂等去重：app 启动/页面进入会多次推送相同配置，直接跳过重建，
        // 避免 SignalR 客户端被反复 dispose/重建导致连接竞态与重复日志
        if (newConfig == config) {
            Logger.enabled = newConfig.enableLogging
            Logger.logLevel = newConfig.logLevel
            Logger.maxBufferSize = newConfig.logBufferSize
            Logger.debug(TAG, "Config unchanged, skipping client rebuild")
            return
        }
        val oldConfig = config
        val serverChanged = oldConfig.serverStorageKey() != newConfig.serverStorageKey()
        val httpChanged = ClientUpdatePolicy.httpChanged(oldConfig, newConfig)
        val signalRChanged = ClientUpdatePolicy.signalRChanged(oldConfig, newConfig)
        val cleanupWasEnabled = config.enableVerificationCodeAutoCleanup
        if (serverChanged) {
            cancelVerificationCleanupTasks(clearPersisted = false)
            historyDeletes.update(null)
        }
        config = newConfig
        if (cleanupWasEnabled && !newConfig.enableVerificationCodeAutoCleanup) {
            cancelVerificationCleanupTasks(clearPersisted = true)
            archive()?.let { scope.launch { it.command("cancelExpiry") } }
        }
        if (httpChanged) rebuildApiClient()
        else if (signalRChanged) rebuildSignalRClient(config.activeServer())
        // 重新评估省电模式：用户可能在省电模式已开启时才打开“省电停止”开关
        reevaluatePowerSaveState()
        // 配置变更后重启 SignalR 连接（自动同步开启且未被息屏/省电暂停时）
        if (isRunning && newConfig.enableAutoSync && !powerPauseApplied) {
            signalRClient?.start()
        }
        // 同步日志开关到 Logger
        Logger.enabled = newConfig.enableLogging
        Logger.logLevel = newConfig.logLevel
        Logger.maxBufferSize = newConfig.logBufferSize
        // 切换服务器时重置历史同步游标，触发全量同步
        if (serverChanged) {
            historyAt = 0L
            uploadedAt = 0L
            receivedAt = 0L
            lastPublishedHash = null
            historyError = null
            lastRemoteHash = null
            lastRemoteProfile = null
            lastRemoteFilePath = null
            synchronized(localDedupLock) { lastLocalHash = null }
            appContext?.let {
                Prefs.resetHistoryLastSyncTime(it)
                Prefs.saveLastRemoteHash(it, null)
                Prefs.saveLastRemoteProfile(it, null)
                Prefs.saveLastRemoteFilePath(it, null)
            }
            Logger.info(TAG, "Server changed, history cursor and remote content cache reset")
            restoreVerificationCleanupTasks()
        }
        appContext?.let { flushUploadQueue(it) }
        // 总开关关闭时：立即置为未连接并停止轮询；断开 SignalR 并清除
        // 息屏/省电/移动网络暂停标志，避免状态残留导致亮屏后触发无意义的 resume 流程
        if (!newConfig.enableAutoSync) {
            setConnected(false)
            signalRClient?.stop()
            screenOffDisconnectJob?.cancel()
            screenOffDisconnectJob = null
            screenOffPaused = false
            batterySaverPaused = false
            mobileDataPaused = false
            powerPauseApplied = false
            if (isPollingActive || isSignalRConnected) {
                isPollingActive = false
                isSignalRConnected = false
                notifySyncStateChanged()
            }
        }
        // 配置变更后重新评估移动网络暂停状态（用户可能刚开启/关闭了移动网络断开）
        reevaluateMobileDataState()
        flushPendingHistoryDeletes()
        if (httpChanged && (oldConfig.useRootNetworkModule || newConfig.useRootNetworkModule)) {
            consecutiveFailures = 0
            pollWake.trySend(Unit)
        }
        if (newConfig.useRootNetworkModule) {
            if (!newConfig.enableAutoSync || (oldConfig.enableBackgroundDownload && !newConfig.enableBackgroundDownload)) {
                rootDownload?.second?.cancel()
            }
            // A settings change must apply immediately even while the event stream is idle.
            pollWake.trySend(Unit)
        }
        Logger.info(TAG, "Config changed, httpRebuilt=$httpChanged, pushRebuilt=$signalRChanged, autoSync=${newConfig.enableAutoSync}")
    }

    fun forceSync() {
        scope.launch {
            var success = false
            var message: String? = null
            try {
                val cached = lastRemoteProfile
                val cachedPath = lastRemoteFilePath
                val client = apiClient
                success = fetchRemoteClipboard(force = true)
                // Only the explicit sync action should restore an unchanged attachment.
                // Opening the app or polling must never overwrite a newer local clip.
                if (success && client is RootClipboardClient && cached != null && cached.hasData &&
                    cached.type != ClipboardContentType.Text && cachedPath != null &&
                    cachedPath == lastRemoteFilePath && cached == lastRemoteProfile && client === apiClient) {
                    val context = checkNotNull(appContext)
                    val directory = rootDownloadDir(EngineStorage.downloadsDir(context, config.serverStorageKey()), cached)
                    val file = EngineStorage.resolveDownloadFile(directory, checkNotNull(cached.dataName))
                    if (file.isFile && file.path == cachedPath) publishAttachment(context, file, cached, client)
                }
                // 历史同步改为手动触发（FORCE_SYNC_HISTORY），不在 forceSync 中执行
                if (success) {
                    // 恢复轮询
                    consecutiveFailures = 0
                    if (!isPollingActive && config.enableAutoSync) {
                        isPollingActive = true
                        notifySyncStateChanged()
                    }
                    message = "Sync OK"
                } else {
                    message = "Sync failed"
                }
            } catch (e: Exception) {
                Logger.error(TAG, "Force sync failed")
                message = "Sync error: ${e.message}"
            }
            notifyActionResult("sync", success, message)
        }
    }

    // A manual refresh joins the active paginated sync for this server.
    private var runningHistory: Pair<SyncClipboardApi, kotlinx.coroutines.Deferred<SyncHistoryResult>>? = null

    private suspend fun syncHistory(): SyncHistoryResult {
        val client = apiClient ?: return SyncHistoryResult(false, 0, "API client is null")
        val task = synchronized(historySyncMutex) {
            val running = runningHistory
            if (running != null && running.first === client && running.second.isActive) {
                running.second
            } else {
                scope.async { syncHistoryPages(client) }.also { runningHistory = client to it }
            }
        }
        return task.await()
    }

    /**
     * 从服务器获取历史，合并到本地；再将本地变更推送到服务器。
     * 仅在 [AppConfig.enableHistorySync] 开启时调用。
     * 使用原项目 /api/history API（仅 SyncClipboard HTTP 服务器支持）。
     *
     * 流程（完整对齐 RN HistorySyncService.executeSync）：
     * 0. 服务端时间校验（与 RN 一致，总是执行，仅警告不阻止）
     * 1. 分页拉取服务器记录（全量或增量）
     * 2. 合并到本地（版本冲突解决）
     * 3. 全量同步时检测孤儿记录
     * 4. 推送本地 NeedSync 记录（PATCH）—— 单条失败不中断整体
     * 5. 上传 LocalOnly 记录（POST）—— 单条失败不中断整体
     * 6. 保存 lastSyncTime 游标
     *
     */
    private suspend fun syncHistoryPages(client: SyncClipboardApi): SyncHistoryResult {
        val serverKey = config.serverStorageKey()
        if (config.activeServer()?.type != ServerType.syncclipboard || client !== apiClient)
            return SyncHistoryResult(false, 0, "History server changed")
        val hs = getHistoryService(serverKey) ?: return SyncHistoryResult(false, 0, "History service is null")
        historySyncMutex.lock()
        try {
            // 批量模式：syncHistory 期间所有 saveToDisk 只标记脏，结束时统一落盘
            historyBusy = true
            notifySyncStateChanged()
            hs.beginBatch()
            // 首次同步没有历史游标，需完整分页。
            val historyCursor = appContext?.let { Prefs.loadHistoryLastSyncTime(it) } ?: 0L
            val nextHistoryCursor = System.currentTimeMillis()
            val isFullSync = historyCursor == 0L
            val modifiedAfter = if (isFullSync) null else java.time.Instant.ofEpochMilli(historyCursor).toString()
            Logger.info(TAG, "syncHistory: ${if (isFullSync) "full" else "incremental"} sync, modifiedAfter=$modifiedAfter")

            // 0. 服务端时间校验（与 RN validateServerTime 一致，总是执行，仅警告不阻止）
            try {
                val serverTime = client.getServerTime()
                if (serverTime != null) {
                    val localTime = System.currentTimeMillis()
                    val diffMs = Math.abs(localTime - serverTime)
                    val diffMin = diffMs / 60000
                    if (diffMin > 5) {
                        Logger.warn(TAG, "syncHistory: server time diff = ${diffMin}min (local=$localTime, server=$serverTime)")
                    }
                }
            } catch (e: Exception) {
                Logger.warn(TAG, "syncHistory: getServerTime failed (non-fatal): ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}")
            }

            // 1. 分页拉取服务器记录（与 RN fetchRemoteRecords 一致）
            val allRecords = mutableListOf<io.github.erenche.syncclipboard.common.model.HistoryRecordDto>()
            val seenHashes = mutableSetOf<String>()
            var page = 1
            val maxPages = 1000 // 安全上限
            while (page <= maxPages) {
                val batch = try {
                    client.queryHistoryRecords(page, modifiedAfter, 15)
                } catch (e: RootNetworkException) {
                    Logger.warn(TAG, "History page $page failed: ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}")
                    throw e
                }
                check(client === apiClient) { "Server changed during history synchronization" }
                Logger.debug(TAG, "syncHistory: page=$page, batch size=${batch.size}")
                if (batch.isEmpty()) break
                // 按 hash 去重（同一 hash 可能跨页出现，保留首次出现版本）
                batch.forEach { dto ->
                    val key = dto.hash.lowercase()
                    if (seenHashes.add(key)) {
                        allRecords.add(dto)
                    }
                }
                // The official server returns fixed pages of 50 results.
                page++
                if (batch.size < 50) break
            }
            Logger.info(TAG, "syncHistory: fetched ${allRecords.size} records from server (pages=${page - 1})")

            // 2. 合并到本地（版本冲突解决）—— 与 RN mergeRemoteRecords 一致
            if (allRecords.isNotEmpty()) {
                hs.mergeFromServerDtos(allRecords)
                Logger.info(TAG, "syncHistory: after merge, local total=${hs.getAll().size}")
            }

            // 3. 全量同步时检测孤儿记录（与 RN detectOrphanData 一致）
            // 安全保护：仅当服务器确实返回了记录时才检测孤儿
            if (isFullSync && allRecords.isNotEmpty()) {
                val serverHashes = allRecords.map { it.hash.lowercase() }.toSet()
                val orphans = hs.detectOrphanRecords(serverHashes)
                if (orphans > 0) {
                    Logger.info(TAG, "syncHistory: detected $orphans orphan records")
                }
            } else if (isFullSync && allRecords.isEmpty()) {
                Logger.warn(TAG, "syncHistory: full sync returned 0 records, skipping orphan detection to protect local data")
            }

            // 4. 推送 NeedSync 记录的元数据变更到服务器（PATCH）—— 并发化
            // 与 RN pushLocalChanges 一致，单条失败用 try-catch 包裹不中断整体
            val needSyncItems = hs.getNeedSyncItems().filterNot { it.isDeleted }.take(MAX_PATCH_PER_SYNC)
            val patchSemaphore = Semaphore(5) // 限制并发度，避免压垮服务器
            val patchResults = coroutineScope {
                needSyncItems.map { item ->
                    async(Dispatchers.IO) {
                        patchSemaphore.withPermit {
                            processPatchItem(item, client, hs)
                        }
                    }
                }.awaitAll()
            }
            val patchSuccess = patchResults.count { it == PatchOutcome.SUCCESS }
            val patchConflict = patchResults.count { it == PatchOutcome.CONFLICT }
            val patchNotFound = patchResults.count { it == PatchOutcome.NOT_FOUND }
            val patchFailed = patchResults.count { it == PatchOutcome.FAILED }
            Logger.info(TAG, "syncHistory: PATCH needSync=${needSyncItems.size}, success=$patchSuccess, conflict=$patchConflict, notFound=$patchNotFound, failed=$patchFailed")

            // 5. 上传 LocalOnly 记录（POST），包括带数据文件的记录，并发化
            // 与 RN pushLocalOnlyRecords 一致，单条失败用 try-catch 包裹不中断整体
            val localOnlyItems = hs.getUnsyncedRecords()
            val postSemaphore = Semaphore(5)
            val postResults = coroutineScope {
                localOnlyItems.map { (item, filePath) ->
                    async(Dispatchers.IO) {
                        postSemaphore.withPermit {
                            processPostItem(item, filePath, client, hs)
                        }
                    }
                }.awaitAll()
            }
            val uploadSuccess = postResults.count { it == PostOutcome.SUCCESS }
            val uploadConflict = postResults.count { it == PostOutcome.CONFLICT }
            val uploadFailed = postResults.count { it == PostOutcome.FAILED }
            Logger.info(TAG, "syncHistory: POST localOnly=${localOnlyItems.size}, success=$uploadSuccess, conflict=$uploadConflict, failed=$uploadFailed")

            check(client === apiClient) { "Server changed during history synchronization" }
            // 6. 保存 lastSyncTime 游标（与 RN 一致，在整个同步流程完成后保存）
            appContext?.let { Prefs.saveHistoryLastSyncTime(it, nextHistoryCursor) }
            historyAt = System.currentTimeMillis()
            historyError = if (patchFailed + uploadFailed > 0) "PARTIAL" else null
            Logger.info(TAG, "History synchronized · received=${allRecords.size}, failed=${patchFailed + uploadFailed}")

            // 仅统计活跃记录：服务器返回值含软删除墓碑（isDeleted==true），
            // 这些记录不会加入本地列表，若计入会导致"服务器数量"远大于实际可见数量
            val activeFetched = allRecords.count { it.isDeleted != true }
            return SyncHistoryResult(true, activeFetched, null)
        } catch (e: Exception) {
            if (client === apiClient) historyError = SafeDiagnostics.category(e)
            Logger.warn(TAG, "syncHistory failed: ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}")
            return SyncHistoryResult(false, 0, e.message ?: "Unknown error")
        } finally {
            // 统一落盘一次（批量模式期间的所有变更）
            historyBusy = false
            hs.endBatch()
            historySyncMutex.unlock()
            notifySyncStateChanged()
        }
    }

    /** PATCH 单条处理结果 */
    private enum class PatchOutcome { SUCCESS, CONFLICT, NOT_FOUND, FAILED }

    /** 处理单条 NeedSync 记录的 PATCH（含 409 冲突重试一次） */
    private suspend fun processPatchItem(
        item: HistoryItem,
        client: SyncClipboardApi,
        hs: HistoryService
    ): PatchOutcome {
        return try {
            var update = io.github.erenche.syncclipboard.common.model.HistoryRecordUpdateDto(
                starred = item.starred,
                pinned = item.pinned,
                isDelete = item.isDeleted,
                version = item.version,
                lastModified = java.time.Instant.ofEpochMilli(item.lastModified).toString()
            )
            var result = client.updateHistoryRecord(item.type, item.profileHash, update)
            if (result == null) {
                // 删除请求返回 404 说明服务器端目标已不存在，删除目的已经达成。
                // 普通元数据更新返回 404 才降级为 LocalOnly，等待重新上传。
                if (item.isDeleted) {
                    hs.markAsSynced(item.profileHash)
                    PatchOutcome.SUCCESS
                } else {
                    hs.markAsLocalOnly(item.profileHash)
                    PatchOutcome.NOT_FOUND
                }
            } else if (item.isDeleted && result.isDeleted == true) {
                // 删除成功时服务器通常会递增 version；以 isDeleted=true 作为明确成功信号，
                // 避免把正常的版本递增误判成 409 冲突并重复 PATCH。
                hs.applyServerUpdate(item.profileHash, result)
                PatchOutcome.SUCCESS
            } else if (result.version != item.version || (item.isDeleted && result.isDeleted == false)) {
                // 409 冲突：服务器 version 较新
                // 仅更新本地 version，保持 NeedSync 和 isDeleted，然后重试一次
                hs.updateVersionOnly(item.profileHash, result)
                val retryItem = hs.getItemByProfileHash(item.profileHash)
                if (retryItem != null) {
                    update = io.github.erenche.syncclipboard.common.model.HistoryRecordUpdateDto(
                        starred = retryItem.starred,
                        pinned = retryItem.pinned,
                        isDelete = retryItem.isDeleted,
                        version = retryItem.version,
                        lastModified = java.time.Instant.ofEpochMilli(retryItem.lastModified).toString()
                    )
                    currentCoroutineContext().ensureActive()
                    if (retryItem.isDeleted && !canDrainHistoryDeletes()) return PatchOutcome.FAILED
                    val retryResult = client.updateHistoryRecord(retryItem.type, retryItem.profileHash, update)
                    if (retryResult == null) {
                        if (retryItem.isDeleted) {
                            hs.markAsSynced(retryItem.profileHash)
                            PatchOutcome.SUCCESS
                        } else {
                            hs.markAsLocalOnly(retryItem.profileHash)
                            PatchOutcome.NOT_FOUND
                        }
                    } else if (retryItem.isDeleted && retryResult.isDeleted == true) {
                        hs.applyServerUpdate(retryItem.profileHash, retryResult)
                        PatchOutcome.SUCCESS
                    } else if (retryResult.version != retryItem.version || (retryItem.isDeleted && retryResult.isDeleted == false)) {
                        if (retryItem.isDeleted) {
                            // 删除不能因连续版本冲突被服务器旧值复活；更新版本并保留 NeedSync 墓碑，稍后重试。
                            hs.updateVersionOnly(retryItem.profileHash, retryResult)
                            PatchOutcome.FAILED
                        } else {
                            // 普通元数据连续冲突时仍以服务器为准。
                            hs.applyServerUpdate(retryItem.profileHash, retryResult)
                            PatchOutcome.CONFLICT
                        }
                    } else {
                        hs.applyServerUpdate(retryItem.profileHash, retryResult)
                        PatchOutcome.SUCCESS
                    }
                } else {
                    PatchOutcome.CONFLICT
                }
            } else {
                // 成功：以服务器版本为准
                hs.applyServerUpdate(item.profileHash, result)
                PatchOutcome.SUCCESS
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.warn(TAG, "syncHistory: PATCH failed for ${item.profileHash}: ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}")
            PatchOutcome.FAILED
        }
    }

    /** POST 单条处理结果 */
    private enum class PostOutcome { SUCCESS, CONFLICT, FAILED }

    /** 上传单条 LocalOnly 记录到服务器 */
    private suspend fun processPostItem(
        item: HistoryItem,
        filePath: String?,
        client: SyncClipboardApi,
        hs: HistoryService
    ): PostOutcome {
        return try {
            if (item.hasData) {
                val dataFile = filePath?.let { java.io.File(it) }
                if (dataFile == null || !dataFile.isFile) {
                    Logger.warn(TAG, "syncHistory: history data file missing for ${item.profileHash}")
                    return PostOutcome.FAILED
                }
            }
            val dto = hs.toDto(item)
            val result = client.uploadHistoryRecord(dto, filePath)
            if (result != null) {
                hs.applyServerUpdate(item.profileHash, result)
                if (result.version != item.version) PostOutcome.CONFLICT else PostOutcome.SUCCESS
            } else {
                PostOutcome.FAILED
            }
        } catch (e: Exception) {
            Logger.warn(TAG, "syncHistory: POST failed for ${item.profileHash}: ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}")
            PostOutcome.FAILED
        }
    }

    /** syncHistory 的返回结果 */
    private data class SyncHistoryResult(
        val success: Boolean,
        val recordsFetched: Int,
        val error: String?
    )

    fun forceUpload() {
        val serverKey = config.serverStorageKey()
        scope.launch {
            var success = false
            var message: String? = null
            try {
                val context = appContext ?: run {
                    message = "No context"
                    notifyActionResult("upload", false, message)
                    return@launch
                }
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE)
                    as? android.content.ClipboardManager ?: run {
                    message = "No clipboard"
                    notifyActionResult("upload", false, message)
                    return@launch
                }
                val clipData = cm.primaryClip ?: run {
                    message = "Empty clipboard"
                    notifyActionResult("upload", false, message)
                    return@launch
                }
                val content = extractFromClip(context, clipData) ?: run {
                    message = "No content"
                    notifyActionResult("upload", false, message)
                    return@launch
                }
                // 手动上传绕过 autoSync/bgUpload 开关，直接上传
                val hash = content.profileHash ?: HashUtils.sha256(content.text)
                lastLocalHash = hash
                if (archive(serverKey) == null) getHistoryService(serverKey)?.addLocalContent(content)
                notifyContentChanged()
                try {
                    success = uploadContent(content, serverKey = serverKey)
                } finally {
                    if (content.type == ClipboardContentType.Group) content.fileUri?.let { java.io.File(it).delete() }
                }
                // 历史同步改为手动触发，上传后不再自动 syncHistory
                message = if (success) "Upload OK" else "Upload failed"
            } catch (e: Exception) {
                Logger.error(TAG, "Force upload failed")
                message = "Upload error: ${e.message}"
            }
            notifyActionResult("upload", success, message)
        }
    }

    /**
     * 直接上传一段文本（如短信验证码）到服务器，绕过 autoSync/bgUpload 开关。
     * 上传前先复制到剪贴板，并通过 profileHash 去重，避免相同内容重复上传。
     */
    fun uploadText(text: String, verificationCode: Boolean = false) {
        if (appContext == null || text.isBlank()) return
        val serverKey = config.serverStorageKey()
        scope.launch {
            if (config.serverStorageKey() != serverKey) return@launch
            try {
                // 先设置 lastLocalHash，阻止 clipChangedListener 在 setPrimaryClip 后把相同
                // 内容当作"新剪贴板变化"再次上传（clipChangedListener 在主线程异步回调，若
                // hash 未先设置将触发第二次 uploadContent，造成重复上传）
                val localHash = HashUtils.sha256(text)
                synchronized(localDedupLock) { lastLocalHash = localHash }

                // 1. 服务端去重：profileHash 与上次上传内容相同则只复制不上传
                val profileHash = HashUtils.sha256(text)
                val alreadyRemote = profileHash.equals(lastRemoteHash, ignoreCase = true)

                // 2. 自动复制到剪贴板（SystemUI 进程拥有完整 ClipboardService 访问权限）
                val ctx = appContext
                if (ctx != null) {
                    try {
                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE)
                            as? android.content.ClipboardManager
                        cm?.setPrimaryClip(
                            android.content.ClipData.newPlainText("SyncClipboard", text)
                        )
                        Logger.info(TAG, "uploadText: copied to clipboard")
                    } catch (e: Exception) {
                        Logger.warn(TAG, "uploadText: clipboard copy failed: ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}")
                    }
                }
                // 不再依赖 60 秒后的剪贴板清理来复位去重标记；仅保留短时窗口抑制本次 setPrimaryClip 的回声。
                scheduleLocalEchoDedupReset(localHash)

                if (alreadyRemote) {
                    Logger.info(TAG, "uploadText: skipped upload (already remote)")
                    if (verificationCode && config.enableVerificationCodeAutoCleanup) {
                        val store = archive(serverKey)
                        if (store != null) store.record(ClipboardContent(type = ClipboardContentType.Text,
                            text = text, hasData = false, timestamp = System.currentTimeMillis()), true, System.currentTimeMillis()+60_000)
                        else {
                            ensureVerificationHistory(text, profileHash, serverKey)
                            scheduleVerificationCleanup(profileHash, serverKey = serverKey)
                        }
                    }
                    return@launch
                }

                val content = ClipboardContent(
                    type = ClipboardContentType.Text,
                    text = text,
                    hasData = false,
                    profileHash = profileHash,
                    timestamp = System.currentTimeMillis()
                )
                if (archive(serverKey) == null) getHistoryService(serverKey)?.addLocalContent(content)
                notifyContentChanged()
                val ok = uploadContent(content, serverKey = serverKey)
                if (ok && verificationCode && config.enableVerificationCodeAutoCleanup) {
                    val store = archive(serverKey)
                    if (store != null) store.command("expire") { put("hash", profileHash); put("due", System.currentTimeMillis()+60_000) }
                    else scheduleVerificationCleanup(profileHash, serverKey = serverKey)
                }
                // 历史同步改为手动触发，上传后不再自动 syncHistory
                Logger.info(TAG, "uploadText: ok=$ok hash=${profileHash.take(12)}, verification=$verificationCode")
            } catch (e: Exception) {
                Logger.error(TAG, "uploadText failed")
            }
        }
    }

    /** 远端内容已存在但本地没有对应历史时，补建本地记录以便定时删除时带版本同步服务器。 */
    private fun ensureVerificationHistory(text: String, profileHash: String, serverKey: String) {
        val hs = getHistoryService(serverKey) ?: return
        val existing = hs.getItemByProfileHash(profileHash)
        if (existing == null || existing.isDeleted) {
            hs.addLocalContent(ClipboardContent(
                type = ClipboardContentType.Text,
                text = text,
                hasData = false,
                profileHash = profileHash,
                timestamp = System.currentTimeMillis()
            ))
            notifyContentChanged()
        }
    }

    /** 延迟释放由模块写入剪贴板产生的回声去重标记，避免它永久阻塞相同内容的新事件。 */
    private fun scheduleLocalEchoDedupReset(expectedHash: String) {
        scope.launch {
            delay(LOCAL_ECHO_DEDUP_RESET_DELAY_MS)
            synchronized(localDedupLock) {
                if (lastLocalHash.equals(expectedHash, ignoreCase = true)) {
                    lastLocalHash = null
                }
            }
        }
    }

    /**
     * 持久化并安排验证码清理。只保存内容 hash 与到期时间，不保存验证码明文。
     */
    private fun scheduleVerificationCleanup(
        profileHash: String,
        dueAt: Long = System.currentTimeMillis() + VERIFICATION_CLEANUP_DELAY_MS,
        persist: Boolean = true,
        serverKey: String = config.serverStorageKey()
    ) {
        if (!config.enableVerificationCodeAutoCleanup || serverKey != config.serverStorageKey()) return
        val key = profileHash.lowercase()
        val jobKey = "$serverKey:$key"
        if (persist) saveVerificationCleanupTask(key, dueAt, serverKey)

        verificationCleanupJobs.remove(jobKey)?.cancel()
        verificationCleanupJobs[jobKey] = scope.launch {
            val waitMs = (dueAt - System.currentTimeMillis()).coerceAtLeast(0L)
            delay(waitMs)
            var localRetry = 30_000L
            while (isActive && serverKey == config.serverStorageKey()) {
                try {
                    val history = checkNotNull(getHistoryService(serverKey))
                    if (history.deleteByProfileHash(key) != null) {
                        // The durable NeedSync row now owns remote delivery, even while offline.
                        notifyContentChanged()
                        flushPendingHistoryDeletes()
                    }
                    removeVerificationCleanupTask(key, serverKey)
                    verificationCleanupJobs.remove(jobKey)
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // 本地数据库暂不可用时保留持久化任务，并在当前进程内继续重试。
                    Logger.warn(TAG, "Verification cleanup failed for ${key.take(12)}: ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}")
                    delay(localRetry)
                    localRetry = (localRetry * 2).coerceAtMost(300_000L)
                }
            }
        }
        Logger.info(TAG, "Verification cleanup scheduled: hash=${key.take(12)}, dueIn=${(dueAt - System.currentTimeMillis()).coerceAtLeast(0L)}ms")
    }

    /** 恢复 SystemUI 重启或模块热重载前尚未执行的验证码清理任务。 */
    private fun restoreVerificationCleanupTasks() {
        if (!config.enableVerificationCodeAutoCleanup) {
            cancelVerificationCleanupTasks(clearPersisted = true)
            return
        }
        loadVerificationCleanupTasks().forEach { (hash, dueAt) ->
            scheduleVerificationCleanup(hash, dueAt, persist = false)
        }
    }

    private fun loadVerificationCleanupTasks(serverKey: String = config.serverStorageKey()): Map<String, Long> {
        val ctx = appContext ?: return emptyMap()
        val values = Prefs.getPrefs(ctx)
            .getStringSet("$PREF_KEY_VERIFICATION_CLEANUP_TASKS:$serverKey", emptySet())
            ?.toSet()
            .orEmpty()
        return buildMap {
            for (value in values) {
                val separator = value.lastIndexOf(':')
                if (separator <= 0) continue
                val hash = value.substring(0, separator).lowercase()
                val dueAt = value.substring(separator + 1).toLongOrNull() ?: continue
                put(hash, dueAt)
            }
        }
    }

    private fun saveVerificationCleanupTask(profileHash: String, dueAt: Long, serverKey: String) {
        val ctx = appContext ?: return
        synchronized(verificationCleanupPrefsLock) {
            val tasks = loadVerificationCleanupTasks(serverKey).toMutableMap()
            tasks[profileHash.lowercase()] = dueAt
            Prefs.getPrefs(ctx).edit()
                .putStringSet(
                    "$PREF_KEY_VERIFICATION_CLEANUP_TASKS:$serverKey",
                    tasks.mapTo(mutableSetOf()) { (hash, time) -> "$hash:$time" }
                )
                .apply()
        }
    }

    private fun removeVerificationCleanupTask(profileHash: String, serverKey: String) {
        val ctx = appContext ?: return
        synchronized(verificationCleanupPrefsLock) {
            val tasks = loadVerificationCleanupTasks(serverKey).toMutableMap()
            tasks.remove(profileHash.lowercase())
            Prefs.getPrefs(ctx).edit()
                .putStringSet(
                    "$PREF_KEY_VERIFICATION_CLEANUP_TASKS:$serverKey",
                    tasks.mapTo(mutableSetOf()) { (hash, time) -> "$hash:$time" }
                )
                .apply()
        }
    }

    private fun cancelVerificationCleanupTasks(clearPersisted: Boolean) {
        verificationCleanupJobs.values.forEach { it.cancel() }
        verificationCleanupJobs.clear()
        if (clearPersisted) {
            appContext?.let { ctx ->
                val prefs = Prefs.getPrefs(ctx)
                val editor = prefs.edit()
                prefs.all.keys.filter {
                    it == PREF_KEY_VERIFICATION_CLEANUP_TASKS || it.startsWith("$PREF_KEY_VERIFICATION_CLEANUP_TASKS:")
                }.forEach { editor.remove(it) }
                editor.apply()
            }
        }
    }

    /**
     * App 进程上传文件成功后向引擎登记（分享/主页"上传文件"入口）。
     *
     * 引擎负责：按同一份文件计算 hash 写入历史、复制文件到历史目录、
     * 更新远端缓存（lastRemoteHash/profile），避免轮询把刚上传的内容
     * 误判为"远端新内容"而重复下载。上传本身已不经过引擎（不再依赖 SystemUI 进程存续）。
     */
    fun registerUploadedContent(
        fileUri: String, fileName: String, isImage: Boolean, fileSize: Long,
        serverKey: String = config.serverStorageKey()
    ) {
        if (appContext == null || fileUri.isBlank() || fileName.isBlank()) return
        scope.launch {
            try {
                val ctx = appContext ?: return@launch
                val type = if (isImage) ClipboardContentType.Image else ClipboardContentType.File
                // 按与 App 上传时相同的规则计算 hash（分块流式）
                val hash = try {
                    val input = ctx.contentResolver.openInputStream(android.net.Uri.parse(fileUri))
                    if (input != null) HashUtils.computeFileHash(fileName, input)
                    else HashUtils.sha256(fileName)
                } catch (e: Exception) {
                    Logger.warn(TAG, "registerUploadedContent: hash fallback: ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}")
                    HashUtils.sha256(fileName)
                }
                val content = ClipboardContent(
                    type = type,
                    text = fileName,
                    fileUri = fileUri,
                    fileName = fileName,
                    fileSize = if (fileSize > 0) fileSize else null,
                    hasData = true,
                    profileHash = hash,
                    timestamp = System.currentTimeMillis()
                )
                val store = archive(serverKey)
                if (store != null) archiveContent(store, content, true)
                else {
                    getHistoryService(serverKey)?.addLocalContent(content)
                    getHistoryService(serverKey)?.enforceDiskLimit()
                }
                if (serverKey != config.serverStorageKey()) return@launch
                uploadedAt = System.currentTimeMillis()
                lastPublishedHash = hash
                lastRemoteHash = hash
                Prefs.saveLastRemoteHash(ctx, hash)
                lastRemoteProfile = ProfileDto(
                    type = type,
                    hash = hash,
                    text = fileName,
                    hasData = true,
                    dataName = fileName,
                    size = if (fileSize > 0) fileSize else null
                )
                Prefs.saveLastRemoteProfile(ctx, lastRemoteProfile)
                notifyContentChanged()
                Logger.info(TAG, "registerUploadedContent: hash=${hash.take(12)}, name=$fileName")
            } catch (e: Exception) {
                Logger.error(TAG, "registerUploadedContent failed")
            }
        }
    }

    /**
     * 清理引擎本地数据：历史库（软删除+文件）、下载目录、上传临时文件、远端缓存。
     * 由 App 手动触发（"清理引擎数据"）或 App 卸载时自动触发。
     */
    fun clearEngineData() {
        scope.launch {
            try {
                cancelVerificationCleanupTasks(clearPersisted = true)
                archive()?.let { store ->
                    migration?.cancelAndJoin()
                    store.command("purge")
                    migration = null
                    rootStatus = null
                    if (!rootConfigSuspended) pollWake.trySend(Unit)
                }
                appContext?.let { ctx ->
                    // 历史归档文件目录（history_files）应一并清空：clearAll 仅按 DB 活跃记录的 fileUri
                    // 逐个删除，可能会因父目录路径比对失败或软删除残留而漏删，这里整体清空目录内容。
                    for (key in EngineStorage.serverKeys(ctx)) {
                        getHistoryService(key)?.clearAll()
                        EngineStorage.historyDir(ctx, key).let { dir ->
                            if (dir.exists()) dir.listFiles()?.forEach { it.deleteRecursively() }
                        }
                        EngineStorage.downloadsDir(ctx, key).let { if (it.exists()) it.deleteRecursively() }
                    }
                    UploadQueue.clear(ctx)
                    EngineStorage.uploadTempDir(ctx).listFiles()?.forEach { it.delete() }
                    // 目录集中化之前的孤儿数据（不存在则忽略）
                    EngineStorage.cleanupLegacy(ctx)
                    Prefs.saveLastRemoteHash(ctx, null)
                    Prefs.saveLastRemoteFilePath(ctx, null)
                    Prefs.saveLastRemoteProfile(ctx, null)
                }
                historyAt = 0L
                appContext?.let { Prefs.resetHistoryLastSyncTime(it) }
                lastRemoteProfile = null
                lastRemoteHash = null
                lastRemoteFilePath = null
                notifyContentChanged()
                Logger.info(TAG, "clearEngineData: engine local data cleared")
            } catch (e: Exception) {
                Logger.warn(TAG, "clearEngineData failed: ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}")
            }
        }
    }

    // ─── 私有方法 ────────────────────────────────────────────────

    private suspend fun fetchRemoteClipboard(force: Boolean = false, supplied: ProfileDto? = null): Boolean {
        // 防护：避免轮询与 IPC 触发的 force fetch 并发下载同一内容
        if (isFetching) {
            if (force) {
                // 手动刷新与轮询撞车：排队，当前拉取结束后补跑一次
                pendingForceFetch = true
                Logger.info(TAG, "fetchRemoteClipboard: fetching in progress, force fetch queued")
            } else {
                Logger.debug(TAG, "fetchRemoteClipboard: already fetching, skipping")
            }
            return true  // 已有拉取在进行中，视为成功（缓存稍后会更新）
        }
        isFetching = true

        // 拉取 profile 并判断内容是否变化（唯一需要持有 isFetching 的临界区）。
        // 网络请求完成后立即释放 isFetching：广播/下载/历史均为异步执行，
        // 不占用 fetch 锁，避免下载卡住时阻塞轮询与后续手动刷新。
        // 释放写在 finally：临界区内任何抛出路径都会漏掉手动清零，
        // 而漏清会让之后每次拉取都在入口短路返回，下载静默停止直到 SystemUI 重启。
        val (profile, hash) = try {
            val client = apiClient
            if (client == null) {
                Logger.warn(TAG, "fetchRemoteClipboard: apiClient is null")
                return false
            }

            val fetched = supplied ?: client.getClipboard()
            check(client === apiClient) { "Server changed during fetch" }
            if (fetched == null) {
                if (client is RootClipboardClient || config.activeServer()?.type != ServerType.syncclipboard) {
                    serverError = null
                    setConnected(true)
                    return true
                }
                setConnected(false)
                Logger.warn(TAG, "fetchRemoteClipboard: getClipboard returned null")
                return false
            }
            Logger.debug(TAG, "fetchRemoteClipboard: type=${fetched.type}, hash=${fetched.hash?.take(12)}, textLength=${fetched.text.length}, hasData=${fetched.hasData}")
            val fetchedHash = fetched.hash
            if (fetchedHash.isNullOrBlank()) {
                setConnected(false)
                Logger.warn(TAG, "fetchRemoteClipboard: profile.hash is null, skipping")
                return false
            }

            serverError = null
            setConnected(true)
            fetched to fetchedHash
        } catch (e: CancellationException) {
            throw e
        } catch (e: RootNetworkException) {
            serverError = SafeDiagnostics.category(e)
            setConnected(false)
            Logger.warn(TAG, "Root clipboard fetch failed: $serverError")
            return false
        } catch (e: Exception) {
            serverError = SafeDiagnostics.category(e)
            setConnected(false)
            Logger.warn(TAG, "Remote fetch error: $serverError")
            return false
        } finally {
            isFetching = false
        }

        // 网络部分完成，补跑排队的手动刷新
        if (pendingForceFetch) {
            pendingForceFetch = false
            if (apiClient != null) {
                Logger.info(TAG, "Executing queued force fetch")
                scope.launch {
                    try {
                        fetchRemoteClipboard(force = true)
                    } catch (e: Exception) {
                        Logger.warn(TAG, "Queued force fetch failed")
                    }
                }
            }
        }

        val contentChanged = !hash.equals(lastRemoteHash, ignoreCase = true)

        if (!force && !contentChanged && !(config.useRootNetworkModule && profile.hasData &&
                config.enableBackgroundDownload && lastRemoteFilePath == null &&
                (profile.size ?: 0L) <= config.autoDownloadMaxSize)) {
            return true
        }

        if (contentChanged) {
            if (config.useRootNetworkModule) {
                lastRemoteFilePath = null
                appContext?.let { Prefs.saveLastRemoteFilePath(it, null) }
            }
            // 内容变化：先广播 profile（app 立即刷新并自行下载预览），
            // 文件下载/历史记录/自动保存由 notifyAndApplyAsync 后台继续，避免大文件阻塞 UI
            lastRemoteHash = hash
            appContext?.let { Prefs.saveLastRemoteHash(it, hash) }
            Logger.info(TAG, "Remote clipboard changed: type=${profile.type}, hash=${profile.hash?.take(12)}, textLength=${profile.text.length}")

            if (force || config.enableBackgroundDownload) {
                notifyAndApplyAsync(profile, force)
            } else {
                // 未开启后台下载：仅更新 profile 缓存，filePath 不变
                lastRemoteProfile = profile
                appContext?.let { Prefs.saveLastRemoteProfile(it, profile) }
                notifyContentChanged()
            }
        } else {
            // 内容未变化：通知 app 停止转圈
            // 补救：内容有数据但 lastRemoteFilePath 为空（重启/下载缺失/失败）时
            // 先尝试按路径规则重建（文件可能仍在），重建不了则重新下载
            if (config.useRootNetworkModule && profile.hasData && lastRemoteFilePath?.let { !java.io.File(it).isFile } == true) {
                lastRemoteFilePath = null
            }
            if (profile.hasData && lastRemoteFilePath.isNullOrBlank() &&
                (config.useRootNetworkModule || profile.type == ClipboardContentType.Image || profile.type == ClipboardContentType.File)) {
                val restored = restoreRemoteFilePath(profile)
                if (restored) {
                    notifyContentChanged()
                } else if (force || config.enableBackgroundDownload) {
                    Logger.info(TAG, "Fetch: content unchanged but file missing, re-downloading")
                    notifyAndApplyAsync(profile, force)
                } else {
                    if (lastRemoteProfile == null) {
                        lastRemoteProfile = profile
                    }
                    notifyContentChanged()
                }
            } else {
                if (lastRemoteProfile == null) {
                    lastRemoteProfile = profile
                }
                notifyContentChanged()
            }
        }
        return true
    }

    /** 尝试按路径规则重建已下载文件的路径（文件可能仍在磁盘，重启后路径丢失）。
     *  返回是否成功恢复。 */
    private fun restoreRemoteFilePath(profile: ProfileDto): Boolean {
        val name = profile.dataName ?: return false
        val ctx = appContext ?: return false
        val path = runCatching {
            val directory = EngineStorage.downloadsDir(ctx, config.serverStorageKey())
            val source = if (config.useRootNetworkModule) rootDownloadDir(directory, profile) else directory
            EngineStorage.resolveDownloadFile(source, name).path
        }.getOrNull() ?: return false
        val file = java.io.File(path)
        if (file.isFile && (config.useRootNetworkModule || file.length() > 0)) {
            lastRemoteFilePath = path
            Prefs.saveLastRemoteFilePath(ctx, path)
            Logger.info(TAG, "Remote file path restored: $path (size=${file.length()})")
            return true
        }
        return false
    }

    private fun rootDownloadDir(directory: java.io.File, profile: ProfileDto): java.io.File =
        java.io.File(directory, "root-${HashUtils.sha256("${profile.type}|${profile.hash}|${profile.transferDataHash}")}")

    /** 先广播 profile 供 app 立即刷新（app 自行下载预览文件），
     *  文件下载/历史记录/自动保存放到后台协程执行，避免大文件下载阻塞 fetch 返回与轮询。 */
    private fun notifyAndApplyAsync(profile: ProfileDto, force: Boolean) {
        val serverKey = config.serverStorageKey()
        lastRemoteProfile = profile
        appContext?.let { Prefs.saveLastRemoteProfile(it, profile) }
        notifyContentChanged()
        if (config.useRootNetworkModule) {
            scheduleRootDownload(profile, serverKey, force)
        } else {
            scope.launch { downloadAndApplyContent(profile, serverKey) }
        }
    }

    @Synchronized
    private fun scheduleRootDownload(profile: ProfileDto, serverKey: String, force: Boolean, ticket: Long? = null) {
        val previous = rootDownload
        if (previous?.first == profile && previous.second.isActive) return
        previous?.second?.cancel()
        val job = scope.launch {
            rootDownloads.withLock {
                if (serverKey == config.serverStorageKey() && profile == lastRemoteProfile &&
                    (force || (config.enableAutoSync && config.enableBackgroundDownload)) &&
                    (ticket != null || !profile.hasData || lastRemoteFilePath == null)) {
                    var retry = 1_000L
                    do {
                        if (ticket != null && rootStatus?.delivery != ticket) break
                        downloadAndApplyContent(profile, serverKey, ticket)
                        if (ticket == null || lastAcknowledged == ticket) break
                        delay(retry)
                        retry = (retry * 2).coerceAtMost(30_000L)
                    } while (isActive && serverKey == config.serverStorageKey() && profile == lastRemoteProfile &&
                        config.enableAutoSync && config.enableBackgroundDownload && !powerPauseApplied)
                }
            }
        }
        rootDownload = profile to job
    }

    /** 上传失败重试队列是否正在重放（防重入） */
    private val uploadQueueFlushing = AtomicBoolean(false)

    /** 网络是否可用（用于 onAvailable 时判断"恢复"场景，避免重复触发队列重放） */
    @Volatile
    private var networkWasAvailable = true

    /**
     * 重放上传重试队列：按序重试，成功即出队，失败保留（下次再试）。
     * 触发时机：入队时、网络恢复（onAvailable）、新上传成功、SignalR 重连成功。
     * （不再在每轮 fetch 成功后触发，避免高频空检查）
     */
    private fun flushUploadQueue(context: Context) {
        // 队列重放属于后台自动同步行为，总开关关闭时不重放（手动上传不受影响）
        if (!config.enableAutoSync || (config.useRootNetworkModule && !config.enableBackgroundUpload)) return
        val serverKey = config.serverStorageKey()
        if (runCatching { UploadQueue.isEmpty(context, serverKey) }.getOrDefault(true)) return
        if (!uploadQueueFlushing.compareAndSet(false, true)) return
        scope.launch {
            try {
                while (isActive && config.enableAutoSync && config.serverStorageKey() == serverKey) {
                    if (config.useRootNetworkModule && !config.enableBackgroundUpload) break
                    val item = UploadQueue.peek(context, serverKey) ?: break
                    val key = UploadQueue.contentKey(item.content)
                    val ok = uploadContent(item.content, serverKey = serverKey, background = true)
                    if (ok) {
                        UploadQueue.remove(context, serverKey, key)
                    } else {
                        // 单条失败：记录重试次数，超过上限丢弃（防止死循环堆积）
                        UploadQueue.markRetry(context, serverKey, key)
                        Logger.warn(TAG, "Upload queue flush failed (retry=${item.retryCount + 1}, key=${key.take(12)}, textLength=${item.content.text.length})")
                        if (item.retryCount >= MAX_UPLOAD_RETRY) {
                            Logger.warn(TAG, "Upload queue: dropping item after $MAX_UPLOAD_RETRY retries")
                            UploadQueue.remove(context, serverKey, key)
                        }
                        break
                    }
                }
            } catch (e: Exception) {
                Logger.warn(TAG, "Upload queue flush error: ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}")
            } finally {
                uploadQueueFlushing.set(false)
                if (config.serverStorageKey() != serverKey) flushUploadQueue(context)
            }
        }
    }

    /**
     * 上传剪贴板内容到服务器。
     *
     * @param onProgress 字节级上传进度回调（sentBytes, totalBytes），
     *   totalBytes 未知时为 0；仅文件类型上传时产生。
     */
    private suspend fun uploadContent(
        content: ClipboardContent,
        onProgress: ((Long, Long) -> Unit)? = null,
        serverKey: String = config.serverStorageKey(),
        background: Boolean = false
    ): Boolean {
        if (serverKey != config.serverStorageKey()) return false
        val client = sessionFor(serverKey)?.client ?: run {
            Logger.warn(TAG, "No API client configured, skipping upload")
            return false
        }

        var rootUploadTemporary: java.io.File? = null
        try {
            // 如果 fileUri 是 content:// URI，先复制到临时文件（putFile 需要文件路径）
            val fileUri = content.fileUri
            val uploadContent = if (content.hasData && fileUri != null &&
                fileUri.startsWith("content://")) {
                val context = appContext ?: return false
                val root = client is RootClipboardClient
                val tempFile = copyUriToTempFile(context, fileUri, content.fileName, root)
                if (tempFile != null) {
                    if (root) rootUploadTemporary = tempFile
                    content.copy(fileUri = tempFile.absolutePath)
                } else {
                    if (client is RootClipboardClient) return false
                    Logger.warn(TAG, "Failed to copy URI to temp file, uploading as text")
                    content.copy(hasData = false)
                }
            } else {
                content
            }

            if (background && client is RootClipboardClient) {
                client.enqueueContent(uploadContent, serverKey)
                notifyContentChanged()
                Logger.info(TAG, "Upload queued in Root")
                return true
            }
            client.putContent(uploadContent, onProgress)
            archive(serverKey)?.let { store ->
                runCatching { store.record(uploadContent, true) }.onFailure {
                    Logger.warn(TAG, "Root history could not record manual transfer")
                }
            }
            check(client === apiClient && serverKey == config.serverStorageKey()) { "Server changed during upload" }
            uploadedAt = System.currentTimeMillis()
            // 设置 lastRemoteHash，防止轮询循环立即下载刚上传的内容
            // 使用 uploadContent（已将 content:// 转为本地路径）保证文件 hash 可读
            lastRemoteHash = uploadContent.profileHash ?: HashUtils.computeContentHash(uploadContent)
            lastPublishedHash = lastRemoteHash
            appContext?.let { Prefs.saveLastRemoteHash(it, lastRemoteHash) }
            // 上传成功说明网络可用：顺带重放失败队列
            appContext?.let { flushUploadQueue(it) }
            // 更新缓存，使 app 端能立即显示刚上传的内容
            lastRemoteProfile = ProfileDto(
                type = uploadContent.type,
                hash = lastRemoteHash,
                text = uploadContent.text,
                hasData = uploadContent.hasData,
                dataName = uploadContent.fileName,
                size = uploadContent.fileSize
            )
            appContext?.let { Prefs.saveLastRemoteProfile(it, lastRemoteProfile) }
            lastRemoteFilePath = uploadContent.fileUri?.takeIf { it.startsWith("/") && rootUploadTemporary == null }
            Logger.info(TAG, "Content uploaded successfully")
            return true
        } catch (e: RootNetworkException) {
            Logger.warn(TAG, "Root clipboard upload failed", e)
            return false
        } catch (e: Exception) {
            Logger.error(TAG, "Upload failed")
            return false
        } finally {
            rootUploadTemporary?.delete()
        }
    }

    /** 清理引擎下载目录：仅保留当前文件，其余删除。
     *  历史归档副本在 history_files/ 由 HistoryService 的磁盘 LRU 管理，下载目录只做"当前文件"暂存。 */
    private fun trimDownloadsDir(context: Context, keepName: String, serverKey: String) {
        try {
            val dir = EngineStorage.downloadsDir(context, serverKey)
            if (!dir.isDirectory) return
            dir.listFiles()?.forEach { f ->
                if (f.isFile && f.name != keepName) f.delete()
            }
        } catch (_: Exception) {}
    }

    /** 将 content:// URI 复制到临时文件，返回临时 File */
    private fun copyUriToTempFile(
        context: Context,
        uriString: String,
        fileName: String?,
        unique: Boolean
    ): java.io.File? {
        return try {
            val uri = android.net.Uri.parse(uriString)
            val directory = EngineStorage.uploadTempDir(context)
            directory.mkdirs()
            val tempFile = if (unique) {
                java.io.File.createTempFile("upload-", ".part", directory)
            } else {
                java.io.File(directory, fileName ?: "temp_${System.currentTimeMillis()}")
            }
            try {
                val source = context.contentResolver.openInputStream(uri) ?: throw java.io.IOException("Clipboard URI unavailable")
                source.use { input -> tempFile.outputStream().use { output -> input.copyTo(output) } }
            } catch (e: Exception) {
                tempFile.delete()
                throw e
            }
            Logger.debug(TAG, "Copied URI to temp file: $uriString -> ${tempFile.absolutePath}")
            tempFile
        } catch (e: Exception) {
            Logger.error(TAG, "Failed to copy URI to temp file: $uriString")
            null
        }
    }

    private fun publishAttachment(context: Context, file: java.io.File, profile: ProfileDto, client: RootClipboardClient) {
        val clip = ClipboardAttachments.publish(context, file, checkNotNull(profile.dataName), profile.type)
        if (client === apiClient && profile == lastRemoteProfile) {
            checkNotNull(context.getSystemService(android.content.ClipboardManager::class.java)).setPrimaryClip(clip)
        }
    }

    @Volatile private var lastAcknowledged = 0L
    private suspend fun downloadAndApplyContent(profile: ProfileDto, serverKey: String = config.serverStorageKey(), ticket: Long? = null) {
        if (serverKey != config.serverStorageKey()) return
        val client = sessionFor(serverKey)?.client ?: run {
            Logger.warn(TAG, "downloadAndApplyContent: apiClient is null, skipping")
            return
        }
        val context = appContext ?: run {
            Logger.warn(TAG, "downloadAndApplyContent: context is null, skipping")
            return
        }
        Logger.info(TAG, "downloadAndApplyContent: start, type=${profile.type}, hash=${profile.hash}, hasData=${profile.hasData}, dataName=${profile.dataName}")

        try {
            var downloadedFilePath: String? = null
            if (profile.hasData && profile.dataName != null) {
                val size = profile.size ?: 0
                if (size <= config.autoDownloadMaxSize) {
                    val name = profile.dataName!!
                    val directory = EngineStorage.downloadsDir(context, serverKey)
                    val dest = if (client is RootClipboardClient) rootDownloadDir(directory, profile) else directory
                    val destPath = EngineStorage.resolveDownloadFile(dest, name).path
                    if (client is RootClipboardClient) {
                        client.downloadClipboardFile(profile, destPath, config.autoDownloadMaxSize)
                        if (client !== apiClient || profile != lastRemoteProfile) {
                            dest.deleteRecursively()
                            return
                        }
                        directory.listFiles()?.filter { it.isDirectory && it.name.startsWith("root-") && it != dest }
                            ?.forEach { it.deleteRecursively() }
                    } else {
                        client.downloadFile(name, destPath)
                        trimDownloadsDir(context, name, serverKey)
                    }
                    downloadedFilePath = destPath
                }
            }

            check(client === apiClient && serverKey == config.serverStorageKey()) { "Server changed during download" }
            if (client is RootClipboardClient && profile != lastRemoteProfile) return
            val attachment = downloadedFilePath?.let { java.io.File(it) }
            val clipboardText = when {
                profile.type == ClipboardContentType.Text && !profile.hasData && profile.dataName.isNullOrBlank() -> profile.text
                client is RootClipboardClient && profile.type == ClipboardContentType.Text &&
                    attachment != null && attachment.length() <= 256 * 1024L -> attachment.readText(Charsets.UTF_8)
                else -> null
            }
            lastRemoteHash = profile.hash ?: HashUtils.sha256(profile.text)
            appContext?.let { Prefs.saveLastRemoteHash(it, lastRemoteHash) }
            if (ticket != null && (rootStatus?.delivery != ticket || client !== apiClient || profile != lastRemoteProfile ||
                    !config.enableAutoSync || !config.enableBackgroundDownload || powerPauseApplied)) return
            if (clipboardText != null) {
                synchronized(localDedupLock) { lastLocalHash = HashUtils.sha256(clipboardText) }
                if (!writeToClipboard(clipboardText) && ticket != null) return
            } else if (client is RootClipboardClient && attachment != null) {
                if (ticket != null) publishAttachment(context, attachment, profile, client)
                else runCatching {
                    publishAttachment(context, attachment, profile, client)
                }.onFailure { Logger.warn(TAG, "Clipboard attachment paste failed: ${it.javaClass.simpleName}") }
            } else if (ticket != null) return
            if (ticket != null && client === apiClient && rootStatus?.delivery == ticket) {
                checkNotNull(archive(serverKey)).command("ack") {
                    put("delivery", ticket)
                    put("hash", profile.hash)
                }
                lastAcknowledged = ticket
            }

            // 自动保存：若开启且为图片/文件类型，则保存到相册或下载目录
            if (config.enableAutoSave && downloadedFilePath != null &&
                (profile.type == ClipboardContentType.Image || profile.type == ClipboardContentType.File ||
                    (client is RootClipboardClient && profile.type == ClipboardContentType.Group))) {
                try {
                    Logger.debug(TAG, "downloadAndApplyContent: auto-saving file")
                    autoSaveToFile(context, downloadedFilePath!!, profile.type, profile.dataName)
                } catch (e: Exception) {
                    Logger.warn(TAG, "Auto save failed: ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}")
                }
            }

            // 记录到历史（syncStatus = Synced，参考原项目 addRemoteContent）
            // 传入服务器的 hash 作为 profileHash，避免本地重新计算时格式不一致
            val historyContent = ClipboardContent(
                type = profile.type,
                text = profile.text,
                fileUri = downloadedFilePath,
                fileName = profile.dataName,
                fileSize = profile.size,
                hasData = profile.hasData,
                profileHash = profile.hash,
                timestamp = System.currentTimeMillis()
            )
            if (archive(serverKey) == null) getHistoryService(serverKey)?.addRemoteContent(historyContent, downloadedFilePath)
            Logger.debug(TAG, "downloadAndApplyContent: history recorded")
            lastRemoteFilePath = downloadedFilePath
            appContext?.let { Prefs.saveLastRemoteFilePath(it, downloadedFilePath) }
            // 缓存一致性：profile 与 filePath 同时更新后再通知 UI
            lastRemoteProfile = profile
            appContext?.let { Prefs.saveLastRemoteProfile(it, profile) }
            notifyContentChanged()
            Logger.debug(TAG, "downloadAndApplyContent: notified app")

            if (!profile.hash.equals(lastPublishedHash, true) && (!profile.hasData || downloadedFilePath != null)) {
                receivedAt = System.currentTimeMillis()
                Logger.info(TAG, "Received ${profile.type} · stored locally")
            }
            lastPublishedHash = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: RootNetworkException) {
            Logger.warn(TAG, "Root clipboard download failed", e)
        } catch (e: Exception) {
            Logger.error(TAG, "Download and apply failed")
        }
    }

    /** 根据文件名猜测 MIME 类型 */
    private fun guessMimeFromName(name: String?): String {
        if (name == null) return "application/octet-stream"
        val lower = name.lowercase()
        return when {
            lower.endsWith(".png") -> "image/png"
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
            lower.endsWith(".gif") -> "image/gif"
            lower.endsWith(".webp") -> "image/webp"
            lower.endsWith(".bmp") -> "image/bmp"
            else -> "application/octet-stream"
        }
    }

    /** 自动保存文件到相册或下载目录 */
    private fun autoSaveToFile(
        context: Context,
        filePath: String,
        type: ClipboardContentType,
        fileName: String?
    ) {
        val srcFile = java.io.File(filePath)
        if (!srcFile.exists()) return
        val resolver = context.contentResolver
        val name = fileName ?: srcFile.name
        val mime = guessMimeFromName(fileName)

        if (type == ClipboardContentType.Image) {
            val values = android.content.ContentValues().apply {
                put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, name)
                put(android.provider.MediaStore.Images.Media.MIME_TYPE, mime)
            }
            val uri = resolver.insert(
                android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
            )
            uri?.let {
                resolver.openOutputStream(it)?.use { out ->
                    srcFile.inputStream().use { input -> input.copyTo(out) }
                }
                Logger.info(TAG, "Auto saved image to gallery: $name")
            }
        } else {
            val values = android.content.ContentValues().apply {
                put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name)
                put(android.provider.MediaStore.Downloads.MIME_TYPE, mime)
            }
            val uri = resolver.insert(
                android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
            )
            uri?.let {
                resolver.openOutputStream(it)?.use { out ->
                    srcFile.inputStream().use { input -> input.copyTo(out) }
                }
                Logger.info(TAG, "Auto saved file to downloads: $name")
            }
        }
    }

    /** 写入文本到剪贴板 */
    private fun writeToClipboard(text: String): Boolean {
        try {
            val context = appContext ?: return false
            val clipboardManager = context.getSystemService(Context.CLIPBOARD_SERVICE)
                as? android.content.ClipboardManager ?: return false

            val clipData = android.content.ClipData.newPlainText("SyncClipboard", text)
            clipboardManager.setPrimaryClip(clipData)

            Logger.debug(TAG, "Written to clipboard: textLength=${text.length}")
            return true
        } catch (e: Exception) {
            Logger.error(TAG, "Failed to write to clipboard")
            return false
        }
    }

    /** 写入 URI（图片/文件）到剪贴板 */
    private fun writeToClipboardUri(uri: android.net.Uri, label: String, mime: String) {
        try {
            val context = appContext ?: return
            val clipboardManager = context.getSystemService(Context.CLIPBOARD_SERVICE)
                as? android.content.ClipboardManager ?: return

            val clipData = android.content.ClipData.newUri(
                context.contentResolver,
                "SyncClipboard",
                uri
            )
            clipboardManager.setPrimaryClip(clipData)

            Logger.info(TAG, "Written URI to clipboard: $uri, mime=$mime, label=$label")
        } catch (e: Exception) {
            Logger.error(TAG, "Failed to write URI to clipboard, falling back to text")
            writeToClipboard(label)
        }
    }

    /** 通知 app 进程内容已变化（本地或远程），触发 UI 刷新 */
    private fun notifyContentChanged() {
        val context = appContext ?: return
        try {
            val intent = Intent(BridgeKeys.EVENT_CLIPBOARD_CHANGED)
                .setPackage("io.github.erenche.syncclipboard")
            BridgeSecurity.sendBroadcast(context, intent)
        } catch (e: Exception) {
            Logger.warn(TAG, "Failed to notify content changed: ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}")
        }
    }

    /** 更新连接状态，状态翻转时通知 app 进程 */
    private fun setConnected(connected: Boolean) {
        if (isConnected != connected) {
            isConnected = connected
            notifySyncStateChanged()
        }
    }

    /** 通知 app 进程同步状态变化（轮询启停） */
    private fun notifySyncStateChanged() {
        val context = appContext ?: return
        try {
            val intent = Intent(BridgeKeys.EVENT_SYNC_STATE_CHANGED)
                .setPackage("io.github.erenche.syncclipboard")
            BridgeSecurity.sendBroadcast(context, intent)
        } catch (e: Exception) {
            Logger.warn(TAG, "Failed to notify sync state changed: ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}")
        }
    }

    /**
     * 通知 app 进程手动操作结果（同步/上传）。
     * 分享/文件上传已改由 App 进程直接执行，不再经引擎回传。
     */
    private fun notifyActionResult(action: String, success: Boolean, message: String?) {
        val context = appContext ?: return
        try {
            val intent = Intent(BridgeKeys.EVENT_ACTION_RESULT)
                .setPackage("io.github.erenche.syncclipboard")
                .putExtra("action", action)
                .putExtra("success", success)
                .putExtra("message", message ?: "")
            BridgeSecurity.sendBroadcast(context, intent)
        } catch (e: Exception) {
            Logger.warn(TAG, "Failed to notify action result: ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}")
        }
    }

    /** 通知 app 进程历史同步已完成（异步通知，配合 FORCE_SYNC_HISTORY 异步化） */
    private fun notifyHistorySyncCompleted(success: Boolean, fetched: Int, count: Int, error: String?) {
        val context = appContext ?: return
        try {
            val intent = Intent(BridgeKeys.EVENT_HISTORY_SYNC_COMPLETED)
                .setPackage("io.github.erenche.syncclipboard")
                .putExtra("success", success)
                .putExtra("fetched", fetched)
                .putExtra("count", count)
            if (error != null) intent.putExtra("error", error)
            BridgeSecurity.sendBroadcast(context, intent)
        } catch (e: Exception) {
            Logger.warn(TAG, "Failed to notify history sync completed: ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}")
        }
    }

    private fun rebuildApiClient() {
        migration?.cancel()
        migration = null
        moduleOwner = null
        rootStatus = null
        rootReady = null
        serverError = null
        isConnected = false
        isPollingActive = false
        consecutiveFailures = 0
        val server = config.servers.getOrNull(config.activeServerIndex)
        val previous = clientSession
        rootDownload?.second?.cancel()
        rootDownload = null
        val transport = if (config.useRootNetworkModule) {
            rootNetworkTransport ?: appContext?.let { RootNetworkTransport(it, scope) { pollWake.trySend(Unit) } }
        } else {
            rootNetworkTransport?.close()
            null
        }
        rootNetworkTransport = transport
        clientSession = if (server != null) {
            try {
                val client = if (config.useRootNetworkModule) {
                    RootClipboardClient(server, checkNotNull(transport), EngineStorage.uploadTempDir(checkNotNull(appContext)))
                } else {
                    ClientFactory.createClient(server)
                }
                ClientSession(config.serverStorageKey(), client)
            } catch (e: Exception) {
                Logger.warn(TAG, "Failed to create API client: ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}")
                null
            }
        } else {
            null
        }
        previous?.client?.close()
        // SignalR 仅在官方服务器模式且配置开启时创建
        rebuildSignalRClient(server)
    }

    /** 根据服务器类型和配置创建/销毁 SignalR 客户端 */
    private fun rebuildSignalRClient(server: ServerConfig?) {
        val serverKey = config.serverStorageKey()
        // 先停止并释放旧连接
        signalRClient?.let { old ->
            old.dispose()
            signalRClient = null
            isSignalRConnected = false
            Logger.info(TAG, "SignalR client disposed")
        }
        // 取消旧的推送消费者
        historyPushConsumer?.cancel()
        historyPushConsumer = null

        rootHistoryGeneration = -1L
        if (server == null || config.useRootNetworkModule) return
        // 仅官方服务器模式且配置开启时启用
        if (server.type != ServerType.syncclipboard) {
            Logger.info(TAG, "SignalR skipped: server type=${server.type}")
            return
        }
        if (!config.enableSignalRPush) {
            Logger.info(TAG, "SignalR skipped: disabled by config")
            return
        }
        // 自动同步总开关关闭时不建立推送连接：SignalR 仅服务于后台自动同步，
        // 关闭后不应收到推送触发下载（手动同步走 HTTP，不依赖 SignalR）
        if (!config.enableAutoSync) {
            Logger.info(TAG, "SignalR skipped: auto sync disabled")
            return
        }

        try {
            val client = SignalRClient(
                baseUrl = server.url,
                username = server.username,
                password = server.password
            )
            client.onProfileChanged = profileChanged@ { profile ->
                if (serverKey != config.serverStorageKey()) return@profileChanged
                // 推送回调：触发强制拉取（复用 fetchRemoteClipboard 的去重和下载逻辑）
                scope.launch {
                    // 防御：配置变更竞态期间收到推送时，总开关已关则丢弃
                    if (!config.enableAutoSync) return@launch
                    Logger.info(TAG, "SignalR push: RemoteProfileChanged, triggering fetch")
                    try {
                        fetchRemoteClipboard(force = true)
                    } catch (e: Exception) {
                        Logger.warn(TAG, "SignalR push fetch failed")
                    }
                }
            }
            client.onHistoryChanged = { dto ->
                // 推送事件送入通道串行化处理，避免批量推送时协程堆积
                historyPushChannel.trySend(HistoryPush(serverKey, dto))
            }
            client.onConnectionStateChanged = connectionChanged@ { connected ->
                if (serverKey != config.serverStorageKey()) return@connectionChanged
                isSignalRConnected = connected
                Logger.info(TAG, "SignalR connection: ${if (connected) "connected" else "disconnected"}")
                if (connected) {
                    // 重连成功后补拉断连期间的数据（与 syncclipboard-mobile 行为一致）
                    scope.launch {
                        try {
                            // 防御：配置变更竞态期间重连时，总开关已关则不补拉
                            if (!config.enableAutoSync) return@launch
                            Logger.info(TAG, "SignalR reconnected, triggering catch-up fetch")
                            fetchRemoteClipboard(force = true)
                        } catch (e: Exception) {
                            Logger.warn(TAG, "Catch-up fetch on SignalR reconnect failed: ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}")
                        }
                    }
                    // 断连期间可能漏掉历史推送：重连后立即补一次历史增量同步
                    scope.launch {
                        try {
                            val server = config.servers.getOrNull(config.activeServerIndex)
                            if (config.enableHistorySync && server?.type == ServerType.syncclipboard) {
                                syncHistory()
                                lastHistorySyncAt = android.os.SystemClock.elapsedRealtime()
                            }
                        } catch (e: Exception) {
                            Logger.warn(TAG, "Catch-up history sync on reconnect failed: ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}")
                        }
                    }
                    // 网络可达：顺带重放上传失败队列
                    appContext?.let { flushUploadQueue(it) }
                }
                notifySyncStateChanged()
            }
            signalRClient = client
            // 启动历史推送通道消费者（串行处理，避免批量推送时协程堆积）
            startHistoryPushConsumer()
            Logger.info(TAG, "SignalR client created for server: ${server.url}")
        } catch (e: Exception) {
            Logger.warn(TAG, "Failed to create SignalR client: ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}")
        }
    }

    /** 启动历史推送通道消费者：串行处理推送事件，避免并发协程堆积 */
    private fun startHistoryPushConsumer() {
        historyPushConsumer?.cancel()
        historyPushConsumer = scope.launch {
            for (push in historyPushChannel) {
                if (push.serverKey != config.serverStorageKey()) continue
                try {
                    handleRemoteHistoryChanged(push.record, push.serverKey)
                } catch (e: Exception) {
                    Logger.warn(TAG, "History push consumer error: ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}")
                }
            }
        }
    }

    /** 处理 SignalR 推送的历史记录变化（增量合并单条 DTO）。
     *  与 syncHistory 互斥，避免全量合并覆盖推送写入的新版本。 */
    private suspend fun handleRemoteHistoryChanged(dto: HistoryRecordDto, serverKey: String) {
        val hs = getHistoryService(serverKey) ?: return
        // 历史推送同步同样受自动同步总开关约束（与轮询路径的历史同步保持一致）
        if (!config.enableAutoSync || !config.enableHistorySync) return
        historySyncMutex.withLock {
            if (serverKey != config.serverStorageKey()) return@withLock
            try {
                Logger.info(TAG, "SignalR push: RemoteHistoryChanged, hash=${dto.hash}, merging")
                hs.mergeFromServerDtos(listOf(dto))
                // 通知 app 端历史记录已变化，触发 UI 刷新
                notifyContentChanged()
            } catch (e: Exception) {
                Logger.warn(TAG, "Failed to merge remote history push: ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}")
            }
        }
    }

    /** 单条历史记录变更后即时 PATCH 推送到服务器。
     *  获取 historySyncMutex 避免与 syncHistory 并发，复用 processPatchItem 逻辑。
     *  仅 SyncClipboard 官方服务器模式生效；WebDAV/S3 不支持历史 PATCH，仅做本地变更。 */
    private suspend fun pushSingleHistoryUpdate(id: String, serverKey: String = config.serverStorageKey(), deleting: Boolean = false): PatchOutcome? {
        if (serverKey != config.serverStorageKey()) return PatchOutcome.FAILED
        val hs = getHistoryService(serverKey) ?: return null
        val initial = hs.getByIdIncludingDeleted(id) ?: return null
        // 星标/置顶受历史同步开关控制，删除队列独立于该开关。
        if (!initial.isDeleted && !config.enableHistorySync) return null
        val server = config.servers.getOrNull(config.activeServerIndex)
        if (server == null || server.type != ServerType.syncclipboard) return null
        val client = sessionFor(serverKey)?.client ?: return PatchOutcome.FAILED
        if (initial.syncStatus != HistorySyncStatus.NeedSync) return null
        return historySyncMutex.withLock {
            if (client !== apiClient || serverKey != config.serverStorageKey()) return@withLock PatchOutcome.FAILED
            // 重新读取，避免在等待锁期间状态被其他流程改变
            val current = hs.getByIdIncludingDeleted(id) ?: return@withLock null
            if (current.syncStatus != HistorySyncStatus.NeedSync || current.isDeleted != deleting) return@withLock null
            if (deleting && !canDrainHistoryDeletes()) return@withLock null
            try {
                val outcome = processPatchItem(current, client, hs)
                Logger.info(TAG, "pushSingleHistoryUpdate: hash=${current.profileHash}, outcome=$outcome")
                outcome
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.warn(TAG, "pushSingleHistoryUpdate failed: ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}")
                PatchOutcome.FAILED
            }
        }
    }

    // Deletion is independent of history mirroring, but observes background network policy.
    private fun canDrainHistoryDeletes(): Boolean =
        isRunning && (!config.useRootNetworkModule || rootStatus?.native == false) && config.enableAutoSync && networkWasAvailable && !powerPauseApplied &&
            config.activeServer()?.type == ServerType.syncclipboard &&
            !isPowerSaveModeBlocked() && !isScreenOffBlocked()

    @Synchronized
    private fun flushPendingHistoryDeletes() {
        historyDeletes.update(if (canDrainHistoryDeletes()) config.serverStorageKey() else null)
    }

    private suspend fun drainHistoryDeletes(serverKey: String, batch: HistoryDeleteBatch): Boolean {
        if (serverKey != config.serverStorageKey() || !canDrainHistoryDeletes()) return true
        val pending = getHistoryService(serverKey)?.getNeedSyncItems() ?: return false
        return batch.send(pending.filter { it.isDeleted }.map { it.id }) { id ->
            currentCoroutineContext().ensureActive()
            serverKey == config.serverStorageKey() && canDrainHistoryDeletes() &&
                pushSingleHistoryUpdate(id, serverKey, deleting = true) != PatchOutcome.FAILED
        }
    }

    @Synchronized
    private fun applyAppConfig(context: Context, data: Bundle): Bundle {
        val revision = data.getLong("revision", 0)
        val prefs = Prefs.getPrefs(context)
        val applied = prefs.getLong("applied_app_revision", 0)
        return try {
            check(io.github.erenche.syncclipboard.bridge.ConfigRevisionPolicy.accepts(revision, applied))
            val raw = requireNotNull(data.getString("config"))
            val next = Json.decodeFromString(AppConfig.serializer(), raw)
            check(revision != applied || next == config) { "Config revision conflict" }
            if (next != config || revision != applied) {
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
                // 已启用版本协议后，忽略旧版单向更新，避免重排覆盖。
                if (Prefs.getPrefs(context).getLong("applied_app_revision", 0) > 0) return@onCommand
                val configJson = data.getString("config") ?: return@onCommand
                try {
                    val newConfig = Json.decodeFromString(AppConfig.serializer(), configJson)
                    Prefs.saveConfig(context, newConfig)
                    onConfigChanged(newConfig)
                } catch (e: Exception) {
                    Logger.warn(TAG, "Config update failed: ${e.javaClass.simpleName}")
                }
            }

            onQuery(BridgeKeys.APPLY_CONFIG) {
                val revision = data.getLong("revision", 0)
                val applied = Prefs.getPrefs(context).getLong("applied_app_revision", 0)
                val next = data.getString("config")?.let { raw ->
                    runCatching { Json.decodeFromString(AppConfig.serializer(), raw) }.getOrNull()
                }
                val stoppingRoot = config.useRootNetworkModule && next != null &&
                    (!next.useRootNetworkModule || next.activeServer() == null) &&
                    revision > applied && io.github.erenche.syncclipboard.bridge.ConfigRevisionPolicy.accepts(revision, applied)
                val result = try {
                    if (stoppingRoot) {
                        rootConfigSuspended = true
                        try {
                            withTimeout(2_500) { stopRootDaemon() }
                        } catch (_: Exception) {
                            if (rootDaemonApplied) {
                                reply(Bundle().apply {
                                    putBoolean("applied", false)
                                    putLong("revision", applied)
                                })
                                return@onQuery
                            }
                        }
                    }
                    applyAppConfig(context, data)
                } finally {
                    if (stoppingRoot) rootConfigSuspended = false
                }
                if (result.getBoolean("applied") && config.useRootNetworkModule) {
                    try {
                        withTimeout(2_500) { syncRootDaemon() }
                    } catch (_: Exception) {
                        result.putBoolean("applied", false)
                    }
                    pollWake.trySend(Unit)
                }
                reply(result)
            }

            onQuery(BridgeKeys.GET_SYNC_STATUS) {
                reply(Bundle().apply {
                    putBoolean("connected", isConnected)
                    putBoolean("running", isRunning)
                    putBoolean("pollingActive", isPollingActive)
                    putBoolean("signalRConnected", isSignalRConnected)
                    putLong("lastSyncTime", maxOf(uploadedAt, receivedAt, historyAt))
                    putString("overview", Json.encodeToString(SyncOverview.serializer(), overview()))
                })
            }

            onQuery(BridgeKeys.GET_CURRENT_CLIPBOARD) {
                // 立即返回当前缓存用于快速渲染，绝不阻塞 IPC
                // 仅当 payload forceFetch=true（用户下拉刷新）时触发异步强制拉取
                // 广播触发的刷新只读缓存，避免 fetch→notify→fetch 循环
                val forceFetch = data.getBoolean("forceFetch", false)
                if (forceFetch && apiClient != null) {
                    scope.launch {
                        try {
                            fetchRemoteClipboard(force = true)
                        } catch (e: Exception) {
                            Logger.warn(TAG, "GET_CURRENT_CLIPBOARD: async fetch failed")
                        }
                    }
                }
                val profile = lastRemoteProfile
                val profileJson = profile?.let {
                    Json.encodeToString(ProfileDto.serializer(), it)
                }
                reply(Bundle().apply {
                    if (profileJson != null) putString("profile", profileJson)
                    if (lastRemoteFilePath != null) putString("filePath", lastRemoteFilePath)
                })
            }

            onCommand(BridgeKeys.TRIGGER_SYNC) {
                forceSync()
            }

            onCommand(BridgeKeys.UPLOAD_NOW) {
                forceUpload()
            }

            onCommand(BridgeKeys.UPLOAD_TEXT) { data ->
                val text = data.getString("text") ?: return@onCommand
                val verificationCode = data.getBoolean("verificationCode", false)
                uploadText(text, verificationCode)
            }

            onCommand(BridgeKeys.REGISTER_UPLOADED) { data ->
                val fileUri = data.getString("fileUri") ?: return@onCommand
                val fileName = data.getString("fileName") ?: return@onCommand
                val isImage = data.getBoolean("isImage", false)
                val fileSize = data.getLong("fileSize", 0L)
                val serverKey = data.getString("serverKey") ?: config.serverStorageKey()
                registerUploadedContent(fileUri, fileName, isImage, fileSize, serverKey)
            }

            onCommand(BridgeKeys.CLEAR_ENGINE_DATA) {
                clearEngineData()
            }

            onQuery(BridgeKeys.GET_ENGINE_STORAGE_SIZE) {
                val ctx = appContext
                val bytes = if (ctx == null) 0L else try {
                    var total = archive()?.command("size")?.jsonPrimitive?.long ?: 0L
                    // 包含所有服务器的历史库、归档和下载目录。
                    EngineStorage.rootDir(ctx).walkTopDown().filter { it.isFile }.forEach { total += it.length() }
                    // 上传临时文件
                    EngineStorage.uploadTempDir(ctx).listFiles()
                        ?.filter { it.isFile }
                        ?.forEach { total += it.length() }
                    total
                } catch (_: Exception) { 0L }
                reply(Bundle().apply { putLong("bytes", bytes) })
            }

            onQuery(BridgeKeys.GET_DOWNLOADED_FILE) {
                // 返回引擎下载目录中已存在文件的 FD（跨进程零拷贝，任意大小），
                // app 端预览免走一次网络下载。FD 由 bridge 在传输后统一关闭防泄露。
                val fileName = data.getString("fileName")
                val requestedHash = data.getString("hash")
                if (fileName.isNullOrBlank()) {
                    reply(Bundle.EMPTY)
                    return@onQuery
                }
                var pfd: android.os.ParcelFileDescriptor? = null
                try {
                    val ctx = appContext
                    if (ctx != null) {
                        val downloads = EngineStorage.downloadsDir(ctx, config.serverStorageKey())
                        val root = config.useRootNetworkModule
                        val profile = lastRemoteProfile
                        val dir = if (root) {
                            if (profile == null || !profile.hasData || profile.dataName != fileName ||
                                (requestedHash != null && !requestedHash.equals(profile.hash, true))) {
                                reply(Bundle.EMPTY)
                                return@onQuery
                            }
                            rootDownloadDir(downloads, profile)
                        } else {
                            downloads
                        }
                        val file = EngineStorage.resolveDownloadFile(dir, fileName)
                        if (file.isFile && (if (root) lastRemoteFilePath == file.path else file.length() > 0)) {
                            pfd = android.os.ParcelFileDescriptor.open(
                                file, android.os.ParcelFileDescriptor.MODE_READ_ONLY
                            )
                            reply(Bundle().apply {
                                putParcelable("pfd", pfd)
                                putLong("size", file.length())
                            })
                            return@onQuery
                        }
                    }
                    reply(Bundle.EMPTY)
                } catch (e: Exception) {
                    // open 成功但 reply 前异常：立即关闭，避免 SystemUI 侧泄露
                    runCatching { pfd?.close() }
                    Logger.warn(TAG, "GET_DOWNLOADED_FILE failed: ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}")
                    reply(Bundle.EMPTY)
                }
            }

            onQuery(BridgeKeys.GET_HISTORY_ATTACHMENT) {
                val serverKey = data.getString("serverKey")
                val itemId = data.getString("id")
                val session = sessionFor()
                val client = session?.client as? RootClipboardClient
                if (session == null || client == null || session.serverKey != serverKey || itemId == null) {
                    reply(Bundle.EMPTY)
                    return@onQuery
                }
                val item = archive(session.serverKey)?.get(itemId) ?: getHistoryService(session.serverKey)?.getByIdIncludingDeleted(itemId)
                if (item == null || item.isDeleted || !item.hasData) {
                    reply(Bundle.EMPTY)
                    return@onQuery
                }

                var temporary: java.io.File? = null
                var descriptor: android.os.ParcelFileDescriptor? = null
                try {
                    val local = item.fileUri?.let { java.io.File(it) }?.takeIf { it.isFile }
                    val file = local ?: run {
                        val scratch = EngineStorage.uploadTempDir(context).also { it.mkdirs() }
                        val tmp = java.io.File.createTempFile("history-", ".part", scratch)
                        temporary = tmp
                        val profileId = "${item.type.name}-${item.profileHash}"
                        if (client.downloadHistoryData(profileId, tmp.path) == null) {
                            reply(Bundle.EMPTY)
                            return@onQuery
                        }
                        tmp
                    }
                    check(session === sessionFor()) { "Server changed during history download" }
                    descriptor = android.os.ParcelFileDescriptor.open(file, android.os.ParcelFileDescriptor.MODE_READ_ONLY)
                    reply(Bundle().apply {
                        putParcelable("pfd", descriptor)
                        putLong("size", file.length())
                    })
                } catch (e: CancellationException) {
                    descriptor?.close()
                    throw e
                } catch (_: Exception) {
                    descriptor?.close()
                    reply(Bundle.EMPTY)
                } finally {
                    temporary?.delete()
                }
            }

            onQuery(BridgeKeys.GET_HISTORY) {
                archive()?.let { reply(it.page(Bundle().apply { putInt("limit", 1000) })); return@onQuery }
                val items = getHistoryService()?.getAll() ?: emptyList()
                Logger.info(TAG, "GET_HISTORY: items=${items.size}")
                val itemsJson = Json.encodeToString(
                    ListSerializer(HistoryItem.serializer()), items
                )
                reply(Bundle().apply { putString("items", itemsJson) })
            }

            onQuery(BridgeKeys.GET_HISTORY_PAGED) {
                archive()?.let { reply(it.page(data)); return@onQuery }
                // 分页查询：减少 IPC 序列化数据量，避免 UI 全量重载卡顿
                val offset = data.getInt("offset", 0)
                val limit = data.getInt("limit", 50)
                val searchText = data.getString("searchText")
                val typeFilter = data.getString("typeFilter")?.takeIf { it.isNotBlank() }
                val hs = getHistoryService()
                if (hs != null) {
                    val pageItems = hs.getPaged(offset, limit, searchText, typeFilter)
                    val totalCount = hs.count(searchText, typeFilter)
                    val itemsJson = Json.encodeToString(
                        ListSerializer(HistoryItem.serializer()), pageItems
                    )
                    reply(Bundle().apply {
                        putString("items", itemsJson)
                        putInt("totalCount", totalCount)
                    })
                } else {
                    reply(Bundle().apply {
                        putString("items", "[]")
                        putInt("totalCount", 0)
                    })
                }
            }

            onQuery(BridgeKeys.FORCE_SYNC_HISTORY) {
                if (config.enableHistorySync && config.activeServer()?.type == ServerType.syncclipboard) {
                    // 异步化：立即回复"已开始"，后台执行增量同步，完成后广播通知
                    reply(Bundle().apply { putBoolean("started", true) })
                    scope.launch {
                        val store = archive()
                        if (store != null) {
                            val outcome = runCatching {
                                val run = store.command("sync").jsonPrimitive.long
                                val deadline = android.os.SystemClock.elapsedRealtime() + 180_000
                                while (archive() === store && (rootStatus?.historyRun ?: 0) <= run &&
                                    android.os.SystemClock.elapsedRealtime() < deadline) delay(250)
                                check(archive() === store)
                                val state = checkNotNull(rootStatus)
                                check(state.historyRun > run && state.problem == null)
                                val count = store.page(Bundle().apply { putInt("limit", 1) }).getInt("totalCount")
                                notifyHistorySyncCompleted(true, state.fetched, count, null)
                            }
                            if (outcome.isFailure) notifyHistorySyncCompleted(false, 0, 0, "History sync failed")
                            return@launch
                        }
                        val result = syncHistory()
                        val localCount = getHistoryService()?.getAll()?.size ?: 0
                        Logger.info(TAG, "FORCE_SYNC_HISTORY: success=${result.success}, fetched=${result.recordsFetched}, local=$localCount, error=${result.error?.let { io.github.erenche.syncclipboard.common.util.SafeDiagnostics.category(it) }}")
                        notifyHistorySyncCompleted(result.success, result.recordsFetched, localCount, result.error)
                    }
                } else {
                    Logger.warn(TAG, "FORCE_SYNC_HISTORY: history sync disabled")
                    reply(Bundle().apply {
                        putBoolean("started", false)
                        putString("error", "History sync disabled")
                    })
                }
            }

            onCommand(BridgeKeys.DELETE_HISTORY_ITEM) { data ->
                val id = data.getString("id") ?: return@onCommand
                archive()?.let { it.command("delete", id); notifyContentChanged(); return@onCommand }
                val tombstone = getHistoryService()?.delete(id)
                if (tombstone != null) {
                    notifyContentChanged()
                    flushPendingHistoryDeletes()
                }
            }

            onCommand(BridgeKeys.UPDATE_HISTORY_ITEM) { data ->
                val id = data.getString("id") ?: return@onCommand
                val action = data.getString("action") ?: "toggleStar"
                if (action == "toggleStar" || action == "togglePin") {
                    archive()?.let { it.command(action, id); notifyContentChanged(); return@onCommand }
                }
                val hs = getHistoryService() ?: return@onCommand
                when (action) {
                    "toggleStar" -> {
                        hs.toggleStar(id)
                        Logger.info(TAG, "History item star toggled: $id")
                        scope.launch { pushSingleHistoryUpdate(id) }
                    }
                    "togglePin" -> {
                        hs.togglePin(id)
                        Logger.info(TAG, "History item pin toggled: $id")
                        scope.launch { pushSingleHistoryUpdate(id) }
                    }
                }
            }

            onCommand(BridgeKeys.CLEAR_HISTORY) {
                archive()?.let { it.command("clear"); notifyContentChanged(); return@onCommand }
                getHistoryService()?.clearAll()
                // 重置历史同步游标，强制下次全量同步
                // 这样 mergeFromServerDtos 会从服务器恢复活跃记录
                historyAt = 0L
                appContext?.let { Prefs.resetHistoryLastSyncTime(it) }
                Logger.info(TAG, "History cleared, sync cursor reset for full sync")
            }

            onQuery(BridgeKeys.TEST_CONNECTION) {
                val rootNetwork = config.useRootNetworkModule
                val serverJson: String = data.getString("server") ?: run {
                    reply(Bundle().apply {
                        putBoolean("success", false)
                        putString("error", "No server configuration provided")
                    })
                    return@onQuery
                }
                try {
                    val serverConfig = Json { ignoreUnknownKeys = true }
                        .decodeFromString(ServerConfig.serializer(), serverJson)
                    withTimeout(if (rootNetwork) 12_000L else 10_000L) {
                        val client = if (rootNetwork) {
                            val transport = rootNetworkTransport ?: throw RootNetworkException("Root network helper is unavailable")
                            RootClipboardClient(serverConfig, transport, EngineStorage.uploadTempDir(context))
                        } else {
                            ClientFactory.createClient(serverConfig)
                        }
                        client.use { it.testConnection() }
                    }
                    reply(Bundle().apply {
                        putBoolean("success", true)
                        putBoolean("rootNetwork", rootNetwork)
                    })
                } catch (e: Exception) {
                    Logger.error(TAG, "Test connection failed")
                    reply(Bundle().apply {
                        putBoolean("success", false)
                        putBoolean("rootNetwork", rootNetwork)
                        putString("error", if (e is RootNetworkException) e.message else io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e))
                    })
                }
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
