package io.github.erenche.syncclipboard.common.util

import org.junit.Assert.*
import org.junit.Test

class SafeDiagnosticsTest {
    @Test fun omitsResponseBodyAndSecrets() {
        assertEquals("IllegalStateException (HTTP 401)", SafeDiagnostics.failure(
            IllegalStateException("HTTP 401: password=secret; 验证码123456")))
    }
    @Test fun omitsUrlCredentialsAndTokens() {
        assertEquals("IllegalArgumentException", SafeDiagnostics.failure(
            IllegalArgumentException("https://user:secret@host/?token=private")))
    }
    @Test fun doesNotFollowSensitiveCause() {
        assertEquals("RuntimeException", SafeDiagnostics.failure(RuntimeException(null,
            IllegalStateException("clipboard: 123456"))))
    }
    @Test fun toleratesMissingMessage() {
        assertEquals("RuntimeException", SafeDiagnostics.failure(RuntimeException()))
    }
    @Test fun filtersBeforeExport() {
        listOf("Bearer sensitive", "clipboard: sensitive", "https://user:sensitive@host/",
            """{"password":"sensitive"}""", "ok\nsensitive", "content://sensitive").forEach {
            assertFalse(SafeDiagnostics.redact(it).contains("sensitive"))
        }
    }
    @Test fun classifies() {
        assertEquals("DNS", SafeDiagnostics.category(RuntimeException(java.net.UnknownHostException())))
        assertEquals("TLS", SafeDiagnostics.category(javax.net.ssl.SSLException("failed")))
        assertEquals("HTTP 403", SafeDiagnostics.category("HTTP 403: private"))
    }
}
