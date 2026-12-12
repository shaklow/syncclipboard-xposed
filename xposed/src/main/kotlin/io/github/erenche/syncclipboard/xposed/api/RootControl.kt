package io.github.erenche.syncclipboard.xposed.api

import android.content.Context
import android.os.Bundle
import android.system.Os
import android.util.AtomicFile
import io.github.erenche.syncclipboard.common.Prefs
import io.github.erenche.syncclipboard.common.model.*
import kotlinx.coroutines.*
import java.io.File
import java.security.SecureRandom

/** App-only authenticated channel. The daemon never accepts an arbitrary UID or file path. */
object RootControl {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var connection: RootNetworkTransport? = null

    @Synchronized private fun connect(context: Context): RootNetworkTransport =
        connection ?: RootNetworkTransport(context.applicationContext, scope, appLane = true) {}
            .also { connection = it }

    private fun key(context: Context) = File(context.noBackupFilesDir, "root-engine.key")

    private fun ensureKey(context: Context) {
        val file = key(context)
        if (file.length() == 32L) return
        val writer = AtomicFile(file)
        val out = writer.startWrite()
        try {
            Os.fchmod(out.fd, 384) // 0600
            out.write(ByteArray(32).also { SecureRandom().nextBytes(it) })
            writer.finishWrite(out)
        } catch (e: Exception) {
            writer.failWrite(out)
            throw e
        }
    }

    suspend fun apply(context: Context, config: AppConfig, revision: Long) = withContext(Dispatchers.IO) {
        if (!config.useRootNetworkModule && !key(context).exists()) return@withContext
        if (config.useRootNetworkModule) ensureKey(context)
        val server = config.activeServer()
        val enabled = config.useRootNetworkModule && config.enableAutoSync && server != null
        val settings = RootEngineSettings(enabled, config.enableBackgroundUpload, config.enableSignalRPush,
            if (config.pollingIntervalSec > 0) config.pollingIntervalSec * 1000L else config.remotePollingInterval,
            config.enableHistorySync, true, config.enableBackgroundDownload, config.autoDownloadMaxSize,
            config.maxHistoryItems, revision, config.needsDevicePolicy())
        connect(context).applyFromApp(server, config.serverStorageKey(), settings, config.useRootNetworkModule)
        if (!config.useRootNetworkModule) {
            connection?.close()
            connection = null
            key(context).delete()
        }
    }

    suspend fun test(context: Context, server: ServerConfig) {
        RootClipboardClient(server, connect(context), context.cacheDir, appClient = true).use { it.testConnection() }
    }

    suspend fun client(context: Context, config: AppConfig): SyncClipboardApi? {
        if (!config.useRootNetworkModule) return null
        val server = config.activeServer() ?: return null
        val transport = connect(context)
        return try {
            RootArchive(transport, config.serverStorageKey()).imported()
            RootClipboardClient(server, transport, context.cacheDir, appClient = true)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }
    }

    suspend fun preview(context: Context, config: AppConfig, profile: ProfileDto, file: File): File? {
        val client = client(context, config) as? RootClipboardClient ?: return null
        client.use { it.downloadClipboardFile(profile, file.path, config.autoDownloadMaxSize) }
        return file
    }

    private suspend fun archive(context: Context): RootArchive? {
        val config = Prefs.loadConfig(context)
        if (!config.useRootNetworkModule || config.activeServer() == null || connection == null) return null
        return RootArchive(connect(context), config.serverStorageKey()).takeIf { it.imported() }
    }

    suspend fun overview(context: Context): SyncOverview? = withContext(Dispatchers.IO) {
        val config = Prefs.loadConfig(context)
        val server = config.activeServer() ?: return@withContext null
        if (!config.useRootNetworkModule) return@withContext null
        val data = RootArchive(connect(context), server.storageKey()).command("status")
        val state = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
            .decodeFromJsonElement(RootEngineStatus.serializer(), data)
        val official = server.type == ServerType.syncclipboard
        SyncOverview(
            running = state.session != 0L || !config.enableAutoSync, enabled = config.enableAutoSync,
            configured = true, online = state.failure != "NETWORK", mobilePaused = false, screenPaused = false,
            batteryPaused = false, root = true, rootReady = true, rootVersion = state.version,
            connected = state.connected, pushEnabled = official && config.enableSignalRPush,
            pushConnected = state.pushConnected, error = state.failure ?: state.downloadError,
            uploadError = state.uploadFailure, exhausted = false, historyEnabled = official && config.enableHistorySync,
            historyBusy = state.busy, historyError = state.problem, pendingUploads = state.pending?.takeIf { it >= 0 },
            pendingDeletes = if (official) state.deletes else null, uploadedAt = state.uploadedAt,
            receivedAt = 0, historyAt = state.historyAt
        )
    }

    suspend fun history(context: Context, args: Bundle): Bundle? = try {
        withContext(Dispatchers.IO) { archive(context)?.page(args) }
    } catch (e: CancellationException) { throw e } catch (_: Exception) { null }

    suspend fun edit(context: Context, action: String, id: String): Boolean = withContext(Dispatchers.IO) {
        val store = try { archive(context) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        if (store == null) return@withContext false
        // A lost acknowledgement must never turn one toggle into two.
        store.command(action, id)
        true
    }
}

internal fun AppConfig.needsDevicePolicy() = stopPollingOnBatterySaver || stopPollingOnScreenOff ||
    disconnectOnMobileData || screenOffDisconnectDelaySec > 0
