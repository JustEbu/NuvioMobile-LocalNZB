package com.nuvio.app.features.usenet

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.local_nzb_error_7z
import nuvio.composeapp.generated.resources.local_nzb_error_bad_root
import nuvio.composeapp.generated.resources.local_nzb_error_empty
import nuvio.composeapp.generated.resources.local_nzb_error_gzip
import nuvio.composeapp.generated.resources.local_nzb_error_no_segments
import nuvio.composeapp.generated.resources.local_nzb_error_pdf
import nuvio.composeapp.generated.resources.local_nzb_error_rar
import nuvio.composeapp.generated.resources.local_nzb_error_too_large
import nuvio.composeapp.generated.resources.local_nzb_error_xml
import nuvio.composeapp.generated.resources.local_nzb_error_zip

class LocalNzbAndroidTest {
    private class MemoryPersistence : LocalNzbPersistence {
        var value: String? = null
        override fun read(): String? = value
        override fun write(raw: String) {
            value = raw
        }
    }

    private fun withTempDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("local-nzb-test").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun validNzb(marker: String = "one"): String = """
        <?xml version="1.0" encoding="UTF-8"?>
        <!DOCTYPE nzb PUBLIC "-//newzBin//DTD NZB 1.1//EN" "http://www.newzbin.com/DTD/nzb/nzb-1.1.dtd">
        <nzb xmlns="http://www.newzbin.com/DTD/2003/nzb">
          <file poster="a@b.c" date="1700000000" subject="$marker.mkv (1/1)">
            <groups><group>alt.binaries.test</group></groups>
            <segments><segment bytes="1024" number="1">$marker@example.com</segment></segments>
          </file>
        </nzb>
    """.trimIndent()

    private fun gzip(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(bytes) }
        return out.toByteArray()
    }

    private fun assertUserError(expected: org.jetbrains.compose.resources.StringResource, result: Result<LocalNzbEntry>) {
        assertTrue(result.isFailure, "Expected failure with $expected, got $result")
        val err = result.exceptionOrNull()
        assertTrue(err is LocalNzbUserError, "Expected LocalNzbUserError, got $err")
        assertEquals(expected, err.messageRes)
    }

    @Test
    fun importsValidNzbWithDoctypeAndDeduplicatesWithNzbGz() = withTempDir { dir ->
        val store = LocalNzbStore(dir, MemoryPersistence())
        val raw = validNzb("movie").toByteArray(Charsets.UTF_8)

        val plain = store.importFromStream(ByteArrayInputStream(raw), "Movie.nzb").getOrThrow()
        val compressed = store.importFromStream(ByteArrayInputStream(gzip(raw)), "Movie.nzb.gz").getOrThrow()

        assertEquals(plain.id, compressed.id)
        assertEquals("Movie.nzb", compressed.displayName)
        assertEquals(1, store.listRecent().size)
        assertContentEquals(raw, store.resolveFile(compressed).readBytes())
    }

    @Test
    fun rejectsCorruptedGzipAndGzipWrappedZip() = withTempDir { dir ->
        val store = LocalNzbStore(dir, MemoryPersistence())
        val badGz = byteArrayOf(0x1F, 0x8B.toByte(), 0x08, 0x00, 0x01, 0x02)
        assertUserError(Res.string.local_nzb_error_gzip, store.importFromStream(ByteArrayInputStream(badGz), "broken.nzb.gz"))

        val fakeZip = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00)
        assertUserError(Res.string.local_nzb_error_zip, store.importFromStream(ByteArrayInputStream(gzip(fakeZip)), "fake.nzb.gz"))
    }

    @Test
    fun blocksGzipBombAndOversizedPlainFile() = withTempDir { dir ->
        val store = LocalNzbStore(dir, MemoryPersistence(), maxBytes = 64 * 1024L)
        val bombBytes = gzip(ByteArray(128 * 1024) { 'A'.code.toByte() })
        assertTrue(bombBytes.size < 10_000)

        assertUserError(Res.string.local_nzb_error_too_large, store.importFromStream(ByteArrayInputStream(bombBytes), "bomb.nzb.gz"))
        assertUserError(Res.string.local_nzb_error_too_large, store.importFromStream(ByteArrayInputStream(ByteArray(70 * 1024)), "big.nzb"))
        assertTrue(dir.listFiles().orEmpty().isEmpty(), "Temp/partial files must be cleaned up")
    }

    @Test
    fun detectsEmptyAndUnsupportedFormats() = withTempDir { dir ->
        val store = LocalNzbStore(dir, MemoryPersistence())
        assertUserError(Res.string.local_nzb_error_empty, store.importFromStream(ByteArrayInputStream(ByteArray(0)), "empty.nzb"))
        assertUserError(Res.string.local_nzb_error_zip, store.importFromStream(ByteArrayInputStream(byteArrayOf(0x50, 0x4B, 0x03, 0x04)), "a.zip"))
        assertUserError(Res.string.local_nzb_error_rar, store.importFromStream(ByteArrayInputStream(byteArrayOf(0x52, 0x61, 0x72, 0x21)), "a.rar"))
        assertUserError(Res.string.local_nzb_error_7z, store.importFromStream(ByteArrayInputStream(byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C)), "a.7z"))
        assertUserError(Res.string.local_nzb_error_pdf, store.importFromStream(ByteArrayInputStream(byteArrayOf(0x25, 0x50, 0x44, 0x46)), "a.pdf"))
    }

    @Test
    fun rejectsMalformedOrIncompleteXml() = withTempDir { dir ->
        val store = LocalNzbStore(dir, MemoryPersistence())
        assertUserError(Res.string.local_nzb_error_xml, store.importFromStream(ByteArrayInputStream("<nzb><unclosed>".toByteArray()), "bad.nzb"))
        assertUserError(Res.string.local_nzb_error_bad_root, store.importFromStream(ByteArrayInputStream("<html><body>hi</body></html>".toByteArray()), "page.nzb"))
        assertUserError(Res.string.local_nzb_error_no_segments, store.importFromStream(ByteArrayInputStream("<nzb></nzb>".toByteArray()), "noseg.nzb"))
    }

    @Test
    fun blocksExternalEntitiesAndDtdFetches() = withTempDir { dir ->
        val hits = AtomicInteger(0)
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { probe ->
            val t = thread(isDaemon = true) {
                while (!probe.isClosed) {
                    runCatching {
                        probe.accept().use { hits.incrementAndGet() }
                    }
                }
            }
            val xxeNzb = """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE nzb [
                  <!ENTITY ext SYSTEM "http://127.0.0.1:${probe.localPort}/secret.dtd">
                ]>
                <nzb>
                  <file poster="a" date="1" subject="&ext;">
                    <groups><group>alt.test</group></groups>
                    <segments><segment bytes="10" number="1">x@y</segment></segments>
                  </file>
                </nzb>
            """.trimIndent()
            val store = LocalNzbStore(dir, MemoryPersistence())
            store.importFromStream(ByteArrayInputStream(xxeNzb.toByteArray(Charsets.UTF_8)), "xxe.nzb")
            probe.close()
            t.join(1000)
            assertEquals(0, hits.get(), "XML parser must never fetch external entities")
        }
    }

    @Test
    fun enforcesTotalStorageBudgetAndCleansOrphans() = withTempDir { dir ->
        val oneBytes = validNzb("first-entry").toByteArray(Charsets.UTF_8)
        val twoBytes = validNzb("second-entry").toByteArray(Charsets.UTF_8)
        val budget = (oneBytes.size + 20).toLong()
        val store = LocalNzbStore(dir, MemoryPersistence(), maxTotalBytes = budget, maxEntries = 10)
        val orphan = File(dir, "orphan.nzb").apply { writeText("stale") }

        val first = store.importFromStream(ByteArrayInputStream(oneBytes), "first.nzb").getOrThrow()
        Thread.sleep(15)
        val second = store.importFromStream(ByteArrayInputStream(twoBytes), "second.nzb").getOrThrow()

        assertEquals(listOf(second.id), store.listRecent().map { it.id })
        assertFalse(store.resolveFile(first).exists())
        assertTrue(store.resolveFile(second).exists())
        assertFalse(orphan.exists())
    }

    @Test
    fun localNzbServerStreamsValidRequestsAndRejectsInvalidOnes() = withTempDir { dir ->
        val payload = validNzb("stream-test").toByteArray(Charsets.UTF_8)
        val file = File(dir, "test.nzb").apply { writeBytes(payload) }

        LocalNzbServer(file).use { server ->
            val getConn = (URL(server.url).openConnection() as HttpURLConnection).apply { requestMethod = "GET" }
            assertEquals(200, getConn.responseCode)
            assertEquals("application/x-nzb", getConn.contentType)
            assertEquals("no-store", getConn.getHeaderField("Cache-Control"))
            assertContentEquals(payload, getConn.inputStream.readBytes())

            val headConn = (URL(server.url).openConnection() as HttpURLConnection).apply { requestMethod = "HEAD" }
            assertEquals(200, headConn.responseCode)
            assertEquals(payload.size.toLong(), headConn.contentLengthLong)
            assertEquals(0, headConn.inputStream.readBytes().size)

            val wrongUrl = server.url.substringBeforeLast("/") + "/00000000000000000000000000000000.nzb"
            val notFoundConn = (URL(wrongUrl).openConnection() as HttpURLConnection).apply { requestMethod = "GET" }
            assertEquals(404, notFoundConn.responseCode)

            val postConn = (URL(server.url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = false
            }
            assertEquals(405, postConn.responseCode)
        }
    }
}