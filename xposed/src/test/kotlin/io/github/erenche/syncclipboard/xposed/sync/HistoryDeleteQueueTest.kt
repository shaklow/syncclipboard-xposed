package io.github.erenche.syncclipboard.xposed.sync

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Test

class HistoryDeleteQueueTest {
    @Test fun failuresBackOffOnceForAllPendingDeletes() = runBlocking {
        val delays = mutableListOf<Long>()
        var attempts = 0
        val queue = HistoryDeleteQueue(this, { delays.add(it) }) { _, _ -> ++attempts == 7 }
        repeat(20) { queue.update("one") }
        yield()
        queue.update(null)
        assertEquals(7, attempts)
        assertEquals(listOf(30_000L, 60_000L, 120_000L, 240_000L, 300_000L, 300_000L), delays)
    }

    @Test fun pauseCancelsBackoffAndResumeDrainsOnlyActiveServer() = runBlocking {
        val calls = mutableListOf<String>()
        val sleeping = Channel<Unit>(Channel.UNLIMITED)
        val timer = Channel<Unit>(Channel.UNLIMITED)
        val queue = HistoryDeleteQueue(this, {
            sleeping.send(Unit)
            timer.receive()
        }) { key, _ ->
            calls.add(key)
            key == "two"
        }
        try {
            queue.update("one")
            withTimeout(2000) { sleeping.receive() }
            repeat(10) { queue.update("one") }
            yield()
            assertEquals(listOf("one"), calls)
            queue.update(null)
            timer.send(Unit)
            yield()
            assertEquals(listOf("one"), calls)
            queue.update("two")
            yield()
            assertEquals(listOf("one", "two"), calls)
        } finally {
            queue.update(null)
        }
    }

    @Test fun deleteArrivingDuringScanDoesNotGetLost() = runBlocking {
        var scans = 0
        lateinit var queue: HistoryDeleteQueue
        queue = HistoryDeleteQueue(this) { key, _ ->
            if (++scans == 1) queue.update(key)
            true
        }
        queue.update("one")
        yield()
        queue.update(null)
        assertEquals(2, scans)
    }

    @Test fun oneFailurePerRoundAndNoStarvation() = runBlocking {
        val batch = HistoryDeleteBatch()
        val sent = mutableListOf<String>()
        val ids = listOf("a", "b", "c")
        assertEquals(false, batch.send(ids) { sent.add(it); false })
        assertEquals(listOf("a"), sent)
        assertEquals(false, batch.send(ids) { sent.add(it); it != "a" })
        assertEquals(listOf("a", "b", "c", "a"), sent)
        assertEquals(true, batch.send(emptyList()) { error("no work") })
        assertEquals(true, batch.send(listOf("a")) { true })
    }
}
