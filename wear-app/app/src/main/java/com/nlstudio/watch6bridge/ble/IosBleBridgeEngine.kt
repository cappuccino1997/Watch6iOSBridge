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
import android.os.ParcelUuid
import android.util.Log
import com.nlstudio.watch6bridge.model.*
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque
import java.util.UUID

interface BridgeEventListener {
    fun onIosNotificationPosted(notification: IosNotification, isPreExisting: Boolean)
    fun onIosNotificationRemoved(uid: Int)
}

/**
 * Ultra-light Single-RPA Pure-BLE Engine for Galaxy Watch 6 <-> iPhone 13 Pro Max.
 *
 * Key architecture wins over v1.x:
 *  - Runs ALL BLE, GATT queue, ANCS fetch queue, and JSON parsing on a background HandlerThread.
 *  - Uses ONE unified BLE advertising set (single RPA):
 *      AdvData:      HID (0x1812) + ANCS Solicitation (0x15, 7905F431-...)  [25 bytes <= 31B]
 *      ScanResponse: Custom Bridge Service (A0E10001-...)                   [18 bytes <= 31B]
 *    So whether iOS connects via Watch6 Bridge app OR Settings > Bluetooth, iOS always sees ANCS Solicitation!
 *  - Removes Classic BR/EDR BluetoothHidDevice collision; uses pure BLE HOGP over GATT for camera shutter.
 *  - Strictly serializes ANCS GetNotificationAttributes requests (1 in-flight UID at a time)
 *    with a 1800ms watchdog and write-error recovery so Data Source never deadlocks.
 */
@SuppressLint("MissingPermission")
class IosBleBridgeEngine(
    private val context: Context,
    private val bleHandler: Handler,
    private val listener: BridgeEventListener
) {
    private val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? = btManager.adapter
    private val advertiser: BluetoothLeAdvertiser? get() = adapter?.bluetoothLeAdvertiser

    private var gattServer: BluetoothGattServer? = null
    private var iphoneGatt: BluetoothGatt? = null
    private var connectedDevice: BluetoothDevice? = null

    private val ancsAssembler = AncsPacketAssembler()
    private val ancsFetchQueue = ArrayDeque<AncsNotificationEvent>()
    private var inFlightAncsEvent: AncsNotificationEvent? = null
    private var lastControlPointWriteUid: Int? = null
    private var pendingDiscoverRunnable: Runnable? = null

    private val gattQueue = ArrayDeque<() -> Unit>()
    private var isGattBusy = false
    private var isStarted = false

    private var primaryAdvertiseCallback: AdvertiseCallback? = null
    private var isHogpRegistered = false
    private var isBondReceiverRegistered = false
    private var hogpInputReportChar: BluetoothGattCharacteristic? = null

    private val ancsTimeoutRunnable = Runnable {
        val stuck = inFlightAncsEvent
        if (stuck != null) {
            Log.w(TAG, "ANCS fetch timeout for uid=${stuck.uid}; recovering queue")
            ancsAssembler.cancelPending(stuck.uid)
            inFlightAncsEvent = null
            BridgeStateRepository.update {
                it.copy(ancsLastError = "Timeout lấy nội dung tin #${stuck.uid}")
            }
            pumpAncsFetchQueue()
        }
    }

    private val gattOpTimeoutRunnable = Runnable {
        if (isGattBusy) {
            Log.w(TAG, "GATT op timed out; advancing queue")
            nextGattOp()
        }
    }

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
            bleHandler.post { handleBondStateChanged(device, state) }
        }
    }

    private fun handleBondStateChanged(device: BluetoothDevice?, state: Int) {
        val target = device ?: connectedDevice ?: return
        if (connectedDevice != null && target.address != connectedDevice?.address) return

        when (state) {
            BluetoothDevice.BOND_BONDING -> {
                BridgeStateRepository.update(immediate = true) {
                    it.copy(
                        bondStateLabel = "Đang ghép đôi...",
                        statusNote = "Bấm 'Ghép đôi' trên iPhone & Đồng hồ"
                    )
                }
            }
            BluetoothDevice.BOND_BONDED -> {
                Log.i(TAG, "Bond completed with ${target.address}, subscribing ANCS/AMS...")
                refreshBondedDevicesInternal()
                BridgeStateRepository.update(immediate = true) {
                    it.copy(bondStateLabel = "Đã ghép đôi")
                }
                val gatt = iphoneGatt
                if (gatt != null) {
                    clearGattQueue()
                    enqueueGatt {
                        if (!gatt.requestMtu(512)) {
                            nextGattOp()
                            scheduleDiscoverServices(gatt, 120L)
                        }
                    }
                    // Follow-up check 4s later in case user taps "Allow" slightly after bond
                    bleHandler.postDelayed({
                        val currentGatt = iphoneGatt
                        if (!BridgeStateRepository.current.isAncsReady && currentGatt != null) {
                            Log.i(TAG, "Re-discovering services after bond for ANCS readiness")
                            subscribeServicesInternal(currentGatt, rediscover = true)
                        }
                    }, 4000L)
                } else {
                    connectGattClientInternal(target, autoConnect = false)
                }
            }
            BluetoothDevice.BOND_NONE -> {
                Log.w(TAG, "Bond removed or failed with ${target.address}")
                refreshBondedDevicesInternal()
                BridgeStateRepository.update(immediate = true) {
                    it.copy(
                        bondStateLabel = "Chưa ghép đôi",
                        isAncsReady = false,
                        isAmsReady = false,
                        statusNote = "Chưa ghép đôi — Kết nối qua app Watch6 Bridge trên iPhone"
                    )
                }
            }
        }
    }

    private val gattServerCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            bleHandler.post {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    Log.i(TAG, "GATT Server connected by ${device.address} (bond=${device.bondState})")
                    connectedDevice = device
                    refreshBondedDevicesInternal()
                    BridgeStateRepository.update(immediate = true) {
                        it.copy(
                            connectionState = BridgeConnectionState.CONNECTING,
                            connectedDeviceName = device.name ?: "iPhone",
                            connectedDeviceAddress = device.address,
                            bondStateLabel = bondLabel(device.bondState),
                            statusNote = "iPhone đã kết nối, đang đọc ANCS/AMS..."
                        )
                    }
                    if (iphoneGatt == null) {
                        connectGattClientInternal(device, autoConnect = false)
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    Log.i(TAG, "GATT Server disconnected from ${device.address}")
                    if (connectedDevice?.address == device.address) {
                        BridgeStateRepository.update(immediate = true) {
                            it.copy(isCompanionConnected = false)
                        }
                    }
                }
            }
        }

        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            bleHandler.post {
                Log.i(TAG, "GATT Server onServiceAdded ${service.uuid} status=$status")
                if (status == BluetoothGatt.GATT_SUCCESS && service.uuid == BleUuids.BRIDGE_SERVICE && !isHogpRegistered) {
                    isHogpRegistered = true
                    addHogpGattService()
                }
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
            bleHandler.post {
                val charUuid = descriptor.characteristic.uuid
                if (charUuid == BleUuids.CHAR_HEALTH_TX || charUuid == BleUuids.CHAR_CMD_TX) {
                    BridgeStateRepository.update { it.copy(isCompanionConnected = true) }
                    if (charUuid == BleUuids.CHAR_HEALTH_TX &&
                        value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                    ) {
                        bleHandler.postDelayed({
                            val s = BridgeStateRepository.current
                            sendHealthMetricsInternal(s.heartRateBpm, s.stepCount)
                        }, 150L)
                    }
                } else if (charUuid == BleUuids.HID_REPORT_CHAR) {
                    val enabled = value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                    BridgeStateRepository.update { it.copy(isHidReady = enabled) }
                }
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                }
            }
        }

        override fun onDescriptorReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            descriptor: BluetoothGattDescriptor
        ) {
            bleHandler.post {
                val payload = when (descriptor.uuid) {
                    BleUuids.HID_REPORT_REF_DESC -> byteArrayOf(0x01, 0x01)
                    else -> byteArrayOf(0x01, 0x00)
                }
                val slice = if (offset < payload.size) payload.copyOfRange(offset, payload.size) else ByteArray(0)
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, slice)
            }
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic
        ) {
            bleHandler.post {
                val state = BridgeStateRepository.current
                val payload = when (characteristic.uuid) {
                    BleUuids.CHAR_HEALTH_TX -> ByteBuffer.allocate(8)
                        .order(ByteOrder.LITTLE_ENDIAN)
                        .putInt(state.heartRateBpm)
                        .putInt(state.stepCount)
                        .array()
                    BleUuids.CHAR_CMD_TX -> "READY".toByteArray(Charsets.UTF_8)
                    BleUuids.HID_INFO_CHAR -> byteArrayOf(0x11, 0x01, 0x00, 0x02)
                    BleUuids.HID_PROTOCOL_MODE_CHAR -> byteArrayOf(0x01)
                    BleUuids.HID_REPORT_MAP_CHAR -> hogpReportMap
                    BleUuids.HID_REPORT_CHAR -> byteArrayOf(0x00)
                    else -> ByteArray(0)
                }
                val slice = if (offset < payload.size) payload.copyOfRange(offset, payload.size) else ByteArray(0)
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, slice)
            }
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
            bleHandler.post {
                if (characteristic.uuid == BleUuids.CHAR_SYNC_RX) {
                    handleCompanionSyncPayload(value)
                    BridgeStateRepository.update { it.copy(isCompanionConnected = true) }
                }
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                }
            }
        }
    }

    private val gattClientCallback: BluetoothGattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            bleHandler.post {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    Log.i(TAG, "GATT Client connected to ${gatt.device.address} (bond=${gatt.device.bondState})")
                    connectedDevice = gatt.device
                    BridgeStateRepository.update(immediate = true) {
                        it.copy(
                            connectionState = BridgeConnectionState.CONNECTED,
                            connectedDeviceName = gatt.device.name ?: "iPhone",
                            connectedDeviceAddress = gatt.device.address,
                            bondStateLabel = bondLabel(gatt.device.bondState),
                            ancsLastError = "",
                            statusNote = "Đã kết nối! Đang kích hoạt ANCS & Nhạc..."
                        )
                    }
                    clearGattQueue()
                    clearAncsPending()
                    enqueueGatt {
                        if (!gatt.requestMtu(512)) {
                            nextGattOp()
                            scheduleDiscoverServices(gatt, 120L)
                        }
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    Log.w(TAG, "GATT Client disconnected (status=$status)")
                    clearGattQueue()
                    clearAncsPending()
                    val disconnectedDev = gatt.device
                    val wasBonded = disconnectedDev.bondState == BluetoothDevice.BOND_BONDED
                    try {
                        gatt.close()
                    } catch (_: Throwable) {
                    }
                    if (iphoneGatt === gatt) {
                        iphoneGatt = null
                    }
                    BridgeStateRepository.update(immediate = true) {
                        it.copy(
                            connectionState = if (it.isAdvertising) BridgeConnectionState.ADVERTISING else BridgeConnectionState.IDLE,
                            isAncsReady = false,
                            isAmsReady = false,
                            activeIncomingCall = null,
                            statusNote = "Mất kết nối — đang tự chờ iPhone..."
                        )
                    }
                    if (wasBonded) {
                        bleHandler.postDelayed({
                            if (isStarted && iphoneGatt == null) {
                                Log.i(TAG, "Auto-reconnecting passive GATT client to ${disconnectedDev.address}")
                                connectGattClientInternal(disconnectedDev, autoConnect = true)
                            }
                        }, 1500L)
                    }
                }
            }
        }

        override fun onServiceChanged(gatt: BluetoothGatt) {
            bleHandler.post {
                Log.i(TAG, "GATT onServiceChanged from iPhone — debouncing discoverServices")
                scheduleDiscoverServices(gatt, 300L)
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            bleHandler.post {
                Log.i(TAG, "MTU negotiated: $mtu (status=$status)")
                nextGattOp()
                scheduleDiscoverServices(gatt, 120L)
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            bleHandler.post {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    Log.w(TAG, "Service discovery failed: $status")
                    BridgeStateRepository.update {
                        it.copy(ancsLastError = "discoverServices lỗi $status")
                    }
                    nextGattOp()
                    return@post
                }
                Log.i(TAG, "Discovered ${gatt.services.size} GATT services on iPhone")
                // Release any pending discoverServices() queue slot so ANCS/AMS subscribe immediately
                bleHandler.removeCallbacks(gattOpTimeoutRunnable)
                isGattBusy = false
                subscribeAncsAndAms(gatt)
            }
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            bleHandler.post {
                val charUuid = descriptor.characteristic.uuid
                Log.i(TAG, "onDescriptorWrite $charUuid status=$status")
                if (status == BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION ||
                    status == BluetoothGatt.GATT_INSUFFICIENT_ENCRYPTION ||
                    status == 137
                ) {
                    BridgeStateRepository.update(immediate = true) {
                        it.copy(
                            ancsLastError = "Cần ghép đôi Bluetooth (status=$status)",
                            statusNote = "Chờ iPhone ghép đôi... Bấm 'Ghép đôi'"
                        )
                    }
                    bleHandler.postDelayed({
                        if (gatt.device.bondState == BluetoothDevice.BOND_NONE) {
                            createBondLeOnly(gatt.device)
                        }
                    }, 1800L)
                } else if (status == BluetoothGatt.GATT_SUCCESS) {
                    when (charUuid) {
                        BleUuids.ANCS_NOTIFICATION_SOURCE -> {
                            BridgeStateRepository.update(immediate = true) {
                                it.copy(
                                    isAncsReady = true,
                                    ancsLastError = "",
                                    statusNote = "ANCS sẵn sàng nhận thông báo"
                                )
                            }
                        }
                        BleUuids.AMS_ENTITY_UPDATE -> {
                            BridgeStateRepository.update { it.copy(isAmsReady = true) }
                        }
                    }
                } else {
                    BridgeStateRepository.update {
                        it.copy(ancsLastError = "CCCD $charUuid lỗi $status")
                    }
                }
                nextGattOp()
            }
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            bleHandler.post {
                if (characteristic.uuid == BleUuids.ANCS_CONTROL_POINT) {
                    val uid = lastControlPointWriteUid
                    lastControlPointWriteUid = null
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        Log.w(TAG, "ANCS Control Point write FAILED status=$status (0x${status.toString(16)}) uid=$uid")
                        BridgeStateRepository.update(immediate = true) {
                            it.copy(ancsLastError = "ANCS CP lỗi 0x${status.toString(16).uppercase()}")
                        }
                        if (uid != null && inFlightAncsEvent?.uid == uid) {
                            bleHandler.removeCallbacks(ancsTimeoutRunnable)
                            ancsAssembler.cancelPending(uid)
                            inFlightAncsEvent = null
                            pumpAncsFetchQueue()
                        }
                    }
                }
                nextGattOp()
            }
        }

        @Deprecated("Deprecated in API 33, still invoked on some OEM builds")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val copy = characteristic.value?.copyOf() ?: return
            val uuid = characteristic.uuid
            bleHandler.post { handleGattNotification(uuid, copy) }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            val copy = value.copyOf()
            val uuid = characteristic.uuid
            bleHandler.post { handleGattNotification(uuid, copy) }
        }
    }

    fun start() {
        bleHandler.post {
            if (isStarted) return@post
            if (adapter == null || !adapter.isEnabled) {
                BridgeStateRepository.update(immediate = true) {
                    it.copy(statusNote = "Bluetooth đang tắt", isAdvertising = false)
                }
                return@post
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
            refreshBondedDevicesInternal()
            setupGattServer()
            startUnifiedAdvertising()
        }
    }

    fun restartAdvertising() {
        bleHandler.post {
            stopAdvertisingInternal()
            startUnifiedAdvertising()
        }
    }

    fun resubscribeAncs() {
        bleHandler.post {
            val gatt = iphoneGatt
            if (gatt == null) {
                BridgeStateRepository.update(immediate = true) {
                    it.copy(statusNote = "Chưa có kết nối GATT tới iPhone")
                }
                return@post
            }
            Log.i(TAG, "Manual ANCS/AMS re-subscribe triggered")
            BridgeStateRepository.update(immediate = true) {
                it.copy(ancsLastError = "", statusNote = "Đang kích hoạt lại ANCS/AMS...")
            }
            subscribeServicesInternal(gatt, rediscover = true)
        }
    }

    fun refreshBondedDevices() {
        bleHandler.post { refreshBondedDevicesInternal() }
    }

    fun connectToBondedDevice(address: String) {
        bleHandler.post {
            val device = try {
                adapter?.getRemoteDevice(address)
            } catch (_: Throwable) {
                null
            } ?: return@post

            BridgeStateRepository.update(immediate = true) {
                it.copy(
                    connectionState = BridgeConnectionState.CONNECTING,
                    connectedDeviceName = device.name ?: "iPhone",
                    connectedDeviceAddress = address,
                    bondStateLabel = bondLabel(device.bondState),
                    statusNote = "Đang kết nối tới ${device.name ?: address}..."
                )
            }
            connectGattClientInternal(device, autoConnect = false)
        }
    }

    fun performAncsAction(uid: Int, positive: Boolean) {
        bleHandler.post {
            val gatt = iphoneGatt ?: return@post
            val cp = gatt.getService(BleUuids.ANCS_SERVICE)
                ?.getCharacteristic(BleUuids.ANCS_CONTROL_POINT) ?: return@post
            val cmd = ancsAssembler.buildPerformActionCommand(uid, positive)
            enqueueGatt {
                lastControlPointWriteUid = null
                writeCharacteristicCompat(gatt, cp, cmd)
            }
        }
    }

    fun sendAmsCommand(cmdId: Byte) {
        bleHandler.post {
            val gatt = iphoneGatt ?: return@post
            val rc = gatt.getService(BleUuids.AMS_SERVICE)
                ?.getCharacteristic(BleUuids.AMS_REMOTE_COMMAND) ?: return@post
            enqueueGatt { writeCharacteristicCompat(gatt, rc, byteArrayOf(cmdId)) }
        }
    }

    fun triggerCameraShutter() {
        bleHandler.post {
            triggerHogpGattShutter()
            sendPhoneCommandInternal("SHUTTER")
        }
    }

    fun sendHealthMetrics(heartRateBpm: Int, steps: Int) {
        bleHandler.post { sendHealthMetricsInternal(heartRateBpm, steps) }
    }

    fun sendPhoneCommand(command: String) {
        bleHandler.post { sendPhoneCommandInternal(command) }
    }

    fun stop() {
        bleHandler.post {
            isStarted = false
            if (isBondReceiverRegistered) {
                try {
                    context.unregisterReceiver(bondStateReceiver)
                } catch (_: Throwable) {
                }
                isBondReceiverRegistered = false
            }
            stopAdvertisingInternal()
            clearGattQueue()
            clearAncsPending()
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
            BridgeStateRepository.update(immediate = true) {
                it.copy(
                    connectionState = BridgeConnectionState.IDLE,
                    isAdvertising = false,
                    isAncsReady = false,
                    isAmsReady = false,
                    isCompanionConnected = false,
                    isHidReady = false
                )
            }
        }
    }

    private fun scheduleDiscoverServices(gatt: BluetoothGatt, delayMs: Long) {
        pendingDiscoverRunnable?.let { bleHandler.removeCallbacks(it) }
        val r = Runnable {
            pendingDiscoverRunnable = null
            if (iphoneGatt === gatt && isStarted) {
                subscribeServicesInternal(gatt, rediscover = true)
            }
        }
        pendingDiscoverRunnable = r
        bleHandler.postDelayed(r, delayMs)
    }

    private fun subscribeServicesInternal(gatt: BluetoothGatt, rediscover: Boolean) {
        clearGattQueue()
        clearAncsPending()
        if (rediscover) {
            enqueueGatt {
                val started = gatt.discoverServices()
                if (!started) nextGattOp()
            }
        } else {
            subscribeAncsAndAms(gatt)
        }
    }

    private fun subscribeAncsAndAms(gatt: BluetoothGatt) {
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
            Log.w(TAG, "ANCS service missing — iOS 'Share System Notifications' not exposed")
            BridgeStateRepository.update(immediate = true) {
                it.copy(
                    isAncsReady = false,
                    ancsLastError = "Không thấy ANCS trên iPhone",
                    statusNote = "Quên đồng hồ trên iPhone rồi ghép lại qua app Watch6 Bridge!"
                )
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

    private fun refreshBondedDevicesInternal() {
        val list = try {
            adapter?.bondedDevices
                ?.map { BondedDeviceItem(name = it.name ?: "Thiết bị Bluetooth", address = it.address) }
                ?.sortedBy { it.name }
                ?: emptyList()
        } catch (_: Throwable) {
            emptyList()
        }
        val currentAddr = connectedDevice?.address
        val activeBond = try {
            if (currentAddr != null) adapter?.getRemoteDevice(currentAddr)?.bondState else null
        } catch (_: Throwable) {
            null
        }
        BridgeStateRepository.update {
            it.copy(
                bondedDevices = list,
                bondStateLabel = if (activeBond != null) bondLabel(activeBond) else it.bondStateLabel
            )
        }
    }

    private fun bondLabel(bondState: Int): String = when (bondState) {
        BluetoothDevice.BOND_BONDED -> "Đã ghép đôi"
        BluetoothDevice.BOND_BONDING -> "Đang ghép đôi..."
        else -> "Chưa ghép đôi"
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
            bleHandler.postDelayed({
                notifyGattServerChar(device, reportChar, byteArrayOf(0x00))
            }, 80L)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "HOGP GATT shutter failed: ${t.message}")
            false
        }
    }

    private fun sendHealthMetricsInternal(heartRateBpm: Int, steps: Int) {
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

    private fun sendPhoneCommandInternal(command: String) {
        val device = connectedDevice ?: return
        val ch = gattServer?.getService(BleUuids.BRIDGE_SERVICE)
            ?.getCharacteristic(BleUuids.CHAR_CMD_TX) ?: return
        notifyGattServerChar(device, ch, command.toByteArray(Charsets.UTF_8))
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

    /**
     * Single unified BLE advertising set (ONE RPA):
     *   - AdvertiseData: Flags(3B) + HID 0x1812(4B) + ANCS Solicitation 128-bit(18B) = 25B <= 31B
     *   - ScanResponse:  Custom Bridge Service 128-bit(18B) <= 31B
     */
    private fun startUnifiedAdvertising() {
        val adv = advertiser ?: run {
            BridgeStateRepository.update(immediate = true) {
                it.copy(statusNote = "Thiết bị không hỗ trợ BLE Advertising", isAdvertising = false)
            }
            return
        }

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setConnectable(true)
            .setTimeout(0)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .build()

        val advData = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceUuid(ParcelUuid(BleUuids.HID_SERVICE))
            .addServiceSolicitationUuid(ParcelUuid(BleUuids.ANCS_SERVICE))
            .build()

        val scanResp = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceUuid(ParcelUuid(BleUuids.BRIDGE_SERVICE))
            .build()

        primaryAdvertiseCallback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                Log.i(TAG, "Single-RPA unified BLE advertise started (ANCS+HID adv / Bridge scanResp)")
                BridgeStateRepository.update(immediate = true) {
                    it.copy(
                        isAdvertising = true,
                        connectionState = if (it.connectionState == BridgeConnectionState.IDLE) {
                            BridgeConnectionState.ADVERTISING
                        } else it.connectionState,
                        statusNote = if (it.connectionState == BridgeConnectionState.CONNECTED) {
                            it.statusNote
                        } else {
                            "Đang phát BLE (ANCS + Bridge) — Mở app iPhone để ghép đôi"
                        }
                    )
                }
            }

            override fun onStartFailure(errorCode: Int) {
                Log.w(TAG, "Unified advertise failed: $errorCode")
                if (errorCode == ADVERTISE_FAILED_DATA_TOO_LARGE) {
                    // Fallback: ANCS solicitation alone (21B) + Bridge scan response (18B)
                    val fallbackData = AdvertiseData.Builder()
                        .setIncludeDeviceName(false)
                        .setIncludeTxPowerLevel(false)
                        .addServiceSolicitationUuid(ParcelUuid(BleUuids.ANCS_SERVICE))
                        .build()
                    val fallbackCb = object : AdvertiseCallback() {
                        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                            Log.i(TAG, "Fallback ANCS-only BLE advertise started")
                            BridgeStateRepository.update(immediate = true) {
                                it.copy(
                                    isAdvertising = true,
                                    connectionState = BridgeConnectionState.ADVERTISING,
                                    statusNote = "Đang phát BLE (ANCS) — Mở app iPhone để kết nối"
                                )
                            }
                        }

                        override fun onStartFailure(code: Int) {
                            Log.e(TAG, "Fallback advertise failed: $code")
                            BridgeStateRepository.update(immediate = true) {
                                it.copy(isAdvertising = false, ancsLastError = "BLE Adv lỗi $code")
                            }
                        }
                    }
                    primaryAdvertiseCallback = fallbackCb
                    adv.startAdvertising(settings, fallbackData, scanResp, fallbackCb)
                } else {
                    BridgeStateRepository.update(immediate = true) {
                        it.copy(isAdvertising = false, ancsLastError = "BLE Adv lỗi $errorCode")
                    }
                }
            }
        }
        adv.startAdvertising(settings, advData, scanResp, primaryAdvertiseCallback)
    }

    private fun stopAdvertisingInternal() {
        try {
            primaryAdvertiseCallback?.let { advertiser?.stopAdvertising(it) }
        } catch (_: Throwable) {
        }
        primaryAdvertiseCallback = null
        BridgeStateRepository.update { it.copy(isAdvertising = false) }
    }

    private fun connectGattClientInternal(device: BluetoothDevice, autoConnect: Boolean) {
        try {
            iphoneGatt?.close()
        } catch (_: Throwable) {
        }
        iphoneGatt = device.connectGatt(context, autoConnect, gattClientCallback, BluetoothDevice.TRANSPORT_LE)
    }

    private fun handleGattNotification(uuid: UUID, value: ByteArray) {
        when (uuid) {
            BleUuids.ANCS_NOTIFICATION_SOURCE -> {
                val event = ancsAssembler.parseNotificationSource(value) ?: return
                Log.i(TAG, "ANCS Event id=${event.eventId} flags=0x${event.eventFlags.toString(16)} cat=${event.categoryId} uid=${event.uid}")
                if (event.isRemoved) {
                    ancsFetchQueue.removeAll { it.uid == event.uid }
                    if (inFlightAncsEvent?.uid == event.uid) {
                        bleHandler.removeCallbacks(ancsTimeoutRunnable)
                        ancsAssembler.cancelPending(event.uid)
                        inFlightAncsEvent = null
                        pumpAncsFetchQueue()
                    }
                    BridgeStateRepository.removeNotification(event.uid)
                    listener.onIosNotificationRemoved(event.uid)
                } else {
                    BridgeStateRepository.update {
                        it.copy(ancsRawEventsCount = it.ancsRawEventsCount + 1)
                    }
                    // Deduplicate queued events for same UID (keep freshest flags)
                    ancsFetchQueue.removeAll { it.uid == event.uid }
                    if (event.categoryId == AncsNotificationEvent.CATEGORY_INCOMING_CALL) {
                        ancsFetchQueue.addFirst(event)
                    } else if (event.isPreExisting) {
                        // Cap pre-existing backlog on initial connect so 200+ old alerts don't flood BLE
                        var preCount = 0
                        for (q in ancsFetchQueue) {
                            if (q.isPreExisting) preCount++
                        }
                        if (preCount >= MAX_PRE_EXISTING_QUEUE) {
                            val oldestPre = ancsFetchQueue.firstOrNull { it.isPreExisting }
                            if (oldestPre != null) ancsFetchQueue.remove(oldestPre)
                        }
                        ancsFetchQueue.addLast(event)
                    } else {
                        // Prioritize live alerts ahead of pre-existing backlog
                        ancsFetchQueue.addFirst(event)
                    }
                    pumpAncsFetchQueue()
                }
            }

            BleUuids.ANCS_DATA_SOURCE -> {
                val parsed = ancsAssembler.onDataSourceChunk(value) ?: return
                val meta = if (inFlightAncsEvent?.uid == parsed.uid) {
                    bleHandler.removeCallbacks(ancsTimeoutRunnable)
                    val m = inFlightAncsEvent
                    inFlightAncsEvent = null
                    m
                } else {
                    null
                }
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
                Log.i(TAG, "ANCS Delivered uid=${notification.uid} app=${notification.appName} pre=${meta?.isPreExisting}")
                BridgeStateRepository.update {
                    it.copy(
                        ancsDeliveredCount = it.ancsDeliveredCount + 1,
                        ancsLastError = ""
                    )
                }
                BridgeStateRepository.addNotification(notification)
                listener.onIosNotificationPosted(notification, meta?.isPreExisting ?: false)
                pumpAncsFetchQueue()
            }

            BleUuids.AMS_ENTITY_UPDATE -> {
                BridgeStateRepository.update {
                    it.copy(mediaState = AmsMediaController.applyEntityUpdate(it.mediaState, value))
                }
            }
        }
    }

    private fun pumpAncsFetchQueue() {
        if (inFlightAncsEvent != null) return
        val gatt = iphoneGatt ?: return
        val cp = gatt.getService(BleUuids.ANCS_SERVICE)
            ?.getCharacteristic(BleUuids.ANCS_CONTROL_POINT) ?: return
        val next = ancsFetchQueue.pollFirst() ?: return

        inFlightAncsEvent = next
        val cmd = ancsAssembler.buildGetAttributesCommand(
            uid = next.uid,
            includePositiveLabel = next.hasPositiveAction,
            includeNegativeLabel = next.hasNegativeAction
        )
        bleHandler.removeCallbacks(ancsTimeoutRunnable)
        bleHandler.postDelayed(ancsTimeoutRunnable, ANCS_FETCH_TIMEOUT_MS)
        enqueueGatt {
            lastControlPointWriteUid = next.uid
            writeCharacteristicCompat(gatt, cp, cmd)
        }
    }

    private fun clearAncsPending() {
        bleHandler.removeCallbacks(ancsTimeoutRunnable)
        ancsFetchQueue.clear()
        inFlightAncsEvent = null
        lastControlPointWriteUid = null
        ancsAssembler.reset()
    }

    private fun handleCompanionSyncPayload(value: ByteArray) {
        try {
            val json = JSONObject(String(value, Charsets.UTF_8))
            when (json.optString("action", "")) {
                "REQ_HEALTH" -> {
                    val s = BridgeStateRepository.current
                    sendHealthMetricsInternal(s.heartRateBpm, s.stepCount)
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
        if (!ok) {
            if (ch.uuid == BleUuids.ANCS_CONTROL_POINT) {
                val failedUid = lastControlPointWriteUid
                lastControlPointWriteUid = null
                if (failedUid != null && inFlightAncsEvent?.uid == failedUid) {
                    bleHandler.removeCallbacks(ancsTimeoutRunnable)
                    ancsAssembler.cancelPending(failedUid)
                    inFlightAncsEvent = null
                    pumpAncsFetchQueue()
                }
            }
            nextGattOp()
        }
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
        gattQueue.addLast(op)
        if (!isGattBusy) nextGattOp()
    }

    private fun nextGattOp() {
        bleHandler.removeCallbacks(gattOpTimeoutRunnable)
        val op = gattQueue.pollFirst()
        if (op == null) {
            isGattBusy = false
            return
        }
        isGattBusy = true
        bleHandler.postDelayed(gattOpTimeoutRunnable, GATT_OP_TIMEOUT_MS)
        bleHandler.post {
            try {
                op()
            } catch (t: Throwable) {
                Log.w(TAG, "GATT op error: ${t.message}")
                nextGattOp()
            }
        }
    }

    private fun clearGattQueue() {
        pendingDiscoverRunnable?.let { bleHandler.removeCallbacks(it) }
        pendingDiscoverRunnable = null
        bleHandler.removeCallbacks(gattOpTimeoutRunnable)
        gattQueue.clear()
        isGattBusy = false
    }

    companion object {
        private const val TAG = "IosBleBridgeEngine"
        private const val ANCS_FETCH_TIMEOUT_MS = 1800L
        private const val GATT_OP_TIMEOUT_MS = 3500L
        private const val MAX_PRE_EXISTING_QUEUE = 15
    }
}
