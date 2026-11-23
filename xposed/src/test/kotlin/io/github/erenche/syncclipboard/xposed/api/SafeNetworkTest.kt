package io.github.erenche.syncclipboard.xposed.api

import io.github.erenche.syncclipboard.common.util.Logger
import okhttp3.Call
import okhttp3.Connection
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class SafeNetworkTest {

    @Before
    fun disableAndroidLogging() {
        Logger.enabled = false
    }

    private fun dns(lookup: (String) -> List<InetAddress>): Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> = lookup(hostname)
    }

    @Test
    fun dnsPermissionFailureBecomesUnknownHostException() {
        val blocked = AtomicBoolean(false)
        val guard = SafeNetwork.GuardedDns(
            delegate = dns { throw SecurityException("Permission denied (missing INTERNET permission?)") },
            onBlocked = { _, _ -> blocked.set(true) }
        )

        val error = assertThrows(UnknownHostException::class.java) { guard.lookup("example.test") }

        assertTrue(blocked.get())
        assertTrue(error.cause is SecurityException)
    }

    @Test
    fun dnsSuccessIsPassedThrough() {
        val addresses = listOf(InetAddress.getLoopbackAddress())
        var blocked = false
        val guard = SafeNetwork.GuardedDns(
            delegate = dns { addresses },
            onBlocked = { _, _ -> blocked = true }
        )

        assertSame(addresses, guard.lookup("example.test"))
        assertFalse(blocked)
    }

    @Test
    fun dnsOtherFailuresAreNotRewrapped() {
        val original = UnknownHostException("no such host")
        val guard = SafeNetwork.GuardedDns(
            delegate = dns { throw original },
            onBlocked = { _, _ -> throw AssertionError("must not report a permission failure") }
        )

        assertSame(original, assertThrows(UnknownHostException::class.java) { guard.lookup("example.test") })
    }

    @Test
    fun interceptorConvertsSecurityExceptionToIoException() {
        val chain = FakeChain { throw SecurityException("denied") }

        val error = assertThrows(IOException::class.java) {
            SafeNetwork.PermissionFailureInterceptor.intercept(chain)
        }

        assertTrue(error.cause is SecurityException)
    }

    @Test
    fun threadGuardContainsSecurityException() {
        val seen = AtomicReference<SecurityException>()
        val runnable = SafeNetwork.GuardedRunnable(
            delegate = Runnable { throw SecurityException("denied") },
            onBlocked = { _, error -> seen.set(error) }
        )

        runnable.run()

        assertEquals("denied", seen.get()?.message)
    }

    @Test
    fun threadGuardStillPropagatesOtherFailures() {
        val runnable = SafeNetwork.GuardedRunnable(
            delegate = Runnable { throw IllegalStateException("real bug") },
            onBlocked = { _, _ -> throw AssertionError("must not swallow non-permission failures") }
        )

        assertThrows(IllegalStateException::class.java) { runnable.run() }
    }

    @Test
    fun dispatcherThreadsAreNamedAndGuarded() {
        val threads = SafeNetwork.GuardedThreadFactory("OkHttp Dispatcher", onBlocked = { _, _ -> }).let {
            listOf(it.newThread {}, it.newThread {})
        }

        assertEquals("OkHttp Dispatcher-1", threads[0].name)
        assertEquals("OkHttp Dispatcher-2", threads[1].name)
    }

    @Test
    fun okHttpBuilderReceivesGuard() {
        val client = OkHttpClient.Builder().applySystemUiNetworkGuard().build()

        assertTrue(client.dns is SafeNetwork.GuardedDns)
        assertTrue(client.interceptors.contains(SafeNetwork.PermissionFailureInterceptor))
    }

    /** 仅覆盖拦截器所需的最小 Chain；其余方法不会被权限兜底调用。 */
    private class FakeChain(private val response: () -> Response) : Interceptor.Chain {
        override fun request(): Request = Request.Builder().url("http://example.test/").build()
        override fun proceed(request: Request): Response = response()
        override fun connection(): Connection? = null
        override fun call(): Call = throw UnsupportedOperationException()
        override fun connectTimeoutMillis(): Int = 0
        override fun withConnectTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
        override fun readTimeoutMillis(): Int = 0
        override fun withReadTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
        override fun writeTimeoutMillis(): Int = 0
        override fun withWriteTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
    }
}
