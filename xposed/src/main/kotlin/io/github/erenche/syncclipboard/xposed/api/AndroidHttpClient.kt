package io.github.erenche.syncclipboard.xposed.api

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.engine.okhttp.OkHttpConfig
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException

internal fun androidHttpClient(configure: HttpClientConfig<OkHttpConfig>.() -> Unit = {}): HttpClient =
    HttpClient(OkHttp) {
        engine {
            config { addInterceptor(NetworkPermissionInterceptor) }
        }
        configure()
    }

private object NetworkPermissionInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response = try {
        chain.proceed(chain.request())
    } catch (e: SecurityException) {
        // OkHttp reports IOExceptions through onFailure. Other exceptions escape its dispatcher.
        // Android can throw SecurityException during DNS lookup or socket creation.
        throw NetworkAccessDeniedException(e)
    }
}

internal class NetworkAccessDeniedException(cause: SecurityException) :
    IOException("Android denied network access", cause)
