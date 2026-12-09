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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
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
    private val scope: CoroutineScope
) : Closeable {
    private val metadata = Lane("network", 12_000)
    private val files = Lane("files", 25_000)
    private var closed = false

    suspend fun exchange(
        operation: String, server: ServerConfig, profile: ProfileDto? = null, isOpen: () -> Boolean
    ): ProfileDto? = metadata.exchange(
        Request(operation, server.toTarget(), profile, media = true), isOpen
    ) { it.response().checked().profile }

    suspend fun upload(
        server: ServerConfig,
        name: String,
        file: File,
        profile: ProfileDto?,
        progress: ((Long, Long) -> Unit)?,
        isOpen: () -> Boolean
    ) {
        val total = profile?.size ?: file.length()
        val request = Request("uploadFile", server.toTarget(), profile, media = true, fileName = name, size = total)
        files.exchange(request, isOpen) { wire ->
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
        isOpen: () -> Boolean
    ): String = downloadToFile(path) { destination ->
        files.exchange(Request("downloadFile", server.toTarget(), fileName = name, maxSize = maxSize), isOpen) { wire ->
            val size = wire.response().checked().size ?: throw IOException("Missing file transfer size")
            val digest = expectedHash?.let { MessageDigest.getInstance("SHA-256") }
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
            if (digest != null && !digest.digest().joinToString("") { "%02x".format(it) }.equals(expectedHash, true)) {
                throw IOException("Clipboard file hash mismatch")
            }
            progress?.invoke(1f)
        }
    }

    @Synchronized
    fun pushEndpoint(): Endpoint {
        if (closed) throw RootNetworkException("Root network transport closed")
        return Endpoint(context, scope, "push", 0)
    }

    suspend fun subscribe(endpoint: Endpoint, server: ServerConfig, event: (String) -> Unit) {
        withContext(Dispatchers.IO) {
            val socket = endpoint.connection()
            try {
                val wire = Wire(socket)
                wire.request(Request("subscribe", server.toTarget()))
                while (true) {
                    coroutineContext.ensureActive()
                    val message = wire.response().checked()
                    message.event?.let(event)
                }
            } finally {
                endpoint.disconnect(socket)
            }
        }
    }

    @Synchronized
    override fun close() {
        closed = true
        metadata.endpoint?.close()
        files.endpoint?.close()
    }

    private fun ServerConfig.toTarget() = Target(type, url, username, password, region, bucketName, objectPrefix, forcePathStyle)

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
        val operation: String, val server: Target, val profile: ProfileDto? = null, val media: Boolean = false,
        val fileName: String? = null, val size: Long? = null, val maxSize: Long? = null
    )

    @Serializable
    private data class Response(
        val profile: ProfileDto? = null, val error: String? = null, val size: Long? = null, val event: String? = null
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
        val json = Json { ignoreUnknownKeys = true }

        fun Closeable.closeQuietly() {
            runCatching { close() }
        }
    }
}

internal class RootNetworkException(message: String, cause: Throwable? = null) : IOException(message, cause)
