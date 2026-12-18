package com.nlstudio.watch6bridge.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppQosSettings
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.concurrent.Executors

/**
 * Registers a standard Bluetooth Consumer Control HID profile so the Galaxy Watch 6
 * can trigger Volume Increment (0xE9) on iPhone — which natively fires the iPhone Camera shutter!
 */
@SuppressLint("MissingPermission")
class HidShutterController(
    private val context: Context,
    private val adapter: BluetoothAdapter?,
    private val onReadyChanged: (Boolean) -> Unit
) {
    private var hidDevice: BluetoothHidDevice? = null
    private var hostDevice: BluetoothDevice? = null
    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var isRegistered = false

    // Compact 1-byte Consumer Control HID descriptor (bits: 0=VolUp, 1=VolDown, 2=Play/Pause)
    private val hidDescriptor = byteArrayOf(
        0x05.toByte(), 0x0C.toByte(), // Usage Page (Consumer)
        0x09.toByte(), 0x01.toByte(), // Usage (Consumer Control)
        0xA1.toByte(), 0x01.toByte(), // Collection (Application)
        0x85.toByte(), 0x01.toByte(), // Report ID (1)
        0x15.toByte(), 0x00.toByte(), // Logical Minimum (0)
        0x25.toByte(), 0x01.toByte(), // Logical Maximum (1)
        0x75.toByte(), 0x01.toByte(), // Report Size (1)
        0x95.toByte(), 0x03.toByte(), // Report Count (3)
        0x09.toByte(), 0xE9.toByte(), // Usage (Volume Increment)
        0x09.toByte(), 0xEA.toByte(), // Usage (Volume Decrement)
        0x09.toByte(), 0xCD.toByte(), // Usage (Play/Pause)
        0x81.toByte(), 0x02.toByte(), // Input (Data, Var, Abs)
        0x75.toByte(), 0x05.toByte(), // Report Size (5) - padding
        0x95.toByte(), 0x01.toByte(), // Report Count (1)
        0x81.toByte(), 0x03.toByte(), // Input (Const, Var, Abs)
        0xC0.toByte()                 // End Collection
    )

    private val profileListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            if (profile != BluetoothProfile.HID_DEVICE) return
            val hid = proxy as BluetoothHidDevice
            hidDevice = hid
            val sdp = BluetoothHidDeviceAppSdpSettings(
                "Watch6 Shutter",
                "Watch6 iOS Camera & Media Remote",
                "NLStudio",
                BluetoothHidDevice.SUBCLASS1_COMBO,
                hidDescriptor
            )
            val qos = BluetoothHidDeviceAppQosSettings(
                BluetoothHidDeviceAppQosSettings.SERVICE_BEST_EFFORT,
                800, 9, 0, 11250, BluetoothHidDeviceAppQosSettings.MAX
            )
            try {
                hid.registerApp(sdp, null, qos, executor, hidCallback)
            } catch (t: Throwable) {
                Log.w(TAG, "HID registerApp failed: ${t.message}")
            }
        }

        override fun onServiceDisconnected(profile: Int) {
            hidDevice = null
            isRegistered = false
            onReadyChanged(false)
        }
    }

    private val hidCallback = object : BluetoothHidDevice.Callback() {
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registered: Boolean) {
            isRegistered = registered
            if (pluggedDevice != null) {
                hostDevice = pluggedDevice
            }
            onReadyChanged(registered && hostDevice != null)
        }

        override fun onConnectionStateChanged(device: BluetoothDevice, state: Int) {
            if (state == BluetoothProfile.STATE_CONNECTED) {
                hostDevice = device
                onReadyChanged(isRegistered)
            } else if (state == BluetoothProfile.STATE_DISCONNECTED && hostDevice?.address == device.address) {
                hostDevice = null
                onReadyChanged(false)
            }
        }
    }

    fun start() {
        try {
            adapter?.getProfileProxy(context, profileListener, BluetoothProfile.HID_DEVICE)
        } catch (t: Throwable) {
            Log.w(TAG, "HID profile proxy unavailable: ${t.message}")
        }
    }

    fun connectHost(device: BluetoothDevice) {
        try {
            hidDevice?.connect(device)
        } catch (t: Throwable) {
            Log.w(TAG, "HID connectHost failed: ${t.message}")
        }
    }

    /**
     * Triggers Volume Increment (bit 0) press and release. Returns true if sent over HID.
     */
    fun triggerCameraShutter(): Boolean {
        val hid = hidDevice ?: return false
        val target = hostDevice ?: hid.connectedDevices.firstOrNull() ?: return false
        return try {
            val press = hid.sendReport(target, 1, byteArrayOf(0x01))
            mainHandler.postDelayed({
                try {
                    hid.sendReport(target, 1, byteArrayOf(0x00))
                } catch (_: Throwable) {
                }
            }, 80L)
            press
        } catch (t: Throwable) {
            Log.w(TAG, "HID sendReport failed: ${t.message}")
            false
        }
    }

    fun stop() {
        try {
            hidDevice?.let {
                it.unregisterApp()
                adapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, it)
            }
        } catch (_: Throwable) {
        }
        hidDevice = null
        hostDevice = null
        isRegistered = false
        onReadyChanged(false)
    }

    companion object {
        private const val TAG = "HidShutterController"
    }
}
