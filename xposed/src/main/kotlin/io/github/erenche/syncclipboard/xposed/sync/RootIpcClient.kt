package io.github.erenche.syncclipboard.xposed.sync

import android.content.Context
import android.os.Bundle
import io.github.erenche.syncclipboard.bridge.BridgeKeys
import io.github.erenche.syncclipboard.bridge.SyncClipboardBridge
import io.github.erenche.syncclipboard.common.Prefs
import io.github.erenche.syncclipboard.common.model.AppConfig
import io.github.erenche.syncclipboard.common.model.ClipboardContent
import io.github.erenche.syncclipboard.common.model.ClipboardContentType
import io.github.erenche.syncclipboard.common.model.ProfileDto
import io.github.erenche.syncclipboard.common.model.ServerConfig
import io.github.erenche.syncclipboard.common.model.ServerType
import io.github.erenche.syncclipboard.common.model.SyncOverview
import io.github.erenche.syncclipboard.common.model.activeServer
import io.github.erenche.syncclipboard.common.util.HashUtils
import io.github.erenche.syncclipboard.common.util.Logger
import io.github.erenche.syncclipboard.common.util.SafeDiagnostics
import io.github.erenche.syncclipboard.xposed.api.RootArchive
import io.github.erenche.syncclipboard.xposed.api.RootClipboardClient
import io.github.erenche.syncclipboard.xposed.api.RootEngineSettings
import io.github.erenche.syncclipboard.xposed.api.RootEngineStatus
import io.github.erenche.syncclipboard.xposed.api.RootNetworkException
import io.github.erenche.syncclipboard.xposed.api.RootNetworkTransport
import io.github.erenche.syncclipboard.xposed.api.SyncClipboardApi
import io.github.erenche.syncclipboard.xposed.api.bridgeKey as serverStorageKey
import io.github.erenche.syncclipboard.xposed.history.EngineStorage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*

/** Root session: the module owns every network connection, history operation and queued upload. */
internal class RootIpcClient(context: Context, initial: AppConfig) : ClipboardBridge(context, initial) {
    override val supportsGroups = true
    @Volatile private var rootNetworkTransport: RootNetworkTransport? = null
    private val rootConfiguration = Mutex()
    @Volatile private var migration: Job? = null
    private fun archive(key: String = config.serverStorageKey()): RootArchive? =
        (sessionFor(key)?.client as? RootClipboardClient)?.archive

    @Synchronized
    private fun adoptArchive(session: ClientSession, state: RootEngineStatus) {
        val client = session.client as? RootClipboardClient ?: return
        check(state.native)
        if (migration != null) return
        migration = scope.launch {
            try {
                val ctx = checkNotNull(appContext)
                RootMigration(ctx, client).run(session.serverKey, config.enableVerificationCodeAutoCleanup)
                notifyContentChanged()
                pollWake.trySend(Unit)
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
            copyUriToTempFile(checkNotNull(appContext), uri) else null
        try {
            store.record(if (tmp == null) content else content.copy(fileUri = tmp.path), published, due)
        } finally { tmp?.delete() }
    }

    @Volatile private var rootConfigSuspended = false
    private val rootDownloads = Mutex()
    private var rootDownload: Pair<ProfileDto, Job>? = null
    @Volatile private var rootReady: Boolean? = null
    @Volatile private var rootStatus: RootEngineStatus? = null
    override fun overview(): SyncOverview {
        val settings = config
        val key = settings.serverStorageKey()
        val official = settings.activeServer()?.type == ServerType.syncclipboard
        val state = rootStatus.takeIf { rootReady == true }
        return SyncOverview(
            running = isRunning, enabled = settings.enableAutoSync, configured = settings.activeServer() != null,
            online = networkWasAvailable, mobilePaused = device.mobilePaused,
            screenPaused = device.screenPaused,
            batteryPaused = device.batteryPaused,
            root = true, rootReady = rootReady, rootVersion = state?.version,
            connected = isConnected, pushEnabled = official && settings.enableSignalRPush,
            pushConnected = isSignalRConnected, error = serverError,
            exhausted = false,
            uploadError = state?.uploadFailure?.let(SafeDiagnostics::category),
            historyEnabled = official && settings.enableHistorySync, historyBusy = historyBusy,
            historyError = historyError,
            pendingUploads = state?.pending?.takeIf { it >= 0 },
            pendingDeletes = if (official) state?.deletes else null,
            uploadedAt = uploadedAt, receivedAt = receivedAt, historyAt = historyAt
        )
    }

    override fun begin() {
        java.io.File(context.cacheDir, "SyncClipboardBridge").deleteRecursively()
        rebuildApiClient()
    }

    private var watching: Job? = null
    @Synchronized
    override fun deviceChanged(resumed: Boolean, reconnected: Boolean) {
        if (powerPauseApplied) rootDownload?.second?.cancel()
        if (watching != null) {
            pollWake.trySend(Unit)
            return
        }
        watching = scope.launch {
            while (isActive && isRunning) {
                try {
                    device.refresh()
                    syncRootDaemon()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (rootReady != false) Logger.warn(TAG, "Root IPC failed: ${SafeDiagnostics.failure(e)}")
                    rootReady = false
                    rootStatus = null
                    updateConnection(false)
                    if (isSignalRConnected || isPollingActive) {
                        isSignalRConnected = false
                        isPollingActive = false
                        notifySyncStateChanged()
                    }
                }
                // Old modules, interrupted subscriptions and failed IPC keep the short retry.
                val subscribed = rootStatus?.watch == true && rootNetworkTransport?.watching == true
                withTimeoutOrNull(if (subscribed) 30_000L else 1_000L) { pollWake.receive() }
            }
        }
    }

    override fun release() {
        rootNetworkTransport?.close()
        rootNetworkTransport = null
    }

    override suspend fun confirmSettings() {
        syncRootDaemon()
        pollWake.trySend(Unit)
    }

    override suspend fun beforeRemoval() {
        rootConfigSuspended = true
        stopRootDaemon()
    }

    override fun update(next: AppConfig) {
        val old = config
        config = next
        if (old.serverStorageKey() != next.serverStorageKey()) {
            resetServerState()
            rebuildApiClient()
        }
        if (!next.enableVerificationCodeAutoCleanup && old.enableVerificationCodeAutoCleanup) {
            archive()?.let { store -> scope.launch { store.command("cancelExpiry") } }
        }
        if (!next.enableAutoSync || !next.enableBackgroundDownload) rootDownload?.second?.cancel()
        if (!next.enableAutoSync) resetConnection()
        device.refresh()
        pollWake.trySend(Unit)
    }

    private suspend fun syncRootDaemon() {
        val (session, state) = rootConfiguration.withLock {
            val session = sessionFor() ?: return
            val client = session.client as? RootClipboardClient ?: return
            val enabled = isRunning && !rootConfigSuspended && config.enableAutoSync && !powerPauseApplied
            val settings = RootEngineSettings(enabled, false, false, 0,
                revision = appContext?.let { Prefs.getPrefs(it).getLong("applied_app_revision", 0) } ?: 0)
            val state = client.configure(session.serverKey, settings)
            session to state
        }
        if (session !== sessionFor() || !isRunning) return
        if (rootReady != true) Logger.info(TAG, "Root IPC connected")
        rootReady = true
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
        updateConnection(state.connected)
        if (config.enableAutoSync && state.connected && !powerPauseApplied) {
            state.profile?.let { profile ->
                val ticket = checkNotNull(state.delivery)
                if (state.ready.isNullOrBlank() || !state.ready.equals(profile.hash, true)) return@let
                if (lastRemoteProfile != profile) {
                    lastRemoteProfile = profile
                    lastRemoteFilePath = null
                    lastRemoteHash = profile.hash
                    notifyContentChanged()
                }
                if (ticket > 0 && ticket != lastAcknowledged) scheduleRootDownload(profile, session.serverKey, false, ticket)
            }
        }
    }

    private suspend fun stopRootDaemon() {
        rootConfiguration.withLock {
            val session = sessionFor() ?: return
            val client = session.client as? RootClipboardClient ?: return
            client.configure(session.serverKey, RootEngineSettings(false, false, false, pollingIntervalMs(),
                revision = appContext?.let { Prefs.getPrefs(it).getLong("applied_app_revision", 0) } ?: 0))
        }
    }

    override suspend fun localCopy(content: ClipboardContent, serverKey: String) {
        val store = archive(serverKey) ?: return
        if (config.enableAutoSync && config.enableBackgroundUpload) {
            // Do not persist a second upload queue in SystemUI.
            repeat(3) { attempt ->
                if (archive(serverKey) !== store || !config.enableAutoSync || !config.enableBackgroundUpload) return
                if (uploadContent(content, serverKey = serverKey, background = true)) return
                if (attempt < 2) delay(1_000L shl attempt)
            }
            Logger.warn(TAG, "Module did not accept clipboard upload")
        } else archiveContent(store, content, false)
    }

    override suspend fun transfer(client: SyncClipboardApi, content: ClipboardContent, key: String, background: Boolean): Boolean {
        check(client is RootClipboardClient)
        if (background) client.enqueueContent(content, key)
        else {
            client.putContent(content)
            runCatching { client.archive.record(content, true) }
                .onFailure { Logger.warn(TAG, "Manual transfer could not be archived") }
        }
        return background
    }

    override suspend fun registerShare(content: ClipboardContent, key: String) {
        archive(key)?.let { archiveContent(it, content, true) }
    }

    override suspend fun expireCode(text: String, hash: String, key: String, existing: Boolean) {
        val store = archive(key) ?: return
        val due = System.currentTimeMillis() + 60_000
        if (existing) store.record(ClipboardContent(type = ClipboardContentType.Text, text = text), true, due)
        else store.command("expire") { put("hash", hash); put("due", due) }
    }

    override suspend fun clearStorage() {
        archive()?.let { store ->
            migration?.cancelAndJoin()
            store.command("purge")
            migration = null
            rootStatus = null
            if (!rootConfigSuspended) pollWake.trySend(Unit)
        }
        java.io.File(context.cacheDir, "SyncClipboardBridge").deleteRecursively()
    }

    // A UI refresh must not paste over a newer local clip. Automatic delivery uses module tickets.
    override suspend fun refreshProfile() { fetchRemoteClipboard(force = false) }

    override suspend fun fetchRemoteClipboard(force: Boolean): Boolean {
        val session = sessionFor() ?: return false
        val profile = try {
            session.client.getClipboard()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (session === sessionFor()) {
                serverError = SafeDiagnostics.category(e)
                updateConnection(false)
            }
            return false
        } ?: return true
        if (session !== sessionFor() || !isRunning) return false
        serverError = null
        lastRemoteHash = profile.hash
        lastRemoteProfile = profile
        lastRemoteFilePath = null
        notifyContentChanged()
        if (force) scheduleRootDownload(profile, session.serverKey, true)
        return true
    }

    private fun rootDownloadDir(directory: java.io.File, profile: ProfileDto): java.io.File =
        java.io.File(directory, "root-${HashUtils.sha256("${profile.type}|${profile.hash}|${profile.transferDataHash}")}")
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

    private fun publishAttachment(context: Context, file: java.io.File, profile: ProfileDto, client: RootClipboardClient) {
        val clip = ClipboardAttachments.publish(context, file, checkNotNull(profile.dataName), profile.type)
        if (client === apiClient && profile == lastRemoteProfile) {
            checkNotNull(context.getSystemService(android.content.ClipboardManager::class.java)).setPrimaryClip(clip)
        }
    }

    @Volatile private var lastAcknowledged = 0L
    private suspend fun downloadAndApplyContent(profile: ProfileDto, serverKey: String = config.serverStorageKey(), ticket: Long? = null) {
        if (serverKey != config.serverStorageKey()) return
        val client = sessionFor(serverKey)?.client as? RootClipboardClient ?: run {
            Logger.warn(TAG, "downloadAndApplyContent: apiClient is null, skipping")
            return
        }
        val context = appContext ?: run {
            Logger.warn(TAG, "downloadAndApplyContent: context is null, skipping")
            return
        }
        Logger.info(TAG, "downloadAndApplyContent: start, type=${profile.type}, hash=${profile.hash}, hasData=${profile.hasData}, dataName=${profile.dataName}")

        var scratch: java.io.File? = null
        try {
            var downloadedFilePath: String? = null
            if (profile.hasData && profile.dataName != null) {
                val size = profile.size ?: 0
                if (size <= config.autoDownloadMaxSize) {
                    val name = profile.dataName!!
                    val directory = java.io.File(context.cacheDir, "SyncClipboardBridge")
                    val dest = rootDownloadDir(directory, profile).also { scratch = it }
                    val destPath = EngineStorage.resolveDownloadFile(dest, name).path
                    client.downloadClipboardFile(profile, destPath, config.autoDownloadMaxSize)
                    if (client !== apiClient || profile != lastRemoteProfile) {
                        dest.deleteRecursively()
                        return
                    }
                    directory.listFiles()?.filter { it.isDirectory && it.name.startsWith("root-") && it != dest }
                        ?.forEach { it.deleteRecursively() }
                    downloadedFilePath = destPath
                }
            }

            check(client === apiClient && serverKey == config.serverStorageKey()) { "Server changed during download" }
            if (profile != lastRemoteProfile) return
            val attachment = downloadedFilePath?.let { java.io.File(it) }
            val clipboardText = when {
                profile.type == ClipboardContentType.Text && !profile.hasData && profile.dataName.isNullOrBlank() -> profile.text
                profile.type == ClipboardContentType.Text &&
                    attachment != null && attachment.length() <= 256 * 1024L -> attachment.readText(Charsets.UTF_8)
                else -> null
            }
            lastRemoteHash = profile.hash ?: HashUtils.sha256(profile.text)
            if (ticket != null && (rootStatus?.delivery != ticket || client !== apiClient || profile != lastRemoteProfile ||
                    !config.enableAutoSync || !config.enableBackgroundDownload || powerPauseApplied)) return
            if (clipboardText != null) {
                synchronized(localDedupLock) { lastLocalHash = HashUtils.sha256(clipboardText) }
                if (!writeToClipboard(clipboardText) && ticket != null) return
            } else if (attachment != null) {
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
                if (client === apiClient) lastAcknowledged = ticket
            }
            lastRemoteFilePath = null
            received(profile, downloadedFilePath)
        } catch (e: CancellationException) {
            throw e
        } catch (e: RootNetworkException) {
            Logger.warn(TAG, "Root clipboard download failed", e)
        } catch (e: Exception) {
            Logger.error(TAG, "Download and apply failed")
        } finally {
            scratch?.deleteRecursively()
            scratch?.parentFile?.delete()
        }
    }

    @Synchronized
    private fun rebuildApiClient() {
        migration?.cancel()
        migration = null
        rootStatus = null
        rootReady = null
        serverError = null
        isConnected = false
        isPollingActive = false
        val server = config.servers.getOrNull(config.activeServerIndex)
        val previous = clientSession
        rootDownload?.second?.cancel()
        rootDownload = null
        lastAcknowledged = 0L
        val transport = rootNetworkTransport ?: RootNetworkTransport(context, scope) { pollWake.trySend(Unit) }
        rootNetworkTransport = transport
        clientSession = server?.let {
            ClientSession(config.serverStorageKey(), RootClipboardClient(it, transport, EngineStorage.uploadTempDir(context)))
        }
        previous?.client?.close()
    }

    override fun registerModeRoutes() {
        SyncClipboardBridge.routing(context) {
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

            onQuery(BridgeKeys.GET_DOWNLOADED_FILE) { reply(Bundle.EMPTY) }
            onQuery(BridgeKeys.GET_HISTORY_ATTACHMENT) {
                val serverKey = data.getString("serverKey")
                val itemId = data.getString("id")
                val session = sessionFor()
                val client = session?.client as? RootClipboardClient
                if (session == null || client == null || session.serverKey != serverKey || itemId == null) {
                    reply(Bundle.EMPTY)
                    return@onQuery
                }
                val item = archive(session.serverKey)?.get(itemId)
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
                reply(archive()?.page(Bundle().apply { putInt("limit", 1000) }) ?: Bundle.EMPTY)
            }
            onQuery(BridgeKeys.GET_HISTORY_PAGED) { reply(archive()?.page(data) ?: Bundle.EMPTY) }
            onQuery(BridgeKeys.FORCE_SYNC_HISTORY) {
                if (config.enableHistorySync && config.activeServer()?.type == ServerType.syncclipboard) {
                    // 异步化：立即回复"已开始"，后台执行增量同步，完成后广播通知
                    reply(Bundle().apply { putBoolean("started", true) })
                    scope.launch {
                        val store = archive()
                        if (store == null) {
                            notifyHistorySyncCompleted(false, 0, 0, "Module unavailable")
                            return@launch
                        }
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
            }

            onCommand(BridgeKeys.UPDATE_HISTORY_ITEM) { data ->
                val id = data.getString("id") ?: return@onCommand
                val action = data.getString("action") ?: "toggleStar"
                if (action == "toggleStar" || action == "togglePin") {
                    archive()?.let { it.command(action, id); notifyContentChanged(); return@onCommand }
                }
            }

            onCommand(BridgeKeys.CLEAR_HISTORY) {
                archive()?.let { it.command("clear"); notifyContentChanged(); return@onCommand }
            }
        }
    }

    override suspend fun testConnection(server: ServerConfig) {
        withTimeout(12_000L) {
            val transport = checkNotNull(rootNetworkTransport)
            RootClipboardClient(server, transport, EngineStorage.uploadTempDir(context)).use { it.testConnection() }
        }
    }
}
