package io.github.erenche.syncclipboard.common.model

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class S3AddressTest {
    private val endpoint = "https://cos.ap-shanghai.myqcloud.com"
    private val bucket = "clip-123456"
    private fun address(key: String, force: Boolean = false, url: String = endpoint) =
        s3Address(url, "ap-shanghai", bucket, "/desktop/a b/", force, key)

    @Test fun explicitFalseSurvivesPersistenceAndIpc() {
        val legacy = Json.decodeFromString<ServerConfig>("""{"type":"s3","url":"$endpoint","bucketName":"$bucket"}""")
        assertTrue(legacy.usePathStyle)
        assertFalse(legacy.copy(url = "").usePathStyle)
        val config = legacy.copy(forcePathStyle = false)
        val saved = Json.decodeFromString<ServerConfig>(Json.encodeToString(config))
        assertFalse(saved.usePathStyle)
        assertEquals(legacy.storageKey(), saved.storageKey())
        assertTrue(saved.copy(forcePathStyle = true).usePathStyle)
    }

    @Test fun cosObjectAndAttachment() {
        val virtual = address("SyncClipboard.json")
        assertEquals("clip-123456.cos.ap-shanghai.myqcloud.com", virtual.host)
        assertEquals("/desktop/a%20b/SyncClipboard.json", virtual.path)
        assertEquals("https://${virtual.host}${virtual.path}", virtual.url)
        assertEquals("/desktop/a%20b/file/a%20%2B~%2A.png", address("file/a +~*.png").path)
        assertEquals("$endpoint/$bucket/desktop/a%20b/SyncClipboard.json", address("SyncClipboard.json", true).url)
    }

    @Test fun probeListsBucketAndEncodesPrefixOnlyInQuery() {
        val query = "list-type=2&max-keys=1&prefix=desktop%2Fa%20b"
        assertEquals("https://$bucket.cos.ap-shanghai.myqcloud.com/?$query", address("").url)
        assertEquals("$endpoint/$bucket?$query", address("", true).url)
        assertEquals("list-type=2&max-keys=1", s3Address(endpoint, "ap-shanghai", bucket, null, false, "").query)
    }

    @Test fun compatibleEndpoints() {
        assertEquals("http://127.0.0.1:9000/base/$bucket/desktop/a%20b/obj",
            address("obj", url = "http://127.0.0.1:9000/base/").url)
        assertEquals("https://$bucket.s3.cn-north-1.amazonaws.com.cn/obj",
            s3Address(null, "cn-north-1", bucket, null, false, "obj").url)
        assertEquals("$endpoint/a.b/obj", s3Address(endpoint, "ap-shanghai", "a.b", null, false, "obj").url)
    }
}
