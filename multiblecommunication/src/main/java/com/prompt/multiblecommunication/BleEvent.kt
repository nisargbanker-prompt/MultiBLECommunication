package com.prompt.multiblecommunication

import android.bluetooth.BluetoothGatt

/**
 * Structured BLE lifecycle and data events emitted on [PromptUtils.bleEventFlow].
 * Unlike [PromptUtils.selectedGattFlow] (a conflating StateFlow), events on [PromptUtils.bleEventFlow]
 * are buffered so rapid multi-device events are not dropped.
 */
sealed class BleEvent {
    object ScanStarted : BleEvent() {
        override fun toString(): String = "ScanStarted"
    }

    object ScanStopped : BleEvent() {
        override fun toString(): String = "ScanStopped"
    }
    data class ScanFailed(val errorCode: Int) : BleEvent()

    data class Connected(
        val key: String,
        val address: String,
        val gatt: BluetoothGatt
    ) : BleEvent()

    data class Disconnected(
        val key: String,
        val address: String,
        val status: Int,
        val gatt: BluetoothGatt
    ) : BleEvent()

    data class ServicesDiscovered(
        val key: String,
        val address: String,
        val gatt: BluetoothGatt
    ) : BleEvent()

    data class MtuChanged(
        val key: String,
        val address: String,
        val mtu: Int,
        val status: Int
    ) : BleEvent()

    data class Configured(
        val key: String,
        val address: String,
        val gatt: BluetoothGatt
    ) : BleEvent()

    data class DataReceived(
        val key: String,
        val address: String,
        val rawBytes: ByteArray,
        val asciiData: String
    ) : BleEvent() {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is DataReceived) return false
            return key == other.key &&
                address == other.address &&
                rawBytes.contentEquals(other.rawBytes) &&
                asciiData == other.asciiData
        }

        override fun hashCode(): Int {
            var result = key.hashCode()
            result = 31 * result + address.hashCode()
            result = 31 * result + rawBytes.contentHashCode()
            result = 31 * result + asciiData.hashCode()
            return result
        }
    }

    data class ConnectionError(
        val key: String,
        val address: String,
        val status: Int,
        val retrying: Boolean
    ) : BleEvent()
}
