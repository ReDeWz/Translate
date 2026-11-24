package com.curtaintranslator.android.service

import com.curtaintranslator.shared.model.CurtainConfig
import com.curtaintranslator.shared.model.CurtainDirection
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class CurtainRuntimeStatus(
    val isRunning: Boolean = false,
    val isScanning: Boolean = false,
    val config: CurtainConfig = CurtainConfig(),
    val translatedBlockCount: Int = 0,
    val statusMessage: String = "Listo para activar la cortina",
    val lastError: String? = null,
)

object CurtainServiceState {
    private val _state = MutableStateFlow(CurtainRuntimeStatus())
    val state: StateFlow<CurtainRuntimeStatus> = _state.asStateFlow()

    fun updateConfig(transform: (CurtainConfig) -> CurtainConfig) {
        _state.update { current -> current.copy(config = transform(current.config)) }
    }

    fun setDirection(direction: CurtainDirection) {
        updateConfig { it.copy(direction = direction) }
    }

    fun setRunning(running: Boolean, message: String) {
        _state.update {
            it.copy(
                isRunning = running,
                isScanning = if (!running) false else it.isScanning,
                translatedBlockCount = if (!running) 0 else it.translatedBlockCount,
                statusMessage = message,
                lastError = if (running) null else it.lastError,
            )
        }
    }

    fun setScanning(scanning: Boolean) {
        _state.update { it.copy(isScanning = scanning) }
    }

    fun setScanResult(blockCount: Int, message: String) {
        _state.update {
            it.copy(
                isScanning = false,
                translatedBlockCount = blockCount,
                statusMessage = message,
                lastError = null,
            )
        }
    }

    fun setError(error: String) {
        _state.update {
            it.copy(
                isScanning = false,
                lastError = error,
                statusMessage = error,
            )
        }
    }
}
