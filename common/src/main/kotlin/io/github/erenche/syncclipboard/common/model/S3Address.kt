package io.github.erenche.syncclipboard.common.model

import java.net.URI
import java.net.URLEncoder
import java.util.Locale

/** The same authority, escaped path and sorted query must be used for SigV4 and HTTP. */
data class S3Address(val host: String, val path: String, val query: String, val url: String)

private fun escape(value: String) = URLEncoder.encode(value, "UTF-8")
    .replace("+", "%20").replace("*", "%2A").replace("%7E", "~")

/** An empty key is a ListObjectsV2 probe. Its prefix belongs only in the query. */
fun s3Address(endpoint: String?, region: String, bucket: String, prefix: String?,
              forcePathStyle: Boolean, key: String): S3Address {
    val domain = if (region.startsWith("cn-")) "amazonaws.com.cn" else "amazonaws.com"
    val base = URI(endpoint.orEmpty().trim().ifEmpty { "https://s3.$region.$domain" })
    val scheme = base.scheme?.lowercase(Locale.ROOT)
    require((scheme == "https" || scheme == "http") && base.userInfo == null &&
        base.query == null && base.fragment == null && !base.host.isNullOrEmpty()) { "Invalid S3 endpoint" }
    require(bucket.matches(Regex("[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]"))) { "Invalid S3 bucket" }
    val hostname = base.host.lowercase(Locale.ROOT)
    val ip = ':' in hostname || hostname.split('.').let { parts ->
        parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 }
    }
    val pathStyle = forcePathStyle || ip || (scheme == "https" && '.' in bucket)
    val port = if (base.port > 0) ":${base.port}" else ""
    val host = (if (pathStyle) "" else "$bucket.") + hostname + port
    val normalized = prefix.orEmpty().replace('\\', '/').trim('/')
    val rawPath = buildString {
        append(base.path.trimEnd('/'))
        if (pathStyle) append("/$bucket")
        if (key.isNotEmpty()) {
            if (normalized.isNotEmpty()) append("/$normalized")
            append('/').append(key.replace('\\', '/').trim('/'))
        }
    }
    val path = rawPath.ifEmpty { "/" }.split('/').joinToString("/") { escape(it) }
    val query = if (key.isNotEmpty()) "" else "list-type=2&max-keys=1" +
        if (normalized.isEmpty()) "" else "&prefix=${escape(normalized)}"
    val url = "$scheme://$host$path" + if (query.isEmpty()) "" else "?$query"
    return S3Address(host, path, query, url)
}
