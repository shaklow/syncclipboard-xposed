package io.github.erenche.syncclipboard.app.transfer

import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import io.github.erenche.syncclipboard.app.net.ServerApi
import io.github.erenche.syncclipboard.bridge.BridgeKeys
import io.github.erenche.syncclipboard.bridge.SyncClipboardBridge
import io.github.erenche.syncclipboard.common.PackageNames
import io.github.erenche.syncclipboard.common.model.AppConfig
import io.github.erenche.syncclipboard.common.model.HistoryItem
import io.github.erenche.syncclipboard.common.model.activeServer
import io.github.erenche.syncclipboard.common.model.serverStorageKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File

internal suspend fun downloadHistoryFile(
    context: Context, config: AppConfig, item: HistoryItem, destination: File, progress: ((Float) -> Unit)? = null
): File? = withContext(Dispatchers.IO) {
    val server = config.activeServer() ?: return@withContext null
    val call = currentCoroutineContext()
    if (!config.useRootNetworkModule) {
        return@withContext ServerApi(server).downloadHistoryData(item.type, item.profileHash, destination, progress) {
            !call.isActive
        }
    }
    io.github.erenche.syncclipboard.xposed.api.RootControl.client(context, config)?.use { client ->
        val path = client.downloadHistoryData("${item.type.name}-${item.profileHash}", destination.path)
        if (path != null) progress?.invoke(1f)
        return@withContext path?.let(::File)
    }
    val reply = SyncClipboardBridge.with(context)
        .to(PackageNames.SYSTEM_UI)
        .key(BridgeKeys.GET_HISTORY_ATTACHMENT)
        .payload(Bundle().apply {
            putString("id", item.id)
            putString("serverKey", config.serverStorageKey())
        }).await(timeout = 130_000)
    val descriptor = if (Build.VERSION.SDK_INT >= 33) {
        reply.getParcelable("pfd", ParcelFileDescriptor::class.java)
    } else {
        @Suppress("DEPRECATION")
        reply.getParcelable<ParcelFileDescriptor>("pfd")
    } ?: return@withContext null
    val size = reply.getLong("size", -1L)
    val temporary = try {
        File.createTempFile("history-", ".part", destination.parentFile)
    } catch (e: Exception) {
        descriptor.close()
        throw e
    }
    try {
        ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input ->
            temporary.outputStream().buffered().use { output ->
                val buffer = ByteArray(64 * 1024)
                var copied = 0L
                while (true) {
                    call.ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                    copied += count
                    if (size > 0) progress?.invoke((copied.toFloat() / size).coerceIn(0f, 1f))
                }
                check(size < 0 || copied == size)
            }
        }
        call.ensureActive()
        check(temporary.renameTo(destination)) { "Could not save the history attachment" }
        progress?.invoke(1f)
        destination
    } finally {
        temporary.delete()
    }
}
