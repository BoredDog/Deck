package com.nav.deck.tuner

import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper

/**
 * Picks the device media is most likely playing through (Bluetooth > USB/wired > speaker),
 * and calls [onChanged] whenever that changes.
 */
class OutputDeviceTracker(
    private val audioManager: AudioManager,
    private val onChanged: (OutputDevice) -> Unit,
) {
    private var current: OutputDevice? = null

    private val callback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = refresh()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = refresh()
    }

    fun start() {
        // Registering immediately invokes onAudioDevicesAdded with the current devices.
        audioManager.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper()))
        refresh()
    }

    fun stop() = audioManager.unregisterAudioDeviceCallback(callback)

    private fun refresh() {
        val picked = try {
            pick(audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS))
        } catch (t: Throwable) {
            DebugLog.e(TAG, "Could not enumerate output devices", t)
            OutputDevice.SPEAKER
        }
        if (picked != current) {
            current = picked
            DebugLog.i(TAG, "Output device: ${picked.name} [${picked.key}]")
            onChanged(picked)
        }
    }

    companion object {
        private const val TAG = "Devices"

        fun pick(devices: Array<AudioDeviceInfo>): OutputDevice {
            val best = devices
                .filter { it.isSink }
                .mapNotNull { d -> rank(d.type)?.let { it to d } }
                .maxByOrNull { it.first }
                ?.second
                ?: return OutputDevice.SPEAKER
            return describe(best)
        }

        private fun rank(type: Int): Int? = when (type) {
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER,
            AudioDeviceInfo.TYPE_HEARING_AID -> 3
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> 2
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> 1
            else -> null
        }

        private fun describe(d: AudioDeviceInfo): OutputDevice {
            val name = d.productName?.toString()?.trim().orEmpty()
            // On Android 14+ apps without BLUETOOTH_CONNECT see an anonymised but stable address
            // (XX:XX:XX:XX:AB:CD); combined with the product name it is a good enough key.
            val address = d.address.orEmpty()
            return when (d.type) {
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> OutputDevice.SPEAKER
                AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES ->
                    OutputDevice("wired", "Wired headphones", OutputDevice.Kind.WIRED)
                AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE ->
                    OutputDevice("usb:$name", name.ifEmpty { "USB audio" }, OutputDevice.Kind.USB)
                else -> OutputDevice(
                    "bt:$name|$address",
                    name.ifEmpty { "Bluetooth device" },
                    OutputDevice.Kind.BLUETOOTH,
                )
            }
        }
    }
}
