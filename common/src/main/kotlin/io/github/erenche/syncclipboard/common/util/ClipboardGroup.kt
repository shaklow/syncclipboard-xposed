package io.github.erenche.syncclipboard.common.util

import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipFile

/** SyncClipboard Group profile: sorted UTF-8 paths and hashes of the uncompressed entries. */
object ClipboardGroup {
    const val MAX_ENTRIES = 512

    data class Entry(val name: String, val size: Long, val hash: String? = null)

    fun validName(name: String): Boolean {
        val path = name.removeSuffix("/")
        return path.isNotBlank() && !path.contains('\\') && path.none { it == '\u0000' || it == '\r' || it == '\n' } &&
            path.split('/').none { it.isBlank() || it == "." || it == ".." || it.contains(':') }
    }

    fun profileHash(entries: List<Entry>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val sorted = entries.map { it to it.name.toByteArray(Charsets.UTF_8) }
            .sortedWith { first, second -> comparePaths(first.second, second.second) }
        for ((entry, _) in sorted) {
            val line = if (entry.hash == null) "D|${entry.name}\u0000"
            else "F|${entry.name}|${entry.size}|${entry.hash.uppercase()}\u0000"
            digest.update(line.toByteArray(Charsets.UTF_8))
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun comparePaths(first: ByteArray, second: ByteArray): Int {
        for (i in 0 until minOf(first.size, second.size)) {
            val difference = (first[i].toInt() and 255) - (second[i].toInt() and 255)
            if (difference != 0) return difference
        }
        return first.size - second.size
    }

    fun verify(archive: File, expectedHash: String, limit: Long) {
        ZipFile(archive, Charsets.UTF_8).use { zip ->
            val entries = zip.entries().asSequence().toList()
            require(entries.size in 1..MAX_ENTRIES && entries.map { it.name }.toSet().size == entries.size)
            var remaining = limit
            val records = entries.map { entry ->
                require(validName(entry.name) && entry.size in 0..remaining)
                remaining -= entry.size
                val hash = if (entry.isDirectory) null else zip.getInputStream(entry).use { input ->
                    val digest = MessageDigest.getInstance("SHA-256")
                    val count = copyBounded(input, entry.size) { data, size -> digest.update(data, 0, size) }
                    require(count == entry.size)
                    digest.digest().joinToString("") { "%02x".format(it) }
                }
                Entry(entry.name, entry.size, hash)
            }
            require(profileHash(records).equals(expectedHash, ignoreCase = true))
        }
    }

    fun copyBounded(input: InputStream, limit: Long, write: (ByteArray, Int) -> Unit): Long {
        val buffer = ByteArray(64 * 1024)
        var count = 0L
        while (true) {
            val size = input.read(buffer)
            if (size < 0) return count
            count += size
            require(count <= limit) { "Clipboard attachment exceeds the size limit" }
            write(buffer, size)
        }
    }
}
