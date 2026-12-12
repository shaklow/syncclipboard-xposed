package io.github.erenche.syncclipboard.xposed.sync

import android.content.Context
import io.github.erenche.syncclipboard.xposed.history.HistoryService
import io.github.erenche.syncclipboard.xposed.history.db.AppDatabase

/** Created only in standard mode. Release every Room handle before handing files to Root. */
internal class StandardHistory(private val context: Context) {
    private val services = mutableMapOf<String, HistoryService>()

    fun service(key: String) = services.getOrPut(key) { HistoryService(context, key) }

    fun close() {
        services.clear()
        AppDatabase.closeInstance()
    }
}
