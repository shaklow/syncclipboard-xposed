package io.github.erenche.syncclipboard.xposed.api

import io.github.erenche.syncclipboard.common.model.ServerConfig
import io.github.erenche.syncclipboard.common.util.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal interface ClipboardPush {
    fun start()
    fun stop()
    fun dispose()
}

internal class RootSignalRClient(
    private val scope: CoroutineScope,
    private val transport: RootNetworkTransport,
    private val server: ServerConfig,
    private val onConnected: (Boolean) -> Unit,
    private val onChanged: () -> Unit
) : ClipboardPush {
    private var endpoint: RootNetworkTransport.Endpoint? = null
    private var subscription: Job? = null
    private var connected = false

    @Synchronized
    override fun start() {
        if (subscription?.isActive == true) return
        val listener = try {
            transport.pushEndpoint()
        } catch (_: Exception) {
            Logger.warn("RootSignalRClient", "Could not start Root SignalR IPC")
            return
        }
        endpoint = listener
        subscription = scope.launch {
            var retry = 2_000L
            while (isActive) {
                try {
                    transport.subscribe(listener, server) { event ->
                        synchronized(this@RootSignalRClient) {
                            if (endpoint !== listener) return@subscribe
                            when (event) {
                                "connected" -> updateConnected(true)
                                "changed" -> onChanged()
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    Logger.debug("RootSignalRClient", "Root SignalR disconnected; retrying")
                } finally {
                    synchronized(this@RootSignalRClient) {
                        if (endpoint === listener) {
                            if (connected) retry = 2_000L
                            updateConnected(false)
                        }
                    }
                }
                delay(retry)
                retry = (retry * 2).coerceAtMost(60_000L)
            }
        }
    }

    @Synchronized
    override fun stop() {
        endpoint?.close()
        endpoint = null
        subscription?.cancel()
        subscription = null
        updateConnected(false)
    }

    override fun dispose() = stop()

    private fun updateConnected(value: Boolean) {
        if (connected == value) return
        connected = value
        onConnected(value)
    }
}
