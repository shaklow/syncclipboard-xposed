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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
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
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** SystemUI listens on a private rendezvous address. Only the root helper may serve requests. */
internal class RootNetworkTransport(
    private val context: Context,
    private val scope: CoroutineScope
) : Closeable {
    private val json = Json { ignoreUnknownKeys = true }
    private val exchanges = Mutex()
    private var endpoint: Endpoint? = null
    private var closed = false

    suspend fun exchange(
        operation: String, server: ServerConfig, profile: ProfileDto? = null, isOpen: () -> Boolean
    ): ProfileDto? =
        withContext(Dispatchers.IO) {
            exchanges.withLock {
                if (!isOpen()) throw RootNetworkException("Clipboard server changed")
                val target = Target(server.type, server.url, server.username, server.password)
                val frame = json.encodeToString(Request.serializer(), Request(operation, target, profile)).encodeToByteArray()
                if (frame.size > MAX_FRAME) throw RootNetworkException("Clipboard exceeds the root network transfer limit")
                val listener = synchronized(this@RootNetworkTransport) {
                    if (closed) throw RootNetworkException("Root network transport closed")
                    endpoint ?: try {
                        Endpoint(context, scope).also { endpoint = it }
                    } catch (e: Exception) {
                        throw RootNetworkException("Could not start root network IPC", e)
                    }
                }
                val socket = listener.connection()
                if (!isOpen()) throw RootNetworkException("Clipboard server changed")
                val response = try {
                    val output = DataOutputStream(socket.outputStream)
                    output.writeInt(frame.size)
                    output.write(frame)
                    output.flush()
                    val input = DataInputStream(socket.inputStream)
                    val length = input.readInt()
                    if (length !in 1..MAX_FRAME) throw IOException("Invalid root network frame")
                    val bytes = ByteArray(length)
                    input.readFully(bytes)
                    json.decodeFromString(Response.serializer(), bytes.decodeToString())
                } catch (e: Exception) {
                    listener.disconnect(socket)
                    throw RootNetworkException("Connection to the root network helper was interrupted", e)
                }
                response.error?.let { throw RootNetworkException(it) }
                response.profile
            }
        }

    @Synchronized
    override fun close() {
        closed = true
        endpoint?.close()
        endpoint = null
    }

    @Serializable
    private data class Target(val type: ServerType, val url: String, val username: String?, val password: String?)

    @Serializable
    private data class Request(val operation: String, val server: Target, val profile: ProfileDto?)

    @Serializable
    private data class Response(val profile: ProfileDto? = null, val error: String? = null)

    private class Endpoint(context: Context, scope: CoroutineScope) : Closeable {
        private val address = "syncclipboard.root.v1.${UUID.randomUUID().toString().replace("-", "")}"
        private val directory = context.createDeviceProtectedStorageContext().noBackupFilesDir
        private val rendezvous = AtomicFile(File(directory, "syncclipboard-root-network-v1"))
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
                        socket.soTimeout = 12_000
                        true
                    }.getOrDefault(false)
                    if (!trusted || pending.trySend(socket).isFailure) socket.closeQuietly()
                }
            } catch (_: IOException) {
                // Closing the listener wakes accept. The next request reports the helper as unavailable.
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
            socket.closeQuietly()
        }

        override fun close() {
            closed.set(true)
            rendezvous.delete()
            pending.cancel()
            acceptJob.cancel()
            runCatching { Os.shutdown(listener.fileDescriptor, OsConstants.SHUT_RDWR) }
            listener.closeQuietly()
            current.getAndSet(null)?.closeQuietly()
        }
    }

    private companion object {
        const val MAX_FRAME = 1 shl 20

        fun Closeable.closeQuietly() {
            runCatching { close() }
        }
    }
}

internal class RootNetworkException(message: String, cause: Throwable? = null) : IOException(message, cause)
