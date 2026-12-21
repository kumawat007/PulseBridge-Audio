package com.pulsebridge.audio

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper

data class ExternalAudioStatus(
    val isConnected: Boolean,
    val deviceLabel: String?,
    val deviceId: Int = 0,
    val deviceInfo: AudioDeviceInfo? = null,
    val hasWiredAnalog: Boolean = false,
    val hasBluetooth: Boolean = false,
    val wiredAuxDevice: AudioDeviceInfo? = null,
    val wiredAuxLabel: String? = null,
    val bluetoothDevice: AudioDeviceInfo? = null,
    val bluetoothLabel: String? = null
)

class AudioDeviceMonitor(context: Context) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    var onStatusChanged: ((ExternalAudioStatus) -> Unit)? = null

    private val callback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<AudioDeviceInfo>) {
            evaluate()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<AudioDeviceInfo>) {
            evaluate()
        }
    }

    fun start() {
        audioManager.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper()))
        evaluate()
    }

    fun stop() {
        runCatching { audioManager.unregisterAudioDeviceCallback(callback) }
    }

    fun evaluate(): ExternalAudioStatus {
        val outputs = listExternalOutputs()
        val wiredDev = outputs.firstOrNull { isWiredOrUsbType(it.type) }
        val btDev = outputs.firstOrNull { isBluetoothType(it.type) }
        val wiredAnalog = outputs.any { isWiredAnalogType(it.type) }
        val bt = btDev != null
        val external = outputs.firstOrNull()
        val status = if (external != null) {
            val label = formatDeviceLabel(external)
            ExternalAudioStatus(
                isConnected = true,
                deviceLabel = label,
                deviceId = external.id,
                deviceInfo = external,
                hasWiredAnalog = wiredAnalog,
                hasBluetooth = bt,
                wiredAuxDevice = wiredDev,
                wiredAuxLabel = wiredDev?.let(::formatDeviceLabel),
                bluetoothDevice = btDev,
                bluetoothLabel = btDev?.let(::formatDeviceLabel)
            )
        } else {
            ExternalAudioStatus(
                isConnected = false,
                deviceLabel = null,
                deviceId = 0,
                deviceInfo = null,
                hasWiredAnalog = wiredAnalog,
                hasBluetooth = bt
            )
        }
        onStatusChanged?.invoke(status)
        return status
    }

    private fun isWiredOrUsbType(type: Int): Boolean =
        isWiredAnalogType(type) ||
            type == AudioDeviceInfo.TYPE_USB_HEADSET ||
            type == AudioDeviceInfo.TYPE_USB_DEVICE ||
            type == AudioDeviceInfo.TYPE_USB_ACCESSORY ||
            type == AudioDeviceInfo.TYPE_LINE_DIGITAL

    private fun formatDeviceLabel(dev: AudioDeviceInfo): String =
        dev.productName?.toString()?.takeIf { it.isNotBlank() } ?: friendlyTypeName(dev.type)

    private fun isWiredAnalogType(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            type == AudioDeviceInfo.TYPE_AUX_LINE ||
            type == AudioDeviceInfo.TYPE_LINE_ANALOG

    private fun isBluetoothType(type: Int): Boolean {
        if (type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
            return true
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                type == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
                type == AudioDeviceInfo.TYPE_BLE_BROADCAST
        }
        return false
    }

    fun listExternalOutputs(): List<AudioDeviceInfo> {
        // Prioritize stereo HD A2DP / BLE / Wired / USB outputs strictly above mono Bluetooth SCO
        return audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .filter { isExternalAudioDevice(it.type) }
            .sortedBy { devicePriority(it.type) }
    }

    private fun devicePriority(type: Int): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            when (type) {
                AudioDeviceInfo.TYPE_BLE_HEADSET -> return 1
                AudioDeviceInfo.TYPE_BLE_SPEAKER -> return 2
                AudioDeviceInfo.TYPE_BLE_BROADCAST -> return 6
            }
        }
        return when (type) {
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> 0
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> 2
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> 3
            AudioDeviceInfo.TYPE_USB_HEADSET -> 4
            AudioDeviceInfo.TYPE_USB_DEVICE -> 5
            AudioDeviceInfo.TYPE_AUX_LINE, AudioDeviceInfo.TYPE_LINE_ANALOG, AudioDeviceInfo.TYPE_LINE_DIGITAL -> 7
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> 50 // Never prefer mono call profile over A2DP!
            else -> 20
        }
    }

    private fun isExternalAudioDevice(type: Int): Boolean {
        if (type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            type == AudioDeviceInfo.TYPE_AUX_LINE ||
            type == AudioDeviceInfo.TYPE_LINE_ANALOG ||
            type == AudioDeviceInfo.TYPE_LINE_DIGITAL ||
            type == AudioDeviceInfo.TYPE_USB_HEADSET ||
            type == AudioDeviceInfo.TYPE_USB_DEVICE ||
            type == AudioDeviceInfo.TYPE_USB_ACCESSORY ||
            type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        ) {
            return true
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                type == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
                type == AudioDeviceInfo.TYPE_BLE_BROADCAST
            ) {
                return true
            }
        }
        return false
    }

    private fun friendlyTypeName(type: Int): String {
        return when (type) {
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_AUX_LINE,
            AudioDeviceInfo.TYPE_LINE_ANALOG -> "Wired / AUX"
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB Audio"
            else -> "Bluetooth / TWS"
        }
    }
}
