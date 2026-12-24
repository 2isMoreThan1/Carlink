package com.carlink.cluster

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Whether a live Templates Host session can relay navigation updates. */
internal object ClusterBindingState {
    private val _available = MutableStateFlow(false)
    val available = _available.asStateFlow()

    fun setAvailable(available: Boolean) {
        _available.value = available
    }
}
