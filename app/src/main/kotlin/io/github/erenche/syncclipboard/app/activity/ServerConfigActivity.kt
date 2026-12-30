package io.github.erenche.syncclipboard.app.activity

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

import io.github.erenche.syncclipboard.app.R
import io.github.erenche.syncclipboard.app.component.BlurredBar
import io.github.erenche.syncclipboard.app.component.rememberBlurBackdrop
import io.github.erenche.syncclipboard.app.compose.AppToolBarListContainer
import io.github.erenche.syncclipboard.app.compose.NavigationBackIcon
import io.github.erenche.syncclipboard.app.compose.theme.AppTheme
import io.github.erenche.syncclipboard.app.util.UiState
import io.github.erenche.syncclipboard.bridge.BridgeKeys
import io.github.erenche.syncclipboard.bridge.SyncClipboardBridge
import io.github.erenche.syncclipboard.common.Prefs
import io.github.erenche.syncclipboard.common.model.AppConfig
import io.github.erenche.syncclipboard.common.model.ServerConfig
import io.github.erenche.syncclipboard.common.model.ServerType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import io.github.erenche.syncclipboard.xposed.api.ClientFactory

import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Add
import top.yukonga.miuix.kmp.icon.extended.CloudFill
import top.yukonga.miuix.kmp.icon.extended.Hide
import top.yukonga.miuix.kmp.icon.extended.Link
import top.yukonga.miuix.kmp.icon.extended.Ok
import top.yukonga.miuix.kmp.icon.extended.Show
import top.yukonga.miuix.kmp.icon.extended.Store
import top.yukonga.miuix.kmp.overlay.OverlayDialog
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 独立承载服务器编辑页，使系统能够接管 Activity 级预测性返回动画。
 * 编辑页不再在 MainActivity 内部模拟固定方向的平移动画。
 */
class ServerConfigActivity : BaseActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            ServerEditHost(
                serverIndex = intent.getIntExtra(EXTRA_SERVER_INDEX, -1),
                onFinished = { changed ->
                    if (changed) setResult(Activity.RESULT_OK)
                    finish()
                }
            )
        }
    }

    companion object {
        const val EXTRA_SERVER_INDEX = "server_index"
    }
}

/**
 * 编辑页状态与配置保存逻辑。配置保存后通过结果通知列表页刷新，
 * 同时继续把配置推送给 SystemUI 中的同步引擎。
 */
@Composable
private fun ServerEditHost(
    serverIndex: Int,
    onFinished: (changed: Boolean) -> Unit,
) {
    val context = LocalContext.current
    var appConfig by remember { mutableStateOf(Prefs.loadConfig(context)) }
    var showDeleteConfirm by remember { mutableStateOf(false) }

    val effectiveIndex = serverIndex.takeIf { it in appConfig.servers.indices } ?: -1
    val editingServer = effectiveIndex.takeIf { it >= 0 }?.let { appConfig.servers[it] }

    fun saveAndFinish(config: AppConfig): Boolean {
        if (!io.github.erenche.syncclipboard.app.ConfigSyncCoordinator.save(context, config)) return false
        appConfig = config
        onFinished(true)
        return true
    }

    ServerEditPage(
        server = editingServer,
        serverIndex = effectiveIndex,
        isActive = effectiveIndex >= 0 && effectiveIndex == appConfig.activeServerIndex,
        bottomPadding = 0.dp,
        showDeleteConfirm = showDeleteConfirm,
        onRequestDelete = { showDeleteConfirm = true },
        onDismissDelete = { showDeleteConfirm = false },
        onConfirmDelete = {
            if (effectiveIndex >= 0) {
                val servers = appConfig.servers.toMutableList()
                servers.removeAt(effectiveIndex)
                var newConfig = appConfig.copy(servers = servers)
                if (effectiveIndex == appConfig.activeServerIndex) {
                    newConfig = newConfig.copy(activeServerIndex = if (servers.isEmpty()) -1 else 0)
                } else if (effectiveIndex < appConfig.activeServerIndex) {
                    newConfig = newConfig.copy(activeServerIndex = appConfig.activeServerIndex - 1)
                }
                showDeleteConfirm = false
                saveAndFinish(newConfig)
            }
        },
        onSetActive = if (effectiveIndex >= 0 && effectiveIndex != appConfig.activeServerIndex) {
            {
                saveAndFinish(appConfig.copy(activeServerIndex = effectiveIndex))
            }
        } else null,
        onBack = { onFinished(false) },
        onSave = { newServer ->
            val servers = appConfig.servers.toMutableList()
            if (effectiveIndex >= 0) {
                servers[effectiveIndex] = newServer
            } else {
                servers.add(newServer)
            }
            var newConfig = appConfig.copy(servers = servers)
            if (appConfig.activeServerIndex < 0) {
                newConfig = newConfig.copy(activeServerIndex = 0)
            }
            if (saveAndFinish(newConfig)) {
                Toast.makeText(context,
                    if (effectiveIndex >= 0) R.string.server_updated else R.string.server_added,
                    Toast.LENGTH_SHORT).show()
            }
        }
    )
}

/**
 * 服务器管理界面 — 服务器列表页。
 *
 * 服务器编辑页由 [ServerConfigActivity] 独立承载，返回时使用系统默认的
 * Activity 预测性返回动画，从而和其他独立页面保持一致。
 */
@Composable
fun ServerConfigScreen(
    bottomPadding: Dp = 0.dp,
    canBack: Boolean = true,
) {
    val context = LocalContext.current
    val activity = context as? Activity

    var appConfig by remember { mutableStateOf(Prefs.loadConfig(context)) }

    val editLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            // 编辑页已将配置写入共享首选项，返回列表后刷新显示。
            appConfig = Prefs.loadConfig(context)
        }
    }

    fun openEditor(index: Int) {
        editLauncher.launch(
            Intent(context, ServerConfigActivity::class.java).apply {
                putExtra(ServerConfigActivity.EXTRA_SERVER_INDEX, index)
            }
        )
    }

    LaunchedEffect(Unit) { io.github.erenche.syncclipboard.app.ConfigSyncCoordinator.retry() }

    ServerListPane(
        appConfig = appConfig,
        bottomPadding = bottomPadding,
        canBack = canBack,
        onBack = { activity?.finish() },
        onAddServer = { openEditor(-1) },
        onEditServer = { index -> openEditor(index) },
    )
}

/**
 * 服务器列表页（背景层）
 */
@Composable
private fun ServerListPane(
    appConfig: AppConfig,
    bottomPadding: Dp,
    canBack: Boolean,
    onBack: () -> Unit,
    onAddServer: () -> Unit,
    onEditServer: (Int) -> Unit,
) {
    val context = LocalContext.current

    AppToolBarListContainer(
        title = stringResource(R.string.activity_server_config),
        canBack = canBack,
        onBack = onBack,
        bottomPadding = bottomPadding,
        actions = {
            IconButton(onClick = onAddServer) {
                Icon(
                    modifier = Modifier.size(26.dp),
                    imageVector = MiuixIcons.Add,
                    contentDescription = stringResource(R.string.server_add)
                )
            }
        }
    ) {
        val servers = appConfig.servers
        val activeIndex = appConfig.activeServerIndex

        if (servers.isEmpty()) {
            item("empty") {
                Card(
                    modifier = Modifier
                        .padding(horizontal = 16.dp, vertical = 32.dp)
                        .fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(40.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = stringResource(R.string.no_server_configured),
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium,
                            color = MiuixTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = stringResource(R.string.no_server_hint),
                            fontSize = 13.sp,
                            color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        TextButton(
                            text = stringResource(R.string.server_add),
                            onClick = onAddServer
                        )
                    }
                }
            }
        } else {
            item("server_list") {
                Card(
                    modifier = Modifier
                        .padding(start = 16.dp, top = 16.dp, end = 16.dp)
                        .fillMaxWidth()
                ) {
                    servers.forEachIndexed { index, server ->
                        val isActive = index == activeIndex
                        Column {
                            ArrowPreference(
                                title = server.name ?: server.url,
                                summary = buildServerSummary(server, context),
                                startAction = {
                                    Box(
                                        modifier = Modifier
                                            .size(32.dp)
                                            .background(
                                                color = MiuixTheme.colorScheme.primary.copy(alpha = if (isActive) 0.12f else 0.06f),
                                                shape = RoundedCornerShape(10.dp)
                                            ),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            imageVector = serverTypeIcon(server.type),
                                            contentDescription = null,
                                            tint = if (isActive) MiuixTheme.colorScheme.primary
                                                else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                },
                                endActions = {
                                    if (isActive) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Icon(
                                                imageVector = MiuixIcons.Ok,
                                                contentDescription = stringResource(R.string.server_active),
                                                tint = MiuixTheme.colorScheme.primary,
                                                modifier = Modifier.size(14.dp)
                                            )
                                            Spacer(modifier = Modifier.width(4.dp))
                                            Text(
                                                text = stringResource(R.string.server_active),
                                                fontSize = 12.sp,
                                                color = MiuixTheme.colorScheme.primary
                                            )
                                        }
                                    }
                                },
                                onClick = { onEditServer(index) }
                            )
                            if (index < servers.lastIndex) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(horizontal = 16.dp),
                                    color = MiuixTheme.colorScheme.dividerLine
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * 服务器类型对应图标
 */
private fun serverTypeIcon(type: ServerType): androidx.compose.ui.graphics.vector.ImageVector =
    when (type) {
        ServerType.syncclipboard -> MiuixIcons.Link
        ServerType.webdav -> MiuixIcons.CloudFill
        ServerType.s3 -> MiuixIcons.Store
    }

/**
 * 构建服务器摘要文本（"当前使用"状态由条目右侧徽章展示，摘要不再重复）
 */
private fun buildServerSummary(server: ServerConfig, context: android.content.Context): String {
    val typeLabel = when (server.type) {
        ServerType.syncclipboard -> context.getString(R.string.server_type_syncclipboard)
        ServerType.webdav -> context.getString(R.string.server_type_webdav)
        ServerType.s3 -> context.getString(R.string.server_type_s3)
    }
    return typeLabel
}

// ═══════════════════════════════════════════════════════════════
// 服务器编辑页 — 整页表单（新建/编辑共用）
// ═══════════════════════════════════════════════════════════════

@Composable
private fun ServerEditPage(
    server: ServerConfig?,
    serverIndex: Int,
    isActive: Boolean,
    bottomPadding: Dp,
    showDeleteConfirm: Boolean,
    onRequestDelete: () -> Unit,
    onDismissDelete: () -> Unit,
    onConfirmDelete: () -> Unit,
    onSetActive: (() -> Unit)?,
    onBack: () -> Unit,
    onSave: (ServerConfig) -> Unit
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val focusManager = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    val isEditing = server != null

    // 使用 TextFieldState（BasicTextField 2）保持文本/光标/输入法组合态同步，避免光标乱跳
    var serverType by remember(serverIndex) { mutableStateOf(server?.type ?: ServerType.syncclipboard) }
    val nameState = rememberTextFieldState(initialText = server?.name ?: "")
    val urlState = rememberTextFieldState(initialText = server?.url ?: "")
    val usernameState = rememberTextFieldState(initialText = server?.username ?: "")
    val passwordState = rememberTextFieldState(initialText = server?.password ?: "")
    val regionState = rememberTextFieldState(initialText = server?.region ?: "")
    val bucketNameState = rememberTextFieldState(initialText = server?.bucketName ?: "")
    val objectPrefixState = rememberTextFieldState(initialText = server?.objectPrefix ?: "")
    // 保留旧配置的缺省值，首次切换后明确记录用户选择。
    var pathStyleChoice by remember(serverIndex) {
        mutableStateOf(if (server?.type == ServerType.s3) server.forcePathStyle else false)
    }
    val forcePathStyle = pathStyleChoice ?: urlState.text.isNotBlank()
    var showPassword by remember { mutableStateOf(false) }
    var isTesting by remember { mutableStateOf(false) }
    val passwordOutputTransformation = remember(showPassword) {
        if (showPassword) {
            null
        } else {
            OutputTransformation {
                // 必须逐字符 1:1 替换：整段 replace(0, length, ...) 会被 Compose OffsetMappingCalculator
                // 视为单个不可分块，导致输入第 2 个字符后光标/选区来回乱跳。
                for (i in 0 until length) {
                    replace(i, i + 1, "\u2022")
                }
            }
        }
    }

    fun buildServerConfig(): ServerConfig {
        val name = nameState.text.toString()
        val url = urlState.text.toString()
        val username = usernameState.text.toString()
        val password = passwordState.text.toString()
        val region = regionState.text.toString()
        val bucketName = bucketNameState.text.toString()
        val objectPrefix = objectPrefixState.text.toString()
        return ServerConfig(
            type = serverType,
            name = name.ifBlank { null },
            // 粘贴的地址常带换行或空格，保存前去掉，否则连接直接失败。
            url = url.trim(),
            username = username.trim(),
            password = password,
            region = if (serverType == ServerType.s3 && region.isNotBlank()) region.trim() else null,
            bucketName = if (serverType == ServerType.s3) bucketName.trim() else null,
            objectPrefix = if (serverType == ServerType.s3 && objectPrefix.isNotBlank()) objectPrefix.trim() else null,
            forcePathStyle = if (serverType == ServerType.s3) pathStyleChoice else null
        )
    }

    /** 必填字段校验，返回错误提示（null 表示通过） */
    fun validateForm(): String? = when (serverType) {
        ServerType.s3 -> when {
            usernameState.text.isBlank() -> resources.getString(R.string.server_access_key_required)
            passwordState.text.isBlank() -> resources.getString(R.string.server_secret_key_required)
            bucketNameState.text.isBlank() -> resources.getString(R.string.server_bucket_required)
            else -> null
        }
        else -> when {
            urlState.text.isBlank() -> resources.getString(R.string.server_url_required)
            usernameState.text.isBlank() -> resources.getString(R.string.server_username_required)
            passwordState.text.isBlank() -> resources.getString(R.string.server_password_required)
            else -> null
        }
    }

    // 全屏无裁剪 LazyColumn + contentPadding 承载 IME / 导航栏高度：
    // 1. 视口永远占满全屏（绝不在外层加 imePadding 裁切），键盘弹起/收起/切换全程无黑边；
    // 2. 小米 HyperOS 切换普通输入法 ↔ 安全密码键盘时系统会先销毁旧 IME（WindowInsets.ime 短暂归零）
    //    再拉起安全键盘；对 contentPadding.bottom 做收缩防抖，防止短暂归零把滚动位置重置到顶部；
    // 3. 表单整体放在单个 item 中，不回收输入框；键盘稳定后由 BringIntoViewRequester 确保焦点框在键盘上方。
    AppTheme {
        val backdrop = rememberBlurBackdrop(UiState.blur)
        val blurActive = backdrop != null
        val density = LocalDensity.current
        val rawImePx = WindowInsets.ime.getBottom(density)
        val navBottomPx = WindowInsets.navigationBars.getBottom(density)
        val imeContentPaddingPx = remember { Animatable(0f) }

        LaunchedEffect(rawImePx) {
            if (rawImePx > imeContentPaddingPx.value) {
                imeContentPaddingPx.snapTo(rawImePx.toFloat())
            } else if (rawImePx == 0 && imeContentPaddingPx.value > 0f) {
                delay(320)
                imeContentPaddingPx.animateTo(0f, tween(180))
            }
        }
        val bottomInset = with(density) {
            maxOf(imeContentPaddingPx.value, navBottomPx.toFloat()).toDp()
        }

        Scaffold(
            topBar = {
                BlurredBar(backdrop) {
                    SmallTopAppBar(
                        title = stringResource(if (isEditing) R.string.server_edit else R.string.server_add),
                        navigationIcon = { NavigationBackIcon(onBack) },
                        color = if (blurActive) Color.Transparent else MiuixTheme.colorScheme.surface
                    )
                }
            }
        ) { paddingValues ->
            val topPadding = paddingValues.calculateTopPadding()
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .then(if (blurActive) Modifier.layerBackdrop(backdrop) else Modifier)
            ) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        top = topPadding,
                        bottom = bottomPadding + bottomInset + 16.dp
                    ),
                    overscrollEffect = null,
                ) {
                    item(key = "server_edit_form") {
                        Column(modifier = Modifier.fillMaxWidth()) {
                    // ── 服务器类型 ─────────────────────────────────────
                    SectionTitle(text = stringResource(R.string.server_type_label))
                    Card(
                        modifier = Modifier
                            .padding(horizontal = 16.dp)
                            .fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(vertical = 6.dp)) {
                            ServerType.entries.forEach { type ->
                                ServerTypeOption(
                                    type = type,
                                    isSelected = serverType == type,
                                    onClick = { serverType = type }
                                )
                            }
                        }
                    }

                    // ── 连接信息 ───────────────────────────────────────
                    SectionTitle(text = stringResource(R.string.server_section_connection))
                    Card(
                        modifier = Modifier
                            .padding(horizontal = 16.dp)
                            .fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            TextField(
                                state = nameState,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .bringIntoViewOnIme(rawImePx),
                                label = stringResource(R.string.server_name),
                                lineLimits = TextFieldLineLimits.SingleLine,
                                keyboardOptions = KeyboardOptions(
                                    keyboardType = KeyboardType.Text,
                                    imeAction = ImeAction.Next,
                                ),
                                onKeyboardAction = { focusManager.moveFocus(FocusDirection.Down) },
                            )
                            Spacer(modifier = Modifier.height(10.dp))

                            TextField(
                                state = urlState,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .bringIntoViewOnIme(rawImePx),
                                label = stringResource(R.string.server_url),
                                lineLimits = TextFieldLineLimits.SingleLine,
                                keyboardOptions = KeyboardOptions(
                                    keyboardType = KeyboardType.Uri,
                                    autoCorrectEnabled = false,
                                    imeAction = ImeAction.Next,
                                ),
                                onKeyboardAction = { focusManager.moveFocus(FocusDirection.Down) },
                            )
                            Spacer(modifier = Modifier.height(10.dp))

                            TextField(
                                state = usernameState,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .bringIntoViewOnIme(rawImePx),
                                label = if (serverType == ServerType.s3) stringResource(R.string.server_access_key)
                                    else stringResource(R.string.server_username),
                                lineLimits = TextFieldLineLimits.SingleLine,
                                keyboardOptions = KeyboardOptions(
                                    keyboardType = KeyboardType.Ascii,
                                    autoCorrectEnabled = false,
                                    imeAction = ImeAction.Next,
                                ),
                                onKeyboardAction = { focusManager.moveFocus(FocusDirection.Down) },
                            )
                            Spacer(modifier = Modifier.height(10.dp))

                            TextField(
                                state = passwordState,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .bringIntoViewOnIme(rawImePx),
                                label = if (serverType == ServerType.s3) stringResource(R.string.server_secret_key)
                                    else stringResource(R.string.server_password),
                                lineLimits = TextFieldLineLimits.SingleLine,
                                outputTransformation = passwordOutputTransformation,
                                keyboardOptions = KeyboardOptions(
                                    keyboardType = KeyboardType.Password,
                                    autoCorrectEnabled = false,
                                    imeAction = if (serverType == ServerType.s3) ImeAction.Next else ImeAction.Done,
                                ),
                                onKeyboardAction = {
                                    if (serverType == ServerType.s3) {
                                        focusManager.moveFocus(FocusDirection.Down)
                                    } else {
                                        focusManager.clearFocus()
                                    }
                                },
                                trailingIcon = {
                                    IconButton(onClick = { showPassword = !showPassword }) {
                                        Icon(
                                            imageVector = if (showPassword) MiuixIcons.Hide else MiuixIcons.Show,
                                            contentDescription = stringResource(
                                                if (showPassword) R.string.password_hide else R.string.password_show
                                            ),
                                            tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }
                            )
                        }
                    }

                    // ── S3 专用字段 ────────────────────────────────────
                    if (serverType == ServerType.s3) {
                        SectionTitle(text = stringResource(R.string.server_section_s3))
                        Card(
                            modifier = Modifier
                                .padding(horizontal = 16.dp)
                                .fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(16.dp)) {
                                TextField(
                                    state = regionState,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .bringIntoViewOnIme(rawImePx),
                                    label = stringResource(R.string.server_region),
                                    lineLimits = TextFieldLineLimits.SingleLine,
                                    keyboardOptions = KeyboardOptions(
                                        keyboardType = KeyboardType.Ascii,
                                        autoCorrectEnabled = false,
                                        imeAction = ImeAction.Next,
                                    ),
                                    onKeyboardAction = { focusManager.moveFocus(FocusDirection.Down) },
                                )
                                Spacer(modifier = Modifier.height(10.dp))

                                TextField(
                                    state = bucketNameState,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .bringIntoViewOnIme(rawImePx),
                                    label = stringResource(R.string.server_bucket),
                                    lineLimits = TextFieldLineLimits.SingleLine,
                                    keyboardOptions = KeyboardOptions(
                                        keyboardType = KeyboardType.Ascii,
                                        autoCorrectEnabled = false,
                                        imeAction = ImeAction.Next,
                                    ),
                                    onKeyboardAction = { focusManager.moveFocus(FocusDirection.Down) },
                                )
                                Spacer(modifier = Modifier.height(10.dp))

                                TextField(
                                    state = objectPrefixState,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .bringIntoViewOnIme(rawImePx),
                                    label = stringResource(R.string.server_prefix),
                                    lineLimits = TextFieldLineLimits.SingleLine,
                                    keyboardOptions = KeyboardOptions(
                                        keyboardType = KeyboardType.Ascii,
                                        autoCorrectEnabled = false,
                                        imeAction = ImeAction.Done,
                                    ),
                                    onKeyboardAction = { focusManager.clearFocus() },
                                )
                                Spacer(modifier = Modifier.height(10.dp))

                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { pathStyleChoice = !forcePathStyle }
                                        .padding(vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Switch(
                                        checked = forcePathStyle,
                                        onCheckedChange = { pathStyleChoice = it }
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = stringResource(R.string.server_path_style),
                                        fontSize = 14.sp,
                                        color = MiuixTheme.colorScheme.onSurface
                                    )
                                }
                                Text(
                                    text = stringResource(R.string.server_path_style_hint),
                                    fontSize = 13.sp,
                                    color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                                )
                            }
                        }
                    }

                    // ── 操作 ──────────────────────────────────────────
                    SectionTitle(text = stringResource(R.string.server_section_actions))
                    Column(modifier = Modifier.padding(horizontal = 16.dp)) {
                        // 设为当前服务器（编辑且未激活时）
                        if (onSetActive != null && !isActive) {
                            TextButton(
                                text = stringResource(R.string.server_set_active),
                                colors = ButtonDefaults.textButtonColorsPrimary(),
                                onClick = onSetActive,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                        }

                        // 测试连接
                        TextButton(
                            text = if (isTesting) stringResource(R.string.server_testing)
                            else stringResource(R.string.action_test_connection),
                            onClick = {
                                if (isTesting) return@TextButton
                                focusManager.clearFocus()
                                // 测试允许 URL 为空（S3），只校验非 S3 的 URL
                                val testError = when (serverType) {
                                    ServerType.s3 -> null
                                    else -> if (urlState.text.isBlank()) resources.getString(R.string.server_url_required) else null
                                }
                                if (testError != null) {
                                    Toast.makeText(context, testError, Toast.LENGTH_SHORT).show()
                                    return@TextButton
                                }

                                isTesting = true
                                scope.launch {
                                    try {
                                        val result = performTestConnection(context, buildServerConfig())
                                        Toast.makeText(
                                            context,
                                            result,
                                            Toast.LENGTH_LONG
                                        ).show()
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        Toast.makeText(
                                            context,
                                            resources.getString(R.string.server_test_fail) + ": ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    } finally {
                                        isTesting = false
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !isTesting
                        )
                    }

                    // ── 底部按钮行：删除（编辑时）/ 保存 ────────────────
                    Row(
                        modifier = Modifier
                            .padding(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 8.dp)
                            .fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        // 删除按钮（仅编辑时）— 错误色填充
                        if (isEditing) {
                            Button(
                                onClick = onRequestDelete,
                                modifier = Modifier.weight(1f),
                                minHeight = 40.dp,
                                minWidth = 0.dp,
                                insideMargin = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                                colors = ButtonColors(
                                    color = MiuixTheme.colorScheme.errorContainer,
                                    disabledColor = MiuixTheme.colorScheme.errorContainer,
                                    contentColor = MiuixTheme.colorScheme.error,
                                    disabledContentColor = MiuixTheme.colorScheme.error
                                )
                            ) {
                                Text(stringResource(R.string.action_delete))
                            }
                        }

                        // 保存 — 主按钮
                        Button(
                            onClick = {
                                focusManager.clearFocus()
                                validateForm()?.let {
                                    Toast.makeText(context, it, Toast.LENGTH_SHORT).show()
                                    return@Button
                                }
                                onSave(buildServerConfig())
                            },
                            modifier = Modifier.weight(1f),
                            minHeight = 40.dp,
                            minWidth = 0.dp,
                            insideMargin = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                        ) {
                            Text(stringResource(R.string.action_save))
                        }
                    }
                        }
                    }
                }

                // ── 删除确认对话框（常驻组合以保留关闭动画）─────────
                OverlayDialog(
                    show = showDeleteConfirm,
                    title = stringResource(R.string.server_delete),
                    summary = stringResource(
                        R.string.server_delete_confirm,
                        server?.name ?: server?.url ?: ""
                    ),
                    onDismissRequest = onDismissDelete
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        TextButton(
                            text = stringResource(R.string.action_cancel),
                            onClick = onDismissDelete,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(
                            text = stringResource(R.string.action_delete),
                            onClick = onConfirmDelete,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        }
    }
}

/**
 * 服务器类型选项行 — 图标 + 标题/说明 + 单选，选中态高亮。
 */
@Composable
private fun ServerTypeOption(
    type: ServerType,
    isSelected: Boolean,
    onClick: () -> Unit
) {
    val primary = MiuixTheme.colorScheme.primary
    val label = when (type) {
        ServerType.syncclipboard -> stringResource(R.string.server_type_syncclipboard)
        ServerType.webdav -> stringResource(R.string.server_type_webdav)
        ServerType.s3 -> stringResource(R.string.server_type_s3)
    }
    val desc = when (type) {
        ServerType.syncclipboard -> stringResource(R.string.server_type_syncclipboard_desc)
        ServerType.webdav -> stringResource(R.string.server_type_webdav_desc)
        ServerType.s3 -> stringResource(R.string.server_type_s3_desc)
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 6.dp, vertical = 3.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(if (isSelected) primary.copy(alpha = 0.08f) else Color.Transparent)
            .clickable { onClick() }
            .padding(horizontal = 10.dp, vertical = 10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .background(
                        color = if (isSelected) primary.copy(alpha = 0.15f)
                            else MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.08f),
                        shape = RoundedCornerShape(10.dp)
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = serverTypeIcon(type),
                    contentDescription = null,
                    tint = if (isSelected) primary else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.size(19.dp)
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = label,
                    fontSize = 15.sp,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (isSelected) primary else MiuixTheme.colorScheme.onSurface
                )
                Text(
                    text = desc,
                    fontSize = 12.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                )
            }
            RadioButton(
                selected = isSelected,
                onClick = onClick
            )
        }
    }
}

/**
 * 当输入框获得焦点且软键盘稳定展开后，确保该输入框滚入键盘上方的可视区域。
 */
@Composable
private fun Modifier.bringIntoViewOnIme(rawImePx: Int): Modifier {
    val requester = remember { BringIntoViewRequester() }
    var isFocused by remember { mutableStateOf(false) }
    LaunchedEffect(isFocused, rawImePx) {
        if (isFocused && rawImePx > 0) {
            delay(50)
            requester.bringIntoView()
        }
    }
    return this
        .bringIntoViewRequester(requester)
        .onFocusChanged { isFocused = it.isFocused }
}

/**
 * 页面内的小节标题
 */
@Composable
private fun SectionTitle(text: String) {
    Box(modifier = Modifier.padding(start = 16.dp, top = 18.dp, bottom = 8.dp)) {
        SmallTitle(text = text)
    }
}

/** 分别从 App 和 SystemUI 执行只读协议检查，不改变当前服务器。 */
private suspend fun performTestConnection(context: android.content.Context, config: ServerConfig): String =
    withContext(Dispatchers.IO) {
        val appResult = try {
            withTimeout(10_000L) {
                ClientFactory.createClient(config).use { it.testConnection() }
            }
            context.getString(R.string.server_test_protocol_success)
        } catch (_: TimeoutCancellationException) {
            context.getString(R.string.server_test_timeout)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            context.getString(R.string.server_test_fail) + ": ${io.github.erenche.syncclipboard.common.util.SafeDiagnostics.failure(e)}"
        }
        val payload = Bundle().apply { putString("server", Json.encodeToString(ServerConfig.serializer(), config)) }
        val reply = SyncClipboardBridge.with(context)
            .to(io.github.erenche.syncclipboard.common.PackageNames.SYSTEM_UI)
            .key(BridgeKeys.TEST_CONNECTION)
            .payload(payload)
            .await(timeout = 14_000L)
        val engineResult = when {
            !reply.containsKey("success") -> context.getString(R.string.server_test_engine_unavailable)
            reply.getBoolean("success") -> context.getString(R.string.server_test_protocol_success)
            else -> context.getString(R.string.server_test_fail) + ": " + reply.getString("error").orEmpty()
        }
        val resultFormat = if (reply.getBoolean("rootNetwork") || Prefs.loadConfig(context).useRootNetworkModule) {
            R.string.server_test_root_process_results
        } else {
            R.string.server_test_process_results
        }
        context.getString(resultFormat, appResult, engineResult)
    }
