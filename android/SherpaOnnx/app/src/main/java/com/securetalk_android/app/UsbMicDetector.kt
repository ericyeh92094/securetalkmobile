package com.securetalk_android.app

import android.content.Context
import android.hardware.usb.UsbManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * Real-time USB microphone detector.
 *
 * Why this class exists:
 *  - `UsbManager.ACTION_USB_DEVICE_ATTACHED` is NOT delivered to receivers registered
 *    at runtime via `Context.registerReceiver()`. It only fires for manifest-declared
 *    receivers with a matching `<usb-device>` intent-filter. This means the previous
 *    implementation could never notice a USB mic that was plugged in AFTER the app
 *    started — it only caught the initial snapshot at `onCreate()` plus detach events.
 *  - Some Android builds do not expose USB audio-class devices via `UsbManager` at
 *    all (they are claimed by the audio HAL). Those devices ARE visible via
 *    `AudioManager.getDevices(GET_DEVICES_INPUTS)` with types TYPE_USB_DEVICE /
 *    TYPE_USB_HEADSET / TYPE_USB_ACCESSORY.
 *
 * `AudioManager.registerAudioDeviceCallback` fires on both attach and detach for
 * every audio-routing change (wired, USB, BT, etc.) and works with dynamically
 * registered callbacks, so it is the correct API for real-time monitoring.
 */
class UsbMicDetector(
    private val context: Context,
    /**
     * If non-null, the detector only reports `isConnected = true` when a USB device
     * matching this exact identity appears in `UsbManager.deviceList`. When null,
     * ANY USB audio input device counts (recommended for portability across mics).
     */
    private val requiredDevice: DeviceMatch? = null,
    private val logTag: String = "UsbMicDetector",
) {
    data class DeviceMatch(
        val productName: String,
        val manufacturerName: String,
        val vendorId: Int,
        val productId: Int,
    )

    fun interface Listener {
        fun onUsbMicStateChanged(connected: Boolean)
    }

    @Volatile
    var isConnected: Boolean = false
        private set

    private var listener: Listener? = null
    private var handler: Handler = Handler(Looper.getMainLooper())

    private val audioManager: AudioManager
        get() = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private val usbManager: UsbManager
        get() = context.getSystemService(Context.USB_SERVICE) as UsbManager

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            Log.d(logTag, "onAudioDevicesAdded: ${addedDevices.joinToString { it.describe() }}")
            recompute()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            Log.d(logTag, "onAudioDevicesRemoved: ${removedDevices.joinToString { it.describe() }}")
            recompute()
        }
    }

    /** Register the callback and perform an initial scan. Safe to call multiple times. */
    fun start(listener: Listener, callbackHandler: Handler = Handler(Looper.getMainLooper())) {
        this.listener = listener
        this.handler = callbackHandler
        audioManager.registerAudioDeviceCallback(audioDeviceCallback, callbackHandler)
        recompute()
    }

    fun stop() {
        try {
            audioManager.unregisterAudioDeviceCallback(audioDeviceCallback)
        } catch (_: Exception) {
        }
        listener = null
    }

    /** Force a re-scan (e.g. right before starting recording). */
    fun refresh() = recompute()

    /**
     * Returns the first USB audio input device (or null). Pass to
     * `AudioRecord.setPreferredDevice(...)` to force routing to the USB mic even
     * when Android has picked another default input.
     */
    fun getPreferredUsbAudioInput(): AudioDeviceInfo? {
        return audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .firstOrNull { it.isUsbAudio() }
    }

    private fun recompute() {
        val usbAudioInputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .filter { it.isUsbAudio() }
        val hasUsbAudioInput = usbAudioInputs.isNotEmpty()

        val matchesRequired = if (requiredDevice != null) {
            val deviceList = try { usbManager.deviceList } catch (_: Exception) { emptyMap() }
            Log.d(logTag, "UsbManager reports ${deviceList.size} devices")
            deviceList.values.any { d ->
                d.productName == requiredDevice.productName &&
                    d.manufacturerName == requiredDevice.manufacturerName &&
                    d.vendorId == requiredDevice.vendorId &&
                    d.productId == requiredDevice.productId
            }
        } else {
            true
        }

        val next = hasUsbAudioInput && matchesRequired
        Log.d(
            logTag,
            "recompute: usbAudioInputs=${usbAudioInputs.size}, matchesRequired=$matchesRequired, connected=$next",
        )
        if (next != isConnected) {
            isConnected = next
            handler.post { listener?.onUsbMicStateChanged(next) }
        }
    }

    private fun AudioDeviceInfo.isUsbAudio(): Boolean =
        type == AudioDeviceInfo.TYPE_USB_DEVICE ||
            type == AudioDeviceInfo.TYPE_USB_HEADSET ||
            type == AudioDeviceInfo.TYPE_USB_ACCESSORY

    private fun AudioDeviceInfo.describe(): String =
        "AudioDevice(type=$type, product=$productName, id=$id, isSource=$isSource, isSink=$isSink)"

    companion object {
        /** Jieli Technology UACDemoV1.0 — the reference USB mic for SecureTalk. */
        val JIELI_UAC_DEMO = DeviceMatch(
            productName = "UACDemoV1.0",
            manufacturerName = "Jieli Technology",
            vendorId = 19530,
            productId = 16725,
        )
    }
}

