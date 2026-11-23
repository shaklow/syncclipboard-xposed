package io.github.erenche.syncclipboard.xposed.api

import io.github.erenche.syncclipboard.common.util.Logger
import io.ktor.client.engine.okhttp.OkHttpConfig
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * SystemUI 缺 INTERNET 权限时的网络兜底。
 *
 * 背景：部分 ROM 的 SystemUI manifest 未声明 INTERNET。权限补齐失败时，
 * `InetAddress.getAllByName` 会抛 `SecurityException`。OkHttp 的
 * `RealCall$AsyncCall.run` 只捕获 `IOException`，`SecurityException` 会击穿
 * Dispatcher 线程池，使 SystemUI 连续崩溃并触发 LSPosed 安全模式。
 *
 * 三道防线，均只处理 `SecurityException`，不吞掉其他异常：
 * 1. [SafeNetwork.GuardedDns]：DNS 阶段的 `SecurityException` 转成 `UnknownHostException`；
 * 2. [SafeNetwork.PermissionFailureInterceptor]：拦截器链上其他 `SecurityException` 转成
 *    `IOException`，让 AsyncCall 走正常的 `onFailure` 回调；
 * 3. [SafeNetwork.GuardedThreadFactory]：Dispatcher 线程最后兜底，避免漏网异常杀掉进程。
 */
internal object SafeNetwork {

    /** 把 DNS 解析的 SecurityException 转成 UnknownHostException（IOException 子类）。 */
    internal class GuardedDns(
        private val delegate: Dns = Dns.SYSTEM,
        private val onBlocked: (String, SecurityException) -> Unit = { host, cause ->
            reportSafeNetworkBlocked("dns:$host", cause)
        }
    ) : Dns {
        override fun lookup(hostname: String): List<InetAddress> = try {
            delegate.lookup(hostname)
        } catch (e: SecurityException) {
            onBlocked(hostname, e)
            throw UnknownHostException("DNS lookup blocked for $hostname").apply { initCause(e) }
        }
    }

    /** 应用层拦截器：链路上任何 SecurityException 都转成 IOException。 */
    internal object PermissionFailureInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response = try {
            chain.proceed(chain.request())
        } catch (e: SecurityException) {
            reportSafeNetworkBlocked("http:${chain.request().url.host}", e)
            throw IOException("Network access blocked: $SAFE_NETWORK_HINT", e)
        }
    }

    /** Dispatcher 线程兜底：未捕获的 SecurityException 只记录，不再杀掉 SystemUI。 */
    internal class GuardedThreadFactory(
        private val name: String,
        private val onBlocked: (Thread, SecurityException) -> Unit = { thread, cause ->
            reportSafeNetworkBlocked("thread:${thread.name}", cause)
        }
    ) : ThreadFactory {
        private val counter = AtomicInteger()

        override fun newThread(runnable: Runnable): Thread =
            Thread(GuardedRunnable(runnable, onBlocked), "$name-${counter.incrementAndGet()}")
    }

    internal class GuardedRunnable(
        private val delegate: Runnable,
        private val onBlocked: (Thread, SecurityException) -> Unit = { thread, cause ->
            reportSafeNetworkBlocked("thread:${thread.name}", cause)
        }
    ) : Runnable {
        override fun run() {
            try {
                delegate.run()
            } catch (e: SecurityException) {
                onBlocked(Thread.currentThread(), e)
            }
        }
    }
}

private const val SAFE_NETWORK_TAG = "SafeNetwork"
private const val SAFE_NETWORK_HINT = "missing INTERNET permission? (INTERNET hook not effective)"

/** 只在首次被拒绝时记录错误，避免轮询/重连反复刷屏。 */
private val safeNetworkBlockedLogged = AtomicBoolean(false)

private fun reportSafeNetworkBlocked(where: String, cause: SecurityException) {
    if (!safeNetworkBlockedLogged.compareAndSet(false, true)) return
    Logger.error(SAFE_NETWORK_TAG, "Network blocked at $where: $SAFE_NETWORK_HINT, cause=${cause.message}")
}

/**
 * 给 OkHttp 客户端加上 SystemUI 权限兜底。
 *
 * 注意：Ktor 会先 `builder.dispatcher(Dispatcher())` 再应用本配置，
 * 因此这里的 dispatcher 覆盖生效。
 */
internal fun OkHttpClient.Builder.applySystemUiNetworkGuard(): OkHttpClient.Builder = apply {
    dns(SafeNetwork.GuardedDns())
    addInterceptor(SafeNetwork.PermissionFailureInterceptor)
    dispatcher(
        Dispatcher(
            Executors.newCachedThreadPool(
                SafeNetwork.GuardedThreadFactory("OkHttp Dispatcher")
            )
        )
    )
}

/** 在 Ktor `engine { }` 块中调用，为 OkHttp 引擎安装权限兜底。 */
internal fun OkHttpConfig.useSystemUiSafeNetwork() {
    config {
        applySystemUiNetworkGuard()
    }
}
