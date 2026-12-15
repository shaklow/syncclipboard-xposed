package io.github.erenche.syncclipboard.app.activity

import android.os.Bundle
import android.provider.MediaStore
import androidx.activity.compose.setContent
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.text.font.FontWeight
import io.github.erenche.syncclipboard.common.model.SyncOverview
import io.github.erenche.syncclipboard.common.util.Logger
import kotlinx.serialization.json.Json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.erenche.syncclipboard.app.R
import io.github.erenche.syncclipboard.app.compose.AppToolBarListContainer
import io.github.erenche.syncclipboard.bridge.BridgeKeys
import io.github.erenche.syncclipboard.bridge.SyncClipboardBridge
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class LogActivity : BaseActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { LogScreen() }
    }
}

private data class LogLine(val raw: String, val source: String, val topic: String, val level: String)
private val header = Regex("""^.{23} \[(App|SystemUI|Root)] \[(\w+)] ([DIWE])/""")

private fun parseLogs(raw: String) = raw.lineSequence().mapNotNull { line ->
    val match = header.find(line) ?: return@mapNotNull null
    val (source, topic, level) = match.destructured
    LogLine(line, source, topic, level)
}.sortedByDescending { it.raw.take(23) }.toList()

@Composable
private fun LogFilter(title: Int, choices: Map<String, String>, selected: String, select: (String) -> Unit) {
    val colors = MiuixTheme.colorScheme
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 3.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Text(stringResource(title), color = colors.onSurface.copy(alpha = .65f), fontSize = 13.sp)
        (mapOf("" to stringResource(R.string.diag_all)) + choices).forEach { (value, label) ->
            val chosen = selected == value
            Text(label, fontSize = 13.sp, color = if (chosen) colors.primary else colors.onSurface,
                modifier = Modifier.background(if (chosen) colors.primary.copy(alpha = .14f)
                    else colors.onSurface.copy(alpha = .05f), RoundedCornerShape(12.dp))
                    .clickable { select(value) }.padding(horizontal = 12.dp, vertical = 9.dp))
        }
    }
}

@Composable
fun LogScreen() {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    var entries by remember { mutableStateOf(emptyList<LogLine>()) }
    var loading by remember { mutableStateOf(false) }
    var problem by remember { mutableIntStateOf(0) }
    var capture by remember { mutableStateOf("") }
    var query by remember { mutableStateOf("") }
    var source by remember { mutableStateOf("") }
    var topic by remember { mutableStateOf("") }
    var level by remember { mutableStateOf("") }

    suspend fun engine(key: String) = SyncClipboardBridge.with(context).to("com.android.systemui")
        .key(key).await(timeout = 5_000)

    fun load(clear: Boolean = false) {
        if (loading) return
        loading = true
        scope.launch {
            try {
                problem = 0
                if (clear) {
                    Logger.clear()
                    if (runCatching { engine(BridgeKeys.CLEAR_LOGS).getBoolean("success") }.getOrNull() != true)
                        problem = R.string.diag_clear_error
                }
                val response = runCatching { engine(BridgeKeys.GET_LOGS) }.getOrNull()
                val remote = response?.getString("logs")
                fun label(value: String?) = when (value) {
                    "Off" -> resources.getString(R.string.diag_off)
                    "Debug", "Info", "Warn", "Error" -> "$value+"
                    else -> "—"
                }
                val app = label(if (Logger.enabled) Logger.logLevel.name else "Off")
                capture = resources.getString(R.string.diag_capture, app, label(response?.getString("capture")))
                if (remote == null) problem = R.string.diag_read_error
                entries = withContext(Dispatchers.Default) { parseLogs(remote.orEmpty() + "\n" + Logger.getLogs()) }
            } finally {
                loading = false
            }
        }
    }

    val lines = remember(entries, query, source, topic, level) {
        entries.filter { (source.isEmpty() || it.source == source) && (topic.isEmpty() || it.topic == topic) &&
            (level.isEmpty() || it.level == level) && it.raw.contains(query.trim(), ignoreCase = true) }
    }

    fun export() {
        val selected = lines
        scope.launch {
            val result = runCatching {
                val status = runCatching { engine(BridgeKeys.GET_SYNC_STATUS).getString("overview")?.let {
                    Json.decodeFromString(SyncOverview.serializer(), it)
                } }.getOrNull()
                withContext(Dispatchers.IO) {
                    val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName
                    val name = "SyncClipboard_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date())}.txt"
                    val resolver = context.contentResolver
                    val uri = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, android.content.ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, name)
                        put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }))
                    try {
                        checkNotNull(resolver.openOutputStream(uri)).bufferedWriter().use { out ->
                            out.appendLine("SyncClipboard $version · Android ${android.os.Build.VERSION.RELEASE} · API ${android.os.Build.VERSION.SDK_INT}")
                            out.appendLine(capture)
                            out.appendLine(status?.let { resources.getString(it.phase.label()) } ?: resources.getString(R.string.sync_status_unavailable))
                            status?.details(context)?.forEach { (k, v) -> out.appendLine("$k  $v") }
                            out.appendLine()
                            selected.asReversed().forEach { out.appendLine(it.raw) }
                        }
                        resolver.update(uri, android.content.ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
                    } catch (e: Exception) {
                        resolver.delete(uri, null, null)
                        throw e
                    }
                    name
                }
            }
            android.widget.Toast.makeText(context, result.fold(
                { resources.getString(R.string.log_export_success, it) },
                { resources.getString(R.string.log_export_failed, it.javaClass.simpleName) }
            ), android.widget.Toast.LENGTH_LONG).show()
        }
    }

    LaunchedEffect(Unit) { load() }
    val topics = mapOf("Network" to stringResource(R.string.diag_network_topic),
        "Push" to stringResource(R.string.diag_push_topic), "Upload" to stringResource(R.string.diag_upload),
        "Download" to stringResource(R.string.diag_download), "History" to stringResource(R.string.diag_history_topic),
        "System" to stringResource(R.string.diag_system))
    var filtersOpen by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    AppToolBarListContainer(title = stringResource(R.string.item_log), canBack = true, largeTitle = true,
        onBack = { (context as? android.app.Activity)?.finish() }) {
        item("filters") {
            TextField(value = query, onValueChange = { query = it }, label = stringResource(R.string.log_search_hint),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), singleLine = true)
            Card(modifier = Modifier.padding(horizontal = 16.dp).fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().clickable { filtersOpen = !filtersOpen }.padding(16.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(stringResource(R.string.log_count, lines.size), fontWeight = FontWeight.SemiBold)
                        Text(stringResource(if (filtersOpen) R.string.diag_collapse else R.string.log_filters),
                            color = MiuixTheme.colorScheme.primary, fontSize = 14.sp)
                    }
                    Text(capture, fontSize = 12.sp, color = MiuixTheme.colorScheme.onSurface.copy(alpha = .7f))
                    val selected = listOf(source, level, topics[topic].orEmpty()).filter { it.isNotBlank() }
                    if (!filtersOpen && selected.isNotEmpty()) Text(selected.joinToString(" · "),
                        color = MiuixTheme.colorScheme.primary, fontSize = 13.sp)
                }
                androidx.compose.animation.AnimatedVisibility(visible = filtersOpen) {
                    Column(Modifier.padding(bottom = 12.dp)) {
                        LogFilter(R.string.diag_source, listOf("App", "SystemUI", "Root").associateWith { it }, source) { source = it }
                        LogFilter(R.string.diag_level, mapOf("E" to "Error", "W" to "Warn", "I" to "Info", "D" to "Debug"), level) { level = it }
                        LogFilter(R.string.diag_topic, topics, topic) { topic = it }
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(text = stringResource(R.string.action_refresh), onClick = { load() }, modifier = Modifier.weight(1f))
                TextButton(text = stringResource(R.string.log_export), onClick = { export() }, modifier = Modifier.weight(1f))
                TextButton(text = stringResource(R.string.diag_clear), onClick = { load(true) }, modifier = Modifier.weight(1f))
            }
            if (problem != 0) Text(stringResource(problem), color = MiuixTheme.colorScheme.error, modifier = Modifier.padding(16.dp))
            if (loading || lines.isEmpty()) Text(stringResource(when {
                loading -> R.string.main_loading
                entries.isEmpty() -> R.string.log_empty
                else -> R.string.diag_no_match
            }), modifier = Modifier.padding(16.dp))
        }
        items(lines) { line ->
            val colors = MiuixTheme.colorScheme
            Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 3.dp)) {
                Column(Modifier.padding(horizontal = 14.dp, vertical = 11.dp)) {
                    Text("${line.raw.substring(11, 23)}   ${line.source} · ${topics[line.topic]}   ${line.level}",
                        fontSize = 12.sp, fontWeight = FontWeight.Medium, color = when (line.level) {
                            "E" -> colors.error
                            "W" -> androidx.compose.ui.graphics.Color(0xFFCC791F)
                            else -> colors.primary
                        })
                    Spacer(Modifier.height(4.dp))
                    Text(line.raw.substringAfter("${line.level}/"), fontFamily = FontFamily.Monospace, fontSize = 12.sp,
                        color = colors.onSurface)
                }
            }
        }
    }
}
