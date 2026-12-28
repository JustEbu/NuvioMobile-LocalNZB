package com.nuvio.app.features.usenet

import androidx.compose.runtime.Composable
import com.nuvio.app.features.streams.StreamItem
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

internal const val LOCAL_NZB_ADDON_ID = "local:nzb"
internal const val LOCAL_NZB_ADDON_NAME = "Lokale NZB"

data class LocalNzbEntry(
    val id: String,
    val displayName: String,
    val fileName: String,
    val sizeBytes: Long,
    val lastOpenedAt: Long,
)

/**
 * Connects the local NZB picker to the app navigator and tells [UsenetSidecar]
 * which ephemeral loopback URLs belong to locally imported NZB files.
 */
internal object LocalNzbBridge {
    private val lock = SynchronizedObject()
    private val activeUrls = mutableSetOf<String>()

    var onLaunchPlayer: ((title: String, resolvedStream: StreamItem) -> Unit)? = null

    fun registerLocalUrl(url: String) = synchronized(lock) { activeUrls.add(url); Unit }

    fun unregisterLocalUrl(url: String) = synchronized(lock) { activeUrls.remove(url); Unit }

    fun isLocalUrl(url: String?): Boolean = url != null && synchronized(lock) { url in activeUrls }
}

internal interface LocalNzbController {
    val entries: List<LocalNzbEntry>
    val isLoading: Boolean
    val errorMessage: String?
    fun openPicker()
    fun play(entry: LocalNzbEntry)
    fun remove(entry: LocalNzbEntry)
}

internal expect object LocalNzbPlatform {
    val isSupported: Boolean
}

@Composable
internal expect fun rememberLocalNzbController(): LocalNzbController