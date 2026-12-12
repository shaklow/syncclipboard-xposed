package io.github.erenche.syncclipboard.xposed.api

import io.github.erenche.syncclipboard.common.model.ClipboardContentType
import io.github.erenche.syncclipboard.common.model.HistoryRecordUpdateDto
import io.github.erenche.syncclipboard.common.util.Logger
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Job
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NetworkClientTest {
    @get:Rule val folder = TemporaryFolder()
    @Before fun disableAndroidLogging() { Logger.enabled = false }

    private fun http(status: HttpStatusCode, body: String): HttpClient = HttpClient(MockEngine {
        respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))
    }) { install(ContentNegotiation) { json() } }

    @Test fun authenticationAndMissingEndpointAreNotSuccess() = runBlocking {
        for (status in listOf(HttpStatusCode.Unauthorized, HttpStatusCode.NotFound)) {
            SyncClipboardHttpClient("https://example.test", httpClient = http(status, "{}")).use {
                assertNotNull(runCatching { it.testConnection() }.exceptionOrNull())
            }
        }
    }

    @Test fun unrelatedHttpServerIsNotAClipboardServer() = runBlocking {
        SyncClipboardHttpClient("https://example.test", httpClient = http(HttpStatusCode.OK, "<html>hello</html>")).use {
            assertNotNull(runCatching { it.testConnection() }.exceptionOrNull())
        }
    }

    @Test fun clipboardProtocolResponsePasses() = runBlocking {
        val body = """{"type":"Text","hash":"abc","text":"hello","hasData":false}"""
        SyncClipboardHttpClient("https://example.test", httpClient = http(HttpStatusCode.OK, body)).use { it.testConnection() }
    }

    @Test fun queryHistoryRecordsIgnoresUnknownServerFields() = runBlocking {
        val body = """[{"tags":["work"],"title":"note","hash":"abc","text":"hello","type":"Text","createTime":"2026-11-28T08:00:00+00:00","lastModified":"2026-11-28T08:00:00+00:00","lastAccessed":"2026-11-28T08:00:00+00:00","starred":false,"pinned":false,"size":5,"hasData":false,"version":1,"isDeleted":false}]"""
        SyncClipboardHttpClient("https://example.test", httpClient = http(HttpStatusCode.OK, body)).use {
            val records = it.queryHistoryRecords(page = 1)
            assertEquals(1, records.size)
            assertEquals("abc", records.first().hash)
            assertEquals("hello", records.first().text)
        }
    }

    private suspend fun patch(status: HttpStatusCode, body: String) =
        SyncClipboardHttpClient("https://example.test", httpClient = http(status, body)).use {
            it.updateHistoryRecord(ClipboardContentType.Text, "abc",
                HistoryRecordUpdateDto(isDelete = true, version = 4, pinned = false))
        }

    @Test fun patchAcceptsOfficialCompactSuccessAndConflict() = runBlocking {
        val body = """{"tags":[],"title":null,"isDelete":true,"version":5,"pinned":true,"starred":false,"lastAccessed":"2026-12-10T00:00:00Z"}"""
        for (status in listOf(HttpStatusCode.OK, HttpStatusCode.Conflict)) {
            val result = checkNotNull(patch(status, body))
            assertEquals("abc", result.hash)
            assertEquals(ClipboardContentType.Text, result.type)
            assertEquals(5, result.version)
            assertEquals(true, result.isDeleted)
            assertEquals(true, result.pinned)
            assertEquals(false, result.starred)
            assertEquals("2026-12-10T00:00:00Z", result.lastAccessed)
        }
    }

    @Test fun patchKeepsFullRecordAndEmptySuccessSemantics() = runBlocking {
        val full = """{"hash":"abc","type":"Text","text":"note","isDeleted":true,"version":6}"""
        for (status in listOf(HttpStatusCode.OK, HttpStatusCode.Conflict)) {
            assertEquals("note", patch(status, full)?.text)
        }
        for (status in listOf(HttpStatusCode.OK, HttpStatusCode.NoContent)) {
            val result = checkNotNull(patch(status, ""))
            assertEquals(4, result.version)
            assertEquals(true, result.isDeleted)
        }
        assertNull(patch(HttpStatusCode.NotFound, ""))
    }

    @Test fun patchDoesNotAcknowledgeFailureOrMalformedPayload() = runBlocking {
        for ((status, body) in listOf(HttpStatusCode.Conflict to "", HttpStatusCode.OK to "{}",
            HttpStatusCode.OK to """{"message":"error"}""", HttpStatusCode.OK to "invalid",
            HttpStatusCode.InternalServerError to "")) {
            assertTrue(runCatching { patch(status, body) }.isFailure)
        }
        val offline = HttpClient(MockEngine { throw java.net.SocketTimeoutException() })
        SyncClipboardHttpClient("https://example.test", httpClient = offline).use {
            assertTrue(runCatching {
                it.updateHistoryRecord(ClipboardContentType.Text, "abc", HistoryRecordUpdateDto(isDelete = true))
            }.isFailure)
        }
    }

    @Test fun closingClientCancelsItsResources() {
        val transport = http(HttpStatusCode.OK, "{}")
        SyncClipboardHttpClient("https://example.test", httpClient = transport).close()
        assertFalse(transport.coroutineContext[Job]!!.isActive)
    }

    @Test fun validWebdavResponsePasses() = runBlocking {
        WebDAVClient("https://example.test/dav", "user", "password", http(HttpStatusCode.MultiStatus, "")).use {
            it.testConnection()
        }
    }

    @Test fun webdavChecksPropfindInsteadOfOrdinaryHttpSuccess() = runBlocking {
        val engine = MockEngine { request ->
            assertEquals("PROPFIND", request.method.value)
            assertEquals("0", request.headers["Depth"])
            assertNotNull(request.headers[HttpHeaders.Authorization])
            respond("", HttpStatusCode.OK)
        }
        WebDAVClient("https://example.test/dav", "user", "password", HttpClient(engine)).use {
            assertNotNull(runCatching { it.testConnection() }.exceptionOrNull())
        }
    }

    @Test fun webdavDownloadChecksLengthAndPreservesExistingFile() = runBlocking {
        val destination = folder.newFile("existing")
        destination.writeText("old")
        val engine = MockEngine { respond("short", HttpStatusCode.OK, headersOf(HttpHeaders.ContentLength, "100")) }
        WebDAVClient("https://example.test/dav", "user", "password", HttpClient(engine)).use {
            assertNotNull(runCatching { it.downloadFile("a b.txt", destination.path) }.exceptionOrNull())
        }
        assertEquals("old", destination.readText())
        assertEquals(1, folder.root.listFiles()!!.size)
    }

    @Test fun webdavDownloadStreamsAndReportsProgress() = runBlocking {
        val destination = folder.newFile("existing")
        val progress = mutableListOf<Float>()
        val engine = MockEngine { request ->
            assertEquals("/dav/file/a%20b.txt", request.url.encodedPath)
            respond("downloaded", HttpStatusCode.OK, headersOf(HttpHeaders.ContentLength, "10"))
        }
        WebDAVClient("https://example.test/dav", "user", "password", HttpClient(engine)).use {
            it.downloadFile("a b.txt", destination.path) { value -> progress.add(value) }
        }
        assertEquals("downloaded", destination.readText())
        assertEquals(1f, progress.last())
    }

    @Test fun webdavHttpErrorDoesNotOverwriteDestination() = runBlocking {
        val destination = folder.newFile("existing")
        destination.writeText("old")
        WebDAVClient("https://example.test", "u", "p", http(HttpStatusCode.Forbidden, "denied")).use {
            assertNotNull(runCatching { it.downloadFile("file", destination.path) }.exceptionOrNull())
        }
        assertEquals("old", destination.readText())
    }
}
