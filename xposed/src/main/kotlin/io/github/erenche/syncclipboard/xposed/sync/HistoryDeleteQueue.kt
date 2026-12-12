package io.github.erenche.syncclipboard.xposed.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Room owns the pending deletes. This worker only holds a wake-up and a retry timer. */
internal class HistoryDeleteQueue(
    private val scope: CoroutineScope,
    private val waitForRetry: suspend (Long) -> Unit = { delay(it) },
    private val drain: suspend (String, HistoryDeleteBatch) -> Boolean
) {
    private var server: String? = null
    private var worker: Job? = null
    private var wake: Channel<Unit>? = null

    /** A null key suspends network retries without touching persisted records. */
    @Synchronized
    fun update(key: String?) {
        if (server != key) {
            worker?.cancel()
            worker = null
            wake = null
            server = key
        }
        if (key == null) return
        if (worker?.isActive != true) {
            val signals = Channel<Unit>(Channel.CONFLATED)
            wake = signals
            worker = scope.launch {
                val batch = HistoryDeleteBatch()
                for (signal in signals) {
                    var retry = 30_000L
                    while (isActive) {
                        val done = try {
                            drain(key, batch)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            false
                        }
                        if (done) break
                        waitForRetry(retry)
                        retry = (retry * 2).coerceAtMost(300_000L)
                        // The next scan already includes changes made during backoff.
                        signals.tryReceive()
                    }
                }
            }
        }
        wake?.trySend(Unit)
    }
}

/** Stop on the first failure. Rotate the next scan so a bad record cannot starve the rest. */
internal class HistoryDeleteBatch {
    private var failedId: String? = null

    suspend fun send(ids: List<String>, patch: suspend (String) -> Boolean): Boolean {
        val start = failedId?.let { ids.indexOf(it) + 1 } ?: 0
        for (offset in ids.indices) {
            val id = ids[(start + offset) % ids.size]
            if (!patch(id)) {
                failedId = id
                return false
            }
        }
        failedId = null
        return true
    }
}
