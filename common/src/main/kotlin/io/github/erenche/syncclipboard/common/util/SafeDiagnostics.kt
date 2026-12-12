package io.github.erenche.syncclipboard.common.util

/** 不输出异常中的响应正文、凭据和剪贴板内容。 */
object SafeDiagnostics {
    private val httpStatus = Regex("\\bHTTP\\s+([1-5]\\d{2})\\b", RegexOption.IGNORE_CASE)

    fun failure(error: Throwable): String {
        val status = httpStatus.find(error.message.orEmpty())?.groupValues?.get(1)
        return error.javaClass.simpleName + (status?.let { " (HTTP $it)" } ?: "")
    }

    private val privateField = Regex("""(?i)\b(authorization|bearer|password|passwd|token|secret|accesskey|username|account|url|uri|path|dataName|fileName|name|label|text|body|payload|clipboard|content|preview|hashes|hash|key)"?\s*[:=]\s*.*""")
    private val address = Regex("""(?i)(?:https?|wss?|content|file)://\S+|(?:^|\s)/(?:data|storage|sdcard)/.*""")
    private val bearer = Regex("""(?i)\bBearer\s+\S+""")
    private val digest = Regex("""(?i)\b[0-9a-f]{12,}\b""")
    private val sensitiveTail = Regex("""(?i)(File downloaded(?: from S3)?|File uploaded to S3|Remote file path restored|Auto saved (?:image to gallery|file to downloads)|Failed to download remote file|Failed to delete history file|Downloaded remote file|Reusing cached remote file|Reused engine-downloaded file):.*""")
    private val fault = Regex("""\b(DNS|TLS|TIMEOUT|NETWORK|REQUEST)\b""")

    fun redact(message: String): String = message.lineSequence().firstOrNull().orEmpty().take(512)
        .replace(bearer, "Bearer …").replace(privateField, "$1=…").replace(address, "…").replace(digest, "…")
        .replace(sensitiveTail, "$1: …")

    fun category(message: String): String = httpStatus.find(message)?.value?.uppercase()
        ?: fault.find(message)?.value ?: "REQUEST"

    fun category(error: Throwable): String {
        for (cause in generateSequence(error) { it.cause }.take(6)) {
            when (cause) {
                is java.net.UnknownHostException -> return "DNS"
                is javax.net.ssl.SSLException -> return "TLS"
                is java.net.SocketTimeoutException -> return "TIMEOUT"
                is java.net.ConnectException -> return "NETWORK"
            }
            val code = category(cause.message.orEmpty())
            if (code != "REQUEST") return code
        }
        return "REQUEST"
    }

    fun topic(tag: String, message: String): String {
        val text = "$tag $message".lowercase()
        return when {
            "histor" in text || "patch" in text || "cleanup" in text -> "History"
            "signalr" in text || "push" in text -> "Push"
            "upload" in text -> "Upload"
            "download" in text || "receive" in text || "fetch" in text -> "Download"
            "server" in text || "network" in text || "connect" in text -> "Network"
            else -> "System"
        }
    }
}
