package io.github.erenche.syncclipboard.xposed.api

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.system.Os
import android.system.OsConstants
import android.util.AtomicFile
import io.github.erenche.syncclipboard.common.model.ProfileDto
import io.github.erenche.syncclipboard.common.model.ServerConfig
import io.github.erenche.syncclipboard.common.model.ServerType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext

/** Root and SystemUI authenticate the peer UID before sending any data. */
internal class RootNetworkTransport(
    private val context: Context,
    private val scope: CoroutineScope,
    private val appLane: Boolean = false,
    private val onChange: () -> Unit
) : Closeable {
    private val metadata = Lane(if (appLane) "app-network" else "network", 12_000)
    private val files = Lane(if (appLane) "app-files" else "files", 25_000)
    private val engine = Lane(if (appLane) "app" else "engine", 3_000)
    private var closed = false

    suspend fun exchange(
        operation: String, server: ServerConfig, profile: ProfileDto? = null, isOpen: () -> Boolean
    ): ProfileDto? = metadata.exchange(
        Request(operation, server.toTarget(), profile, media = true, extended = true), isOpen
    ) { it.response().checked().profile }

    suspend fun history(
        server: ServerConfig, operation: String, profileId: String? = null,
        page: Int = 0, modifiedAfter: String? = null, types: Int = 0,
        payload: JsonElement? = null, file: File? = null, fileName: String? = null,
        dataHash: String? = null, isOpen: () -> Boolean
    ): JsonElement? {
        val request = Request(
            operation, server.toTarget(), extended = true, historyId = profileId, page = page,
            modifiedAfter = modifiedAfter, types = types, payload = payload, size = file?.length(),
            fileName = fileName, dataHash = dataHash
        )
        return if (file == null) {
            metadata.exchange(request, isOpen) { it.response().checked().payload }
        } else {
            sendFile(request, file, null, isOpen).payload
        }
    }

    suspend fun upload(
        server: ServerConfig,
        name: String,
        file: File,
        profile: ProfileDto?,
        progress: ((Long, Long) -> Unit)?,
        operation: String = "uploadFile",
        engineKey: String? = null,
        isOpen: () -> Boolean
    ) {
        val request = Request(operation, server.toTarget(), profile, media = true, fileName = name, size = file.length(), engineKey = engineKey)
        sendFile(request, file, progress, isOpen)
    }

    private suspend fun sendFile(
        request: Request, file: File, progress: ((Long, Long) -> Unit)?, isOpen: () -> Boolean
    ): Response {
        val total = checkNotNull(request.size)
        return files.exchange(request, isOpen) { wire ->
            wire.response().checked()
            var sent = 0L
            progress?.invoke(0, total)
            file.inputStream().use { source ->
                val buffer = ByteArray(CHUNK)
                while (sent < total) {
                    coroutineContext.ensureActive()
                    if (!isOpen()) throw IOException("Clipboard server changed")
                    val count = source.read(buffer, 0, minOf(total - sent, CHUNK.toLong()).toInt())
                    if (count < 0) throw IOException("Clipboard file changed during upload")
                    wire.output.write(buffer, 0, count)
                    sent += count
                    progress?.invoke(sent, total)
                }
            }
            wire.output.flush()
            wire.response().checked()
        }
    }

    suspend fun download(
        server: ServerConfig,
        name: String,
        path: String,
        maxSize: Long?,
        expectedHash: String?,
        progress: ((Float) -> Unit)?,
        isOpen: () -> Boolean,
        validate: (File) -> Unit = {}
    ): String = checkNotNull(receiveFile(
        Request("downloadFile", server.toTarget(), fileName = name, maxSize = maxSize), path, expectedHash, progress, isOpen, validate
    ))

    suspend fun downloadHistory(server: ServerConfig, profileId: String, path: String, isOpen: () -> Boolean): String? =
        receiveFile(Request("historyDownloadFile", server.toTarget(), historyId = profileId), path, null, null, isOpen)

    private suspend fun receiveFile(
        request: Request, path: String, expectedHash: String?, progress: ((Float) -> Unit)?, isOpen: () -> Boolean,
        validate: (File) -> Unit = {}
    ): String? = try {
        downloadToFile(path, validate) { destination ->
            files.exchange(request, isOpen) { wire ->
                val initial = wire.response().checked()
                if (initial.event == "missing") throw RemoteError(MISSING_FILE)
                val size = initial.size ?: throw IOException("Missing file transfer size")
                val hash = expectedHash ?: initial.dataHash
                val digest = hash?.let { MessageDigest.getInstance("SHA-256") }
                val maxSize = request.maxSize
                var received = 0L
                val buffer = ByteArray(CHUNK)
                progress?.invoke(0f)
                while (true) {
                    coroutineContext.ensureActive()
                    if (!isOpen()) throw IOException("Clipboard server changed")
                    val count = wire.input.readInt()
                    if (count == 0) break
                    if (count !in 1..CHUNK) throw IOException("Invalid clipboard file frame")
                    received += count
                    if ((size >= 0 && received > size) || (maxSize != null && received > maxSize)) {
                        throw IOException("Clipboard file exceeds the download size limit")
                    }
                    wire.input.readFully(buffer, 0, count)
                    destination.write(buffer, 0, count)
                    digest?.update(buffer, 0, count)
                    if (size > 0) progress?.invoke(received.toFloat() / size)
                }
                wire.response().checked()
                if (size >= 0 && received != size) throw IOException("Incomplete clipboard file")
                if (digest != null && !digest.digest().joinToString("") { "%02x".format(it) }.equals(hash, true)) {
                    throw IOException("Clipboard file hash mismatch")
                }
                progress?.invoke(1f)
            }
        }
    } catch (e: RootNetworkException) {
        if (e.message == MISSING_FILE) null else throw e
    }

    private var afterEvent = 0L
    private data class Applied(val server: ServerConfig, val key: String, val settings: RootEngineSettings, val session: Long)
    private var applied: Applied? = null
    private var events: Endpoint? = null
    private var watcher: Job? = null
    @Volatile var watching = false
        private set

    // Independent from the command lane: a waiting subscriber never blocks pause or uploads.
    @Synchronized
    private fun startWatcher() {
        if (closed || watcher?.isActive == true) return
        val listener = try {
            Endpoint(context, scope, "events", 45_000)
        } catch (_: Exception) {
            return // Keep short polling if the ROM rejects this socket.
        }
        events = listener
        watcher = scope.launch(Dispatchers.IO) {
            while (isActive) {
                var current: LocalSocket? = null
                try {
                    val socket = listener.connection()
                    current = socket
                    val wire = Wire(socket)
                    while (isActive) {
                        when (wire.response().event) {
                            "changed" -> {
                                watching = true
                                onChange()
                            }
                            "alive" -> Unit
                            else -> throw IOException("Unknown Root event")
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // The next command will resubmit configuration if the helper restarted.
                } finally {
                    current?.let(listener::disconnect)
                    val lost = watching
                    watching = false
                    if (lost && isActive) onChange()
                }
                delay(500)
            }
        }
    }

    // Serialized by SyncEngine.rootConfiguration. Cache only a successfully applied session.
    suspend fun configure(
        server: ServerConfig, key: String, settings: RootEngineSettings, isOpen: () -> Boolean
    ): RootEngineStatus {
        val cached = applied?.takeIf { it.key == key && it.settings == settings && it.server == server }
        applied = null
        val previous = io.github.erenche.syncclipboard.common.Prefs.loadLastRemoteProfile(context)
        val seed = previous?.hash?.takeIf {
            !previous.hasData || io.github.erenche.syncclipboard.common.Prefs.loadLastRemoteFilePath(context)?.let { path -> File(path).isFile } == true
        }
        val request = Request("engineSync", if (settings.enabled) server.toTarget() else null,
            engineKey = key, engine = settings, afterEvent = afterEvent, previous = seed)
        val state = engine.exchange(
            if (cached == null) request else Request("engineState", null, engineKey = key,
                session = cached.session, afterEvent = afterEvent), isOpen
        ) { wire ->
            var result = wire.response()
            if (cached != null && result.event == "configure") {
                if (!isOpen()) throw RootNetworkException("Clipboard server changed")
                wire.request(request)
                result = wire.response()
            }
            result.checked().engine ?: throw IOException("Missing Root sync state")
        }
        if (state.watch) startWatcher()
        if (state.session != 0L && settings.enabled) applied = Applied(server, key, settings, state.session)
        for (event in state.events) {
            if (event.id <= afterEvent) continue
            io.github.erenche.syncclipboard.common.util.Logger.root(event.at, event.action, event.failure)
            afterEvent = event.id
        }
        return state
    }

    suspend fun applyFromApp(server: ServerConfig?, key: String, settings: RootEngineSettings) {
        check(appLane)
        engine.exchange(Request("appApply", server?.takeIf { settings.enabled }?.toTarget(),
            engineKey = key, engine = settings), { !closed }) { it.response().checked() }
    }

    suspend fun local(key: String, payload: JsonElement, profile: ProfileDto? = null): JsonElement =
        engine.exchange(Request("local", null, profile, engineKey = key, payload = payload), { !closed }) {
            checkNotNull(it.response().checked().payload)
        }

    suspend fun importFile(key: String, hash: String, file: File) {
        sendFile(Request("cacheImport", null, engineKey = key, historyId = hash,
            size = file.length()), file, null) { !closed }
    }

    suspend fun readCache(key: String, hash: String, path: String, limit: Long?,
                          digest: String?, isOpen: () -> Boolean, validate: (File) -> Unit = {}): String? =
        receiveFile(Request("cacheRead", null, engineKey = key, historyId = hash, maxSize = limit),
            path, digest, null, isOpen, validate)

    suspend fun enqueue(server: ServerConfig, key: String, profile: ProfileDto, isOpen: () -> Boolean) {
        engine.exchange(Request("engineQueue", server.toTarget(), profile = profile, engineKey = key), isOpen) {
            it.response().checked()
        }
    }

    @Synchronized
    override fun close() {
        closed = true
        watcher?.cancel()
        events?.close()
        metadata.endpoint?.close()
        files.endpoint?.close()
        engine.endpoint?.close()
    }

    private fun ServerConfig.toTarget() = Target(type, url, username, password, region, bucketName, objectPrefix, usePathStyle)

    private inner class Lane(private val name: String, private val timeout: Int) {
        private val exchanges = Mutex()
        var endpoint: Endpoint? = null
            private set

        suspend fun <T> exchange(request: Request, isOpen: () -> Boolean, transfer: suspend (Wire) -> T): T =
            withContext(Dispatchers.IO) {
                exchanges.withLock {
                    if (!isOpen()) throw RootNetworkException("Clipboard server changed")
                    val listener = synchronized(this@RootNetworkTransport) {
                        if (closed) throw RootNetworkException("Root network transport closed")
                        endpoint ?: try {
                            Endpoint(context, scope, name, timeout).also { endpoint = it }
                        } catch (e: Exception) {
                            throw RootNetworkException("Could not start root network IPC", e)
                        }
                    }
                    val socket = listener.connection()
                    if (!isOpen()) throw RootNetworkException("Clipboard server changed")
                    try {
                        socket.soTimeout = if (request.operation == "historyQuery") 75_000 else timeout
                        val wire = Wire(socket)
                        wire.request(request)
                        transfer(wire)
                    } catch (e: RemoteError) {
                        // A complete error response leaves the socket aligned to the next frame.
                        throw RootNetworkException(e.message ?: "Root network request failed")
                    } catch (e: CancellationException) {
                        listener.disconnect(socket)
                        throw e
                    } catch (e: Exception) {
                        listener.disconnect(socket)
                        throw RootNetworkException("Root network transfer failed (${e.javaClass.simpleName})", e)
                    }
                }
            }
    }

    @Serializable
    private data class Target(
        val type: ServerType, val url: String, val username: String?, val password: String?,
        val region: String?, val bucketName: String?, val objectPrefix: String?, val forcePathStyle: Boolean
    )

    @Serializable
    private data class Request(
        val operation: String, val server: Target?, val profile: ProfileDto? = null, val media: Boolean = false,
        val extended: Boolean = false,
        val fileName: String? = null, val size: Long? = null, val maxSize: Long? = null,
        val historyId: String? = null, val page: Int = 0, val modifiedAfter: String? = null,
        val types: Int = 0, val payload: JsonElement? = null, val dataHash: String? = null,
        val engineKey: String? = null, val engine: RootEngineSettings? = null, val afterEvent: Long = 0,
        val session: Long = 0, val previous: String? = null
    )

    @Serializable
    private data class Response(
        val profile: ProfileDto? = null, val error: String? = null, val size: Long? = null, val event: String? = null,
        val payload: JsonElement? = null, val dataHash: String? = null,
        val engine: RootEngineStatus? = null
    ) {
        fun checked(): Response {
            error?.let { throw RemoteError(it) }
            return this
        }
    }

    private class RemoteError(message: String) : IOException(message)

    private class Wire(socket: LocalSocket) {
        val output = DataOutputStream(socket.outputStream)
        val input = DataInputStream(socket.inputStream)

        fun request(request: Request) {
            val frame = json.encodeToString(Request.serializer(), request).encodeToByteArray()
            if (frame.size > MAX_FRAME) throw IOException("Clipboard exceeds the root network transfer limit")
            output.writeInt(frame.size)
            output.write(frame)
            output.flush()
        }

        fun response(): Response {
            val length = input.readInt()
            if (length !in 1..MAX_FRAME) throw IOException("Invalid root network frame")
            val bytes = ByteArray(length)
            input.readFully(bytes)
            return json.decodeFromString(Response.serializer(), bytes.decodeToString())
        }
    }

    internal class Endpoint(context: Context, scope: CoroutineScope, lane: String, timeout: Int) : Closeable {
        private val address = "syncclipboard.root.v1.${UUID.randomUUID().toString().replace("-", "")}"
        private val directory = context.createDeviceProtectedStorageContext().noBackupFilesDir
        private val rendezvous = AtomicFile(File(directory, "syncclipboard-root-${lane}-v1"))
        private val listener = LocalServerSocket(address)
        private val pending = Channel<LocalSocket>(Channel.CONFLATED) { it.closeQuietly() }
        private val current = AtomicReference<LocalSocket?>(null)
        private val closed = AtomicBoolean()

        init {
            try {
                val output = rendezvous.startWrite()
                try {
                    output.write(address.encodeToByteArray())
                    rendezvous.finishWrite(output)
                } catch (e: Exception) {
                    rendezvous.failWrite(output)
                    throw e
                }
            } catch (e: Exception) {
                listener.closeQuietly()
                throw e
            }
        }

        private val acceptJob = scope.launch(Dispatchers.IO) {
            try {
                while (true) {
                    val socket = listener.accept()
                    val trusted = runCatching {
                        if (socket.peerCredentials.uid != 0) return@runCatching false
                        socket.soTimeout = timeout
                        true
                    }.getOrDefault(false)
                    if (!trusted || pending.trySend(socket).isFailure) socket.closeQuietly()
                }
            } catch (_: IOException) {
                // Closing the listener wakes accept.
            } finally {
                pending.close()
            }
        }

        suspend fun connection(): LocalSocket {
            val available = pending.tryReceive().getOrNull() ?: current.get()?.let { return it }
                ?: withTimeoutOrNull(3_000L) { pending.receiveCatching().getOrNull() }
                ?: throw RootNetworkException("Root network helper is unavailable")
            current.getAndSet(available)?.closeQuietly()
            if (closed.get()) {
                disconnect(available)
                throw RootNetworkException("Root network transport closed")
            }
            return available
        }

        fun disconnect(socket: LocalSocket) {
            current.compareAndSet(socket, null)
            shutdown(socket)
        }

        override fun close() {
            closed.set(true)
            rendezvous.delete()
            pending.cancel()
            acceptJob.cancel()
            runCatching { Os.shutdown(listener.fileDescriptor, OsConstants.SHUT_RDWR) }
            listener.closeQuietly()
            current.getAndSet(null)?.let(::shutdown)
        }

        private fun shutdown(socket: LocalSocket) {
            runCatching { Os.shutdown(socket.fileDescriptor, OsConstants.SHUT_RDWR) }
            socket.closeQuietly()
        }
    }

    private companion object {
        const val MAX_FRAME = 1 shl 20
        const val CHUNK = 64 * 1024
        const val MISSING_FILE = "History attachment missing"
        val json = Json { ignoreUnknownKeys = true }

        fun Closeable.closeQuietly() {
            runCatching { close() }
        }
    }
}

@Serializable
internal data class RootEngineSettings(val enabled: Boolean, val upload: Boolean, val push: Boolean, val interval: Long, val history: Boolean = false,
    val native: Boolean = false, val download: Boolean = false, val limit: Long = 0,
    val maxItems: Int = 1000, val revision: Long = 0, val policy: Boolean = false)

@Serializable
internal data class RootEngineStatus(
    val native: Boolean = false, val ready: String? = null, val delivery: Long? = null, val downloadError: String? = null,
    val busy: Boolean = false, val historyRun: Long = 0, val historyAt: Long = 0,
    val fetched: Int = 0, val problem: String? = null, val deletes: Int = 0,
    val watch: Boolean = false, val session: Long = 0,
    val version: String? = null, val pending: Int? = null, val uploadedAt: Long = 0,
    val uploadedHash: String? = null, val failure: String? = null, val uploadFailure: String? = null,
    val events: List<RootEvent> = emptyList(),
    val connected: Boolean, val pushConnected: Boolean, val profile: ProfileDto? = null, val historyChanged: Long = 0
)

@Serializable
internal data class RootEvent(val id: Long, val at: Long, val action: String, val failure: String? = null)

internal class RootNetworkException(message: String, cause: Throwable? = null) : IOException(message, cause)
