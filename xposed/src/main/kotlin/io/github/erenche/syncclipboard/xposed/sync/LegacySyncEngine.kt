package io.github.erenche.syncclipboard.xposed.sync

import android.content.Context
import android.os.Bundle
import io.github.erenche.syncclipboard.bridge.BridgeKeys
import io.github.erenche.syncclipboard.bridge.SyncClipboardBridge
import io.github.erenche.syncclipboard.common.Prefs
import io.github.erenche.syncclipboard.common.model.AppConfig
import io.github.erenche.syncclipboard.common.model.ClipboardContent
import io.github.erenche.syncclipboard.common.model.ClipboardContentType
import io.github.erenche.syncclipboard.common.model.HistoryItem
import io.github.erenche.syncclipboard.common.model.HistoryRecordDto
import io.github.erenche.syncclipboard.common.model.HistorySyncStatus
import io.github.erenche.syncclipboard.common.model.ProfileDto
import io.github.erenche.syncclipboard.common.model.ServerConfig
import io.github.erenche.syncclipboard.common.model.ServerType
import io.github.erenche.syncclipboard.common.model.SyncOverview
import io.github.erenche.syncclipboard.common.model.activeServer
import io.github.erenche.syncclipboard.common.util.HashUtils
import io.github.erenche.syncclipboard.common.util.Logger
import io.github.erenche.syncclipboard.common.util.SafeDiagnostics
import io.github.erenche.syncclipboard.xposed.api.ClientFactory
import io.github.erenche.syncclipboard.xposed.api.SignalRClient
import io.github.erenche.syncclipboard.xposed.api.SyncClipboardApi
import io.github.erenche.syncclipboard.xposed.api.bridgeKey as serverStorageKey
import io.github.erenche.syncclipboard.xposed.history.EngineStorage
import io.github.erenche.syncclipboard.xposed.history.HistoryService
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.*

internal class LegacySyncEngine(context: Context, initial: AppConfig) : ClipboardBridge(context, initial) {
    private val VERIFICATION_CLEANUP_DELAY_MS = 60_000L
    private var standardHistory: StandardHistory? = null

    /** 验证码清理任务：hash → 延迟 Job。到期时间另存 SharedPreferences，热重载后可恢复。 */
    private val verificationCleanupJobs = java.util.concurrent.ConcurrentHashMap<String, Job>()

    /** 已软删除历史的服务器重试任务，避免网络回调连续触发时重复并发。 */
    private var historyDeletes: HistoryDeleteQueue? = null

    /** 历史服务懒加载：首次真正用到时才初始化（Room DB、目录），
     *  enableHistorySync=false 的用户不产生任何开销 */
    @Synchronized
    private fun getHistoryService(serverKey: String = config.serverStorageKey()): HistoryService? {
        val context = appContext ?: return null
        return (standardHistory ?: StandardHistory(context).also { standardHistory = it }).service(serverKey)
    }
    /** SignalR 推送客户端（仅官方服务器模式创建） */
    @Volatile
    private var signalRClient: SignalRClient? = null
    /** 历史推送事件通道：串行化处理，避免批量推送时协程堆积 */
    private data class HistoryPush(val serverKey: String, val record: HistoryRecordDto)
    private val historyPushChannel = Channel<HistoryPush>(Channel.UNLIMITED)
    /** 历史推送通道消费者协程 */
    private var historyPushConsumer: Job? = null
    /** 正在从服务器拉取中（防止轮询与 IPC 触发的 force fetch 并发） */
    @Volatile
    private var isFetching = false

    /** 手动刷新请求排队标志：轮询 fetch 进行中收到 force 时置位，当前拉取结束后补跑 */
    @Volatile
    private var pendingForceFetch = false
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
    override fun overview(): SyncOverview {
        val settings = config
        val key = settings.serverStorageKey()
        val official = settings.activeServer()?.type == ServerType.syncclipboard
        return SyncOverview(
            running = isRunning, enabled = settings.enableAutoSync, configured = settings.activeServer() != null,
            online = networkWasAvailable, mobilePaused = device.mobilePaused,
            screenPaused = device.screenPaused,
            batteryPaused = device.batteryPaused,
            root = false, rootReady = null, rootVersion = null,
            connected = isConnected, pushEnabled = official && settings.enableSignalRPush,
            pushConnected = isSignalRConnected, error = serverError,
            exhausted = consecutiveFailures >= maxConsecutiveFailures,
            uploadError = null,
            historyEnabled = official && settings.enableHistorySync, historyBusy = historyBusy,
            historyError = historyError,
            pendingUploads = runCatching { UploadQueue.size(context, key) }.getOrNull(),
            pendingDeletes = if (official) runCatching { getHistoryService(key)?.pendingDeletes() }.getOrNull() else null,
            uploadedAt = uploadedAt, receivedAt = receivedAt, historyAt = historyAt
        )
    }

    override fun begin() {
        scope.launch { Prefs.migrateSensitiveValues(context) }
        historyAt = Prefs.loadHistoryLastSyncTime(context)
        EngineStorage.ensureDirs(context)
        EngineStorage.serverRoot(context, config.serverStorageKey())
        lastRemoteHash = Prefs.loadLastRemoteHash(context)
        lastRemoteFilePath = Prefs.loadLastRemoteFilePath(context)
        lastRemoteProfile = Prefs.loadLastRemoteProfile(context)

        rebuildApiClient()
        restoreVerificationCleanupTasks()
    }

    override fun release() {
        historyDeletes?.update(null)
        signalRClient?.dispose()
        standardHistory?.close()
        standardHistory = null
    }

    protected fun isSignalRDisconnectEnabled(): Boolean {
        if (!config.enableAutoSync) return false
        val server = config.servers.getOrNull(config.activeServerIndex)
        return server?.type == ServerType.syncclipboard && config.enableSignalRPush
    }

    private var polling: Job? = null
    @Synchronized
    override fun deviceChanged(resumed: Boolean, reconnected: Boolean) {
        if (powerPauseApplied || !config.enableAutoSync) {
            signalRClient?.stop()
            resetConnection()
        } else {
            signalRClient?.start()
            if (reconnected || resumed) {
                consecutiveFailures = 0
                flushUploadQueue(context)
            }
            if (resumed && isSignalRDisconnectEnabled()) scope.launch { fetchRemoteClipboard(true) }
        }
        flushPendingHistoryDeletes()
        if (polling != null) {
            pollWake.trySend(Unit)
            return
        }
        polling = scope.launch {
            while (isActive && isRunning) {
                device.refresh()
                val shouldPoll = config.enableAutoSync && networkWasAvailable &&
                        !powerPauseApplied &&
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
                    if (isPollingActive) {
                        isPollingActive = false
                        notifySyncStateChanged()
                    }
                    if (!config.enableAutoSync) {
                        updateConnection(false)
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
    }

    override fun update(next: AppConfig) {
        val newConfig = next
        val oldConfig = config
        val serverChanged = oldConfig.serverStorageKey() != newConfig.serverStorageKey()
        val httpChanged = ClientUpdatePolicy.httpChanged(oldConfig, newConfig)
        val signalRChanged = ClientUpdatePolicy.signalRChanged(oldConfig, newConfig)
        val cleanupWasEnabled = config.enableVerificationCodeAutoCleanup
        if (serverChanged) {
            cancelVerificationCleanupTasks(clearPersisted = false)
            historyDeletes?.update(null)
        }
        config = newConfig
        if (cleanupWasEnabled && !newConfig.enableVerificationCodeAutoCleanup) {
            cancelVerificationCleanupTasks(clearPersisted = true)
        }
        if (httpChanged) rebuildApiClient()
        else if (signalRChanged) rebuildSignalRClient(config.activeServer())
        if (serverChanged) {
            resetServerState()
            consecutiveFailures = 0
            persistStandard {
                Prefs.resetHistoryLastSyncTime(it)
                Prefs.saveLastRemoteHash(it, null)
                Prefs.saveLastRemoteProfile(it, null)
                Prefs.saveLastRemoteFilePath(it, null)
            }
            Logger.info(TAG, "Server changed, history cursor and remote content cache reset")
            restoreVerificationCleanupTasks()
        }
        appContext?.let { flushUploadQueue(it) }

        device.refresh()
        deviceChanged(false, false)
    }

    private fun persistStandard(block: (Context) -> Unit) { appContext?.let(block) }
    override fun syncSucceeded() { consecutiveFailures = 0 }
    override suspend fun localCopy(content: ClipboardContent, serverKey: String) {
        getHistoryService(serverKey)?.addLocalContent(content)
        if (config.enableAutoSync && config.enableBackgroundUpload &&
            !uploadContent(content, serverKey = serverKey, background = true)) {
            UploadQueue.enqueue(context, serverKey, content)
            flushUploadQueue(context)
        }
    }

    override suspend fun transfer(client: SyncClipboardApi, content: ClipboardContent, key: String, background: Boolean): Boolean {
        client.putContent(content)
        if (client === apiClient) flushUploadQueue(context)
        return false
    }

    override fun rememberManual(content: ClipboardContent, serverKey: String) { getHistoryService(serverKey)?.addLocalContent(content) }
    override fun rememberRemote() {
        Prefs.saveLastRemoteHash(context, lastRemoteHash)
        Prefs.saveLastRemoteProfile(context, lastRemoteProfile)
    }

    override suspend fun registerShare(content: ClipboardContent, key: String) {
        getHistoryService(key)?.addLocalContent(content)
        getHistoryService(key)?.enforceDiskLimit()
    }

    override suspend fun expireCode(text: String, hash: String, key: String, existing: Boolean) {
        if (existing) ensureVerificationHistory(text, hash, key)
        scheduleVerificationCleanup(hash, serverKey = key)
    }

    override suspend fun clearStorage() {
        cancelVerificationCleanupTasks(clearPersisted = true)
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
        appContext?.let { Prefs.resetHistoryLastSyncTime(it) }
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
                val batch = client.queryHistoryRecords(page, modifiedAfter, 15)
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
        if (persist) LegacyExpiryStore.update(context, serverKey, key, dueAt)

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
                    LegacyExpiryStore.update(context, serverKey, key, null)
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
        LegacyExpiryStore.load(context, config.serverStorageKey()).forEach { (hash, dueAt) ->
            scheduleVerificationCleanup(hash, dueAt, persist = false)
        }
    }

    private fun cancelVerificationCleanupTasks(clearPersisted: Boolean) {
        verificationCleanupJobs.values.forEach { it.cancel() }
        verificationCleanupJobs.clear()
        if (clearPersisted) LegacyExpiryStore.clear(context)
    }

    override suspend fun fetchRemoteClipboard(force: Boolean): Boolean {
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

            val fetched = client.getClipboard()
            check(client === apiClient) { "Server changed during fetch" }
            if (fetched == null) {
                if (config.activeServer()?.type != ServerType.syncclipboard) {
                    serverError = null
                    updateConnection(true)
                    return true
                }
                updateConnection(false)
                Logger.warn(TAG, "fetchRemoteClipboard: getClipboard returned null")
                return false
            }
            Logger.debug(TAG, "fetchRemoteClipboard: type=${fetched.type}, hash=${fetched.hash?.take(12)}, textLength=${fetched.text.length}, hasData=${fetched.hasData}")
            val fetchedHash = fetched.hash
            if (fetchedHash.isNullOrBlank()) {
                updateConnection(false)
                Logger.warn(TAG, "fetchRemoteClipboard: profile.hash is null, skipping")
                return false
            }

            serverError = null
            updateConnection(true)
            fetched to fetchedHash
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            serverError = SafeDiagnostics.category(e)
            updateConnection(false)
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

        if (!force && !contentChanged) return true
        if (contentChanged) {
            // 内容变化：先广播 profile（app 立即刷新并自行下载预览），
            // 文件下载/历史记录/自动保存由 notifyAndApplyAsync 后台继续，避免大文件阻塞 UI
            lastRemoteHash = hash
            persistStandard { Prefs.saveLastRemoteHash(it, hash) }
            Logger.info(TAG, "Remote clipboard changed: type=${profile.type}, hash=${profile.hash?.take(12)}, textLength=${profile.text.length}")

            if (force || config.enableBackgroundDownload) {
                notifyAndApplyAsync(profile, force)
            } else {
                // 未开启后台下载：仅更新 profile 缓存，filePath 不变
                lastRemoteProfile = profile
                persistStandard { Prefs.saveLastRemoteProfile(it, profile) }
                notifyContentChanged()
            }
        } else {
            // 内容未变化：通知 app 停止转圈
            // 补救：内容有数据但 lastRemoteFilePath 为空（重启/下载缺失/失败）时
            // 先尝试按路径规则重建（文件可能仍在），重建不了则重新下载
            if (profile.hasData && lastRemoteFilePath.isNullOrBlank() &&
                (profile.type == ClipboardContentType.Image || profile.type == ClipboardContentType.File)) {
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
            EngineStorage.resolveDownloadFile(directory, name).path
        }.getOrNull() ?: return false
        val file = java.io.File(path)
        if (file.isFile && file.length() > 0) {
            lastRemoteFilePath = path
            Prefs.saveLastRemoteFilePath(ctx, path)
            Logger.info(TAG, "Remote file path restored: $path (size=${file.length()})")
            return true
        }
        return false
    }

    private fun notifyAndApplyAsync(profile: ProfileDto, force: Boolean) {
        val serverKey = config.serverStorageKey()
        lastRemoteProfile = profile
        persistStandard { Prefs.saveLastRemoteProfile(it, profile) }
        notifyContentChanged()
        scope.launch { downloadAndApplyContent(profile, serverKey) }
    }
    /** 上传失败重试队列是否正在重放（防重入） */
    private val uploadQueueFlushing = AtomicBoolean(false)
    /**
     * 重放上传重试队列：按序重试，成功即出队，失败保留（下次再试）。
     * 触发时机：入队时、网络恢复（onAvailable）、新上传成功、SignalR 重连成功。
     * （不再在每轮 fetch 成功后触发，避免高频空检查）
     */
    private fun flushUploadQueue(context: Context) {
        // 队列重放属于后台自动同步行为，总开关关闭时不重放（手动上传不受影响）
        if (!config.enableAutoSync) return
        val serverKey = config.serverStorageKey()
        if (runCatching { UploadQueue.isEmpty(context, serverKey) }.getOrDefault(true)) return
        if (!uploadQueueFlushing.compareAndSet(false, true)) return
        scope.launch {
            try {
                while (isActive && config.enableAutoSync && config.serverStorageKey() == serverKey) {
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

    private fun trimDownloadsDir(context: Context, keepName: String, serverKey: String) {
        try {
            val dir = EngineStorage.downloadsDir(context, serverKey)
            if (!dir.isDirectory) return
            dir.listFiles()?.forEach { f ->
                if (f.isFile && f.name != keepName) f.delete()
            }
        } catch (_: Exception) {}
    }

    private suspend fun downloadAndApplyContent(profile: ProfileDto, serverKey: String = config.serverStorageKey()) {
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
                    val destPath = EngineStorage.resolveDownloadFile(EngineStorage.downloadsDir(context, serverKey), name).path
                    client.downloadFile(name, destPath)
                    trimDownloadsDir(context, name, serverKey)
                    downloadedFilePath = destPath
                }
            }

            check(client === apiClient && serverKey == config.serverStorageKey()) { "Server changed during download" }
            lastRemoteHash = profile.hash ?: HashUtils.sha256(profile.text)
            persistStandard { Prefs.saveLastRemoteHash(it, lastRemoteHash) }
            if (profile.type == ClipboardContentType.Text && !profile.hasData && profile.dataName.isNullOrBlank()) {
                synchronized(localDedupLock) { lastLocalHash = HashUtils.sha256(profile.text) }
                writeToClipboard(profile.text)
            }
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
            getHistoryService(serverKey)?.addRemoteContent(historyContent, downloadedFilePath)
            lastRemoteFilePath = downloadedFilePath
            Prefs.saveLastRemoteFilePath(context, downloadedFilePath)
            Prefs.saveLastRemoteProfile(context, profile)
            received(profile, downloadedFilePath)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.error(TAG, "Download and apply failed")
        }
    }

    private fun rebuildApiClient() {
        serverError = null
        isConnected = false
        isPollingActive = false
        consecutiveFailures = 0
        val server = config.servers.getOrNull(config.activeServerIndex)
        val previous = clientSession
        clientSession = if (server != null) {
            try {
                val client = ClientFactory.createClient(server)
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

        if (server == null) return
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
        isRunning && config.enableAutoSync && networkWasAvailable && !powerPauseApplied &&
            config.activeServer()?.type == ServerType.syncclipboard

    @Synchronized
    private fun flushPendingHistoryDeletes() {
        if (!canDrainHistoryDeletes()) {
            historyDeletes?.update(null)
            historyDeletes = null
            return
        }
        val queue = historyDeletes ?: HistoryDeleteQueue(scope, drain = ::drainHistoryDeletes).also { historyDeletes = it }
        queue.update(config.serverStorageKey())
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

    override fun registerModeRoutes() {
        SyncClipboardBridge.routing(context) {
            onQuery(BridgeKeys.GET_ENGINE_STORAGE_SIZE) {
                val ctx = appContext
                val bytes = if (ctx == null) 0L else try {
                    var total = 0L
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
                if (fileName.isNullOrBlank()) {
                    reply(Bundle.EMPTY)
                    return@onQuery
                }
                var pfd: android.os.ParcelFileDescriptor? = null
                try {
                    val ctx = appContext
                    if (ctx != null) {
                        val downloads = EngineStorage.downloadsDir(ctx, config.serverStorageKey())
                        val dir = downloads
                        val file = EngineStorage.resolveDownloadFile(dir, fileName)
                        if (file.isFile && file.length() > 0) {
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

            onQuery(BridgeKeys.GET_HISTORY_ATTACHMENT) { reply(Bundle.EMPTY) }
            onQuery(BridgeKeys.GET_HISTORY) {
                val items = getHistoryService()?.getAll() ?: emptyList()
                Logger.info(TAG, "GET_HISTORY: items=${items.size}")
                val itemsJson = Json.encodeToString(
                    ListSerializer(HistoryItem.serializer()), items
                )
                reply(Bundle().apply { putString("items", itemsJson) })
            }

            onQuery(BridgeKeys.GET_HISTORY_PAGED) {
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
                val tombstone = getHistoryService()?.delete(id)
                if (tombstone != null) {
                    notifyContentChanged()
                    flushPendingHistoryDeletes()
                }
            }

            onCommand(BridgeKeys.UPDATE_HISTORY_ITEM) { data ->
                val id = data.getString("id") ?: return@onCommand
                val action = data.getString("action") ?: "toggleStar"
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
                getHistoryService()?.clearAll()
                // 重置历史同步游标，强制下次全量同步
                // 这样 mergeFromServerDtos 会从服务器恢复活跃记录
                historyAt = 0L
                appContext?.let { Prefs.resetHistoryLastSyncTime(it) }
                Logger.info(TAG, "History cleared, sync cursor reset for full sync")
            }
        }
    }

    override suspend fun testConnection(server: ServerConfig) {
        withTimeout(10_000L) { ClientFactory.createClient(server).use { it.testConnection() } }
    }
}
