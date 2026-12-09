package io.github.erenche.syncclipboard.xposed.api

import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.get
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Dispatcher
import okhttp3.Dns
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class AndroidHttpClientTest {
    @Test fun deniedDnsLookupFailsWithoutThrowingFromHttpDispatcher() = runBlocking {
        assertDeniedNetworkAccess { it.get("https://clipboard.test/SyncClipboard.json") }
    }

    @Test fun deniedDnsLookupFailsWithoutThrowingFromWebSocketDispatcher() = runBlocking {
        assertDeniedNetworkAccess { it.webSocket(urlString = "wss://clipboard.test/SyncClipboardHub") {} }
    }

    private suspend fun assertDeniedNetworkAccess(request: suspend (HttpClient) -> Unit) {
        val denied = SecurityException("Permission denied")
        val uncaught = ConcurrentLinkedQueue<Throwable>()
        val threads = ConcurrentLinkedQueue<Thread>()
        val executor = Executors.newSingleThreadExecutor { task ->
            Thread(task, "OkHttp permission test").apply {
                isDaemon = true
                uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error -> uncaught.add(error) }
                threads.add(this)
            }
        }
        val client = androidHttpClient {
            install(WebSockets)
            engine {
                config {
                    dispatcher(Dispatcher(executor))
                    dns(object : Dns {
                        override fun lookup(hostname: String): List<InetAddress> = throw denied
                    })
                }
            }
        }

        val failure = try {
            runCatching { withTimeout(5_000L) { request(client) } }.exceptionOrNull()
        } finally {
            client.close()
            executor.shutdown()
            assertTrue("OkHttp executor did not terminate", executor.awaitTermination(5, TimeUnit.SECONDS))
            threads.forEach { it.join(1_000L) }
        }

        assertTrue("Uncaught exception on the OkHttp worker: $uncaught", uncaught.isEmpty())
        assertTrue("Expected NetworkAccessDeniedException, got $failure", failure is NetworkAccessDeniedException)
        assertSame(denied, failure!!.cause)
    }
}
