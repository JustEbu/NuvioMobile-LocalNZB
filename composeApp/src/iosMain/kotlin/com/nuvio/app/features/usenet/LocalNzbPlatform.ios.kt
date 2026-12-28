package com.nuvio.app.features.usenet

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember

internal actual object LocalNzbPlatform {
    actual val isSupported: Boolean = false
}

@Composable
internal actual fun rememberLocalNzbController(): LocalNzbController = remember {
    object : LocalNzbController {
        override val entries: List<LocalNzbEntry> = emptyList()
        override val isLoading: Boolean = false
        override val errorMessage: String? = null
        override fun openPicker() = Unit
        override fun play(entry: LocalNzbEntry) = Unit
        override fun remove(entry: LocalNzbEntry) = Unit
    }
}