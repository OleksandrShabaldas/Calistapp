package com.calistapp.wear.sync

import com.calistapp.core.sync.WatchLibrary
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The phone's saved workouts, plan and last result, as last received. Null until the Data Layer has
 * handed over its copy, which it keeps across restarts, so nothing is stored a second time here.
 */
object WearLibraryHolder {
    private val _library = MutableStateFlow<WatchLibrary?>(null)
    val library: StateFlow<WatchLibrary?> = _library.asStateFlow()

    fun update(bytes: ByteArray) {
        runCatching { WatchLibrary.decode(bytes) }.onSuccess { _library.value = it }
    }
}
