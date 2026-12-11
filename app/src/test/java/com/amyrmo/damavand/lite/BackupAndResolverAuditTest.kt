package com.amyrmo.damavand.lite

import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Test

class BackupAndResolverAuditTest {
    @Test
    fun exportZipRefusesAnEntryLargerThanTheImporterLimit() {
        val oversizedJson = "x".repeat(10 * 1024 * 1024 + 1)
        try {
            BackupManager.zipBackupJson(oversizedJson)
            throw AssertionError("oversized backup was accepted")
        } catch (_: IllegalArgumentException) {
            // Expected: exports must remain importable by this app.
        }
    }

    @Test
    fun exportZipAcceptsAnEntryAtTheImporterLimit() {
        val json = "x".repeat(10 * 1024 * 1024)
        val zipBytes = BackupManager.zipBackupJson(json)
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zip ->
            assertEquals("backup.json", zip.nextEntry?.name)
            var bytes = 0
            val buffer = ByteArray(32 * 1024)
            while (true) {
                val count = zip.read(buffer)
                if (count < 0) break
                bytes += count
            }
            assertEquals(json.length, bytes)
        }
    }

    @Test
    fun webDavRequiresHttpsWithoutEmbeddedCredentialsOrQuery() {
        assertNull(WebDavBackup.fileUrl(WebDavBackup.Config("http://example.com/dav/", "u", "p")))
        assertNull(WebDavBackup.fileUrl(WebDavBackup.Config("https://u:p@example.com/dav/", "u", "p")))
        assertNull(WebDavBackup.fileUrl(WebDavBackup.Config("https://example.com/dav/?token=x", "u", "p")))
        assertEquals(
            "https://example.com/dav/damavand-lite-backup.json",
            WebDavBackup.fileUrl(WebDavBackup.Config("https://example.com/dav/", "u", "p")),
        )
        assertNotNull(WebDavBackup.fileUrl(WebDavBackup.Config("https://example.com/backup.json", "", "")))
    }

    @Test
    fun resolverParserHandlesIpv6AndRejectsInvalidPorts() {
        assertEquals("::1" to 853, parseResolverHostPort("[::1]", 853))
        assertEquals("2001:db8::1" to 8853, parseResolverHostPort("[2001:db8::1]:8853/path", 853))
        assertEquals("2001:db8::1" to 53, parseResolverHostPort("2001:db8::1", 53))
        assertEquals("dns.example" to 5353, parseResolverHostPort("dns.example:5353", 53))
        assertNull(parseResolverHostPort("[::1]:0", 53))
        assertNull(parseResolverHostPort("[::1]:65536", 53))
        assertNull(parseResolverHostPort("dns.example:bad", 53))
        assertNull(parseResolverHostPort("[::1]suffix", 53))
        assertNull(parseResolverHostPort("dns.example?unexpected", 53))
        assertNull(parseResolverHostPort("dns.example#fragment", 53))
    }
}
