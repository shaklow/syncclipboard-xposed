package io.github.erenche.syncclipboard.xposed.sync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import io.github.erenche.syncclipboard.bridge.BridgeKeys
import io.github.erenche.syncclipboard.bridge.BridgeSecurity
import io.github.erenche.syncclipboard.bridge.SyncClipboardBridge
import io.github.erenche.syncclipboard.common.PackageNames
import io.github.erenche.syncclipboard.common.model.AppConfig
import io.github.erenche.syncclipboard.common.model.ClipboardContent
import io.github.erenche.syncclipboard.common.model.ClipboardContentType
import io.github.erenche.syncclipboard.common.model.ProfileDto
import io.github.erenche.syncclipboard.common.model.ServerConfig
import io.github.erenche.syncclipboard.common.model.SyncOverview
import io.github.erenche.syncclipboard.common.util.HashUtils
import io.github.erenche.syncclipboard.common.util.Logger
import io.github.erenche.syncclipboard.common.util.SafeDiagnostics
import io.github.erenche.syncclipboard.common.util.VerificationCodeExtractor
import io.github.erenche.syncclipboard.xposed.api.SyncClipboardApi
import io.github.erenche.syncclipboard.xposed.api.bridgeKey as serverStorageKey
import io.github.erenche.syncclipboard.xposed.history.EngineStorage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*

/** Android-facing session. Server scheduling and history belong to the selected implementation. */
internal abstract class ClipboardBridge(protected val context: Context, initial: AppConfig) {
    protected val TAG = javaClass.simpleName
    private val LOCAL_ECHO_DEDUP_RESET_DELAY_MS = 5_000L
    @Volatile var config = initial
        protected set
    @Volatile protected var appContext: Context? = context
        private set
    protected val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    protected data class ClientSession(val serverKey: String, val client: SyncClipboardApi)
    @Volatile protected var clientSession: ClientSession? = null
    protected fun sessionFor(serverKey: String = config.serverStorageKey()): ClientSession? =
        clientSession?.takeIf { it.serverKey == serverKey }
    protected val apiClient: SyncClipboardApi? get() = sessionFor()?.client
    @Volatile
    var isSignalRConnected: Boolean = false
        protected set

    /** 本地哈希去重 — 锁保护的原子 check-and-set */
    @Volatile
    protected var lastLocalHash: String? = null

    /** 去重锁：listener 后台化后多线程并发触发，保证 check-and-set 原子性 */
    protected val localDedupLock = Any()
    @Volatile
    protected var lastRemoteHash: String? = null

    /** 最近一次从服务器拉取（或上传）的 ProfileDto — 供 app 端通过 IPC 查询 */
    @Volatile
    protected var lastRemoteProfile: ProfileDto? = null
    /** 最近一次下载到本地的文件路径 — 供 app 端预览 */
    @Volatile
    protected var lastRemoteFilePath: String? = null

    @Volatile
    protected var isRunning = false
    @Volatile
    var isConnected: Boolean = false
        protected set

    /** 轮询是否处于活动状态（未因省电/熄屏/不可达而停止） */
    @Volatile
    var isPollingActive: Boolean = false
        protected set
    @Volatile protected var uploadedAt = 0L
    @Volatile protected var receivedAt = 0L
    @Volatile protected var historyAt = 0L
    @Volatile protected var historyError: String? = null
    @Volatile protected var historyBusy = false
    @Volatile protected var serverError: String? = null
    @Volatile protected var lastPublishedHash: String? = null
    protected var uninstallReceiver: BroadcastReceiver? = null

    /** system_server 通知截获广播接收器（仅信任 system uid 发送） */
    protected var notifCaptureReceiver: BroadcastReceiver? = null

    protected val device = DeviceMonitor(context, scope, { config }) { resumed, reconnected ->
        if (isRunning) deviceChanged(resumed, reconnected)
    }

    protected val powerPauseApplied get() = device.paused
    protected val networkWasAvailable get() = device.online
    protected val pollWake = Channel<Unit>(Channel.CONFLATED)
    protected open val supportsGroups = false

    private val serverJsonFormat = Json { ignoreUnknownKeys = true }
    protected abstract suspend fun testConnection(server: ServerConfig)
    protected abstract fun begin()
    protected abstract fun release()
    protected abstract fun deviceChanged(resumed: Boolean, reconnected: Boolean)
    abstract fun update(next: AppConfig)
    open suspend fun confirmSettings() {}
    protected abstract fun overview(): SyncOverview
    protected abstract fun registerModeRoutes()
    protected abstract suspend fun localCopy(content: ClipboardContent, serverKey: String)
    protected abstract suspend fun fetchRemoteClipboard(force: Boolean = false): Boolean
    protected abstract suspend fun transfer(client: SyncClipboardApi, content: ClipboardContent, key: String, background: Boolean): Boolean
    protected abstract suspend fun expireCode(text: String, hash: String, key: String, existing: Boolean)
    protected abstract suspend fun registerShare(content: ClipboardContent, key: String)
    protected abstract suspend fun clearStorage()
    protected open fun rememberManual(content: ClipboardContent, serverKey: String) {}
    protected open fun rememberRemote() {}
    protected open fun syncSucceeded() {}
    protected open suspend fun refreshProfile() { fetchRemoteClipboard(force = true) }
    protected open suspend fun beforeRemoval() {}

    fun start() {
        begin()
        registerModeRoutes()
        registerCommonRoutes()
        registerClipListener()
        registerUninstallMonitor()
        registerNotifCaptureMonitor()
        device.start()
        isRunning = true
        deviceChanged(false, false)
    }

    fun close() {
        isRunning = false
        device.close()
        uninstallReceiver?.let { receiver ->
            runCatching { appContext?.unregisterReceiver(receiver) }
            uninstallReceiver = null
        }
        // 停止通知截获监听
        notifCaptureReceiver?.let { receiver ->
            runCatching { appContext?.unregisterReceiver(receiver) }
            notifCaptureReceiver = null
        }
        try {
            val cm = appContext?.getSystemService(Context.CLIPBOARD_SERVICE)
                as? android.content.ClipboardManager
            cm?.removePrimaryClipChangedListener(clipChangedListener)
        } catch (_: Exception) {}

        scope.cancel()
        clientSession?.client?.close()
        clientSession = null
        release()
        appContext = null
    }

    protected fun resetServerState() {
        historyAt = 0L
        uploadedAt = 0L
        receivedAt = 0L
        lastPublishedHash = null
        historyError = null
        lastRemoteHash = null
        lastRemoteProfile = null
        lastRemoteFilePath = null
        synchronized(localDedupLock) { lastLocalHash = null }
        serverError = null
        historyBusy = false
        resetConnection()
    }

    protected fun resetConnection() {
        updateConnection(false)
        isPollingActive = false
        isSignalRConnected = false
        notifySyncStateChanged()
    }

    protected fun pollingIntervalMs(): Long {
        val sec = config.pollingIntervalSec
        return if (sec > 0) sec * 1000L else config.remotePollingInterval
    }

    private fun registerUninstallMonitor() {
        try {
            val ctx = appContext ?: return
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    // 仅信任系统发出的卸载广播：第三方应用可伪造发送该 action，但不具备 system uid
                    if (android.os.Binder.getCallingUid() != android.os.Process.SYSTEM_UID) return
                    if (intent.data?.scheme != "package") return
                    if (intent.data?.schemeSpecificPart != PackageNames.APPLICATION) return
                    Logger.info(TAG, "App uninstalled (PACKAGE_FULLY_REMOVED), clearing engine data")
                    scope.launch {
                        try { withTimeout(3_000) { beforeRemoval() } }
                        finally { clearEngineData() }
                    }
                }
            }
            val filter = IntentFilter(Intent.ACTION_PACKAGE_FULLY_REMOVED).apply {
                addDataScheme("package")
            }
            androidx.core.content.ContextCompat.registerReceiver(
                ctx, receiver, filter, androidx.core.content.ContextCompat.RECEIVER_EXPORTED
            )
            uninstallReceiver = receiver
            Logger.info(TAG, "Uninstall monitor registered")
        } catch (e: Exception) {
            Logger.warn(TAG, "Failed to register uninstall monitor: ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}")
        }
    }

    /** 监听 system_server 转发的通知验证码广播（仅信任 system uid 发送方） */
    private fun registerNotifCaptureMonitor() {
        try {
            val ctx = appContext ?: return
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (intent.action != BridgeKeys.ACTION_NOTIF_CAPTURE) return
                    if (!BridgeSecurity.isTrustedSender(context, this, BridgeSecurity.PERMISSION_SYSTEM_EVENT)) return
                    val body = intent.getStringExtra(BridgeKeys.EXTRA_NOTIF_BODY) ?: return
                    val pkg = intent.getStringExtra(BridgeKeys.EXTRA_NOTIF_PKG) ?: "?"
                    handleCapturedBody(pkg, body)
                }
            }
            androidx.core.content.ContextCompat.registerReceiver(
                ctx, receiver,
                IntentFilter(BridgeKeys.ACTION_NOTIF_CAPTURE),
                BridgeSecurity.PERMISSION_SYSTEM_EVENT, null,
                androidx.core.content.ContextCompat.RECEIVER_EXPORTED
            )
            notifCaptureReceiver = receiver
            Logger.info(TAG, "Notif-capture monitor registered")
        } catch (e: Exception) {
            Logger.warn(TAG, "Failed to register notif capture monitor: ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}")
        }
    }

    /** system_server 截获的通知正文 → 正则提取验证码后上传（受通知上传开关门控）。
     *  正则/提取在引擎进程执行，不占用 system_server 的 NMS 热路径。 */
    private fun handleCapturedBody(pkg: String, body: String) {
        if (!config.enableNotificationUpload) return
        if (!VerificationCodeExtractor.contains(body)) return
        val code = VerificationCodeExtractor.extract(body) ?: return
        // 引擎侧短窗去重：多个来源（system_server 截获 + App 监听器）可能重复送达同一验证码
        if (!VerificationCodeExtractor.shouldForward(code)) return
        Logger.info(TAG, "Captured verification code from $pkg (length=${code.length})")
        uploadText(code, verificationCode = true)
    }

    private fun registerClipListener() {
        try {
            val context = appContext ?: return
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE)
                as? android.content.ClipboardManager ?: return
            cm.addPrimaryClipChangedListener(clipChangedListener)
            Logger.info(TAG, "OnPrimaryClipChangedListener registered")
        } catch (e: Exception) {
            Logger.warn(TAG, "Failed to register clip listener: ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}")
        }
    }

    private val clipChangedListener = android.content.ClipboardManager.OnPrimaryClipChangedListener {
        val ctx = appContext ?: return@OnPrimaryClipChangedListener
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE)
            as? android.content.ClipboardManager ?: return@OnPrimaryClipChangedListener
        // 主线程仅取 ClipData 快照；provider 查询（跨进程 Binder）转后台执行
        val clip = cm.primaryClip ?: return@OnPrimaryClipChangedListener
        val serverKey = config.serverStorageKey()
        scope.launch {
            val content = extractFromClip(ctx, clip) ?: return@launch
            onLocalClipboardChanged(content, serverKey = serverKey)
        }
    }

    /**
     * 从 ClipData 提取统一内容 — 优先处理图片/文件（URI），再处理文本。
     *
     * 关键：必须优先检查 item.uri，因为图片剪贴板中 item.text 可能返回文件名而非 null，
     * 导致图片被误当作文本处理。
     */
    private fun extractFromClip(
        context: Context,
        clip: android.content.ClipData
    ): ClipboardContent? {
        if (clip.itemCount == 0) return null
        val item = clip.getItemAt(0)
        if (supportsGroups && item.uri != null) {
            val uris = (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
            if (uris.any(ClipboardAttachments::isOwn)) return null
            if (uris.size > 1) {
                return runCatching { ClipboardAttachments.createGroup(context, uris) }.getOrElse {
                    Logger.warn(TAG, "Could not prepare the clipboard file group")
                    null
                }
            }
        }

        // 优先处理 URI（图片/文件）
        val uri = item.uri
        if (uri != null) {
            val isImage = isImageUri(context, clip.description, uri)
            val type = if (isImage) ClipboardContentType.Image else ClipboardContentType.File
            val fileName = ClipboardAttachments.displayName(context, uri, "file_${System.currentTimeMillis()}")
            val fileSize = queryFileSize(context, uri)

            Logger.debug(TAG, "Extracted URI content: type=$type, name=$fileName, size=$fileSize")

            return ClipboardContent(
                type = type,
                text = "",
                fileUri = uri.toString(),
                fileName = fileName,
                fileSize = fileSize,
                hasData = true,
                timestamp = System.currentTimeMillis()
            )
        }

        // 文本类型
        val text = item.text?.toString()
            ?: item.htmlText
            ?: return null

        return ClipboardContent(
            type = ClipboardContentType.Text,
            text = text,
            hasData = false,
            timestamp = System.currentTimeMillis()
        )
    }

    /** 判断 URI 是否为图片 */
    private fun isImageUri(
        context: Context,
        desc: android.content.ClipDescription,
        uri: android.net.Uri
    ): Boolean {
        // 1. 通过 ClipDescription 的 MIME 类型判断
        if (desc.hasMimeType("image/*")) return true
        // 2. 通过 ContentResolver 查询实际 MIME 类型
        try {
            val mime = context.contentResolver.getType(uri)
            if (mime != null && mime.startsWith("image/")) return true
        } catch (_: Exception) {}
        // 3. 通过文件扩展名判断
        val path = uri.lastPathSegment ?: return false
        val lower = path.lowercase()
        return lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg") ||
               lower.endsWith(".gif") || lower.endsWith(".webp") || lower.endsWith(".bmp")
    }

    /** 查询 URI 指向文件的大小（字节） */
    private fun queryFileSize(context: Context, uri: android.net.Uri): Long? {
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(android.provider.OpenableColumns.SIZE),
                null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else null
            }
        } catch (_: Exception) { null }
    }

    /**
     * 当检测到本地剪贴板变化时由 clipChangedListener 调用（后台线程）。
     *
     * 哈希去重以 [localDedupLock] 保护 check-and-set，多线程触发不会重复上传。
     *
     * @param force 是否强制处理（跳过去重），用于手动上传
     */
    fun onLocalClipboardChanged(
        content: ClipboardContent, force: Boolean = false, serverKey: String = config.serverStorageKey()
    ) {
        // 仅在已初始化的进程（SystemUI）中处理，App 进程的未初始化实例直接跳过
        if (appContext == null) return

        // 文本用内容 hash 去重；图片/文件用 fileUri 去重（text 为空，无法区分不同文件）
        val hash = content.profileHash
            ?: if (content.hasData && content.fileUri != null) HashUtils.sha256(content.fileUri!!)
            else HashUtils.sha256(content.text)

        synchronized(localDedupLock) {
            if (serverKey == config.serverStorageKey()) {
                if (!force && hash.equals(lastLocalHash, ignoreCase = true)) {
                    if (content.type == ClipboardContentType.Group) content.fileUri?.let { java.io.File(it).delete() }
                    return
                }
                lastLocalHash = hash
            }
        }

        scope.launch {
            try {
                if (isRunning && serverKey == config.serverStorageKey()) {
                    localCopy(content, serverKey)
                    notifyContentChanged()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.warn(TAG, "Local clipboard handling failed", e)
            } finally {
                if (content.type == ClipboardContentType.Group) content.fileUri?.let { java.io.File(it).delete() }
            }
        }
    }

    fun forceSync() {
        scope.launch {
            var success = false
            var message: String? = null
            try {
                success = fetchRemoteClipboard(force = true)
                if (success) {
                    syncSucceeded()
                    if (!isPollingActive && config.enableAutoSync) {
                        isPollingActive = true
                        notifySyncStateChanged()
                    }
                    message = "Sync OK"
                } else {
                    message = "Sync failed"
                }
            } catch (e: Exception) {
                Logger.error(TAG, "Force sync failed")
                message = "Sync error: ${e.message}"
            }
            notifyActionResult("sync", success, message)
        }
    }

    fun forceUpload() {
        val serverKey = config.serverStorageKey()
        scope.launch {
            var success = false
            var message: String? = null
            try {
                val context = appContext ?: run {
                    message = "No context"
                    notifyActionResult("upload", false, message)
                    return@launch
                }
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE)
                    as? android.content.ClipboardManager ?: run {
                    message = "No clipboard"
                    notifyActionResult("upload", false, message)
                    return@launch
                }
                val clipData = cm.primaryClip ?: run {
                    message = "Empty clipboard"
                    notifyActionResult("upload", false, message)
                    return@launch
                }
                val content = extractFromClip(context, clipData) ?: run {
                    message = "No content"
                    notifyActionResult("upload", false, message)
                    return@launch
                }
                // 手动上传绕过 autoSync/bgUpload 开关，直接上传
                val hash = content.profileHash ?: HashUtils.sha256(content.text)
                lastLocalHash = hash
                rememberManual(content, serverKey)
                notifyContentChanged()
                try {
                    success = uploadContent(content, serverKey = serverKey)
                } finally {
                    if (content.type == ClipboardContentType.Group) content.fileUri?.let { java.io.File(it).delete() }
                }
                // 历史同步改为手动触发，上传后不再自动 syncHistory
                message = if (success) "Upload OK" else "Upload failed"
            } catch (e: Exception) {
                Logger.error(TAG, "Force upload failed")
                message = "Upload error: ${e.message}"
            }
            notifyActionResult("upload", success, message)
        }
    }

    /**
     * 直接上传一段文本（如短信验证码）到服务器，绕过 autoSync/bgUpload 开关。
     * 上传前先复制到剪贴板，并通过 profileHash 去重，避免相同内容重复上传。
     */
    fun uploadText(text: String, verificationCode: Boolean = false) {
        if (appContext == null || text.isBlank()) return
        val serverKey = config.serverStorageKey()
        scope.launch {
            if (config.serverStorageKey() != serverKey) return@launch
            try {
                // 先设置 lastLocalHash，阻止 clipChangedListener 在 setPrimaryClip 后把相同
                // 内容当作"新剪贴板变化"再次上传（clipChangedListener 在主线程异步回调，若
                // hash 未先设置将触发第二次 uploadContent，造成重复上传）
                val localHash = HashUtils.sha256(text)
                synchronized(localDedupLock) { lastLocalHash = localHash }

                // 1. 服务端去重：profileHash 与上次上传内容相同则只复制不上传
                val profileHash = HashUtils.sha256(text)
                val alreadyRemote = profileHash.equals(lastRemoteHash, ignoreCase = true)

                // 2. 自动复制到剪贴板（SystemUI 进程拥有完整 ClipboardService 访问权限）
                val ctx = appContext
                if (ctx != null) {
                    try {
                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE)
                            as? android.content.ClipboardManager
                        cm?.setPrimaryClip(
                            android.content.ClipData.newPlainText("SyncClipboard", text)
                        )
                        Logger.info(TAG, "uploadText: copied to clipboard")
                    } catch (e: Exception) {
                        Logger.warn(TAG, "uploadText: clipboard copy failed: ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}")
                    }
                }
                // 不再依赖 60 秒后的剪贴板清理来复位去重标记；仅保留短时窗口抑制本次 setPrimaryClip 的回声。
                scheduleLocalEchoDedupReset(localHash)

                if (alreadyRemote) {
                    Logger.info(TAG, "uploadText: skipped upload (already remote)")
                    if (verificationCode && config.enableVerificationCodeAutoCleanup) {
                        expireCode(text, profileHash, serverKey, true)
                    }
                    return@launch
                }

                val content = ClipboardContent(
                    type = ClipboardContentType.Text,
                    text = text,
                    hasData = false,
                    profileHash = profileHash,
                    timestamp = System.currentTimeMillis()
                )
                rememberManual(content, serverKey)
                notifyContentChanged()
                val ok = uploadContent(content, serverKey = serverKey)
                if (ok && verificationCode && config.enableVerificationCodeAutoCleanup) {
                    expireCode(text, profileHash, serverKey, false)
                }
                // 历史同步改为手动触发，上传后不再自动 syncHistory
                Logger.info(TAG, "uploadText: ok=$ok hash=${profileHash.take(12)}, verification=$verificationCode")
            } catch (e: Exception) {
                Logger.error(TAG, "uploadText failed")
            }
        }
    }

    private fun scheduleLocalEchoDedupReset(expectedHash: String) {
        scope.launch {
            delay(LOCAL_ECHO_DEDUP_RESET_DELAY_MS)
            synchronized(localDedupLock) {
                if (lastLocalHash.equals(expectedHash, ignoreCase = true)) {
                    lastLocalHash = null
                }
            }
        }
    }

    fun registerUploadedContent(
        fileUri: String, fileName: String, isImage: Boolean, fileSize: Long,
        serverKey: String = config.serverStorageKey()
    ) {
        if (appContext == null || fileUri.isBlank() || fileName.isBlank()) return
        scope.launch {
            try {
                val ctx = appContext ?: return@launch
                val type = if (isImage) ClipboardContentType.Image else ClipboardContentType.File
                // 按与 App 上传时相同的规则计算 hash（分块流式）
                val hash = try {
                    val input = ctx.contentResolver.openInputStream(android.net.Uri.parse(fileUri))
                    if (input != null) HashUtils.computeFileHash(fileName, input)
                    else HashUtils.sha256(fileName)
                } catch (e: Exception) {
                    Logger.warn(TAG, "registerUploadedContent: hash fallback: ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}")
                    HashUtils.sha256(fileName)
                }
                val content = ClipboardContent(
                    type = type,
                    text = fileName,
                    fileUri = fileUri,
                    fileName = fileName,
                    fileSize = if (fileSize > 0) fileSize else null,
                    hasData = true,
                    profileHash = hash,
                    timestamp = System.currentTimeMillis()
                )
                if (serverKey != config.serverStorageKey()) return@launch
                registerShare(content, serverKey)
                if (serverKey != config.serverStorageKey()) return@launch
                uploadedAt = System.currentTimeMillis()
                lastPublishedHash = hash
                lastRemoteHash = hash
                lastRemoteProfile = ProfileDto(
                    type = type,
                    hash = hash,
                    text = fileName,
                    hasData = true,
                    dataName = fileName,
                    size = if (fileSize > 0) fileSize else null
                )
                rememberRemote()
                notifyContentChanged()
                Logger.info(TAG, "registerUploadedContent: hash=${hash.take(12)}, name=$fileName")
            } catch (e: Exception) {
                Logger.error(TAG, "registerUploadedContent failed")
            }
        }
    }

    fun clearEngineData() {
        scope.launch {
            try {
                clearStorage()
                historyAt = 0L
                lastRemoteProfile = null
                lastRemoteHash = null
                lastRemoteFilePath = null
                notifyContentChanged()
                Logger.info(TAG, "clearEngineData: engine local data cleared")
            } catch (e: Exception) {
                Logger.warn(TAG, "clearEngineData failed: ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}")
            }
        }
    }

    protected suspend fun uploadContent(
        content: ClipboardContent, serverKey: String = config.serverStorageKey(), background: Boolean = false
    ): Boolean {
        val client = sessionFor(serverKey)?.client ?: return false
        val uri = content.fileUri
        val temporary = if (content.hasData && uri != null && uri.startsWith("content://"))
            copyUriToTempFile(context, uri) ?: return false else null
        try {
            val uploadContent = if (temporary == null) content else content.copy(fileUri = temporary.absolutePath)
            if (transfer(client, uploadContent, serverKey, background)) {
                notifyContentChanged()
                return true
            }
            check(client === apiClient && serverKey == config.serverStorageKey()) { "Server changed during upload" }
            uploadedAt = System.currentTimeMillis()
            // 设置 lastRemoteHash，防止轮询循环立即下载刚上传的内容
            // 使用 uploadContent（已将 content:// 转为本地路径）保证文件 hash 可读
            lastRemoteHash = uploadContent.profileHash ?: HashUtils.computeContentHash(uploadContent)
            lastPublishedHash = lastRemoteHash
            lastRemoteProfile = ProfileDto(
                type = uploadContent.type,
                hash = lastRemoteHash,
                text = uploadContent.text,
                hasData = uploadContent.hasData,
                dataName = uploadContent.fileName,
                size = uploadContent.fileSize
            )
            lastRemoteFilePath = uploadContent.fileUri?.takeIf { it.startsWith("/") && temporary == null }
            rememberRemote()
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.warn(TAG, "Clipboard upload failed", e)
            return false
        } finally {
            temporary?.delete()
        }
    }

    protected fun received(profile: ProfileDto, downloadedFilePath: String?) {
        // 自动保存：若开启且为图片/文件类型，则保存到相册或下载目录
        if (config.enableAutoSave && downloadedFilePath != null &&
            (profile.type == ClipboardContentType.Image || profile.type == ClipboardContentType.File ||
                (supportsGroups && profile.type == ClipboardContentType.Group))) {
            try {
                Logger.debug(TAG, "downloadAndApplyContent: auto-saving file")
                autoSaveToFile(context, downloadedFilePath, profile.type, profile.dataName)
            } catch (e: Exception) {
                Logger.warn(TAG, "Auto save failed: ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}")
            }
        }
        lastRemoteProfile = profile
        notifyContentChanged()
        Logger.debug(TAG, "downloadAndApplyContent: notified app")

        if (!profile.hash.equals(lastPublishedHash, true) && (!profile.hasData || downloadedFilePath != null)) {
            receivedAt = System.currentTimeMillis()
            Logger.info(TAG, "Received ${profile.type} · stored locally")
        }
        lastPublishedHash = null
    }

    protected fun copyUriToTempFile(
        context: Context,
        uriString: String
    ): java.io.File? {
        return try {
            val uri = android.net.Uri.parse(uriString)
            val directory = EngineStorage.uploadTempDir(context)
            directory.mkdirs()
            val tempFile = java.io.File.createTempFile("upload-", ".part", directory)
            try {
                val source = context.contentResolver.openInputStream(uri) ?: throw java.io.IOException("Clipboard URI unavailable")
                source.use { input -> tempFile.outputStream().use { output -> input.copyTo(output) } }
            } catch (e: Exception) {
                tempFile.delete()
                throw e
            }
            tempFile
        } catch (e: Exception) {
            Logger.error(TAG, "Failed to copy URI to temp file: $uriString")
            null
        }
    }

    /** 根据文件名猜测 MIME 类型 */
    private fun guessMimeFromName(name: String?): String {
        if (name == null) return "application/octet-stream"
        val lower = name.lowercase()
        return when {
            lower.endsWith(".png") -> "image/png"
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
            lower.endsWith(".gif") -> "image/gif"
            lower.endsWith(".webp") -> "image/webp"
            lower.endsWith(".bmp") -> "image/bmp"
            else -> "application/octet-stream"
        }
    }

    /** 自动保存文件到相册或下载目录 */
    private fun autoSaveToFile(
        context: Context,
        filePath: String,
        type: ClipboardContentType,
        fileName: String?
    ) {
        val srcFile = java.io.File(filePath)
        if (!srcFile.exists()) return
        val resolver = context.contentResolver
        val name = fileName ?: srcFile.name
        val mime = guessMimeFromName(fileName)

        if (type == ClipboardContentType.Image) {
            val values = android.content.ContentValues().apply {
                put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, name)
                put(android.provider.MediaStore.Images.Media.MIME_TYPE, mime)
            }
            val uri = resolver.insert(
                android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
            )
            uri?.let {
                resolver.openOutputStream(it)?.use { out ->
                    srcFile.inputStream().use { input -> input.copyTo(out) }
                }
                Logger.info(TAG, "Auto saved image to gallery: $name")
            }
        } else {
            val values = android.content.ContentValues().apply {
                put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name)
                put(android.provider.MediaStore.Downloads.MIME_TYPE, mime)
            }
            val uri = resolver.insert(
                android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
            )
            uri?.let {
                resolver.openOutputStream(it)?.use { out ->
                    srcFile.inputStream().use { input -> input.copyTo(out) }
                }
                Logger.info(TAG, "Auto saved file to downloads: $name")
            }
        }
    }

    /** 写入文本到剪贴板 */
    protected fun writeToClipboard(text: String): Boolean {
        try {
            val context = appContext ?: return false
            val clipboardManager = context.getSystemService(Context.CLIPBOARD_SERVICE)
                as? android.content.ClipboardManager ?: return false

            val clipData = android.content.ClipData.newPlainText("SyncClipboard", text)
            clipboardManager.setPrimaryClip(clipData)

            Logger.debug(TAG, "Written to clipboard: textLength=${text.length}")
            return true
        } catch (e: Exception) {
            Logger.error(TAG, "Failed to write to clipboard")
            return false
        }
    }

    protected fun notifyContentChanged() {
        val context = appContext ?: return
        try {
            val intent = Intent(BridgeKeys.EVENT_CLIPBOARD_CHANGED)
                .setPackage("io.github.erenche.syncclipboard")
            BridgeSecurity.sendBroadcast(context, intent)
        } catch (e: Exception) {
            Logger.warn(TAG, "Failed to notify content changed: ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}")
        }
    }

    /** 更新连接状态，状态翻转时通知 app 进程 */
    protected fun updateConnection(connected: Boolean) {
        if (isConnected != connected) {
            isConnected = connected
            notifySyncStateChanged()
        }
    }

    /** 通知 app 进程同步状态变化（轮询启停） */
    protected fun notifySyncStateChanged() {
        val context = appContext ?: return
        try {
            val intent = Intent(BridgeKeys.EVENT_SYNC_STATE_CHANGED)
                .setPackage("io.github.erenche.syncclipboard")
            BridgeSecurity.sendBroadcast(context, intent)
        } catch (e: Exception) {
            Logger.warn(TAG, "Failed to notify sync state changed: ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}")
        }
    }

    /**
     * 通知 app 进程手动操作结果（同步/上传）。
     * 分享/文件上传已改由 App 进程直接执行，不再经引擎回传。
     */
    private fun notifyActionResult(action: String, success: Boolean, message: String?) {
        val context = appContext ?: return
        try {
            val intent = Intent(BridgeKeys.EVENT_ACTION_RESULT)
                .setPackage("io.github.erenche.syncclipboard")
                .putExtra("action", action)
                .putExtra("success", success)
                .putExtra("message", message ?: "")
            BridgeSecurity.sendBroadcast(context, intent)
        } catch (e: Exception) {
            Logger.warn(TAG, "Failed to notify action result: ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}")
        }
    }

    /** 通知 app 进程历史同步已完成（异步通知，配合 FORCE_SYNC_HISTORY 异步化） */
    protected fun notifyHistorySyncCompleted(success: Boolean, fetched: Int, count: Int, error: String?) {
        val context = appContext ?: return
        try {
            val intent = Intent(BridgeKeys.EVENT_HISTORY_SYNC_COMPLETED)
                .setPackage("io.github.erenche.syncclipboard")
                .putExtra("success", success)
                .putExtra("fetched", fetched)
                .putExtra("count", count)
            if (error != null) intent.putExtra("error", error)
            BridgeSecurity.sendBroadcast(context, intent)
        } catch (e: Exception) {
            Logger.warn(TAG, "Failed to notify history sync completed: ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}")
        }
    }

    private fun registerCommonRoutes() {
        SyncClipboardBridge.routing(context) {
            onQuery(BridgeKeys.GET_SYNC_STATUS) {
                reply(Bundle().apply {
                    putBoolean("connected", isConnected)
                    putBoolean("running", isRunning)
                    putBoolean("pollingActive", isPollingActive)
                    putBoolean("signalRConnected", isSignalRConnected)
                    putLong("lastSyncTime", maxOf(uploadedAt, receivedAt, historyAt))
                    putString("overview", Json.encodeToString(SyncOverview.serializer(), overview()))
                })
            }

            onQuery(BridgeKeys.GET_CURRENT_CLIPBOARD) {
                // 立即返回当前缓存用于快速渲染，绝不阻塞 IPC
                // 仅当 payload forceFetch=true（用户下拉刷新）时触发异步强制拉取
                // 广播触发的刷新只读缓存，避免 fetch→notify→fetch 循环
                val forceFetch = data.getBoolean("forceFetch", false)
                if (forceFetch && apiClient != null) {
                    scope.launch {
                        try {
                            refreshProfile()
                        } catch (e: Exception) {
                            Logger.warn(TAG, "GET_CURRENT_CLIPBOARD: async fetch failed")
                        }
                    }
                }
                val profile = lastRemoteProfile
                val profileJson = profile?.let {
                    Json.encodeToString(ProfileDto.serializer(), it)
                }
                reply(Bundle().apply {
                    if (profileJson != null) putString("profile", profileJson)
                    if (lastRemoteFilePath != null) putString("filePath", lastRemoteFilePath)
                })
            }

            onCommand(BridgeKeys.TRIGGER_SYNC) {
                forceSync()
            }

            onCommand(BridgeKeys.UPLOAD_NOW) {
                forceUpload()
            }

            onCommand(BridgeKeys.UPLOAD_TEXT) { data ->
                val text = data.getString("text") ?: return@onCommand
                val verificationCode = data.getBoolean("verificationCode", false)
                uploadText(text, verificationCode)
            }

            onCommand(BridgeKeys.REGISTER_UPLOADED) { data ->
                val fileUri = data.getString("fileUri") ?: return@onCommand
                val fileName = data.getString("fileName") ?: return@onCommand
                val isImage = data.getBoolean("isImage", false)
                val fileSize = data.getLong("fileSize", 0L)
                val serverKey = data.getString("serverKey") ?: config.serverStorageKey()
                registerUploadedContent(fileUri, fileName, isImage, fileSize, serverKey)
            }

            onCommand(BridgeKeys.CLEAR_ENGINE_DATA) {
                clearEngineData()
            }

            onQuery(BridgeKeys.TEST_CONNECTION) {
                val serverJson: String = data.getString("server") ?: run {
                    reply(Bundle().apply {
                        putBoolean("success", false)
                        putString("error", "No server configuration provided")
                    })
                    return@onQuery
                }
                try {
                    val serverConfig = serverJsonFormat
                        .decodeFromString(ServerConfig.serializer(), serverJson)
                    testConnection(serverConfig)
                    reply(Bundle().apply {
                        putBoolean("success", true)
                        putBoolean("rootNetwork", config.useRootNetworkModule)
                    })
                } catch (e: Exception) {
                    Logger.error(TAG, "Test connection failed")
                    reply(Bundle().apply {
                        putBoolean("success", false)
                        putBoolean("rootNetwork", config.useRootNetworkModule)
                        putString("error", io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e))
                    })
                }
            }
        }
    }
}
