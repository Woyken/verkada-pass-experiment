package com.woyken.verkadapass.ble

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Live state of the BLE peripheral service, observed by the door list. */
data class BleRuntimeState(
    val supported: Boolean = true,
    val enabled: Boolean = false,
    val starting: Boolean = false,
    val advertising: Boolean = false,
    val gattReady: Boolean = false,
    val connectedAddress: String? = null,
    val lastReaderSerial: String? = null,
    val lastPayloadBytes: Int? = null,
    val lastError: String? = null,
)

object BleRuntime {
    private val _state = MutableStateFlow(BleRuntimeState())
    val state: StateFlow<BleRuntimeState> = _state.asStateFlow()

    fun update(block: (BleRuntimeState) -> BleRuntimeState) = _state.update(block)

    fun reset() = _state.update { BleRuntimeState() }
}
