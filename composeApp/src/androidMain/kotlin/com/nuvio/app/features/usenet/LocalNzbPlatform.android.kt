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
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal actual object LocalNzbPlatform {
    actual val isSupported: Boolean = true
}

@Composable
internal actual fun rememberLocalNzbController(): LocalNzbController {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember(context) { LocalNzbStore(context.applicationContext) }

    var entries by remember { mutableStateOf(store.listRecent()) }
    var isLoading by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    fun launchFile(displayName: String, file: File) {
        if (isLoading) return
        val servers = UsenetRepository.sources().servers()
        if (servers.isEmpty()) {
            errorMessage = "Bitte zuerst oben mindestens einen aktiven NNTP-Provider hinzufügen."
            return
        }
        scope.launch {
            isLoading = true
            errorMessage = null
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
                    errorMessage = "Player konnte nicht geöffnet werden."
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                errorMessage = runCatching { UsenetPlayback.failureMessage(err) }
                    .getOrDefault(err.message ?: "NZB konnte nicht geöffnet werden.")
            } finally {
                localUrl?.let(LocalNzbBridge::unregisterLocalUrl)
                server?.close()
                isLoading = false
            }
        }
    }

    val picker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            errorMessage = null
            val result = withContext(Dispatchers.IO) { store.importFromUri(uri) }
            result.onSuccess { entry ->
                entries = store.listRecent()
                launchFile(entry.displayName, store.resolveFile(entry))
            }.onFailure { err ->
                errorMessage = err.message ?: "Fehler beim Importieren der NZB-Datei."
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
                store.touch(entry)
                entries = store.listRecent()
                launchFile(entry.displayName, store.resolveFile(entry))
            }

            override fun remove(entry: LocalNzbEntry) {
                store.remove(entry)
                entries = store.listRecent()
            }
        }
    }
}

private class LocalNzbServer(private val nzbFile: File) : Closeable {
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
                }
                thread(isDaemon = true, name = "local-nzb-conn") { handleClient(socket) }
            }
        }
    }

    private fun handleClient(socket: Socket) {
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
            val bytes = nzbFile.readBytes()
            val header = buildString {
                append("HTTP/1.1 200 OK\r\n")
                append("Content-Type: application/x-nzb\r\n")
                append("Content-Length: ${bytes.size}\r\n")
                append("Cache-Control: no-store\r\n")
                append("Connection: close\r\n\r\n")
            }
            out.write(header.toByteArray(StandardCharsets.US_ASCII))
            if (method == "GET") out.write(bytes)
            out.flush()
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
}

private class LocalNzbStore(private val context: Context) {
    private val prefs = context.getSharedPreferences("local_nzb_history", Context.MODE_PRIVATE)
    private val dir = File(context.filesDir, "local_nzbs").apply { mkdirs() }

    companion object {
        private const val KEY_ENTRIES = "entries"
        private const val MAX_BYTES = 50L * 1024L * 1024L
        private const val MAX_ENTRIES = 30
    }

    fun listRecent(): List<LocalNzbEntry> {
        val raw = prefs.getString(KEY_ENTRIES, null) ?: return emptyList()
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val items = mutableListOf<LocalNzbEntry>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val entry = LocalNzbEntry(
                id = obj.optString("id"),
                displayName = obj.optString("displayName"),
                fileName = obj.optString("fileName"),
                sizeBytes = obj.optLong("sizeBytes"),
                lastOpenedAt = obj.optLong("lastOpenedAt"),
            )
            if (entry.id.isNotBlank() && resolveFile(entry).isFile) {
                items += entry
            }
        }
        return items.sortedByDescending { it.lastOpenedAt }
    }

    fun importFromUri(uri: Uri): Result<LocalNzbEntry> = runCatching {
        val bytes = readLimitedBytes(uri)
        require(bytes.isNotEmpty()) { "Die Datei ist leer." }
        val head = String(bytes, 0, minOf(bytes.size, 4096), Charsets.UTF_8)
        require(head.contains("<nzb", ignoreCase = true)) {
            "Das sieht nicht nach einer gültigen .nzb-Datei aus."
        }
        val id = sha256Prefix(bytes)
        val fileName = "$id.nzb"
        File(dir, fileName).writeBytes(bytes)
        val displayName = queryDisplayName(uri) ?: "$id.nzb"
        val entry = LocalNzbEntry(
            id = id,
            displayName = displayName,
            fileName = fileName,
            sizeBytes = bytes.size.toLong(),
            lastOpenedAt = System.currentTimeMillis(),
        )
        upsert(entry)
        entry
    }

    fun touch(entry: LocalNzbEntry) = upsert(entry.copy(lastOpenedAt = System.currentTimeMillis()))

    fun remove(entry: LocalNzbEntry) {
        resolveFile(entry).delete()
        save(listRecent().filterNot { it.id == entry.id })
    }

    fun resolveFile(entry: LocalNzbEntry): File = File(dir, entry.fileName)

    private fun upsert(entry: LocalNzbEntry) {
        val updated = listOf(entry) + listRecent().filterNot { it.id == entry.id }
        val kept = updated.take(MAX_ENTRIES)
        updated.drop(MAX_ENTRIES).forEach { resolveFile(it).delete() }
        save(kept)
    }

    private fun save(entries: List<LocalNzbEntry>) {
        val array = JSONArray()
        entries.forEach { e ->
            array.put(
                JSONObject()
                    .put("id", e.id)
                    .put("displayName", e.displayName)
                    .put("fileName", e.fileName)
                    .put("sizeBytes", e.sizeBytes)
                    .put("lastOpenedAt", e.lastOpenedAt),
            )
        }
        prefs.edit().putString(KEY_ENTRIES, array.toString()).apply()
    }

    private fun readLimitedBytes(uri: Uri): ByteArray {
        val input = context.contentResolver.openInputStream(uri) ?: error("Konnte die Datei nicht öffnen.")
        return input.use { stream ->
            val buffer = ByteArray(16 * 1024)
            val out = ByteArrayOutputStream()
            var total = 0L
            while (true) {
                val read = stream.read(buffer)
                if (read <= 0) break
                total += read
                require(total <= MAX_BYTES) { "Datei ist größer als 50 MB." }
                out.write(buffer, 0, read)
            }
            out.toByteArray()
        }
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
    }.getOrNull()

    private fun sha256Prefix(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.take(12).joinToString("") { "%02x".format(it) }
    }
}