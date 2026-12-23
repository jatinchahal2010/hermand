package com.hermesvm

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

object VmStateStore {
    private val logBuffer = LogBuffer(maxLines = 500)
    private val _state = MutableStateFlow(VmSnapshot())
    val state: StateFlow<VmSnapshot> = _state.asStateFlow()

    fun update(transform: (VmSnapshot) -> VmSnapshot) {
        _state.update(transform)
    }

    fun appendLog(line: String) {
        logBuffer.add(line)
        val snap = logBuffer.snapshot()
        _state.update { it.copy(logs = snap) }
    }

    fun clearLogs() {
        logBuffer.clear()
        _state.update { it.copy(logs = emptyList()) }
    }
}
