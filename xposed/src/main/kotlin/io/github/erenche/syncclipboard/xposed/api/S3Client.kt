package io.github.erenche.syncclipboard.xposed.api

import io.github.erenche.syncclipboard.common.model.ClipboardContent
import io.github.erenche.syncclipboard.common.model.ClipboardContentType
import io.github.erenche.syncclipboard.common.model.HistoryRecordDto
import io.github.erenche.syncclipboard.common.model.HistoryRecordUpdateDto
import io.github.erenche.syncclipboard.common.model.HistoryStatisticsDto
import io.github.erenche.syncclipboard.common.model.ProfileDto
import io.github.erenche.syncclipboard.common.util.HashUtils
import io.github.erenche.syncclipboard.common.util.Logger
import kotlinx.coroutines.cancel
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpMethod
import io.ktor.http.isSuccess
import kotlinx.serialization.json.Json
import java.io.File
import io.github.erenche.syncclipboard.common.model.s3Address
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * S3 兼容存储客户端 — 通过 S3 REST API 操作对象。
 *
 * 端口自 C# S3Adapter.cs，使用 AWS Signature Version 4 对请求签名。
 * 与 SyncClipboard 服务端/桌面端使用的路径一致：
 * - 剪贴板配置文件: SyncClipboard.json
 * - 文件目录: file/
 */
class S3Client(
    private val serviceUrl: String? = null,
    private val region: String,
    private val bucketName: String,
    private val objectPrefix: String? = null,
    private val forcePathStyle: Boolean = false,
    private val accessKeyId: String,
    private val secretAccessKey: String
) : SyncClipboardApi {

    companion object {
        private const val TAG = "S3Client"
        private const val CLIPBOARD_KEY = "SyncClipboard.json"
        private const val FILE_FOLDER = "file"
        private const val SERVICE = "s3"
        private const val ALGORITHM = "AWS4-HMAC-SHA256"
        /** 使用未签名 payload，避免大文件双重读取，与 C# DisablePayloadSigning 一致 */
        private const val UNSIGNED_PAYLOAD = "UNSIGNED-PAYLOAD"
    }

    private val client = androidHttpClient()

    private val json = Json { ignoreUnknownKeys = true; prettyPrint = false }

    override fun close() {
        client.coroutineContext.cancel()
        client.close()
    }

    // ─── SigV4 签名工具 ──────────────────────────────────────

    private fun hmacSha256(key: ByteArray, data: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data.toByteArray(Charsets.UTF_8))
    }

    private fun sha256Hex(data: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        return digest.digest(data).joinToString("") { "%02x".format(it) }
    }

    private fun signingKey(dateStamp: String): ByteArray {
        val kSecret = ("AWS4" + secretAccessKey).toByteArray(Charsets.UTF_8)
        val kDate = hmacSha256(kSecret, dateStamp)
        val kRegion = hmacSha256(kDate, region)
        val kService = hmacSha256(kRegion, SERVICE)
        return hmacSha256(kService, "aws4_request")
    }

    /**
     * 构建 S3 SigV4 签名并发送请求。
     */
    private suspend fun sendSignedRequest(
        method: HttpMethod,
        objectKey: String,
        body: Any? = null,
        contentType: String? = null
    ): HttpResponse {
        val (hostHeader, canonicalPath, canonicalQueryString, url) =
            s3Address(serviceUrl, region, bucketName, objectPrefix, forcePathStyle, objectKey)

        // 时间戳
        val now = Date()
        val amzDate = SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(now)
        val dateStamp = amzDate.substring(0, 8)

        // 构建头部（小写键名）
        val headers = mutableMapOf(
            "host" to hostHeader,
            "x-amz-content-sha256" to UNSIGNED_PAYLOAD,
            "x-amz-date" to amzDate
        )
        contentType?.let { headers["content-type"] = it }

        // 规范化头部
        val canonicalHeaders = headers.entries.sortedBy { it.key }
            .joinToString("") { "${it.key}:${it.value.trim()}\n" }
        val signedHeaders = headers.keys.sorted().joinToString(";")

        // Canonical Request
        val canonicalRequest = buildString {
            append(method.value).append('\n')
            append(canonicalPath).append('\n')
            append(canonicalQueryString).append('\n')
            append(canonicalHeaders).append('\n')
            append(signedHeaders).append('\n')
            append(UNSIGNED_PAYLOAD)
        }

        // String to Sign
        val credentialScope = "$dateStamp/$region/$SERVICE/aws4_request"
        val stringToSign = buildString {
            append(ALGORITHM).append('\n')
            append(amzDate).append('\n')
            append(credentialScope).append('\n')
            append(sha256Hex(canonicalRequest.toByteArray(Charsets.UTF_8)))
        }

        // 计算签名
        val signingKey = signingKey(dateStamp)
        val signature = hmacSha256(signingKey, stringToSign)
            .joinToString("") { "%02x".format(it) }

        // Authorization header
        val authorization = "$ALGORITHM " +
            "Credential=$accessKeyId/$credentialScope, " +
            "SignedHeaders=$signedHeaders, " +
            "Signature=$signature"

        Logger.debug(TAG, "S3 request: $method")

        return client.request(url) {
            this.method = method
            header("x-amz-date", amzDate)
            header("x-amz-content-sha256", UNSIGNED_PAYLOAD)
            header("Authorization", authorization)
            contentType?.let { header("Content-Type", it) }
            if (body != null) {
                setBody(body)
            }
        }
    }

    // ─── SyncClipboardApi 实现 ───────────────────────────────

    override suspend fun getClipboard(): ProfileDto? {
        val response = sendSignedRequest(HttpMethod.Get, CLIPBOARD_KEY)
        if (response.status.value == 404) {
            Logger.debug(TAG, "Clipboard object not found (404), returning null")
            return null
        }
        if (!response.status.isSuccess()) {
            throw java.io.IOException("HTTP ${response.status.value}")
        }
        val body = response.bodyAsText()
        return json.decodeFromString(ProfileDto.serializer(), body)
    }

    override suspend fun putClipboard(profile: ProfileDto) {
        val body = json.encodeToString(ProfileDto.serializer(), profile)
            .toByteArray(Charsets.UTF_8)
        val response = sendSignedRequest(
            method = HttpMethod.Put,
            objectKey = CLIPBOARD_KEY,
            body = body,
            contentType = "application/json; charset=utf-8"
        )
        if (!response.status.isSuccess()) {
            runCatching { response.bodyAsText() }
            throw IllegalStateException("S3 putClipboard failed: HTTP ${response.status.value}")
        }
    }

    override suspend fun downloadFile(
        fileName: String,
        destinationPath: String,
        onProgress: ((Float) -> Unit)?
    ): String {
        val destFile = File(destinationPath)
        destFile.parentFile?.mkdirs()

        val response = sendSignedRequest(HttpMethod.Get, "$FILE_FOLDER/$fileName")
        if (!response.status.isSuccess()) {
            throw IllegalStateException("S3 downloadFile failed: ${response.status.value}")
        }
        val bytes = response.readRawBytes()
        destFile.writeBytes(bytes)
        Logger.info(TAG, "File downloaded from S3: $fileName -> $destinationPath")
        return destinationPath
    }

    override suspend fun putFile(fileName: String, filePath: String, onProgress: ((Long, Long) -> Unit)?) {
        val file = File(filePath)
        if (!file.exists()) throw IllegalStateException("File not found: $filePath")

        // 分块流式上传：按块读取并上报真实字节进度
        val total = file.length()
        val body = CountingFileContent(file, null) { sent ->
            onProgress?.invoke(sent, total)
        }
        onProgress?.invoke(0L, total)
        val response = sendSignedRequest(
            method = HttpMethod.Put,
            objectKey = "$FILE_FOLDER/$fileName",
            body = body
        )
        if (!response.status.isSuccess()) {
            runCatching { response.bodyAsText() }
            throw IllegalStateException("S3 putFile failed: HTTP ${response.status.value}")
        }
        onProgress?.invoke(total, total)
        Logger.info(TAG, "File uploaded to S3: $fileName")
    }

    override suspend fun putContent(content: ClipboardContent, onProgress: ((Long, Long) -> Unit)?) {
        if (content.hasData && content.fileUri != null && content.fileName != null) {
            putFile(content.fileName!!, content.fileUri!!, onProgress)
        }

        val profile = ProfileDto(
            type = content.type,
            hash = HashUtils.computeContentHash(content),
            text = content.text,
            hasData = content.hasData,
            dataName = content.fileName,
            size = content.fileSize
        )
        putClipboard(profile)
    }

    /**
     * 测试连接 — 通过 ListObjectsV2 列出 bucket（最多 1 个 key）。
     * 与 C# S3Adapter.TestConnectionAsync 一致。
     */
    override suspend fun testConnection() {
        val response = sendSignedRequest(HttpMethod.Get, "")
        if (!response.status.isSuccess()) {
            runCatching { response.bodyAsText() }
            throw IllegalStateException("S3 test connection failed: HTTP ${response.status.value}")
        }
        Logger.info(TAG, "S3 connection test successful")
    }

    // S3 不支持原项目的 /api/history API
    override suspend fun queryHistoryRecords(page: Int, modifiedAfter: String?, types: Int): List<HistoryRecordDto> = emptyList()
    override suspend fun uploadHistoryRecord(record: HistoryRecordDto, filePath: String?): HistoryRecordDto? = null
    override suspend fun updateHistoryRecord(type: ClipboardContentType, hash: String, update: HistoryRecordUpdateDto): HistoryRecordDto? = null
    override suspend fun getHistoryRecord(profileId: String): HistoryRecordDto? = null
    override suspend fun getHistoryStatistics(): HistoryStatisticsDto? = null
    override suspend fun downloadHistoryData(hash: String, destinationPath: String): String? = null
    override suspend fun getServerTime(): Long? = null
}
