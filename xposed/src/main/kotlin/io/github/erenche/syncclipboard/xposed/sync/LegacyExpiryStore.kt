package io.github.erenche.syncclipboard.xposed.sync

import android.content.Context
import io.github.erenche.syncclipboard.common.Prefs

/** Ordinary-mode deadlines, also read during the one-way handover to the daemon. */
internal object LegacyExpiryStore {
    private const val PREFIX = "verification_cleanup_tasks"

    @Synchronized
    fun load(context: Context, key: String): Map<String, Long> = buildMap {
        for (entry in Prefs.getPrefs(context).getStringSet("$PREFIX:$key", emptySet()).orEmpty()) {
            val separator = entry.lastIndexOf(':')
            if (separator <= 0) continue
            val due = entry.substring(separator + 1).toLongOrNull() ?: continue
            put(entry.substring(0, separator).lowercase(), due)
        }
    }

    @Synchronized
    fun update(context: Context, key: String, hash: String, due: Long?) {
        val tasks = load(context, key).toMutableMap()
        if (due == null) tasks.remove(hash.lowercase()) else tasks[hash.lowercase()] = due
        val editor = Prefs.getPrefs(context).edit()
        if (tasks.isEmpty()) editor.remove("$PREFIX:$key")
        else editor.putStringSet("$PREFIX:$key", tasks.mapTo(mutableSetOf()) { (id, time) -> "$id:$time" })
        editor.apply()
    }

    @Synchronized
    fun clear(context: Context) {
        val prefs = Prefs.getPrefs(context)
        val editor = prefs.edit()
        prefs.all.keys.filter { it == PREFIX || it.startsWith("$PREFIX:") }.forEach { editor.remove(it) }
        editor.apply()
    }
}
