package com.nuvio.app.features.usenet

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.nuvio.app.features.streams.StreamItem
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.StringReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream
import javax.xml.XMLConstants
import javax.xml.parsers.SAXParserFactory
import kotlin.concurrent.thread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.local_nzb_error_7z
import nuvio.composeapp.generated.resources.local_nzb_error_bad_root
import nuvio.composeapp.generated.resources.local_nzb_error_cannot_read
import nuvio.composeapp.generated.resources.local_nzb_error_empty
import nuvio.composeapp.generated.resources.local_nzb_error_file_missing
import nuvio.composeapp.generated.resources.local_nzb_error_gzip
import nuvio.composeapp.generated.resources.local_nzb_error_import_failed
import nuvio.composeapp.generated.resources.local_nzb_error_no_provider
import nuvio.composeapp.generated.resources.local_nzb_error_no_root
import nuvio.composeapp.generated.resources.local_nzb_error_no_segments
import nuvio.composeapp.generated.resources.local_nzb_error_open_failed
import nuvio.composeapp.generated.resources.local_nzb_error_pdf
import nuvio.composeapp.generated.resources.local_nzb_error_player_unavailable
import nuvio.composeapp.generated.resources.local_nzb_error_rar
import nuvio.composeapp.generated.resources.local_nzb_error_too_large
import nuvio.composeapp.generated.resources.local_nzb_error_xml
import nuvio.composeapp.generated.resources.local_nzb_error_zip
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.xml.sax.Attributes
import org.xml.sax.EntityResolver
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler

internal actual object LocalNzbPlatform {
    actual val isSupported: Boolean = true
}

internal class LocalNzbUserError(val messageRes: StringResource, val arg: String? = null) : Exception()

internal interface LocalNzbPersistence {
    fun read(): String?
    fun write(raw: String)
}

private class SharedPrefsLocalNzbPersistence(context: Context) : LocalNzbPersistence {
    private val prefs = context.getSharedPreferences("local_nzb_history", Context.MODE_PRIVATE)
    override fun read(): String? = prefs.getString("entries", null)
    override fun write(raw: String) {
        prefs.edit().putString("entries", raw).apply()
    }
}

private suspend fun Throwable.toLocalNzbMessage(fallback: StringResource): String = when (this) {
    is LocalNzbUserError -> if (arg != null) getString(messageRes, arg) else getString(messageRes)
    else -> message?.takeIf { it.isNotBlank() } ?: getString(fallback)
}

@Composable
internal actual fun rememberLocalNzbController(): LocalNzbController {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember(context) { LocalNzbStore(context.applicationContext) }

    var entries by remember { mutableStateOf(store.listRecent()) }
    var isLoading by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    suspend fun playFileLocked(displayName: String, file: File, servers: List<String>) {
        var server: LocalNzbServer? = null
        var localUrl: String? = null
        try {
            server = withContext(Dispatchers.IO) { LocalNzbServer(file) }
            localUrl = server.url
            LocalNzbBridge.registerLocalUrl(localUrl)
            val stream = StreamItem(
                name = displayName,
                title = displayName,
                addonName = LOCAL_NZB_ADDON_NAME,
                addonId = LOCAL_NZB_ADDON_ID,
                nzbUrl = localUrl,
                nzbServers = servers,
            )
            val resolved = UsenetPlayback.prepare(stream, season = null, episode = null)
            val opener = LocalNzbBridge.onLaunchPlayer
            if (opener != null) {
                opener(displayName, resolved)
            } else {
                UsenetPlayback.release(resolved.url)
                errorMessage = getString(Res.string.local_nzb_error_player_unavailable)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Exception) {
            errorMessage = runCatching { UsenetPlayback.failureMessage(err) }
                .getOrElse { err.toLocalNzbMessage(Res.string.local_nzb_error_open_failed) }
        } finally {
            localUrl?.let(LocalNzbBridge::unregisterLocalUrl)
            server?.close()
        }
    }

    val picker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null || isLoading) return@rememberLauncherForActivityResult
        scope.launch {
            isLoading = true
            errorMessage = null
            try {
                val result = withContext(Dispatchers.IO) { store.importFromUri(uri) }
                val entry = result.getOrElse { err ->
                    errorMessage = err.toLocalNzbMessage(Res.string.local_nzb_error_import_failed)
                    return@launch
                }
                entries = store.listRecent()
                val servers = UsenetRepository.sources().servers()
                if (servers.isEmpty()) {
                    errorMessage = getString(Res.string.local_nzb_error_no_provider)
                    return@launch
                }
                playFileLocked(entry.displayName, store.resolveFile(entry), servers)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                errorMessage = err.toLocalNzbMessage(Res.string.local_nzb_error_import_failed)
            } finally {
                isLoading = false
            }
        }
    }

    return remember(entries, isLoading, errorMessage) {
        object : LocalNzbController {
            override val entries: List<LocalNzbEntry> = entries
            override val isLoading: Boolean = isLoading
            override val errorMessage: String? = errorMessage

            override fun openPicker() {
                if (!isLoading) picker.launch(arrayOf("*/*"))
            }

            override fun play(entry: LocalNzbEntry) {
                if (isLoading) return
                scope.launch {
                    isLoading = true
                    errorMessage = null
                    try {
                        val file = store.resolveFile(entry)
                        if (!file.isFile) {
                            entries = store.listRecent()
                            errorMessage = getString(Res.string.local_nzb_error_file_missing)
                            return@launch
                        }
                        val servers = UsenetRepository.sources().servers()
                        if (servers.isEmpty()) {
                            errorMessage = getString(Res.string.local_nzb_error_no_provider)
                            return@launch
                        }
                        store.touch(entry)
                        entries = store.listRecent()
                        playFileLocked(entry.displayName, file, servers)
                    } finally {
                        isLoading = false
                    }
                }
            }

            override fun remove(entry: LocalNzbEntry) {
                store.remove(entry)
                entries = store.listRecent()
            }
        }
    }
}

internal class LocalNzbServer(private val nzbFile: File) : Closeable {
    private val running = AtomicBoolean(true)
    private val token: String = ByteArray(16).also { SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it) }
    private val expectedPath = "/$token.nzb"
    private val serverSocket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))

    val url: String
        get() = "http://127.0.0.1:${serverSocket.localPort}$expectedPath"

    init {
        thread(isDaemon = true, name = "local-nzb-http") {
            while (running.get()) {
                val socket = try {
                    serverSocket.accept()
                } catch (_: SocketException) {
                    break
                } catch (_: IOException) {
                    break
                }
                thread(isDaemon = true, name = "local-nzb-conn") { handleClient(socket) }
            }
        }
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.use { s ->
                s.soTimeout = 10_000
                val reader = BufferedReader(InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII))
                val requestLine = reader.readLine() ?: return
                val parts = requestLine.split(' ')
                if (parts.size < 2) return

                val method = parts[0]
                val path = parts[1].substringBefore('?')
                val out = s.getOutputStream()

                if (method != "GET" && method != "HEAD") {
                    writeStatus(out, "405 Method Not Allowed")
                    return
                }
                val matches = MessageDigest.isEqual(
                    path.toByteArray(StandardCharsets.UTF_8),
                    expectedPath.toByteArray(StandardCharsets.UTF_8),
                )
                if (!matches || !nzbFile.isFile) {
                    writeStatus(out, "404 Not Found")
                    return
                }
                val fileLength = nzbFile.length()
                val header = buildString {
                    append("HTTP/1.1 200 OK\r\n")
                    append("Content-Type: application/x-nzb\r\n")
                    append("Content-Length: $fileLength\r\n")
                    append("Cache-Control: no-store\r\n")
                    append("Connection: close\r\n\r\n")
                }
                out.write(header.toByteArray(StandardCharsets.US_ASCII))
                if (method == "GET") {
                    FileInputStream(nzbFile).use { input ->
                        input.copyTo(out, bufferSize = STREAM_BUFFER_BYTES)
                    }
                }
                out.flush()
            }
        } catch (_: IOException) {
            // Client closed early or timed out.
        } catch (_: SecurityException) {
            // File became unavailable mid-response.
        }
    }

    private fun writeStatus(out: OutputStream, status: String) {
        val body = "$status\n".toByteArray(StandardCharsets.US_ASCII)
        val header = "HTTP/1.1 $status\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        out.write(header.toByteArray(StandardCharsets.US_ASCII))
        out.write(body)
        out.flush()
    }

    override fun close() {
        if (running.compareAndSet(true, false)) {
            runCatching { serverSocket.close() }
        }
    }

    companion object {
        private const val STREAM_BUFFER_BYTES = 32 * 1024
    }
}

internal class LocalNzbStore internal constructor(
    private val dir: File,
    private val persistence: LocalNzbPersistence,
    private val context: Context? = null,
    private val maxBytes: Long = MAX_BYTES,
    private val maxTotalBytes: Long = MAX_TOTAL_BYTES,
    private val maxEntries: Int = MAX_ENTRIES,
) {
    constructor(context: Context) : this(
        dir = File(context.filesDir, "local_nzbs"),
        persistence = SharedPrefsLocalNzbPersistence(context),
        context = context,
    )

    init {
        dir.mkdirs()
    }

    companion object {
        const val MAX_BYTES = 50L * 1024L * 1024L
        const val MAX_TOTAL_BYTES = 150L * 1024L * 1024L
        const val MAX_ENTRIES = 30
        private const val STALE_TEMP_MS = 10L * 60L * 1000L

        private val MAGIC_GZIP = byteArrayOf(0x1F, 0x8B.toByte())
        private val MAGIC_ZIP = byteArrayOf(0x50, 0x4B, 0x03, 0x04)
        private val MAGIC_ZIP_EMPTY = byteArrayOf(0x50, 0x4B, 0x05, 0x06)
        private val MAGIC_RAR = byteArrayOf(0x52, 0x61, 0x72, 0x21)
        private val MAGIC_7Z = byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C)
        private val MAGIC_PDF = byteArrayOf(0x25, 0x50, 0x44, 0x46)
    }

    fun listRecent(): List<LocalNzbEntry> {
        val raw = persistence.read() ?: return emptyList()
        val array = runCatching { Json.parseToJsonElement(raw).jsonArray }.getOrNull() ?: return emptyList()
        val items = mutableListOf<LocalNzbEntry>()
        for (element in array) {
            val obj = runCatching { element.jsonObject }.getOrNull() ?: continue
            val entry = LocalNzbEntry(
                id = obj["id"]?.jsonPrimitive?.content.orEmpty(),
                displayName = obj["displayName"]?.jsonPrimitive?.content.orEmpty(),
                fileName = File(obj["fileName"]?.jsonPrimitive?.content.orEmpty()).name,
                sizeBytes = obj["sizeBytes"]?.jsonPrimitive?.longOrNull ?: 0L,
                lastOpenedAt = obj["lastOpenedAt"]?.jsonPrimitive?.longOrNull ?: 0L,
            )
            if (entry.id.isNotBlank() && entry.fileName.isNotBlank() && resolveFile(entry).isFile) {
                items += entry
            }
        }
        return items.sortedByDescending { it.lastOpenedAt }
    }

    fun importFromUri(uri: Uri): Result<LocalNzbEntry> {
        val ctx = context ?: return Result.failure(LocalNzbUserError(Res.string.local_nzb_error_cannot_read))
        val input = ctx.contentResolver.openInputStream(uri)
            ?: return Result.failure(LocalNzbUserError(Res.string.local_nzb_error_cannot_read))
        return importFromStream(input, queryDisplayName(ctx, uri))
    }

    internal fun importFromStream(rawInput: InputStream, rawDisplayName: String?): Result<LocalNzbEntry> = runCatching {
        val tempFile = File(dir, "import-${System.nanoTime()}.tmp")
        try {
            val buffered = BufferedInputStream(rawInput, 32 * 1024)
            buffered.mark(16)
            val rawHead = ByteArray(16)
            val rawHeadLen = readUpTo(buffered, rawHead)
            buffered.reset()

            if (rawHeadLen <= 0) throw LocalNzbUserError(Res.string.local_nzb_error_empty)
            val isGzip = rawHead.startsWith(MAGIC_GZIP, rawHeadLen)
            if (!isGzip) checkUnsupportedFormat(rawHead, rawHeadLen, allowGzip = false)

            val digest = MessageDigest.getInstance("SHA-256")
            var totalBytes = 0L
            val innerHead = ByteArray(16)
            var innerHeadLen = 0

            val sourceStream: InputStream = if (isGzip) {
                try {
                    GZIPInputStream(CountingInputStream(buffered, maxBytes), 32 * 1024)
                } catch (_: IOException) {
                    throw LocalNzbUserError(Res.string.local_nzb_error_gzip)
                }
            } else {
                CountingInputStream(buffered, maxBytes)
            }

            try {
                sourceStream.use { stream ->
                    FileOutputStream(tempFile).use { out ->
                        val buffer = ByteArray(32 * 1024)
                        while (true) {
                            val read = stream.read(buffer)
                            if (read <= 0) break
                            totalBytes += read
                            if (totalBytes > maxBytes) {
                                throw LocalNzbUserError(Res.string.local_nzb_error_too_large)
                            }
                            if (innerHeadLen < innerHead.size) {
                                val toCopy = minOf(read, innerHead.size - innerHeadLen)
                                System.arraycopy(buffer, 0, innerHead, innerHeadLen, toCopy)
                                innerHeadLen += toCopy
                            }
                            digest.update(buffer, 0, read)
                            out.write(buffer, 0, read)
                        }
                        out.flush()
                    }
                }
            } catch (_: IOException) {
                if (isGzip) throw LocalNzbUserError(Res.string.local_nzb_error_gzip)
                throw LocalNzbUserError(Res.string.local_nzb_error_cannot_read)
            }

            if (totalBytes <= 0L) throw LocalNzbUserError(Res.string.local_nzb_error_empty)
            if (isGzip) checkUnsupportedFormat(innerHead, innerHeadLen, allowGzip = true)
            validateNzbXml(tempFile)

            val id = digest.digest().take(12).joinToString("") { "%02x".format(it) }
            val fileName = "$id.nzb"
            val target = File(dir, fileName)
            if (target.isFile) {
                tempFile.delete()
            } else {
                moveAtomically(tempFile, target)
            }

            val cleanedName = rawDisplayName
                ?.takeIf { it.isNotBlank() }
                ?.let { name ->
                    if (isGzip && name.endsWith(".gz", ignoreCase = true) && name.length > 3) name.dropLast(3) else name
                }
                ?: fileName

            val entry = LocalNzbEntry(
                id = id,
                displayName = cleanedName,
                fileName = fileName,
                sizeBytes = target.length(),
                lastOpenedAt = System.currentTimeMillis(),
            )
            upsert(entry)
            entry
        } finally {
            if (tempFile.exists()) tempFile.delete()
        }
    }

    fun touch(entry: LocalNzbEntry) = upsert(entry.copy(lastOpenedAt = System.currentTimeMillis()))

    fun remove(entry: LocalNzbEntry) {
        resolveFile(entry).delete()
        val remaining = listRecent().filterNot { it.id == entry.id }
        save(remaining)
        cleanupOrphans(remaining.map { it.fileName }.toSet())
    }

    fun resolveFile(entry: LocalNzbEntry): File = File(dir, File(entry.fileName).name)

    private fun checkUnsupportedFormat(head: ByteArray, length: Int, allowGzip: Boolean) {
        when {
            allowGzip && head.startsWith(MAGIC_GZIP, length) -> throw LocalNzbUserError(Res.string.local_nzb_error_gzip)
            head.startsWith(MAGIC_ZIP, length) || head.startsWith(MAGIC_ZIP_EMPTY, length) ->
                throw LocalNzbUserError(Res.string.local_nzb_error_zip)
            head.startsWith(MAGIC_RAR, length) -> throw LocalNzbUserError(Res.string.local_nzb_error_rar)
            head.startsWith(MAGIC_7Z, length) -> throw LocalNzbUserError(Res.string.local_nzb_error_7z)
            head.startsWith(MAGIC_PDF, length) -> throw LocalNzbUserError(Res.string.local_nzb_error_pdf)
        }
    }

    private class WrongRootException(val tag: String) : SAXException()

    /**
     * Streams the file through SAX with external DTD/entity resolution completely disabled
     * while still accepting standard `<!DOCTYPE nzb ...>` headers.
     */
    private fun validateNzbXml(file: File) {
        var sawRoot = false
        var hasFile = false
        var hasSegment = false

        val factory = SAXParserFactory.newInstance().apply {
            isNamespaceAware = true
            isValidating = false
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
            runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
        }
        val reader = factory.newSAXParser().xmlReader
        reader.entityResolver = EntityResolver { _, _ -> InputSource(StringReader("")) }
        reader.contentHandler = object : DefaultHandler() {
            override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                val name = localName?.takeIf { it.isNotEmpty() } ?: qName.orEmpty()
                if (!sawRoot) {
                    sawRoot = true
                    if (!name.equals("nzb", ignoreCase = true)) {
                        throw WrongRootException(name)
                    }
                } else if (name.equals("file", ignoreCase = true)) {
                    hasFile = true
                } else if (name.equals("segment", ignoreCase = true)) {
                    hasSegment = true
                }
            }
        }

        try {
            BufferedInputStream(FileInputStream(file), 32 * 1024).use { stream ->
                reader.parse(InputSource(stream))
            }
        } catch (e: WrongRootException) {
            throw LocalNzbUserError(Res.string.local_nzb_error_bad_root, e.tag)
        } catch (_: SAXException) {
            throw LocalNzbUserError(Res.string.local_nzb_error_xml)
        }

        if (!sawRoot) throw LocalNzbUserError(Res.string.local_nzb_error_no_root)
        if (!hasFile || !hasSegment) throw LocalNzbUserError(Res.string.local_nzb_error_no_segments)
    }

    private fun moveAtomically(tempFile: File, target: File) {
        if (!tempFile.renameTo(target)) {
            tempFile.copyTo(target, overwrite = true)
            tempFile.delete()
        }
    }

    private fun upsert(entry: LocalNzbEntry) {
        val sorted = (listOf(entry) + listRecent().filterNot { it.id == entry.id })
            .sortedByDescending { it.lastOpenedAt }
        val kept = mutableListOf<LocalNzbEntry>()
        var totalBytes = 0L

        for (item in sorted) {
            val withinCount = kept.size < maxEntries
            val withinBudget = totalBytes + item.sizeBytes <= maxTotalBytes
            if (kept.isEmpty() || (withinCount && withinBudget)) {
                kept += item
                totalBytes += item.sizeBytes
            } else {
                resolveFile(item).delete()
            }
        }
        save(kept)
        cleanupOrphans(kept.map { it.fileName }.toSet())
    }

    private fun cleanupOrphans(keptFileNames: Set<String>) {
        val now = System.currentTimeMillis()
        dir.listFiles()?.forEach { file ->
            when {
                file.name.endsWith(".nzb") && file.name !in keptFileNames -> file.delete()
                file.name.endsWith(".tmp") && now - file.lastModified() > STALE_TEMP_MS -> file.delete()
            }
        }
    }

    private fun save(entries: List<LocalNzbEntry>) {
        val json = buildJsonArray {
            entries.forEach { e ->
                add(
                    buildJsonObject {
                        put("id", e.id)
                        put("displayName", e.displayName)
                        put("fileName", e.fileName)
                        put("sizeBytes", e.sizeBytes)
                        put("lastOpenedAt", e.lastOpenedAt)
                    },
                )
            }
        }.toString()
        persistence.write(json)
    }

    private fun readUpTo(stream: InputStream, target: ByteArray): Int {
        var offset = 0
        while (offset < target.size) {
            val n = stream.read(target, offset, target.size - offset)
            if (n <= 0) break
            offset += n
        }
        return offset
    }

    private fun queryDisplayName(ctx: Context, uri: Uri): String? = runCatching {
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
    }.getOrNull()

    private class CountingInputStream(
        private val delegate: InputStream,
        private val maxBytes: Long,
    ) : InputStream() {
        private var count = 0L

        override fun read(): Int {
            val b = delegate.read()
            if (b >= 0) add(1L)
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = delegate.read(b, off, len)
            if (n > 0) add(n.toLong())
            return n
        }

        private fun add(bytes: Long) {
            count += bytes
            if (count > maxBytes) throw LocalNzbUserError(Res.string.local_nzb_error_too_large)
        }

        override fun close() = delegate.close()
    }

    private fun ByteArray.startsWith(prefix: ByteArray, length: Int): Boolean {
        if (length < prefix.size) return false
        for (i in prefix.indices) {
            if (this[i] != prefix[i]) return false
        }
        return true
    }
}