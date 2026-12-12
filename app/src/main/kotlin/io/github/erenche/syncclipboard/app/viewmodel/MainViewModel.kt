package io.github.erenche.syncclipboard.app.viewmodel

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.erenche.syncclipboard.common.model.SyncOverview
import io.github.erenche.syncclipboard.app.SyncClipboardApp
import io.github.erenche.syncclipboard.app.net.ServerApi
import io.github.erenche.syncclipboard.bridge.BridgeKeys
import io.github.erenche.syncclipboard.bridge.BridgeSecurity
import io.github.erenche.syncclipboard.bridge.SyncClipboardBridge
import io.github.erenche.syncclipboard.common.model.ClipboardContentType
import io.github.erenche.syncclipboard.common.model.ProfileDto
import io.github.erenche.syncclipboard.common.model.ServerType
import io.github.erenche.syncclipboard.common.util.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File

/** GitHub 最新 release 信息 */
data class UpdateInfo(
    val versionCode: Long,
    val versionName: String,
    val releaseUrl: String,
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val app get() = getApplication<SyncClipboardApp>()

    val isModuleActive = mutableStateOf(false)

    val overview = mutableStateOf<SyncOverview?>(null)
    val statusChecked = mutableStateOf(false)
    val legacyEngine = mutableStateOf(false)
    private var statusRequest = 0L

    private val _toast = MutableStateFlow<String?>(null)
    val toast: StateFlow<String?> = _toast.asStateFlow()

    private val _isBusy = mutableStateOf(false)
    val isBusy: State<Boolean> = _isBusy

    /** 服务器最新 profile */
    private val _remoteProfile = mutableStateOf<ProfileDto?>(null)
    val remoteProfile: State<ProfileDto?> = _remoteProfile

    /** 下载到本地的图片文件路径 */
    private val _downloadedFile = mutableStateOf<File?>(null)
    val downloadedFile: State<File?> = _downloadedFile

    /** 已下载文件的 profile hash 缓存，避免重复下载同一内容 */
    @Volatile
    private var downloadedHash: String? = null
    private var previewJob: kotlinx.coroutines.Job? = null

    /** 是否正在加载远程内容 */
    private val _isLoadingRemote = mutableStateOf(false)
    val isLoadingRemote: State<Boolean> = _isLoadingRemote

    /** GitHub 最新 release 信息（仅在有新版本时非空） */
    private val _updateInfo = mutableStateOf<UpdateInfo?>(null)
    val updateInfo: State<UpdateInfo?> = _updateInfo

    private val resultReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            intent ?: return
            if (context == null || !BridgeSecurity.isTrustedSender(context, this, BridgeSecurity.PERMISSION_SYSTEM_EVENT)) return
            when (intent.action) {
                BridgeKeys.EVENT_ACTION_RESULT -> {
                    val action = intent.getStringExtra("action") ?: return
                    val success = intent.getBooleanExtra("success", false)
                    val message = intent.getStringExtra("message").orEmpty()
                    val label = when (action) {
                        "sync" -> "同步"
                        "upload" -> "上传"
                        else -> action
                    }
                    _toast.value = "$label${if (success) "成功" else "失败"}: $message"
                    refreshStatus()
                }
                BridgeKeys.EVENT_SYNC_STATE_CHANGED -> {
                    refreshStatus()
                }
            }
        }
    }

    init {
        val filter = IntentFilter().apply {
            addAction(BridgeKeys.EVENT_ACTION_RESULT)
            addAction(BridgeKeys.EVENT_SYNC_STATE_CHANGED)
        }
        ContextCompat.registerReceiver(app, resultReceiver, filter,
            BridgeSecurity.PERMISSION_SYSTEM_EVENT, null, ContextCompat.RECEIVER_EXPORTED)
        refreshStatus()
    }

    override fun onCleared() {
        try { app.unregisterReceiver(resultReceiver) } catch (_: Exception) {}
        super.onCleared()
    }

    /** 清除已下载的预览文件状态（文件被外部删除后调用，如"清除缓存"） */
    fun clearDownloadedState() {
        _downloadedFile.value = null
        downloadedHash = null
    }

    /** 检查 GitHub 最新 release，有新版本时更新 [updateInfo] */
    fun checkUpdate() {
        viewModelScope.launch {
            _updateInfo.value = withContext(Dispatchers.IO) { fetchLatestRelease() }
        }
    }

    @Suppress("DEPRECATION")
    private fun fetchLatestRelease(): UpdateInfo? {
        val releaseApi = "https://api.github.com/repos/shaklow/syncclipboard-xposed/releases/latest"
        return runCatching {
            val conn = java.net.URL(releaseApi).openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = 5000
            conn.readTimeout = 5000
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            try {
                if (conn.responseCode != 200) return@runCatching null
                val json = org.json.JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                // tag 格式 "v1.1.2"
                val remoteName = json.optString("tag_name").removePrefix("v")
                if (remoteName.isEmpty()) return@runCatching null
                val localName = app.packageManager.getPackageInfo(app.packageName, 0).versionName ?: return@runCatching null
                if (compareVersionName(remoteName, localName) > 0) {
                    UpdateInfo(0L, remoteName, json.optString("html_url"))
                } else null
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    /** 语义化版本比较：返回正数表示 a 更新 */
    private fun compareVersionName(a: String, b: String): Int {
        val pa = a.split('.').map { it.toIntOrNull() ?: 0 }
        val pb = b.split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }

    fun refreshStatus() {
        val request = ++statusRequest
        viewModelScope.launch {
            val bundle = runCatching {
                SyncClipboardBridge.with(app).to("com.android.systemui")
                    .key(BridgeKeys.GET_SYNC_STATUS).await(timeout = 3000)
            }.getOrNull()
            if (request != statusRequest) return@launch
            legacyEngine.value = bundle?.containsKey("running") == true && !bundle.containsKey("overview")
            val result = bundle?.getString("overview")?.let {
                runCatching { Json.decodeFromString(SyncOverview.serializer(), it) }.getOrNull()
            } ?: runCatching { io.github.erenche.syncclipboard.xposed.api.RootControl.overview(app) }.getOrNull()
            if (request != statusRequest) return@launch
            overview.value = result
            statusChecked.value = true
        }
    }

    /** 上次 forceFetch 触发时间（连续下拉节流用，ms） */
    private var lastForceFetchAt = 0L

    /** 通过 IPC 从 SyncEngine 获取服务器最新内容（支持所有服务器类型）。
     *  用户下拉刷新调用：await 引擎即时回包（缓存）即停转圈；
     *  回包非空时立即应用（含引擎缓存的最新 profile，即使 fetch/广播链路异常也能刷新预览），
     *  fetch 完成后由 EVENT_CLIPBOARD_CHANGED 广播（refreshRemoteContentCache）再次刷新。
     *  连续下拉（间隔 <1.5s）只读缓存不重复触发引擎 force fetch，避免 fetch 排队积压。 */
    fun refreshRemoteContent() {
        _isLoadingRemote.value = true
        val now = System.currentTimeMillis()
        val forceFetch = now - lastForceFetchAt > 1500
        if (forceFetch) lastForceFetchAt = now
        val payload = android.os.Bundle().apply { putBoolean("forceFetch", forceFetch) }
        viewModelScope.launch {
            try {
                val bundle = SyncClipboardBridge.with(app)
                    .to("com.android.systemui")
                    .key(BridgeKeys.GET_CURRENT_CLIPBOARD)
                    .payload(payload)
                    .await(timeout = 5000)
                if (!bundle.isEmpty) {
                    applyRemoteBundle(bundle)
                }
            } catch (_: Exception) {
            } finally {
                _isLoadingRemote.value = false
            }
        }
        // 兜底超时保护：IPC 异常时 10 秒后强制停止转圈
        viewModelScope.launch {
            kotlinx.coroutines.delay(10000)
            _isLoadingRemote.value = false
        }
    }

    /** 仅读取缓存更新 UI，不触发服务端拉取。
     *  供 EVENT_CLIPBOARD_CHANGED 广播调用：fetch 已完成，读取最新缓存并停止转圈。
     *  超时/空回包时保留现有 UI（不清空），仅停止转圈。 */
    fun refreshRemoteContentCache() {
        viewModelScope.launch {
            try {
                val bundle = SyncClipboardBridge.with(app)
                    .to("com.android.systemui")
                    .key(BridgeKeys.GET_CURRENT_CLIPBOARD)
                    .await(timeout = 5000)
                if (bundle.isEmpty) {
                    Logger.warn("MainViewModel", "refreshRemoteContentCache: empty reply (timeout/engine not ready), keep current UI")
                    return@launch
                }
                applyRemoteBundle(bundle)
            } catch (_: Exception) {
            } finally {
                // fetch 完成，停止转圈
                _isLoadingRemote.value = false
            }
        }
    }

    private fun applyRemoteBundle(bundle: android.os.Bundle) {
        val profileJson = bundle.getString("profile")
        val profile = profileJson?.let {
            Json.decodeFromString(ProfileDto.serializer(), it)
        }
        _remoteProfile.value = profile

        previewJob?.cancel()
        if (profile == null || !profile.hasData || profile.dataName.isNullOrBlank() ||
            profile.type == ClipboardContentType.Text) {
            clearDownloadedState()
            return
        }
        if (profile.hash != null && profile.hash == downloadedHash && _downloadedFile.value?.isFile == true) return
        clearDownloadedState()
        val engineReady = !bundle.getString("filePath").isNullOrBlank()
        previewJob = viewModelScope.launch {
            val file = withContext(Dispatchers.IO) { downloadRemoteFile(profile, engineReady) }
            if (file != null && _remoteProfile.value == profile) {
                _downloadedFile.value = file
                downloadedHash = profile.hash
            }
        }
    }

    /** 通过 ServerApi 下载远程文件到 app cacheDir，按 hash 缓存文件名。
     *  优先从引擎下载目录获取（引擎已下载过则免走网络），未命中再走网络。 */
    private suspend fun downloadRemoteFile(profile: ProfileDto, engineReady: Boolean): File? {
        return try {
            val config = io.github.erenche.syncclipboard.common.Prefs.loadConfig(app)
            val server = config.servers.getOrNull(config.activeServerIndex)
            if (server == null) {
                Logger.warn("MainViewModel", "downloadRemoteFile: no active server (servers=${config.servers.size}, activeIdx=${config.activeServerIndex})")
                return null
            }
            val name = requireNotNull(profile.dataName)
            require(name.isNotBlank() && name != "." && name != ".." && '/' !in name && '\\' !in name)
            val key = io.github.erenche.syncclipboard.common.util.HashUtils.sha256("${profile.type}|${profile.hash}|$name")
            val directory = File(app.cacheDir, "clipboard-preview/$key")
            check(directory.isDirectory || directory.mkdirs())
            val destFile = File(directory, name)
            if (profile.hash != null && destFile.isFile && destFile.length() > 0 &&
                (profile.type == ClipboardContentType.Group || profile.size == null || profile.size == destFile.length())) return destFile
            if (engineReady && copyEngineDownloadedFile(profile, destFile)) return destFile
            if (config.useRootNetworkModule) {
                io.github.erenche.syncclipboard.xposed.api.RootControl.preview(app, config, profile, destFile)?.let { return it }
                if (config.enableBackgroundDownload && config.enableAutoSync &&
                    (profile.size ?: 0L) <= config.autoDownloadMaxSize) return null
            }
            val api = ServerApi(server)
            val result = when (server.type) {
                ServerType.s3 -> api.downloadFileS3(profile.dataName!!, destFile)
                else -> api.downloadFile(profile.dataName!!, destFile)
            }
            if (result != null) {
                Logger.info("MainViewModel", "Downloaded remote file: ${destFile.name}, size=${destFile.length()}")
            } else {
                Logger.warn("MainViewModel", "Failed to download remote file: ${profile.dataName}")
            }
            result
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.error("MainViewModel", "downloadRemoteFile error", e)
            null
        }
    }

    /** 通过引擎返回的 FD 流式拷贝已下载文件到 [destFile]，未命中或失败返回 false */
    private suspend fun copyEngineDownloadedFile(profile: ProfileDto, destFile: File): Boolean {
        return try {
            val bundle = SyncClipboardBridge.with(app)
                .to("com.android.systemui")
                .key(BridgeKeys.GET_DOWNLOADED_FILE)
                .payload(android.os.Bundle().apply {
                    putString("fileName", profile.dataName)
                    putString("hash", profile.hash)
                })
                .await(timeout = 4000)
            val pfd = if (android.os.Build.VERSION.SDK_INT >= 33) {
                bundle.getParcelable("pfd", android.os.ParcelFileDescriptor::class.java)
            } else {
                @Suppress("DEPRECATION")
                bundle.getParcelable<android.os.ParcelFileDescriptor>("pfd")
            } ?: return false
            try {
                // AutoCloseInputStream 关闭时同步释放 FD
                android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
                    val tmp = File.createTempFile("preview-", ".part", destFile.parentFile)
                    try {
                        val bytes = tmp.outputStream().use { output -> input.copyTo(output) }
                        check(bytes == bundle.getLong("size", -1L))
                        java.nio.file.Files.move(tmp.toPath(), destFile.toPath(),
                            java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                    } finally {
                        tmp.delete()
                    }
                }
                true
            } catch (e: Exception) {

                false
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.debug("MainViewModel", "copyEngineDownloadedFile miss: ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}")
            false
        }
    }

    fun triggerSync() {
        SyncClipboardBridge.with(app)
            .to("com.android.systemui")
            .key(BridgeKeys.TRIGGER_SYNC)
            .send()
        _toast.value = "正在同步..."
    }

    fun uploadNow() {
        SyncClipboardBridge.with(app)
            .to("com.android.systemui")
            .key(BridgeKeys.UPLOAD_NOW)
            .send()
        _toast.value = "正在上传..."
    }

    fun onToastShown() {
        _toast.value = null
    }
}
