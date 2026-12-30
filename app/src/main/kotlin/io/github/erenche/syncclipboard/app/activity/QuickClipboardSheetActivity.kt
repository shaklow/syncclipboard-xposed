package io.github.erenche.syncclipboard.app.activity

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.FolderZip
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.TextFields
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import io.github.erenche.syncclipboard.app.R
import io.github.erenche.syncclipboard.app.compose.theme.AppTheme
import io.github.erenche.syncclipboard.app.net.ServerApi
import io.github.erenche.syncclipboard.app.transfer.RemoteAttachmentHelper
import io.github.erenche.syncclipboard.app.transfer.downloadHistoryFile
import io.github.erenche.syncclipboard.app.util.AppLangUtils
import io.github.erenche.syncclipboard.app.util.ThemeState
import io.github.erenche.syncclipboard.app.util.UiState
import io.github.erenche.syncclipboard.bridge.BridgeKeys
import io.github.erenche.syncclipboard.bridge.BridgeSecurity
import io.github.erenche.syncclipboard.bridge.SyncClipboardBridge
import io.github.erenche.syncclipboard.common.PackageNames
import io.github.erenche.syncclipboard.common.Prefs
import io.github.erenche.syncclipboard.common.model.ClipboardContentType
import io.github.erenche.syncclipboard.common.model.HistoryItem
import io.github.erenche.syncclipboard.common.model.ProfileDto
import io.github.erenche.syncclipboard.common.model.ServerType
import io.github.erenche.syncclipboard.common.util.Logger
import io.github.erenche.syncclipboard.common.util.SafeDiagnostics
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.LinearProgressIndicator
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.io.File
import kotlin.math.roundToInt

/**
 * 快捷设置磁贴拉起的半屏浮窗 — 无需切换到完整应用即可快速预览、分享、复制、保存或打开远端剪贴板内容，
 * 并支持在底部直接切换最近几条历史记录（方便找回稍早同步的图片/文件）。
 */
class QuickClipboardSheetActivity : ComponentActivity() {

    private var reloadTick = mutableIntStateOf(0)

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLangUtils.wrapContext(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        disableWindowTransition()
        ThemeState.sync(this)
        UiState.sync(this)

        setContent {
            AppTheme {
                QuickClipboardSheetContent(
                    reloadTick = reloadTick.intValue,
                    onDismissFinished = {
                        finish()
                        disableExitTransition()
                    },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        reloadTick.intValue++
    }

    private fun disableWindowTransition() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    private fun disableExitTransition() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }
}

private sealed class SheetSource {
    abstract val key: String
    abstract val type: ClipboardContentType
    abstract val text: String
    abstract val dataName: String?
    abstract val size: Long?
    abstract val hasData: Boolean
    abstract val hash: String?

    data class CurrentRemote(
        val profile: ProfileDto,
        val engineReady: Boolean,
    ) : SheetSource() {
        override val key: String = "remote:${profile.type}:${profile.hash}:${profile.dataName}:${profile.text.hashCode()}"
        override val type: ClipboardContentType = profile.type
        override val text: String = profile.text
        override val dataName: String? = profile.dataName
        override val size: Long? = profile.size
        override val hasData: Boolean = profile.hasData
        override val hash: String? = profile.hash
    }

    data class HistoryEntry(
        val item: HistoryItem,
    ) : SheetSource() {
        override val key: String = "history:${item.id}"
        override val type: ClipboardContentType = item.type
        override val text: String = item.text
        override val dataName: String? = item.dataName
        override val size: Long? = item.size
        override val hasData: Boolean = item.hasData
        override val hash: String? = item.profileHash
    }
}

private val sheetJson = Json { ignoreUnknownKeys = true }

@Composable
private fun QuickClipboardSheetContent(
    reloadTick: Int,
    onDismissFinished: () -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val containerSize = LocalWindowInfo.current.containerSize

    var visible by remember { mutableStateOf(false) }
    var dismissing by remember { mutableStateOf(false) }
    val dragOffsetPx = remember { Animatable(0f) }

    var remoteSource by remember { mutableStateOf<SheetSource.CurrentRemote?>(null) }
    var recentHistory by remember { mutableStateOf<List<HistoryItem>>(emptyList()) }
    /** null 表示当前选中“最新远端”，非 null 表示选中了某条历史记录 */
    var selectedHistoryId by remember { mutableStateOf<String?>(null) }

    var isFetchingRemote by remember { mutableStateOf(true) }
    var localFile by remember { mutableStateOf<File?>(null) }
    var isDownloadingFile by remember { mutableStateOf(false) }
    var downloadProgress by remember { mutableStateOf<Float?>(null) }
    var downloadFailed by remember { mutableStateOf(false) }
    var retryToken by remember { mutableIntStateOf(0) }
    var saving by remember { mutableStateOf(false) }

    val activeSource: SheetSource? = remember(remoteSource, recentHistory, selectedHistoryId) {
        val histId = selectedHistoryId
        if (histId != null) {
            recentHistory.firstOrNull { it.id == histId }?.let { SheetSource.HistoryEntry(it) }
                ?: remoteSource
        } else {
            remoteSource ?: recentHistory.firstOrNull()?.let { SheetSource.HistoryEntry(it) }
        }
    }

    fun dismiss() {
        if (dismissing) return
        dismissing = true
        visible = false
        scope.launch {
            delay(210)
            onDismissFinished()
        }
    }

    suspend fun loadRecentHistory() {
        val loaded = runCatching {
            val bundle = SyncClipboardBridge.with(context)
                .to(PackageNames.SYSTEM_UI)
                .key(BridgeKeys.GET_HISTORY_PAGED)
                .payload(Bundle().apply {
                    putInt("offset", 0)
                    putInt("limit", 12)
                })
                .await(timeout = 4000)
            val json = bundle.getString("items")
            if (!json.isNullOrBlank()) {
                sheetJson.decodeFromString(ListSerializer(HistoryItem.serializer()), json)
            } else {
                emptyList()
            }
        }.getOrElse { emptyList() }
        if (loaded.isNotEmpty() || recentHistory.isEmpty()) {
            recentHistory = loaded
        }
    }

    suspend fun loadRemote(forceFetch: Boolean) {
        isFetchingRemote = true
        try {
            val bundle = runCatching {
                SyncClipboardBridge.with(context)
                    .to(PackageNames.SYSTEM_UI)
                    .key(BridgeKeys.GET_CURRENT_CLIPBOARD)
                    .payload(Bundle().apply { putBoolean("forceFetch", forceFetch) })
                    .await(timeout = 4000)
            }.getOrNull()

            val profileFromEngine = bundle?.getString("profile")?.let {
                runCatching { sheetJson.decodeFromString(ProfileDto.serializer(), it) }.getOrNull()
            }
            if (profileFromEngine != null) {
                val engineReady = !bundle.getString("filePath").isNullOrBlank()
                remoteSource = SheetSource.CurrentRemote(profileFromEngine, engineReady)
            } else {
                // 引擎未响应时，普通模式下尝试直连服务器兜底获取（syncclipboard / webdav）
                val fallback = withContext(Dispatchers.IO) {
                    val config = Prefs.loadConfig(context)
                    val server = config.servers.getOrNull(config.activeServerIndex)
                    if (!config.useRootNetworkModule && server != null && server.type != ServerType.s3) {
                        ServerApi(server).getClipboard()
                    } else {
                        null
                    }
                }
                if (fallback != null) {
                    remoteSource = SheetSource.CurrentRemote(fallback, engineReady = false)
                }
            }
        } finally {
            isFetchingRemote = false
        }
    }

    // 首次进入和 onNewIntent 触发加载
    LaunchedEffect(Unit) {
        visible = true
    }

    LaunchedEffect(reloadTick) {
        launch { loadRemote(forceFetch = true) }
        launch { loadRecentHistory() }
    }

    // 监听引擎剪贴板更新广播：forceFetch 完成或后台下载落盘后自动刷新
    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (!BridgeSecurity.isTrustedSender(ctx, this, BridgeSecurity.PERMISSION_SYSTEM_EVENT)) return
                if (intent.action == BridgeKeys.EVENT_CLIPBOARD_CHANGED) {
                    scope.launch {
                        loadRemote(forceFetch = false)
                        loadRecentHistory()
                    }
                }
            }
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(BridgeKeys.EVENT_CLIPBOARD_CHANGED),
            BridgeSecurity.PERMISSION_SYSTEM_EVENT,
            null,
            ContextCompat.RECEIVER_EXPORTED,
        )
        onDispose {
            runCatching { context.unregisterReceiver(receiver) }
        }
    }

    // 选中项变化或手动重试时，自动获取/下载附件文件
    LaunchedEffect(activeSource?.key, retryToken) {
        val source = activeSource
        localFile = null
        downloadFailed = false
        downloadProgress = null
        if (source == null || !source.hasData || source.type == ClipboardContentType.Text) {
            isDownloadingFile = false
            return@LaunchedEffect
        }
        isDownloadingFile = true
        try {
            val resolved = resolveSourceFile(context, source, remoteSource) { progress ->
                downloadProgress = progress
            }
            if (resolved != null && resolved.isFile && resolved.length() > 0) {
                localFile = resolved
                downloadFailed = false
            } else {
                downloadFailed = true
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.warn("QuickSheet", "Download failed: ${SafeDiagnostics.failure(e)}")
            downloadFailed = true
        } finally {
            isDownloadingFile = false
        }
    }

    // 为图片附件异步解码缩放后的预览位图
    var previewBitmap by remember(localFile?.absolutePath, localFile?.lastModified()) {
        mutableStateOf<Bitmap?>(null)
    }
    LaunchedEffect(localFile, activeSource?.type) {
        val file = localFile
        if (file == null || activeSource?.type != ClipboardContentType.Image) {
            previewBitmap = null
            return@LaunchedEffect
        }
        val reqWidth = (containerSize.width - with(density) { 48.dp.roundToPx() }).coerceAtLeast(1)
        val reqHeight = with(density) { 260.dp.roundToPx().coerceAtLeast(1) }
        previewBitmap = withContext(Dispatchers.IO) {
            decodeSampledBitmap(file, reqWidth, reqHeight)
        }
    }

    BackHandler { dismiss() }

    val maxSheetHeight = with(density) { (containerSize.height * 0.72f).toDp() }
    val dismissThresholdPx = with(density) { 110.dp.toPx() }

    Box(modifier = Modifier.fillMaxSize()) {
        // 半透明遮罩
        AnimatedVisibility(
            visible = visible,
            enter = fadeIn(tween(180)),
            exit = fadeOut(tween(180)),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(ComposeColor.Black.copy(alpha = 0.44f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { dismiss() },
                    )
            )
        }

        // 底部半屏浮窗
        AnimatedVisibility(
            visible = visible,
            enter = slideInVertically(
                animationSpec = tween(240, easing = FastOutSlowInEasing),
                initialOffsetY = { it },
            ),
            exit = slideOutVertically(
                animationSpec = tween(200, easing = FastOutSlowInEasing),
                targetOffsetY = { it },
            ),
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            val sheetShape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = maxSheetHeight)
                    .offset { IntOffset(0, dragOffsetPx.value.roundToInt().coerceAtLeast(0)) }
                    .clip(sheetShape)
                    .background(MiuixTheme.colorScheme.surface)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    )
                    .navigationBarsPadding()
                    .padding(bottom = 14.dp),
            ) {
                // 顶部拖拽条 + 标题栏（支持下拉关闭）
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .pointerInput(Unit) {
                            detectVerticalDragGestures(
                                onVerticalDrag = { change, dragAmount ->
                                    change.consume()
                                    val next = (dragOffsetPx.value + dragAmount).coerceAtLeast(0f)
                                    scope.launch { dragOffsetPx.snapTo(next) }
                                },
                                onDragEnd = {
                                    if (dragOffsetPx.value > dismissThresholdPx) {
                                        dismiss()
                                    } else {
                                        scope.launch {
                                            dragOffsetPx.animateTo(0f, tween(180))
                                        }
                                    }
                                },
                                onDragCancel = {
                                    scope.launch { dragOffsetPx.animateTo(0f, tween(180)) }
                                },
                            )
                        }
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 10.dp, bottom = 4.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            modifier = Modifier
                                .width(36.dp)
                                .height(4.dp)
                                .clip(CircleShape)
                                .background(MiuixTheme.colorScheme.onBackgroundVariant.copy(alpha = 0.3f))
                        )
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 20.dp, end = 12.dp, top = 4.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.quick_sheet_title),
                                fontSize = 18.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MiuixTheme.colorScheme.onSurface,
                            )
                            val subtitle = activeSource?.let { sourceSubtitle(it) }
                            if (!subtitle.isNullOrBlank()) {
                                Text(
                                    text = subtitle,
                                    fontSize = 12.sp,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }

                        IconButton(
                            onClick = {
                                selectedHistoryId = null
                                scope.launch {
                                    loadRemote(forceFetch = true)
                                    loadRecentHistory()
                                }
                            },
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = stringResource(R.string.action_refresh),
                                tint = MiuixTheme.colorScheme.onSurface,
                                modifier = Modifier.size(20.dp),
                            )
                        }

                        IconButton(
                            onClick = {
                                val intent = Intent(context, MainActivity::class.java).apply {
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                                }
                                context.startActivity(intent)
                                dismiss()
                            },
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                                contentDescription = stringResource(R.string.quick_sheet_open_app),
                                tint = MiuixTheme.colorScheme.onSurface,
                                modifier = Modifier.size(20.dp),
                            )
                        }

                        IconButton(onClick = { dismiss() }) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = stringResource(R.string.action_close),
                                tint = MiuixTheme.colorScheme.onSurface,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                }

                // 主内容区（可滚动，防止超长文本或大预览撑爆小屏）
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    when {
                        isFetchingRemote && activeSource == null -> {
                            Card(modifier = Modifier.fillMaxWidth()) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(20.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.main_loading),
                                        fontSize = 14.sp,
                                        color = MiuixTheme.colorScheme.onSurface,
                                    )
                                    LinearProgressIndicator(
                                        progress = null,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                            }
                        }

                        activeSource == null -> {
                            Card(modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(16.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = stringResource(R.string.main_no_content),
                                        fontSize = 14.sp,
                                        color = MiuixTheme.colorScheme.onBackgroundVariant,
                                    )
                                    TextButton(
                                        text = stringResource(R.string.action_refresh),
                                        onClick = {
                                            scope.launch {
                                                loadRemote(forceFetch = true)
                                                loadRecentHistory()
                                            }
                                        },
                                        colors = ButtonDefaults.textButtonColorsPrimary(),
                                        minHeight = 34.dp,
                                        minWidth = 0.dp,
                                        insideMargin = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    )
                                }
                            }
                        }

                        else -> {
                            QuickContentPreviewCard(
                                source = activeSource,
                                localFile = localFile,
                                previewBitmap = previewBitmap,
                                isDownloading = isDownloadingFile,
                                downloadProgress = downloadProgress,
                                downloadFailed = downloadFailed,
                                onRetryDownload = { retryToken++ },
                                onPreviewClick = {
                                    val file = localFile ?: return@QuickContentPreviewCard
                                    RemoteAttachmentHelper.openFile(context, file, activeSource.type)
                                        .onSuccess { dismiss() }
                                        .onFailure {
                                            Toast.makeText(
                                                context,
                                                resources.getString(R.string.quick_sheet_open_failed),
                                                Toast.LENGTH_SHORT,
                                            ).show()
                                        }
                                },
                            )

                            QuickActionRow(
                                source = activeSource,
                                fileReady = localFile != null,
                                busy = isDownloadingFile || saving,
                                onShare = {
                                    if (activeSource.type == ClipboardContentType.Text) {
                                        RemoteAttachmentHelper.shareText(
                                            context,
                                            activeSource.text,
                                            resources.getString(R.string.action_share),
                                        ).onSuccess { dismiss() }
                                    } else {
                                        val file = localFile ?: return@QuickActionRow
                                        RemoteAttachmentHelper.shareFiles(
                                            context,
                                            file,
                                            activeSource.type,
                                            resources.getString(R.string.action_share),
                                        ).onSuccess {
                                            dismiss()
                                        }.onFailure {
                                            Toast.makeText(
                                                context,
                                                resources.getString(R.string.quick_sheet_share_failed),
                                                Toast.LENGTH_SHORT,
                                            ).show()
                                        }
                                    }
                                },
                                onCopy = {
                                    if (activeSource.type == ClipboardContentType.Text) {
                                        RemoteAttachmentHelper.copyTextToClipboard(context, activeSource.text)
                                            .onSuccess {
                                                Toast.makeText(context, R.string.history_copied, Toast.LENGTH_SHORT).show()
                                                dismiss()
                                            }
                                    } else {
                                        val file = localFile ?: return@QuickActionRow
                                        RemoteAttachmentHelper.copyFilesToClipboard(context, file, activeSource.type)
                                            .onSuccess {
                                                Toast.makeText(context, R.string.history_copied, Toast.LENGTH_SHORT).show()
                                                dismiss()
                                            }
                                            .onFailure {
                                                Toast.makeText(
                                                    context,
                                                    resources.getString(R.string.quick_sheet_copy_failed),
                                                    Toast.LENGTH_SHORT,
                                                ).show()
                                            }
                                    }
                                },
                                onSave = {
                                    val file = localFile ?: return@QuickActionRow
                                    saving = true
                                    scope.launch {
                                        try {
                                            val result = RemoteAttachmentHelper.saveToDevice(
                                                context = context,
                                                file = file,
                                                contentType = activeSource.type,
                                                displayNameOverride = activeSource.dataName,
                                            )
                                            result.onSuccess { saved ->
                                                val msg = when {
                                                    saved.imagesSaved > 0 && saved.filesSaved == 0 ->
                                                        resources.getString(R.string.quick_sheet_saved_gallery)
                                                    saved.filesSaved > 0 && saved.imagesSaved == 0 ->
                                                        resources.getString(R.string.quick_sheet_saved_downloads)
                                                    else ->
                                                        resources.getString(R.string.quick_sheet_saved_count, saved.total)
                                                }
                                                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                            }.onFailure {
                                                Toast.makeText(
                                                    context,
                                                    resources.getString(R.string.quick_sheet_save_failed),
                                                    Toast.LENGTH_SHORT,
                                                ).show()
                                            }
                                        } finally {
                                            saving = false
                                        }
                                    }
                                },
                                onOpen = {
                                    val file = localFile ?: return@QuickActionRow
                                    RemoteAttachmentHelper.openFile(context, file, activeSource.type)
                                        .onSuccess { dismiss() }
                                        .onFailure {
                                            Toast.makeText(
                                                context,
                                                resources.getString(R.string.quick_sheet_open_failed),
                                                Toast.LENGTH_SHORT,
                                            ).show()
                                        }
                                },
                            )
                        }
                    }

                    // 最近记录快速切换条（便于拿到刚刚被文本覆盖掉的图片/文件）
                    val switchableHistory = remember(recentHistory, remoteSource) {
                        val currentRemote = remoteSource
                        recentHistory.filterNot { item ->
                            if (currentRemote == null || item.type != currentRemote.type) {
                                false
                            } else {
                                val remoteHash = currentRemote.hash?.trim().orEmpty()
                                val itemHash = item.profileHash.trim()
                                val sameHash = remoteHash.isNotEmpty() && (
                                    itemHash.equals(remoteHash, ignoreCase = true) ||
                                        itemHash.substringAfter('-', itemHash)
                                            .equals(remoteHash.substringAfter('-', remoteHash), ignoreCase = true)
                                    )
                                val sameText = item.type == ClipboardContentType.Text &&
                                    item.text == currentRemote.text
                                val sameAttachment = item.type != ClipboardContentType.Text &&
                                    !currentRemote.dataName.isNullOrBlank() &&
                                    item.dataName == currentRemote.dataName &&
                                    (currentRemote.size == null || item.size == null || item.size == currentRemote.size)
                                sameHash || sameText || sameAttachment
                            }
                        }.take(8)
                    }
                    val activeHistoryId = selectedHistoryId
                        ?: if (remoteSource == null) recentHistory.firstOrNull()?.id else null
                    val showRecentStrip = switchableHistory.isNotEmpty() &&
                        (remoteSource != null || switchableHistory.size > 1)
                    if (showRecentStrip) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = stringResource(R.string.quick_sheet_recent),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                color = MiuixTheme.colorScheme.onBackgroundVariant,
                                modifier = Modifier.padding(start = 4.dp, top = 2.dp),
                            )
                            LazyRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                contentPadding = PaddingValues(horizontal = 2.dp, vertical = 2.dp),
                            ) {
                                if (remoteSource != null) {
                                    item(key = "chip_latest") {
                                        RecentItemChip(
                                            type = remoteSource!!.type,
                                            label = stringResource(R.string.quick_sheet_latest),
                                            selected = selectedHistoryId == null,
                                            onClick = { selectedHistoryId = null },
                                        )
                                    }
                                }
                                items(switchableHistory, key = { it.id }) { item ->
                                    val label = when (item.type) {
                                        ClipboardContentType.Image,
                                        ClipboardContentType.File,
                                        ClipboardContentType.Group ->
                                            item.dataName?.takeIf { it.isNotBlank() }
                                                ?: item.text.lineSequence().firstOrNull().orEmpty()
                                        ClipboardContentType.Text ->
                                            item.text.replace('\n', ' ').trim()
                                    }.ifBlank { typeLabel(item.type) }.take(14)

                                    RecentItemChip(
                                        type = item.type,
                                        label = label,
                                        selected = activeHistoryId == item.id,
                                        onClick = { selectedHistoryId = item.id },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QuickContentPreviewCard(
    source: SheetSource,
    localFile: File?,
    previewBitmap: Bitmap?,
    isDownloading: Boolean,
    downloadProgress: Float?,
    downloadFailed: Boolean,
    onRetryDownload: () -> Unit,
    onPreviewClick: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when (source.type) {
                ClipboardContentType.Image -> {
                    if (previewBitmap != null) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 120.dp, max = 220.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(MiuixTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                                .clickable(onClick = onPreviewClick),
                            contentAlignment = Alignment.Center,
                        ) {
                            Image(
                                bitmap = previewBitmap.asImageBitmap(),
                                contentDescription = stringResource(R.string.history_image_preview),
                                contentScale = ContentScale.Fit,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 220.dp),
                            )
                        }
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Image,
                            contentDescription = null,
                            tint = MiuixTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = source.dataName ?: source.text.ifBlank { stringResource(R.string.type_image) },
                            fontSize = 14.sp,
                            color = MiuixTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        val fileSize = localFile?.length() ?: source.size
                        if (fileSize != null && fileSize > 0) {
                            Text(
                                text = RemoteAttachmentHelper.formatFileSize(fileSize),
                                fontSize = 12.sp,
                                color = MiuixTheme.colorScheme.onBackgroundVariant,
                            )
                        }
                    }
                }

                ClipboardContentType.File, ClipboardContentType.Group -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(44.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.12f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = if (source.type == ClipboardContentType.Group) {
                                    Icons.Rounded.FolderZip
                                } else {
                                    Icons.AutoMirrored.Rounded.InsertDriveFile
                                },
                                contentDescription = null,
                                tint = MiuixTheme.colorScheme.primary,
                                modifier = Modifier.size(24.dp),
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = source.dataName?.takeIf { it.isNotBlank() }
                                    ?: source.text.lineSequence().firstOrNull().orEmpty(),
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Medium,
                                color = MiuixTheme.colorScheme.onSurface,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val fileSize = localFile?.length() ?: source.size
                            if (fileSize != null && fileSize > 0) {
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = RemoteAttachmentHelper.formatFileSize(fileSize),
                                    fontSize = 12.sp,
                                    color = MiuixTheme.colorScheme.onBackgroundVariant,
                                )
                            }
                        }
                    }
                    if (source.type == ClipboardContentType.Group && source.text.isNotBlank()) {
                        val lines = remember(source.text) {
                            source.text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
                        }
                        if (lines.isNotEmpty()) {
                            val preview = lines.take(4).joinToString("\n") +
                                if (lines.size > 4) "\n…" else ""
                            Text(
                                text = preview,
                                fontSize = 12.sp,
                                lineHeight = 18.sp,
                                color = MiuixTheme.colorScheme.onBackgroundVariant,
                                maxLines = 5,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                ClipboardContentType.Text -> {
                    Text(
                        text = source.text,
                        fontSize = 14.sp,
                        lineHeight = 20.sp,
                        color = MiuixTheme.colorScheme.onSurface,
                        maxLines = 7,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (isDownloading) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    LinearProgressIndicator(
                        progress = downloadProgress?.takeIf { it > 0f },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        text = if (downloadProgress != null && downloadProgress > 0f) {
                            stringResource(R.string.quick_sheet_downloading_progress, (downloadProgress * 100).roundToInt())
                        } else {
                            stringResource(R.string.quick_sheet_downloading)
                        },
                        fontSize = 12.sp,
                        color = MiuixTheme.colorScheme.onBackgroundVariant,
                    )
                }
            } else if (downloadFailed) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = stringResource(R.string.transfer_failed),
                        fontSize = 13.sp,
                        color = MiuixTheme.colorScheme.error,
                    )
                    TextButton(
                        text = stringResource(R.string.transfer_retry),
                        onClick = onRetryDownload,
                        colors = ButtonDefaults.textButtonColorsPrimary(),
                        minHeight = 32.dp,
                        minWidth = 0.dp,
                        insideMargin = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun QuickActionRow(
    source: SheetSource,
    fileReady: Boolean,
    busy: Boolean,
    onShare: () -> Unit,
    onCopy: () -> Unit,
    onSave: () -> Unit,
    onOpen: () -> Unit,
) {
    if (source.type == ClipboardContentType.Text) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            QuickActionTile(
                icon = Icons.Rounded.ContentCopy,
                label = stringResource(R.string.action_copy),
                primary = true,
                enabled = source.text.isNotEmpty(),
                onClick = onCopy,
                modifier = Modifier.weight(1f),
            )
            QuickActionTile(
                icon = Icons.Rounded.Share,
                label = stringResource(R.string.action_share),
                primary = false,
                enabled = source.text.isNotEmpty(),
                onClick = onShare,
                modifier = Modifier.weight(1f),
            )
        }
    } else {
        val enabled = fileReady && !busy
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            QuickActionTile(
                icon = Icons.Rounded.Share,
                label = stringResource(R.string.action_share),
                primary = true,
                enabled = enabled,
                onClick = onShare,
                modifier = Modifier.weight(1f),
            )
            QuickActionTile(
                icon = Icons.Rounded.ContentCopy,
                label = stringResource(R.string.action_copy),
                primary = false,
                enabled = enabled,
                onClick = onCopy,
                modifier = Modifier.weight(1f),
            )
            QuickActionTile(
                icon = Icons.Rounded.Download,
                label = stringResource(R.string.action_download),
                primary = false,
                enabled = enabled,
                onClick = onSave,
                modifier = Modifier.weight(1f),
            )
            QuickActionTile(
                icon = Icons.AutoMirrored.Rounded.OpenInNew,
                label = stringResource(R.string.action_view),
                primary = false,
                enabled = enabled,
                onClick = onOpen,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun QuickActionTile(
    icon: ImageVector,
    label: String,
    primary: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bgColor = when {
        primary && enabled -> MiuixTheme.colorScheme.primary
        primary && !enabled -> MiuixTheme.colorScheme.primary.copy(alpha = 0.35f)
        enabled -> MiuixTheme.colorScheme.surfaceContainer
        else -> MiuixTheme.colorScheme.surfaceContainer.copy(alpha = 0.5f)
    }
    val contentColor = when {
        primary -> MiuixTheme.colorScheme.onPrimary.copy(alpha = if (enabled) 1f else 0.7f)
        enabled -> MiuixTheme.colorScheme.onSurface
        else -> MiuixTheme.colorScheme.onSurface.copy(alpha = 0.4f)
    }

    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(bgColor)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 12.dp, horizontal = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = contentColor,
            modifier = Modifier.size(20.dp),
        )
        Text(
            text = label,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = contentColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun RecentItemChip(
    type: ClipboardContentType,
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    val bg = if (selected) {
        MiuixTheme.colorScheme.primary.copy(alpha = 0.16f)
    } else {
        MiuixTheme.colorScheme.surfaceContainer
    }
    val borderColor = if (selected) {
        MiuixTheme.colorScheme.primary.copy(alpha = 0.6f)
    } else {
        ComposeColor.Transparent
    }
    val contentColor = if (selected) {
        MiuixTheme.colorScheme.primary
    } else {
        MiuixTheme.colorScheme.onSurface
    }

    Row(
        modifier = Modifier
            .clip(shape)
            .background(bg)
            .border(1.dp, borderColor, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(
            imageVector = typeIcon(type),
            contentDescription = null,
            tint = contentColor,
            modifier = Modifier.size(15.dp),
        )
        Text(
            text = label,
            fontSize = 12.sp,
            color = contentColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun typeLabel(type: ClipboardContentType): String = when (type) {
    ClipboardContentType.Text -> stringResource(R.string.type_text)
    ClipboardContentType.Image -> stringResource(R.string.type_image)
    ClipboardContentType.File -> stringResource(R.string.type_file)
    ClipboardContentType.Group -> stringResource(R.string.type_group)
}

private fun typeIcon(type: ClipboardContentType): ImageVector = when (type) {
    ClipboardContentType.Image -> Icons.Rounded.Image
    ClipboardContentType.File -> Icons.Rounded.Description
    ClipboardContentType.Group -> Icons.Rounded.FolderZip
    ClipboardContentType.Text -> Icons.Rounded.TextFields
}

@Composable
private fun sourceSubtitle(source: SheetSource): String {
    val label = typeLabel(source.type)
    return when (source.type) {
        ClipboardContentType.Text ->
            "$label · ${stringResource(R.string.quick_sheet_text_length, source.text.length)}"
        ClipboardContentType.Group -> {
            val count = source.text.lineSequence().count { it.isNotBlank() }
            if (count > 0) "$label · ${stringResource(R.string.quick_sheet_group_count, count)}" else label
        }
        ClipboardContentType.Image, ClipboardContentType.File -> {
            val sizeText = source.size?.takeIf { it > 0 }?.let { RemoteAttachmentHelper.formatFileSize(it) }
            if (sizeText != null) "$label · $sizeText" else label
        }
    }
}

private suspend fun resolveSourceFile(
    context: Context,
    source: SheetSource,
    currentRemote: SheetSource.CurrentRemote?,
    onProgress: (Float) -> Unit,
): File? {
    return when (source) {
        is SheetSource.CurrentRemote -> {
            RemoteAttachmentHelper.fetchRemoteProfileFile(
                context = context,
                profile = source.profile,
                engineReady = source.engineReady,
                onProgress = onProgress,
            )
        }
        is SheetSource.HistoryEntry -> {
            val item = source.item
            // 若该历史条目与当前远端一致，优先走远端文件缓存/引擎通道
            if (currentRemote != null &&
                currentRemote.profile.type == item.type &&
                !currentRemote.profile.hash.isNullOrBlank() &&
                currentRemote.profile.hash.equals(item.profileHash, ignoreCase = true)
            ) {
                RemoteAttachmentHelper.fetchRemoteProfileFile(
                    context = context,
                    profile = currentRemote.profile,
                    engineReady = currentRemote.engineReady,
                    onProgress = onProgress,
                )?.let { return it }
            }

            // 复用本地历史缓存（与 HistoryActivity 共享同一文件名）
            val safeName = (item.dataName ?: "file_${item.id}")
                .replace(Regex("[/\\\\]"), "_")
            val cachedDest = File(context.cacheDir, "hist_${item.id}_$safeName")
            val existing = withContext(Dispatchers.IO) {
                cachedDest.takeIf { it.isFile && it.length() > 0 }
                    ?: item.fileUri?.let { File(it) }?.takeIf { it.isFile && it.length() > 0 }
            }
            if (existing != null) {
                onProgress(1f)
                return existing
            }

            val config = Prefs.loadConfig(context)
            downloadHistoryFile(context, config, item, cachedDest, onProgress)
        }
    }
}

private fun decodeSampledBitmap(file: File, requestWidth: Int, requestHeight: Int): Bitmap? {
    if (!file.isFile || file.length() <= 0L) return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

    var sampleSize = 1
    while (
        bounds.outWidth / sampleSize > requestWidth * 2 ||
        bounds.outHeight / sampleSize > requestHeight * 2
    ) {
        sampleSize *= 2
    }
    return BitmapFactory.decodeFile(
        file.absolutePath,
        BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        },
    )
}
