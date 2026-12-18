package com.nlstudio.watch6bridge.ble

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import com.nlstudio.watch6bridge.model.*
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentLinkedQueue

interface BridgeEventListener {
    fun onIosNotificationPosted(notification: IosNotification, isPreExisting: Boolean)
    fun onIosNotificationRemoved(uid: Int)
}

/**
 * Dual-role BLE Engine for Galaxy Watch 6 <-> iPhone 13 Pro Max:
 *  - Set 1 Advertise: 0x1812 (HID) + ANCS Service Solicitation UUID (<= 25 bytes, fits 31B limit)
 *  - Set 2 Advertise: Custom Bridge Service UUID (A0E10001-...) for iOS Companion App
 *  - GATT Server: Exposes Health TX, Sync RX, and Command TX characteristics
 *  - GATT Client: Connects to iPhone ANCS, AMS, and Current Time Service via serialized queue
 */
@SuppressLint("MissingPermission")
class IosBleBridgeEngine(
    private val context: Context,
    private val listener: BridgeEventListener
) {
    private val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? = btManager.adapter
    private val advertiser: BluetoothLeAdvertiser? get() = adapter?.bluetoothLeAdvertiser
    private val mainHandler = Handler(Looper.getMainLooper())

    private var gattServer: BluetoothGattServer? = null
    private var iphoneGatt: BluetoothGatt? = null
    private var connectedDevice: BluetoothDevice? = null

    private val ancsAssembler = AncsPacketAssembler()
    private val eventMetaByUid = mutableMapOf<Int, AncsNotificationEvent>()
    private val hidController = HidShutterController(context, adapter) { ready ->
        BridgeStateRepository.update { it.copy(isHidReady = ready) }
    }

    private val gattQueue = ConcurrentLinkedQueue<() -> Unit>()
    private var isGattBusy = false
    private var isStarted = false

    private var primaryAdvertiseCallback: AdvertiseCallback? = null
    private var companionAdvertiseCallback: AdvertiseCallback? = null
    private var isHogpRegistered = false
    private var isBondReceiverRegistered = false
    private var hogpInputReportChar: BluetoothGattCharacteristic? = null

    private val hogpReportMap = byteArrayOf(
        0x05.toByte(), 0x0C.toByte(), // Usage Page (Consumer)
        0x09.toByte(), 0x01.toByte(), // Usage (Consumer Control)
        0xA1.toByte(), 0x01.toByte(), // Collection (Application)
        0x85.toByte(), 0x01.toByte(), // Report ID (1)
        0x15.toByte(), 0x00.toByte(), // Logical Min (0)
        0x25.toByte(), 0x01.toByte(), // Logical Max (1)
        0x75.toByte(), 0x01.toByte(), // Report Size (1)
        0x95.toByte(), 0x03.toByte(), // Report Count (3)
        0x09.toByte(), 0xE9.toByte(), // Usage (Volume Increment)
        0x09.toByte(), 0xEA.toByte(), // Usage (Volume Decrement)
        0x09.toByte(), 0xCD.toByte(), // Usage (Play/Pause)
        0x81.toByte(), 0x02.toByte(), // Input (Data, Var, Abs)
        0x75.toByte(), 0x05.toByte(), // Padding (5 bits)
        0x95.toByte(), 0x01.toByte(),
        0x81.toByte(), 0x03.toByte(), // Input (Const, Var, Abs)
        0xC0.toByte()                 // End Collection
    )

    private val bondStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            if (intent.action != BluetoothDevice.ACTION_BOND_STATE_CHANGED) return
            val device: BluetoothDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            }
            val state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)
            val target = device ?: connectedDevice ?: return
            if (connectedDevice != null && target.address != connectedDevice?.address) return

            if (state == BluetoothDevice.BOND_BONDED) {
                Log.i(TAG, "Bond completed with ${target.address}, subscribing ANCS/AMS...")
                refreshBondedDevices()
                val gatt = iphoneGatt
                if (gatt != null) {
                    clearGattQueue()
                    enqueueGatt {
                        if (!gatt.requestMtu(512)) {
                            nextGattOp()
                            gatt.discoverServices()
                        }
                    }
                    // Follow-up check 4s later in case user taps "Allow" on iOS Share System Notifications slightly after bond
                    mainHandler.postDelayed({
                        val currentState = BridgeStateRepository.state.value
                        if (!currentState.isAncsReady && iphoneGatt != null) {
                            Log.i(TAG, "Re-discovering services after bond for ANCS readiness")
                            iphoneGatt?.discoverServices()
                        }
                    }, 4000L)
                } else {
                    connectGattClient(target)
                }
            } else if (state == BluetoothDevice.BOND_NONE) {
                Log.w(TAG, "Bond removed or failed with ${target.address}")
                refreshBondedDevices()
                BridgeStateRepository.update {
                    it.copy(
                        isAncsReady = false,
                        isAmsReady = false,
                        statusNote = "Chưa ghép đôi ANCS — Mở Bluetooth iPhone > chọn đồng hồ để ghép đôi"
                    )
                }
            }
        }
    }

    private val gattServerCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                Log.i(TAG, "GATT Server connected by ${device.address}")
                connectedDevice = device
                refreshBondedDevices()
                BridgeStateRepository.update {
                    it.copy(
                        connectionState = BridgeConnectionState.CONNECTING,
                        connectedDeviceName = device.name ?: "iPhone",
                        connectedDeviceAddress = device.address,
                        statusNote = "iPhone đã kết nối, đang đọc ANCS/AMS..."
                    )
                }
                // Connect back as GATT Client to subscribe to ANCS & AMS on iPhone
                if (iphoneGatt == null) {
                    mainHandler.post { connectGattClient(device) }
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                Log.i(TAG, "GATT Server disconnected from ${device.address}")
                if (connectedDevice?.address == device.address) {
                    BridgeStateRepository.update {
                        it.copy(isCompanionConnected = false)
                    }
                }
            }
        }

        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            Log.i(TAG, "GATT Server onServiceAdded ${service.uuid} status=$status")
            if (status == BluetoothGatt.GATT_SUCCESS && service.uuid == BleUuids.BRIDGE_SERVICE && !isHogpRegistered) {
                isHogpRegistered = true
                addHogpGattService()
            }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray
        ) {
            if (descriptor.characteristic.uuid == BleUuids.CHAR_HEALTH_TX ||
                descriptor.characteristic.uuid == BleUuids.CHAR_CMD_TX
            ) {
                BridgeStateRepository.update { it.copy(isCompanionConnected = true) }
                if (descriptor.characteristic.uuid == BleUuids.CHAR_HEALTH_TX &&
                    value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                ) {
                    mainHandler.postDelayed({
                        val s = BridgeStateRepository.state.value
                        sendHealthMetrics(s.heartRateBpm, s.stepCount)
                    }, 150L)
                }
            } else if (descriptor.characteristic.uuid == BleUuids.HID_REPORT_CHAR) {
                val enabled = value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                BridgeStateRepository.update { it.copy(isHidReady = enabled || it.isHidReady) }
            }
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            }
        }

        override fun onDescriptorReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            descriptor: BluetoothGattDescriptor
        ) {
            val payload = when (descriptor.uuid) {
                BleUuids.HID_REPORT_REF_DESC -> byteArrayOf(0x01, 0x01) // Report ID 1, Input
                else -> byteArrayOf(0x01, 0x00)
            }
            val slice = if (offset < payload.size) payload.copyOfRange(offset, payload.size) else ByteArray(0)
            gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, slice)
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic
        ) {
            val state = BridgeStateRepository.state.value
            val payload = when (characteristic.uuid) {
                BleUuids.CHAR_HEALTH_TX -> ByteBuffer.allocate(8)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(state.heartRateBpm)
                    .putInt(state.stepCount)
                    .array()
                BleUuids.CHAR_CMD_TX -> "READY".toByteArray(Charsets.UTF_8)
                BleUuids.HID_INFO_CHAR -> byteArrayOf(0x11, 0x01, 0x00, 0x02) // HID 1.11, Country 0, RemoteWake
                BleUuids.HID_PROTOCOL_MODE_CHAR -> byteArrayOf(0x01) // Report Protocol
                BleUuids.HID_REPORT_MAP_CHAR -> hogpReportMap
                BleUuids.HID_REPORT_CHAR -> byteArrayOf(0x00)
                else -> ByteArray(0)
            }
            val slice = if (offset < payload.size) payload.copyOfRange(offset, payload.size) else ByteArray(0)
            gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, slice)
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray
        ) {
            if (characteristic.uuid == BleUuids.CHAR_SYNC_RX) {
                handleCompanionSyncPayload(value)
                BridgeStateRepository.update { it.copy(isCompanionConnected = true) }
            }
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            }
        }
    }

    private val gattClientCallback: BluetoothGattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                Log.i(TAG, "GATT Client connected to ${gatt.device.address}")
                connectedDevice = gatt.device
                BridgeStateRepository.update {
                    it.copy(
                        connectionState = BridgeConnectionState.CONNECTED,
                        connectedDeviceName = gatt.device.name ?: "iPhone",
                        connectedDeviceAddress = gatt.device.address,
                        statusNote = "Đã kết nối! Đang kích hoạt ANCS & Nhạc..."
                    )
                }
                // Always discover ANCS/AMS immediately; let iOS initiate clean LE pairing on encrypted access
                clearGattQueue()
                enqueueGatt {
                    if (!gatt.requestMtu(512)) {
                        nextGattOp()
                        gatt.discoverServices()
                    }
                }
                hidController.connectHost(gatt.device)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                Log.w(TAG, "GATT Client disconnected (status=$status)")
                clearGattQueue()
                ancsAssembler.reset()
                eventMetaByUid.clear()
                val disconnectedDev = gatt.device
                val wasBonded = disconnectedDev.bondState == BluetoothDevice.BOND_BONDED
                gatt.close()
                if (iphoneGatt === gatt) {
                    iphoneGatt = null
                }
                BridgeStateRepository.update {
                    it.copy(
                        connectionState = BridgeConnectionState.ADVERTISING,
                        isAncsReady = false,
                        isAmsReady = false,
                        activeIncomingCall = null,
                        statusNote = "Mất kết nối — đang tự chờ iPhone..."
                    )
                }
                if (wasBonded) {
                    mainHandler.postDelayed({
                        if (isStarted && iphoneGatt == null) {
                            Log.i(TAG, "Starting passive auto-reconnect to bonded iPhone ${disconnectedDev.address}")
                            connectGattClient(disconnectedDev, autoConnect = true)
                        }
                    }, 1500L)
                }
            }
        }

        override fun onServiceChanged(gatt: BluetoothGatt) {
            Log.i(TAG, "GATT onServiceChanged from iPhone — re-discovering ANCS/AMS")
            clearGattQueue()
            enqueueGatt {
                gatt.discoverServices()
                nextGattOp()
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            Log.i(TAG, "MTU negotiated: $mtu (status=$status)")
            nextGattOp()
            gatt.discoverServices()
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.w(TAG, "Service discovery failed: $status")
                return
            }
            Log.i(TAG, "Discovered ${gatt.services.size} GATT services on iPhone")

            val ancs = gatt.getService(BleUuids.ANCS_SERVICE)
            if (ancs != null) {
                val dataSource = ancs.getCharacteristic(BleUuids.ANCS_DATA_SOURCE)
                val notifSource = ancs.getCharacteristic(BleUuids.ANCS_NOTIFICATION_SOURCE)
                // Apple ANCS spec: subscribe Data Source FIRST, then Notification Source
                if (dataSource != null && notifSource != null) {
                    enqueueGatt { enableNotify(gatt, dataSource) }
                    enqueueGatt { enableNotify(gatt, notifSource) }
                }
            } else {
                Log.w(TAG, "ANCS service missing — user may need to enable 'Share System Notifications' on iPhone")
                BridgeStateRepository.update {
                    it.copy(statusNote = "Hãy bật 'Chia sẻ thông báo hệ thống' trong Bluetooth iPhone!")
                }
            }

            val ams = gatt.getService(BleUuids.AMS_SERVICE)
            if (ams != null) {
                val entityUpdate = ams.getCharacteristic(BleUuids.AMS_ENTITY_UPDATE)
                if (entityUpdate != null) {
                    enqueueGatt { enableNotify(gatt, entityUpdate) }
                    enqueueGatt { writeCharacteristicCompat(gatt, entityUpdate, AmsMediaController.buildPlayerSubscription()) }
                    enqueueGatt { writeCharacteristicCompat(gatt, entityUpdate, AmsMediaController.buildTrackSubscription()) }
                }
            }
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            val charUuid = descriptor.characteristic.uuid
            Log.i(TAG, "onDescriptorWrite $charUuid status=$status")
            if (status == BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION ||
                status == BluetoothGatt.GATT_INSUFFICIENT_ENCRYPTION ||
                status == 137
            ) {
                BridgeStateRepository.update {
                    it.copy(statusNote = "Chờ iPhone ghép đôi... Bấm 'Ghép đôi' trên iPhone & Đồng hồ")
                }
                mainHandler.postDelayed({
                    if (gatt.device.bondState == BluetoothDevice.BOND_NONE) {
                        createBondLeOnly(gatt.device)
                    }
                }, 2000L)
            } else if (status == BluetoothGatt.GATT_SUCCESS) {
                when (charUuid) {
                    BleUuids.ANCS_NOTIFICATION_SOURCE -> {
                        BridgeStateRepository.update {
                            it.copy(isAncsReady = true, statusNote = "ANCS sẵn sàng nhận thông báo")
                        }
                    }
                    BleUuids.AMS_ENTITY_UPDATE -> {
                        BridgeStateRepository.update { it.copy(isAmsReady = true) }
                    }
                }
            }
            nextGattOp()
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            nextGattOp()
        }

        @Deprecated("Deprecated in API 33, still invoked on some OEM builds")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val value = characteristic.value ?: return
            handleGattNotification(gatt, characteristic.uuid, value)
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            handleGattNotification(gatt, characteristic.uuid, value)
        }
    }

    fun start() {
        if (isStarted) return
        if (adapter == null || !adapter.isEnabled) {
            BridgeStateRepository.update { it.copy(statusNote = "Bluetooth đang tắt") }
            return
        }
        isStarted = true
        if (!isBondReceiverRegistered) {
            val filter = IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(bondStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                context.registerReceiver(bondStateReceiver, filter)
            }
            isBondReceiverRegistered = true
        }
        refreshBondedDevices()
        setupGattServer()
        hidController.start()
        startDualAdvertising()
    }

    fun restartAdvertising() {
        stopAdvertising()
        startDualAdvertising()
    }

    fun refreshBondedDevices() {
        val list = try {
            adapter?.bondedDevices
                ?.map { BondedDeviceItem(name = it.name ?: "Thiết bị Bluetooth", address = it.address) }
                ?.sortedBy { it.name }
                ?: emptyList()
        } catch (_: Throwable) {
            emptyList()
        }
        BridgeStateRepository.update { it.copy(bondedDevices = list) }
    }

    fun connectToBondedDevice(address: String) {
        val device = try {
            adapter?.getRemoteDevice(address)
        } catch (_: Throwable) {
            null
        } ?: return

        BridgeStateRepository.update {
            it.copy(
                connectionState = BridgeConnectionState.CONNECTING,
                connectedDeviceName = device.name ?: "iPhone",
                connectedDeviceAddress = address,
                statusNote = "Đang kết nối tới ${device.name ?: address}..."
            )
        }
        connectGattClient(device)
    }

    fun performAncsAction(uid: Int, positive: Boolean) {
        val gatt = iphoneGatt ?: return
        val cp = gatt.getService(BleUuids.ANCS_SERVICE)
            ?.getCharacteristic(BleUuids.ANCS_CONTROL_POINT) ?: return
        val cmd = ancsAssembler.buildPerformActionCommand(uid, positive)
        enqueueGatt { writeCharacteristicCompat(gatt, cp, cmd) }
    }

    fun sendAmsCommand(cmdId: Byte) {
        val gatt = iphoneGatt ?: return
        val rc = gatt.getService(BleUuids.AMS_SERVICE)
            ?.getCharacteristic(BleUuids.AMS_REMOTE_COMMAND) ?: return
        enqueueGatt { writeCharacteristicCompat(gatt, rc, byteArrayOf(cmdId)) }
    }

    fun triggerCameraShutter(): Boolean {
        val hidSent = hidController.triggerCameraShutter()
        val hogpSent = if (hidSent) true else triggerHogpGattShutter()
        // Also notify Companion app for diagnostics/status visibility
        sendPhoneCommand("SHUTTER")
        return hogpSent
    }

    private fun createBondLeOnly(device: BluetoothDevice) {
        try {
            val method = BluetoothDevice::class.java.getMethod("createBond", Int::class.javaPrimitiveType)
            method.invoke(device, BluetoothDevice.TRANSPORT_LE)
        } catch (_: Throwable) {
            try {
                device.createBond()
            } catch (t: Throwable) {
                Log.w(TAG, "createBondLeOnly failed: ${t.message}")
            }
        }
    }

    private fun triggerHogpGattShutter(): Boolean {
        val device = connectedDevice ?: return false
        val reportChar = hogpInputReportChar ?: return false
        return try {
            notifyGattServerChar(device, reportChar, byteArrayOf(0x01))
            mainHandler.postDelayed({
                notifyGattServerChar(device, reportChar, byteArrayOf(0x00))
            }, 80L)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "HOGP GATT shutter failed: ${t.message}")
            false
        }
    }

    fun sendHealthMetrics(heartRateBpm: Int, steps: Int) {
        val device = connectedDevice ?: return
        val ch = gattServer?.getService(BleUuids.BRIDGE_SERVICE)
            ?.getCharacteristic(BleUuids.CHAR_HEALTH_TX) ?: return
        val payload = ByteBuffer.allocate(8)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(heartRateBpm)
            .putInt(steps)
            .array()
        notifyGattServerChar(device, ch, payload)
    }

    fun sendPhoneCommand(command: String) {
        val device = connectedDevice ?: return
        val ch = gattServer?.getService(BleUuids.BRIDGE_SERVICE)
            ?.getCharacteristic(BleUuids.CHAR_CMD_TX) ?: return
        notifyGattServerChar(device, ch, command.toByteArray(Charsets.UTF_8))
    }

    fun stop() {
        isStarted = false
        if (isBondReceiverRegistered) {
            try {
                context.unregisterReceiver(bondStateReceiver)
            } catch (_: Throwable) {
            }
            isBondReceiverRegistered = false
        }
        stopAdvertising()
        clearGattQueue()
        hidController.stop()
        isHogpRegistered = false
        hogpInputReportChar = null
        try {
            iphoneGatt?.close()
            gattServer?.close()
        } catch (_: Throwable) {
        }
        iphoneGatt = null
        gattServer = null
        connectedDevice = null
    }

    private fun setupGattServer() {
        gattServer = btManager.openGattServer(context, gattServerCallback)
        val service = BluetoothGattService(
            BleUuids.BRIDGE_SERVICE,
            BluetoothGattService.SERVICE_TYPE_PRIMARY
        )

        val healthTx = BluetoothGattCharacteristic(
            BleUuids.CHAR_HEALTH_TX,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED
        ).apply {
            addDescriptor(
                BluetoothGattDescriptor(
                    BleUuids.CCCD,
                    BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE_ENCRYPTED
                )
            )
        }

        val syncRx = BluetoothGattCharacteristic(
            BleUuids.CHAR_SYNC_RX,
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE_ENCRYPTED
        )

        val cmdTx = BluetoothGattCharacteristic(
            BleUuids.CHAR_CMD_TX,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED
        ).apply {
            addDescriptor(
                BluetoothGattDescriptor(
                    BleUuids.CCCD,
                    BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE_ENCRYPTED
                )
            )
        }

        service.addCharacteristic(healthTx)
        service.addCharacteristic(syncRx)
        service.addCharacteristic(cmdTx)
        gattServer?.addService(service)
    }

    private fun addHogpGattService() {
        try {
            val hidService = BluetoothGattService(
                BleUuids.HID_SERVICE,
                BluetoothGattService.SERVICE_TYPE_PRIMARY
            )
            val hidInfo = BluetoothGattCharacteristic(
                BleUuids.HID_INFO_CHAR,
                BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ
            )
            val protocolMode = BluetoothGattCharacteristic(
                BleUuids.HID_PROTOCOL_MODE_CHAR,
                BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_READ or BluetoothGattCharacteristic.PERMISSION_WRITE
            )
            val controlPoint = BluetoothGattCharacteristic(
                BleUuids.HID_CONTROL_POINT_CHAR,
                BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE
            )
            val reportMap = BluetoothGattCharacteristic(
                BleUuids.HID_REPORT_MAP_CHAR,
                BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED
            )
            val inputReport = BluetoothGattCharacteristic(
                BleUuids.HID_REPORT_CHAR,
                BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED
            ).apply {
                addDescriptor(
                    BluetoothGattDescriptor(
                        BleUuids.CCCD,
                        BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE_ENCRYPTED
                    )
                )
                addDescriptor(
                    BluetoothGattDescriptor(
                        BleUuids.HID_REPORT_REF_DESC,
                        BluetoothGattDescriptor.PERMISSION_READ
                    )
                )
            }
            hogpInputReportChar = inputReport

            hidService.addCharacteristic(hidInfo)
            hidService.addCharacteristic(protocolMode)
            hidService.addCharacteristic(controlPoint)
            hidService.addCharacteristic(reportMap)
            hidService.addCharacteristic(inputReport)
            gattServer?.addService(hidService)
        } catch (t: Throwable) {
            Log.w(TAG, "addHogpGattService error: ${t.message}")
        }
    }

    private fun startDualAdvertising() {
        val adv = advertiser ?: run {
            BridgeStateRepository.update { it.copy(statusNote = "Thiết bị không hỗ trợ BLE Advertising") }
            return
        }

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setConnectable(true)
            .setTimeout(0)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .build()

        // Primary packet: 16-bit HID (4B) + 128-bit ANCS Solicitation (18B) + Flags (3B) = 25B <= 31B!
        val primaryData = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceUuid(ParcelUuid(BleUuids.HID_SERVICE))
            .addServiceSolicitationUuid(ParcelUuid(BleUuids.ANCS_SERVICE))
            .build()

        val primaryScanResp = AdvertiseData.Builder()
            .setIncludeDeviceName(true)
            .build()

        primaryAdvertiseCallback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                BridgeStateRepository.update {
                    if (it.connectionState == BridgeConnectionState.IDLE) {
                        it.copy(
                            connectionState = BridgeConnectionState.ADVERTISING,
                            statusNote = "Đang phát BLE — Mở Bluetooth trên iPhone để ghép đôi"
                        )
                    } else it
                }
            }

            override fun onStartFailure(errorCode: Int) {
                Log.w(TAG, "Primary advertise failed: $errorCode")
                if (errorCode == ADVERTISE_FAILED_DATA_TOO_LARGE) {
                    // Fallback: empty scan response if Watch Bluetooth name > 29 bytes
                    val fallbackCb = object : AdvertiseCallback() {}
                    primaryAdvertiseCallback = fallbackCb
                    adv.startAdvertising(settings, primaryData, AdvertiseData.Builder().build(), fallbackCb)
                }
            }
        }
        adv.startAdvertising(settings, primaryData, primaryScanResp, primaryAdvertiseCallback)

        // Companion discovery packet: 128-bit Custom Bridge UUID (18B) + Flags (3B) = 21B <= 31B
        val companionData = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceUuid(ParcelUuid(BleUuids.BRIDGE_SERVICE))
            .build()

        companionAdvertiseCallback = object : AdvertiseCallback() {
            override fun onStartFailure(errorCode: Int) {
                Log.w(TAG, "Companion advertise failed: $errorCode")
            }
        }
        adv.startAdvertising(settings, companionData, companionAdvertiseCallback)
    }

    private fun stopAdvertising() {
        try {
            primaryAdvertiseCallback?.let { advertiser?.stopAdvertising(it) }
            companionAdvertiseCallback?.let { advertiser?.stopAdvertising(it) }
        } catch (_: Throwable) {
        }
    }

    private fun connectGattClient(device: BluetoothDevice, autoConnect: Boolean = false) {
        try {
            iphoneGatt?.close()
        } catch (_: Throwable) {
        }
        iphoneGatt = device.connectGatt(context, autoConnect, gattClientCallback, BluetoothDevice.TRANSPORT_LE)
    }

    private fun handleGattNotification(gatt: BluetoothGatt, uuid: java.util.UUID, value: ByteArray) {
        when (uuid) {
            BleUuids.ANCS_NOTIFICATION_SOURCE -> {
                val event = ancsAssembler.parseNotificationSource(value) ?: return
                if (event.isRemoved) {
                    eventMetaByUid.remove(event.uid)
                    BridgeStateRepository.removeNotification(event.uid)
                    listener.onIosNotificationRemoved(event.uid)
                } else {
                    eventMetaByUid[event.uid] = event
                    val cp = gatt.getService(BleUuids.ANCS_SERVICE)
                        ?.getCharacteristic(BleUuids.ANCS_CONTROL_POINT) ?: return
                    val cmd = ancsAssembler.buildGetAttributesCommand(
                        uid = event.uid,
                        includePositiveLabel = event.hasPositiveAction,
                        includeNegativeLabel = event.hasNegativeAction
                    )
                    enqueueGatt { writeCharacteristicCompat(gatt, cp, cmd) }
                }
            }

            BleUuids.ANCS_DATA_SOURCE -> {
                val parsed = ancsAssembler.onDataSourceChunk(value) ?: return
                val meta = eventMetaByUid.remove(parsed.uid)
                val appName = IosAppMapper.resolveAppName(parsed.appId)
                val notification = IosNotification(
                    uid = parsed.uid,
                    appId = parsed.appId,
                    appName = appName,
                    title = parsed.title.ifBlank { appName },
                    subtitle = parsed.subtitle,
                    message = parsed.message,
                    timestampMs = System.currentTimeMillis(),
                    categoryId = meta?.categoryId ?: 0,
                    hasPositiveAction = meta?.hasPositiveAction ?: false,
                    hasNegativeAction = meta?.hasNegativeAction ?: false,
                    positiveLabel = parsed.positiveLabel.ifBlank {
                        if (meta?.categoryId == AncsNotificationEvent.CATEGORY_INCOMING_CALL) "Nghe máy" else "Mở"
                    },
                    negativeLabel = parsed.negativeLabel.ifBlank {
                        if (meta?.categoryId == AncsNotificationEvent.CATEGORY_INCOMING_CALL) "Từ chối" else "Xóa"
                    }
                )
                BridgeStateRepository.addNotification(notification)
                listener.onIosNotificationPosted(notification, meta?.isPreExisting ?: false)
            }

            BleUuids.AMS_ENTITY_UPDATE -> {
                BridgeStateRepository.update {
                    it.copy(mediaState = AmsMediaController.applyEntityUpdate(it.mediaState, value))
                }
            }
        }
    }

    private fun handleCompanionSyncPayload(value: ByteArray) {
        try {
            val json = JSONObject(String(value, Charsets.UTF_8))
            val action = json.optString("action", "")
            when (action) {
                "REQ_HEALTH" -> {
                    val s = BridgeStateRepository.state.value
                    sendHealthMetrics(s.heartRateBpm, s.stepCount)
                    return
                }
                "TEST_ALERT" -> {
                    val uid = (System.currentTimeMillis() % 100000).toInt()
                    val notif = IosNotification(
                        uid = uid,
                        appId = "com.nlstudio.watch6companion",
                        appName = "iPhone 13 Pro Max",
                        title = json.optString("title", "Kết nối 2 chiều OK!"),
                        subtitle = "",
                        message = json.optString("message", "Thông báo thử từ ứng dụng Watch6 Bridge trên iPhone."),
                        timestampMs = System.currentTimeMillis(),
                        categoryId = 0,
                        hasPositiveAction = false,
                        hasNegativeAction = false,
                        positiveLabel = "Mở",
                        negativeLabel = "Xóa"
                    )
                    BridgeStateRepository.addNotification(notif)
                    listener.onIosNotificationPosted(notif, isPreExisting = false)
                    return
                }
            }
            val battery = if (json.has("battery")) json.getInt("battery") else null
            val weather = json.optString("weather", "")
            val nextEvent = json.optString("nextEvent", "")
            BridgeStateRepository.update {
                it.copy(
                    phoneSync = PhoneSyncStatus(
                        batteryPercent = battery ?: it.phoneSync.batteryPercent,
                        weatherSummary = weather.ifBlank { it.phoneSync.weatherSummary },
                        nextCalendarEvent = nextEvent.ifBlank { it.phoneSync.nextCalendarEvent },
                        lastUpdatedMs = System.currentTimeMillis()
                    )
                )
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Invalid sync JSON from iPhone: ${t.message}")
        }
    }

    private fun enableNotify(gatt: BluetoothGatt, ch: BluetoothGattCharacteristic) {
        gatt.setCharacteristicNotification(ch, true)
        val cccd = ch.getDescriptor(BleUuids.CCCD)
        if (cccd == null) {
            nextGattOp()
            return
        }
        val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            @Suppress("DEPRECATION")
            gatt.writeDescriptor(cccd)
        }
        if (!ok) nextGattOp()
    }

    private fun writeCharacteristicCompat(
        gatt: BluetoothGatt,
        ch: BluetoothGattCharacteristic,
        data: ByteArray
    ) {
        val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(ch, data, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            ch.value = data
            @Suppress("DEPRECATION")
            ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            @Suppress("DEPRECATION")
            gatt.writeCharacteristic(ch)
        }
        if (!ok) nextGattOp()
    }

    private fun notifyGattServerChar(
        device: BluetoothDevice,
        ch: BluetoothGattCharacteristic,
        payload: ByteArray
    ) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gattServer?.notifyCharacteristicChanged(device, ch, false, payload)
            } else {
                @Suppress("DEPRECATION")
                ch.value = payload
                @Suppress("DEPRECATION")
                gattServer?.notifyCharacteristicChanged(device, ch, false)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "notifyCharacteristicChanged error: ${t.message}")
        }
    }

    private fun enqueueGatt(op: () -> Unit) {
        gattQueue.add(op)
        if (!isGattBusy) nextGattOp()
    }

    private fun nextGattOp() {
        val op = gattQueue.poll()
        if (op == null) {
            isGattBusy = false
            return
        }
        isGattBusy = true
        mainHandler.post {
            try {
                op()
            } catch (t: Throwable) {
                Log.w(TAG, "GATT op error: ${t.message}")
                nextGattOp()
            }
        }
    }

    private fun clearGattQueue() {
        gattQueue.clear()
        isGattBusy = false
    }

    companion object {
        private const val TAG = "IosBleBridgeEngine"
    }
}
