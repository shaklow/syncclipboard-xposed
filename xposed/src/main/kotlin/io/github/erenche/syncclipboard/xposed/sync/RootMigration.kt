package io.github.erenche.syncclipboard.xposed.sync

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import io.github.erenche.syncclipboard.common.Prefs
import io.github.erenche.syncclipboard.common.util.Logger
import io.github.erenche.syncclipboard.xposed.api.RootClipboardClient
import io.github.erenche.syncclipboard.xposed.history.EngineStorage
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import java.io.File

/** One-way handover. Never opens Room or creates a database for a new account. */
internal class RootMigration(private val context: Context, private val client: RootClipboardClient) {
    private val prefs = Prefs.getPrefs(context)
    private val keyPattern = Regex("[a-f0-9]{64}")

    suspend fun run(active: String, expireCodes: Boolean) {
        if (expireCodes) {
            for ((hash, due) in LegacyExpiryStore.load(context, active)) {
                client.archive.command("expire") { put("hash", hash); put("due", due) }
                LegacyExpiryStore.update(context, active, hash, null)
            }
        } else {
            client.archive.command("cancelExpiry")
        }
        val keys = setOf(active) + EngineStorage.serverKeys(context) +
            prefs.all.keys.filter { it.startsWith("upload_queue:") }.map { it.substringAfter(':') }
        for (key in keys.filter(keyPattern::matches)) {
            currentCoroutineContext().ensureActive()
            val store = client.archiveFor(key)
            val queueKey = "upload_queue:$key"
            if (prefs.contains(queueKey)) {
                for (entry in UploadQueue.snapshot(context, key)) {
                    client.enqueueContent(entry.content, key)
                    UploadQueue.remove(context, key, UploadQueue.contentKey(entry.content))
                }
                check(prefs.edit().remove(queueKey).commit())
            }
            val rootDir = EngineStorage.rootDir(context)
            val directory = if (key == prefs.getString("legacy_history_server", null)) rootDir else File(rootDir, "servers/$key")
            val database = File(directory, "clipboard_history.db")
            val history = File(directory, "history_files")
            val copied = mutableSetOf<File>()
            if (database.isFile) {
                SQLiteDatabase.openDatabase(database.path, null, SQLiteDatabase.OPEN_READONLY) { error("Corrupt legacy history retained") }.use { db ->
                    db.rawQuery("SELECT * FROM history_items ORDER BY id", null).use { rows ->
                        val batch = mutableListOf<JsonObject>()
                        while (rows.moveToNext()) {
                            val record = rows.record()
                            val path = rows.getString(rows.getColumnIndexOrThrow("fileUri"))
                            val file = path?.let { File(it).canonicalFile }
                            val hash = record.getValue("profileHash").jsonPrimitive.content
                            if (file != null && file.isFile && file.startsWith(history.canonicalFile)) {
                                store.copyAsset(hash, file)
                                copied.add(file)
                            }
                            batch.add(record)
                            if (batch.size == 20) {
                                store.importVerified(batch)
                                batch.clear()
                            }
                        }
                        if (batch.isNotEmpty()) store.importVerified(batch)
                    }
                }
            }
            if (database.isFile || !store.imported()) store.command("commit")
            currentCoroutineContext().ensureActive()
            if (database.isFile) {
                check(SQLiteDatabase.deleteDatabase(database))
                copied.forEach { it.delete() }
            }
            history.delete() // Only succeeds for an empty directory.
            File(directory, "downloads").deleteRecursively()
            directory.delete()
        }
        val root = EngineStorage.rootDir(context)
        File(root, "servers").delete()
        root.delete()
        val edit = prefs.edit()
        if (!File(root, "clipboard_history.db").exists()) edit.remove("legacy_history_server")
        if (prefs.contains("upload_queue") && Prefs.loadSensitiveString(context, "upload_queue")?.trim() == "[]")
            edit.remove("upload_queue")
        check(edit.remove("last_remote_profile").remove("last_remote_hash").remove("last_remote_file_path")
            .remove("history_last_sync_time").commit())
        Logger.info("Root", "Legacy storage handover verified")
    }

    private fun Cursor.record() = buildJsonObject {
        for (name in columnNames) {
            val index = getColumnIndexOrThrow(name)
            if (name == "fileUri" || isNull(index)) continue
            when (name) {
                "hasData", "starred", "pinned", "isDeleted" -> put(name, getInt(index) != 0)
                else -> if (getType(index) == Cursor.FIELD_TYPE_INTEGER) put(name, getLong(index))
                        else put(name, getString(index))
            }
        }
    }
}
