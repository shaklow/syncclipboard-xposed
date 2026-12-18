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
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import android.content.Intent
import androidx.compose.ui.layout.onSizeChanged
import io.github.erenche.syncclipboard.common.extensions.defaultSharedPreferences
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.erenche.syncclipboard.app.R
import io.github.erenche.syncclipboard.app.util.ThemeState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.io.File

private fun artwork(context: Context) = AtomicFile(File(context.noBackupFilesDir, "cover.jpg"))
private var revision by mutableIntStateOf(0)
internal val LocalCover = staticCompositionLocalOf<State<Bitmap?>?> { null }

internal fun storedCrop(context: Context): CoverCrop {
    val prefs = context.defaultSharedPreferences
    return CoverCrop(
        prefs.getFloat("cover_zoom", 1f).coerceIn(1f, CoverCrop.MAX_ZOOM),
        prefs.getFloat("cover_x", .5f).coerceIn(0f, 1f),
        prefs.getFloat("cover_y", .5f).coerceIn(0f, 1f)
    )
}

internal fun loadArtwork(context: Context, uri: Uri?): Bitmap {
    if (uri == null) return artwork(context).openRead().use { checkNotNull(BitmapFactory.decodeStream(it)) }
    return ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
        val size = info.size
        val scale = minOf(1f, 2560f / maxOf(size.width, size.height))
        decoder.setTargetSize((size.width * scale).toInt().coerceAtLeast(1), (size.height * scale).toInt().coerceAtLeast(1))
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    }
}

internal fun saveArtwork(context: Context, bitmap: Bitmap, crop: CoverCrop, aspect: Float, replace: Boolean): Int {
    val region = crop.region(bitmap.width, bitmap.height, aspect)
    val visible = Bitmap.createBitmap(bitmap, region.left, region.top, region.width, region.height)
    val seed = WallpaperColors.fromBitmap(visible).primaryColor.toArgb()
    if (visible !== bitmap) visible.recycle()
    // Keep the uncropped source so the user can reframe it without repeated JPEG recompression.
    if (replace) {
        val file = artwork(context)
        val stream = file.startWrite()
        try {
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 93, stream))
            file.finishWrite(stream)
        } catch (e: Exception) {
            file.failWrite(stream)
            throw e
        }
    }
    check(context.defaultSharedPreferences.edit().putFloat("cover_zoom", crop.zoom)
        .putFloat("cover_x", crop.x).putFloat("cover_y", crop.y).commit())
    return seed
}

internal fun publishArtwork(context: Context, seed: Int) {
    ThemeState.setCoverSeed(context, seed)
    revision++
}

@Composable
internal fun CropImage(bitmap: Bitmap, crop: CoverCrop, modifier: Modifier) {
    val image = remember(bitmap) { bitmap.asImageBitmap() }
    Canvas(modifier) {
        if (size.width < 1f || size.height < 1f) return@Canvas
        val src = crop.region(bitmap.width, bitmap.height, size.width / size.height)
        drawImage(image, srcOffset = IntOffset(src.left, src.top), srcSize = IntSize(src.width, src.height),
            dstSize = IntSize(size.width.toInt(), size.height.toInt()), filterQuality = FilterQuality.Medium)
    }
}

// Prefer the actual hero dimensions, including system insets, split layout and sidebar width.
internal var measuredCoverAspect: Float = 0f
    private set
internal fun Modifier.measureCover() = onSizeChanged {
    if (it.height > 0 && it.width > 0) measuredCoverAspect = it.width.toFloat() / it.height
}

@Composable
internal fun rememberCover(): Bitmap? = (LocalCover.current ?: loadCoverState()).value

@Composable
internal fun loadCoverState(): State<Bitmap?> {
    val context = LocalContext.current
    return produceState<Bitmap?>(null, revision) {
        value = withContext(Dispatchers.IO) {
            runCatching { artwork(context).openRead().use { BitmapFactory.decodeStream(it) } }.getOrNull()
        }
    }
}

@Composable
internal fun CoverPreferences() {
    val openPage = pageLauncher()
    val context = LocalContext.current
    val photo = rememberCover()
    LaunchedEffect(photo) {
        if (photo != null && ThemeState.coverSeed == 0) {
            val seed = withContext(Dispatchers.Default) { WallpaperColors.fromBitmap(photo).primaryColor.toArgb() }
            ThemeState.setCoverSeed(context, seed)
        }
    }
    fun edit(uri: Uri? = null) {
        openPage(Intent(context, CoverEditorActivity::class.java).apply {
            data = uri
            if (uri != null) addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        })
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) edit(uri)
    }
    Card(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).fillMaxWidth()) {
        CoverArt(Modifier.fillMaxWidth().height(112.dp), photo)
        ArrowPreference(title = stringResource(R.string.cover_choose), onClick = {
            picker.launch("image/*")
        })
        if (photo != null) {
            ArrowPreference(title = stringResource(R.string.crop_edit), onClick = { edit() })
            ArrowPreference(title = stringResource(R.string.cover_reset), onClick = {
                artwork(context).delete()
                context.defaultSharedPreferences.edit().remove("cover_zoom").remove("cover_x").remove("cover_y").apply()
                publishArtwork(context, 0)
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
            val context = LocalContext.current
            val crop = remember(revision) { storedCrop(context) }
            CropImage(photo, crop, Modifier.matchParentSize())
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
