package io.github.erenche.syncclipboard.app.activity

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.erenche.syncclipboard.app.R
import io.github.erenche.syncclipboard.app.compose.theme.AppTheme
import io.github.erenche.syncclipboard.app.util.UiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Slider
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme

class CoverEditorActivity : BaseActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { CoverEditor(intent.data) { finish() } }
    }
}

@Composable
internal fun CoverEditor(uri: Uri?, close: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val editor = androidx.lifecycle.viewmodel.compose.viewModel<CoverEditorModel>()
    LaunchedEffect(uri) { editor.load(uri) }
    AppTheme {
        BackHandler(enabled = editor.saving) {}
        LaunchedEffect(editor.failed, editor.saved) {
            if (editor.failed) {
                Toast.makeText(context, R.string.cover_failed, Toast.LENGTH_SHORT).show()
                editor.failed = false
                if (editor.source == null) close()
            }
            if (editor.saved) close()
        }
        val photo = editor.source
        val colors = MiuixTheme.colorScheme
        Box(Modifier.fillMaxSize().background(colors.surface).safeDrawingPadding(), contentAlignment = Alignment.Center) {
            if (photo == null) Text(stringResource(R.string.main_loading))
            else CropEditor(photo, if (uri == null) storedCrop(context) else CoverCrop(),
                editor.saving, cancel = { close() }, save = { crop, aspect -> editor.save(crop, aspect, uri != null) })
        }
    }
}

internal class CoverEditorModel(private val app: Application) : AndroidViewModel(app) {
    var source by mutableStateOf<Bitmap?>(null)
        private set
    var saving by mutableStateOf(false)
        private set
    var saved by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
    private var started = false

    fun load(uri: Uri?) {
        if (started) return
        started = true
        viewModelScope.launch {
            try {
                source = withContext(Dispatchers.IO) { loadArtwork(app, uri) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failed = true
            }
        }
    }

    fun save(crop: CoverCrop, aspect: Float, replace: Boolean) {
        val bitmap = source ?: return
        if (saving || saved) return
        saving = true
        viewModelScope.launch {
            try {
                val seed = withContext(Dispatchers.IO) { saveArtwork(app, bitmap, crop, aspect, replace) }
                publishArtwork(app, seed)
                saved = true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failed = true
            } finally {
                saving = false
            }
        }
    }
}

private val cropSaver = listSaver<CoverCrop, Float>(
    save = { listOf(it.zoom, it.x, it.y) },
    restore = { CoverCrop(it[0], it[1], it[2]) }
)

@Composable
private fun CropEditor(
    photo: Bitmap, initial: CoverCrop, saving: Boolean, cancel: () -> Unit, save: (CoverCrop, Float) -> Unit
) {
    var crop by rememberSaveable(stateSaver = cropSaver) { mutableStateOf(initial) }
    val imageRatio = photo.width.toFloat() / photo.height
    val aspect = measuredCoverAspect.takeIf { it > 0f } ?: if (UiState.panorama) .7f else 2f
    val colors = MiuixTheme.colorScheme
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(text = stringResource(R.string.action_cancel), enabled = !saving, onClick = cancel)
            Text(stringResource(R.string.crop_title), fontSize = 17.sp, color = colors.onSurface)
            TextButton(text = stringResource(if (saving) R.string.crop_saving else R.string.action_save),
                enabled = !saving, onClick = { save(crop, aspect) })
        }
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            Box(Modifier.aspectRatio(aspect).clip(RoundedCornerShape(18.dp))
                .pointerInput(photo, aspect, saving) {
                    if (!saving) detectTransformGestures { center, pan, zoom, _ ->
                        crop = crop.transform(imageRatio, aspect, zoom,
                            center.x / size.width, center.y / size.height, pan.x / size.width, pan.y / size.height)
                    }
                }) {
                CropImage(photo, crop, Modifier.matchParentSize())
                Canvas(Modifier.matchParentSize()) {
                    for (part in 1..2) {
                        val x = size.width * part / 3
                        val y = size.height * part / 3
                        drawLine(Color.White.copy(alpha = .52f), Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
                        drawLine(Color.White.copy(alpha = .52f), Offset(0f, y), Offset(size.width, y), 1.dp.toPx())
                    }
                }
            }
        }
        Text(stringResource(R.string.crop_hint), fontSize = 13.sp, color = colors.onSurfaceVariantSummary)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.crop_zoom) + " " + "%.1f×".format(crop.zoom), fontSize = 14.sp)
            Slider(value = crop.zoom, enabled = !saving, modifier = Modifier.weight(1f),
                valueRange = 1f..CoverCrop.MAX_ZOOM, onValueChange = {
                    crop = crop.transform(imageRatio, aspect, it / crop.zoom)
                })
            TextButton(text = stringResource(R.string.crop_reset), enabled = !saving, onClick = { crop = CoverCrop() })
        }
    }
}
