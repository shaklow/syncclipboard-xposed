package io.github.erenche.syncclipboard.app.activity

import android.app.WallpaperColors
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.AtomicFile
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.erenche.syncclipboard.app.R
import io.github.erenche.syncclipboard.app.util.ThemeState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.io.File

private fun artwork(context: Context) = AtomicFile(File(context.noBackupFilesDir, "cover.jpg"))
private var revision by mutableIntStateOf(0)

private suspend fun importCover(context: Context, uri: Uri) = withContext(Dispatchers.IO) {
    val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
        val size = info.size
        val scale = minOf(1f, 1600f / maxOf(size.width, size.height))
        decoder.setTargetSize((size.width * scale).toInt().coerceAtLeast(1), (size.height * scale).toInt().coerceAtLeast(1))
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    }
    val seed = WallpaperColors.fromBitmap(bitmap).primaryColor.toArgb()
    val file = artwork(context)
    val stream = file.startWrite()
    try {
        check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, stream))
        file.finishWrite(stream)
        seed
    } catch (e: Exception) {
        file.failWrite(stream)
        throw e
    }
}

@Composable
internal fun rememberCover(): Bitmap? {
    val context = LocalContext.current
    return produceState<Bitmap?>(null, revision) {
        value = withContext(Dispatchers.IO) {
            runCatching { artwork(context).openRead().use { BitmapFactory.decodeStream(it) } }.getOrNull()
        }
    }.value
}

@Composable
internal fun CoverPreferences() {
    val context = LocalContext.current
    val photo = rememberCover()
    LaunchedEffect(photo) {
        if (photo != null && ThemeState.coverSeed == 0) {
            val seed = withContext(Dispatchers.Default) { WallpaperColors.fromBitmap(photo).primaryColor.toArgb() }
            ThemeState.setCoverSeed(context, seed)
        }
    }
    val scope = rememberCoroutineScope()
    var importing by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) scope.launch {
            importing = true
            try {
                ThemeState.setCoverSeed(context, importCover(context, uri))
                revision++
            } catch (_: java.io.IOException) {
                android.widget.Toast.makeText(context, R.string.cover_failed, android.widget.Toast.LENGTH_SHORT).show()
            } catch (_: RuntimeException) {
                android.widget.Toast.makeText(context, R.string.cover_failed, android.widget.Toast.LENGTH_SHORT).show()
            } finally {
                importing = false
            }
        }
    }
    Card(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).fillMaxWidth()) {
        CoverArt(Modifier.fillMaxWidth().height(112.dp), photo)
        ArrowPreference(title = stringResource(R.string.cover_choose), onClick = {
            if (!importing) picker.launch("image/*")
        })
        if (photo != null) {
            ArrowPreference(title = stringResource(R.string.cover_reset), onClick = {
                if (!importing) {
                    artwork(context).delete()
                    ThemeState.setCoverSeed(context, 0)
                    revision++
                }
            })
        }
    }
}

@Composable
internal fun CoverArt(modifier: Modifier, photo: Bitmap? = rememberCover()) {
    val colors = MiuixTheme.colorScheme
    val sky = colors.primary
    val base = colors.surface
    Box(modifier) {
        if (photo != null) {
            Image(photo.asImageBitmap(), null, Modifier.matchParentSize(), contentScale = ContentScale.Crop)
        } else Canvas(Modifier.matchParentSize()) {
            val w = size.width
            val h = size.height
            drawRect(Brush.linearGradient(listOf(lerp(base, sky, .44f), lerp(base, sky, .09f))))
            val sun = Offset(w * .72f, h * .39f)
            drawCircle(Brush.radialGradient(listOf(Color.White.copy(.36f), Color.Transparent),
                center = sun, radius = h * .5f), h * .5f, sun)
            drawCircle(Color.White.copy(.68f), minOf(h * .208f, w * .225f), sun)
            // Two tiny birds over the ridge, drawn at the scale of the cover.
            for ((x, y) in listOf(.29f to .32f, .37f to .24f)) {
                val a = w*x
                val b = h*y
                val r = minOf(w, h) * .048f
                drawPath(Path().apply {
                    moveTo(a-r, b)
                    quadraticTo(a-r*.3f, b-r*.18f, a, b+r*.42f)
                    quadraticTo(a+r*.16f, b-r*.28f, a+r, b-r*.32f)
                }, colors.onSurface.copy(alpha = .45f),
                    style = androidx.compose.ui.graphics.drawscope.Stroke(width = 1.5.dp.toPx(), cap = StrokeCap.Round))
            }
            fun ridge(top: Float, crest: Float, alpha: Float) {
                val path = Path().apply {
                    moveTo(0f, h * top)
                    cubicTo(.35f*w, h*(top-.48f), .47f*w, h*(crest+.46f), w, h*crest)
                    lineTo(w,h)
                    lineTo(0f,h)
                    close()
                }
                drawPath(path, sky.copy(alpha = alpha))
            }
            ridge(.66f, .24f, .22f)
            ridge(.84f, .42f, .38f)
            ridge(1.06f, .61f, .68f)
        }
        Box(Modifier.matchParentSize().background(Brush.verticalGradient(
            0f to base.copy(alpha = 0f), .42f to base.copy(alpha = .03f), 1f to base
        )))
    }
}
