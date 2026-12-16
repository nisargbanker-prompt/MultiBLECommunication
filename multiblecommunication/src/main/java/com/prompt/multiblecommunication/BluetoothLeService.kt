package com.prompt.multiblecommunication

import android.Manifest
import android.annotation.SuppressLint
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.ActivityCompat
import com.prompt.multiblecommunication.PromptUtils.ACTION_DATA_AVAILABLE
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "BluetoothLeService"

class BluetoothLeService : Service() {

    private data class ConnectionRequest(
        val key: String,
        val address: String,
        val retryCount: Int = 0
    )

    internal class BleDeviceConnection(
        @Volatile var key: String,
        val address: String,
        val gatt: BluetoothGatt,
        val operationQueue: GattOperationQueue
    ) {
        @Volatile
        var rxCharacteristic: BluetoothGattCharacteristic? = null

        @Volatile
        var txCharacteristic: BluetoothGattCharacteristic? = null

        @Volatile
        var negotiatedMtu: Int = GattOperationQueue.DEFAULT_ATT_MTU

        @Volatile
        var isConfigured: Boolean = false

        @Volatile
        var isConfiguringNotifications: Boolean = false

        @Volatile
        var didRefreshCache: Boolean = false
    }

    private var bluetoothManager: BluetoothManager? = null
    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // Thread-safe per-device state keyed by normalized uppercase MAC address
    private val connectedDevices = ConcurrentHashMap<String, BleDeviceConnection>()
    private val pendingGattMap = ConcurrentHashMap<String, BluetoothGatt>()
    private val addressToKey = ConcurrentHashMap<String, String>()
    private val keyToAddress = ConcurrentHashMap<String, String>()

    // Serialized full-setup handshake queue (connect -> discoverServices -> MTU -> CCCD)
    // to prevent Android GATT 133 / 62 / HCI collisions on MediaTek, Motorola, Realme, and Redmi.
    private val handshakeLock = Any()
    private val handshakeQueue = ArrayDeque<ConnectionRequest>()
    private var activeHandshake: ConnectionRequest? = null
    private var handshakeTimeoutJob: Job? = null

    @Volatile
    private var lastHandshakeFinishedAtMs: Long = 0L

    companion object {
        private const val PREFERRED_MTU = 512
        private const val FIRST_ATTEMPT_SCANNED_TIMEOUT_MS = 2_500L
        private const val RETRY_SCANNED_TIMEOUT_MS = 4_500L
        private const val UNCACHED_CONNECTION_TIMEOUT_MS = 3_500L
        private const val SETUP_TIMEOUT_MS = 10_000L
        private const val DISCOVER_SERVICES_TIMEOUT_MS = 5_000L
        private const val MTU_REQUEST_TIMEOUT_MS = 2_000L
        private const val DESCRIPTOR_WRITE_TIMEOUT_MS = 4_000L
        private const val POST_CONNECT_DELAY_MS = 180L
        private const val POST_DISCOVERY_DELAY_MS = 60L
        private const val INTER_DEVICE_DELAY_MS = 200L
        private const val MAX_CONNECT_RETRIES = 2
        private const val RETRY_BASE_DELAY_MS = 250L

        private const val GATT_ERROR_133 = 133
        private const val GATT_CONNECTION_TIMEOUT_147 = 147
        private const val GATT_ERROR_257 = 257
        private const val GATT_CONN_TIMEOUT = 8
        private const val GATT_CONN_TERMINATE_PEER_USER = 19
        private const val GATT_CONN_TERMINATE_LOCAL_HOST = 22
        private const val GATT_CONN_FAIL_ESTABLISH = 62
        private const val GATT_HANDSHAKE_TIMEOUT = -1
        private const val GATT_LOCAL_ERROR = -2

        private val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private val SYSTEM_SERVICE_UUIDS: Set<UUID> = setOf(
            UUID.fromString("00001800-0000-1000-8000-00805f9b34fb"), // Generic Access
            UUID.fromString("00001801-0000-1000-8000-00805f9b34fb"), // Generic Attribute
            UUID.fromString("0000180a-0000-1000-8000-00805f9b34fb")  // Device Information
        )

        @Volatile
        var bluetoothAdapter: BluetoothAdapter? = null

        var selectedBluetoothGattRXCharacteristicList: ArrayList<Pair<String, BluetoothGattCharacteristic>> =
            ArrayList()
        var selectedBluetoothGattTXCharacteristicList: ArrayList<Pair<String, BluetoothGattCharacteristic>> =
            ArrayList()
        val tempBleGatt: BluetoothGatt? = null

        internal val characteristicListLock = Any()
    }

    override fun onCreate() {
        super.onCreate()
        ensureBluetoothInitialized()
    }

    fun initialize(): Boolean {
        ensureBluetoothInitialized()
        if (bluetoothAdapter == null) {
            DLog.e(TAG, "Unable to obtain a BluetoothAdapter.")
            return false
        }
        return true
    }

    override fun onBind(intent: Intent): IBinder {
        ensureBluetoothInitialized()
        return binder
    }

    override fun onUnbind(intent: Intent?): Boolean {
        disconnectAllDevices()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        disconnectAllDevices()
        serviceScope.cancel()
        super.onDestroy()
    }

    inner class LocalBinder : Binder() {
        fun getService(): BluetoothLeService {
            return this@BluetoothLeService
        }
    }

    private fun ensureBluetoothInitialized() {
        if (bluetoothManager == null) {
            bluetoothManager = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        }
        if (bluetoothAdapter == null) {
            bluetoothAdapter = bluetoothManager?.adapter
        }
    }

    private fun hasConnectPermission(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ActivityCompat.checkSelfPermission(
                this,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
    }

    private val bluetoothGattCallback = object : BluetoothGattCallback() {

        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt?, status: Int, newState: Int) {
            if (gatt == null) return
            val address = Utils.normalizeMac(gatt.device.address)
            val key = resolveKeyForAddress(address)

            if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                DLog.i(TAG, "[$key] Connected to GATT server ($address).")
                pendingGattMap.remove(address)

                // Keep handshake slot locked until full setup (discoverServices + MTU + CCCD)
                // finishes so Moto/Realme/Redmi controllers never suffer HCI/ATT collisions.
                startSetupWatchdogIfMatching(address)

                val existing = connectedDevices[address]
                if (existing != null && existing.gatt !== gatt) {
                    existing.operationQueue.clear()
                    safeCloseGatt(existing.gatt)
                }

                val connection = BleDeviceConnection(
                    key = key,
                    address = address,
                    gatt = gatt,
                    operationQueue = GattOperationQueue(deviceTag = key, scope = serviceScope)
                )
                connectedDevices[address] = connection
                addressToKey[address] = key
                keyToAddress[key] = address

                PromptUtils.putSelectedGatt(key, gatt)
                PromptUtils.emitGattEvent(
                    action = PromptUtils.ACTION_GATT_CONNECTED,
                    gatt = gatt,
                    event = BleEvent.Connected(key, address, gatt)
                )

                if (!hasConnectPermission()) {
                    DLog.w(TAG, "[$key] Missing BLUETOOTH_CONNECT permission for service discovery.")
                    handleDisconnectCleanup(address, key, gatt, GATT_LOCAL_ERROR)
                    return
                }

                // Avoid CONNECTION_PRIORITY_HIGH before service discovery: it triggers
                // LL_CONNECTION_UPDATE_IND collisions and starves sibling connections on
                // MediaTek / Realme / Redmi controllers. Give the link 250ms to settle first.
                serviceScope.launch {
                    delay(POST_CONNECT_DELAY_MS)
                    if (connectedDevices[address] === connection) {
                        enqueueServiceDiscovery(connection)
                    }
                }
            } else {
                DLog.i(TAG, "[$key] Disconnected / error on GATT ($address): status=$status, newState=$newState")
                val wasConnected = connectedDevices.containsKey(address)
                val failedHandshake = synchronized(handshakeLock) {
                    if (activeHandshake?.address == address) activeHandshake else null
                }

                // Retry transient Android BLE handshake errors (133/257/8/62/22/19) cleanly
                if (!wasConnected &&
                    failedHandshake != null &&
                    isTransientHandshakeError(status) &&
                    failedHandshake.retryCount < MAX_CONNECT_RETRIES
                ) {
                    pendingGattMap.remove(address)
                    if (failedHandshake.retryCount >= 1) {
                        refreshDeviceCache(gatt)
                    }
                    safeCloseGatt(gatt)
                    val nextAttempt = failedHandshake.retryCount + 1
                    DLog.w(TAG, "[$key] Transient GATT error $status on $address. Scheduling retry $nextAttempt/$MAX_CONNECT_RETRIES")
                    PromptUtils.emitBleEventOnly(
                        BleEvent.ConnectionError(key, address, status, retrying = true)
                    )
                    completeActiveHandshakeIfMatching(address, triggerNext = false)
                    serviceScope.launch {
                        delay(RETRY_BASE_DELAY_MS * nextAttempt)
                        enqueueHandshake(failedHandshake.copy(retryCount = nextAttempt))
                    }
                    return
                }

                handleDisconnectCleanup(address, key, gatt, status)
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(gatt: BluetoothGatt?, status: Int) {
            if (gatt == null) return
            val address = Utils.normalizeMac(gatt.device.address)
            val connection = connectedDevices[address] ?: return
            connection.operationQueue.onOperationCompleted("discoverServices")

            if (status == BluetoothGatt.GATT_SUCCESS && !gatt.services.isNullOrEmpty()) {
                PromptUtils.emitGattEvent(
                    action = PromptUtils.ACTION_GATT_SERVICES_DISCOVERED,
                    gatt = gatt,
                    event = BleEvent.ServicesDiscovered(connection.key, address, gatt)
                )
                configureDiscoveredServices(connection, gatt.services)
            } else {
                DLog.w(TAG, "[${connection.key}] onServicesDiscovered status=$status, services=${gatt.services?.size ?: 0}")
                handleServiceDiscoveryFailure(connection, status)
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt?, mtu: Int, status: Int) {
            super.onMtuChanged(gatt, mtu, status)
            if (gatt == null) return
            val address = Utils.normalizeMac(gatt.device.address)
            val connection = connectedDevices[address] ?: return

            if (status == BluetoothGatt.GATT_SUCCESS && mtu >= GattOperationQueue.DEFAULT_ATT_MTU) {
                connection.negotiatedMtu = mtu
                DLog.i(TAG, "[${connection.key}] MTU negotiated: $mtu (max chunk=${mtu - GattOperationQueue.ATT_OVERHEAD_BYTES})")
            } else {
                DLog.w(TAG, "[${connection.key}] MTU negotiation failed (status=$status, mtu=$mtu); using ${connection.negotiatedMtu}")
            }

            PromptUtils.emitBleEventOnly(BleEvent.MtuChanged(connection.key, address, mtu, status))
            connection.operationQueue.onOperationCompleted("requestMtu")
            enqueueEnableNotificationsAndFinalize(connection)
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt?,
            descriptor: BluetoothGattDescriptor?,
            status: Int
        ) {
            super.onDescriptorWrite(gatt, descriptor, status)
            if (gatt == null) return
            val address = Utils.normalizeMac(gatt.device.address)
            val connection = connectedDevices[address] ?: return
            DLog.d(TAG, "[${connection.key}] onDescriptorWrite status=$status")
            connection.operationQueue.onOperationCompleted("enableNotifications")
            finalizeDeviceConfiguration(connection)
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt?,
            characteristic: BluetoothGattCharacteristic?,
            status: Int
        ) {
            super.onCharacteristicWrite(gatt, characteristic, status)
            if (gatt == null) return
            val address = Utils.normalizeMac(gatt.device.address)
            val connection = connectedDevices[address] ?: return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                DLog.w(TAG, "[${connection.key}] onCharacteristicWrite failed with status=$status")
            }
            connection.operationQueue.onOperationCompleted("writeCharacteristic")
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            super.onCharacteristicChanged(gatt, characteristic, value)
            handleCharacteristicChanged(gatt, value)
        }

        @Deprecated("Deprecated in API 33")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt?,
            characteristic: BluetoothGattCharacteristic?
        ) {
            super.onCharacteristicChanged(gatt, characteristic)
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU && gatt != null && characteristic != null) {
                val value = characteristic.value ?: return
                handleCharacteristicChanged(gatt, value)
            }
        }

        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int
        ) {
            super.onCharacteristicRead(gatt, characteristic, value, status)
            val address = Utils.normalizeMac(gatt.device.address)
            connectedDevices[address]?.operationQueue?.onOperationCompleted()
        }

        @Deprecated("Deprecated in API 33")
        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(
            gatt: BluetoothGatt?,
            characteristic: BluetoothGattCharacteristic?,
            status: Int
        ) {
            super.onCharacteristicRead(gatt, characteristic, status)
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU && gatt != null) {
                val address = Utils.normalizeMac(gatt.device.address)
                connectedDevices[address]?.operationQueue?.onOperationCompleted()
            }
        }
    }

    private fun handleCharacteristicChanged(gatt: BluetoothGatt, value: ByteArray) {
        val rawAddress = gatt.device.address
        val normalizedAddress = Utils.normalizeMac(rawAddress)
        val key = resolveKeyForAddress(normalizedAddress)
        val asciiData = Utils.bytesToAscii(value)

        PromptUtils.mutableDataFromBLE.postValue(Pair(rawAddress, asciiData))
        PromptUtils.emitGattEvent(
            action = ACTION_DATA_AVAILABLE,
            gatt = gatt,
            event = BleEvent.DataReceived(
                key = key,
                address = rawAddress,
                rawBytes = value.copyOf(),
                asciiData = asciiData
            )
        )
    }

    private fun handleDisconnectCleanup(
        address: String,
        key: String,
        gatt: BluetoothGatt,
        status: Int
    ) {
        val connection = connectedDevices.remove(address)
        val wasConnected = connection != null
        connection?.operationQueue?.clear()
        val pendingGatt = pendingGattMap.remove(address)
        if (pendingGatt != null && pendingGatt !== gatt) {
            safeCloseGatt(pendingGatt)
        }
        safeCloseGatt(gatt)

        removeCharacteristicsForKey(key)
        PromptUtils.removeSelectedGatt(key, gatt)
        PromptUtils.removeSelectedDevice(gatt.device)

        PromptUtils.emitGattEvent(
            action = PromptUtils.ACTION_GATT_DISCONNECTED,
            gatt = gatt,
            event = BleEvent.Disconnected(key, address, status, gatt)
        )
        if (wasConnected) {
            PromptUtils.mutableDisconnectedBLE.postValue(gatt.device.address)
        }

        completeActiveHandshakeIfMatching(address, delayNextMs = INTER_DEVICE_DELAY_MS)
    }

    fun getSupportedGattServices(gatt: BluetoothGatt): List<BluetoothGattService?>? {
        return gatt.services
    }

    fun connect(address: String) {
        val normalizedAddress = Utils.normalizeMac(address)
        val resolvedKey = addressToKey[normalizedAddress]
            ?: PromptUtils.getKeyForAddress(normalizedAddress)
            ?: PromptUtils.bleKey.ifEmpty { normalizedAddress }
        connect(resolvedKey, normalizedAddress)
    }

    fun connect(key: String, address: String) {
        val normalizedAddress = Utils.normalizeMac(address)
        val effectiveKey = key.ifEmpty { normalizedAddress }

        ensureBluetoothInitialized()
        val adapter = bluetoothAdapter
        if (adapter == null) {
            DLog.w(TAG, "BluetoothAdapter not initialized")
            PromptUtils.emitConnectionFailure(effectiveKey, normalizedAddress, GATT_LOCAL_ERROR)
            return
        }
        if (!adapter.isEnabled) {
            DLog.w(TAG, "Bluetooth is disabled. Cannot connect to $address")
            PromptUtils.emitConnectionFailure(effectiveKey, normalizedAddress, GATT_LOCAL_ERROR)
            return
        }
        if (!hasConnectPermission()) {
            DLog.w(TAG, "Missing BLUETOOTH_CONNECT permission. Cannot connect to $address")
            PromptUtils.emitConnectionFailure(effectiveKey, normalizedAddress, GATT_LOCAL_ERROR)
            return
        }

        if (!BluetoothAdapter.checkBluetoothAddress(normalizedAddress)) {
            DLog.w(TAG, "Invalid Bluetooth address: $address")
            PromptUtils.emitConnectionFailure(effectiveKey, normalizedAddress, GATT_LOCAL_ERROR)
            return
        }

        addressToKey[normalizedAddress] = effectiveKey
        keyToAddress[effectiveKey] = normalizedAddress

        val existing = connectedDevices[normalizedAddress]
        if (existing != null) {
            existing.key = effectiveKey
            DLog.i(TAG, "[$effectiveKey] Device $normalizedAddress already connected (configured=${existing.isConfigured}).")
            if (existing.isConfigured) {
                PromptUtils.emitGattEvent(
                    action = PromptUtils.ACTION_BLE_CONFIGURED,
                    gatt = existing.gatt,
                    event = BleEvent.Configured(effectiveKey, normalizedAddress, existing.gatt)
                )
            } else if (existing.operationQueue.pendingCount == 0 && !existing.isConfiguringNotifications) {
                enqueueServiceDiscovery(existing)
            }
            return
        }

        enqueueHandshake(ConnectionRequest(key = effectiveKey, address = normalizedAddress))
    }

    private fun enqueueHandshake(request: ConnectionRequest) {
        val shouldStart = synchronized(handshakeLock) {
            if (connectedDevices.containsKey(request.address)) {
                return
            }
            if (activeHandshake?.address == request.address) {
                return
            }
            if (handshakeQueue.any { it.address == request.address }) {
                return
            }
            handshakeQueue.addLast(request)
            activeHandshake == null
        }
        if (shouldStart) {
            processNextHandshake()
        }
    }

    @SuppressLint("MissingPermission")
    private fun processNextHandshake() {
        val next = synchronized(handshakeLock) {
            if (activeHandshake != null) return
            val candidate = handshakeQueue.pollFirst() ?: return
            activeHandshake = candidate
            candidate
        }

        serviceScope.launch {
            val adapter = bluetoothAdapter
            if (adapter == null || !adapter.isEnabled || !hasConnectPermission()) {
                DLog.w(TAG, "[${next.key}] Skipping connection to ${next.address}: adapter unavailable or missing permission")
                PromptUtils.emitConnectionFailure(next.key, next.address, GATT_LOCAL_ERROR)
                completeActiveHandshakeIfMatching(next.address)
                return@launch
            }

            // Enforce minimum HCI settle cooldown after the previous device finished setup/disconnect
            if (next.retryCount == 0 && lastHandshakeFinishedAtMs > 0L) {
                val elapsed = SystemClock.elapsedRealtime() - lastHandshakeFinishedAtMs
                val remainingCooldown = INTER_DEVICE_DELAY_MS - elapsed
                if (remainingCooldown > 0L) {
                    delay(remainingCooldown)
                }
            }

            // Never call connectGatt while an active BLE scan is running (prevents MediaTek/Redmi GATT 133)
            if (ScanBLEViewModel.stopScanIfRunning()) {
                delay(200L)
            }

            // If this MAC hasn't been seen in a recent BLE scan yet, run a brief automatic warmup
            // scan so Android's Bluetooth stack caches its address type and ScanResult.device
            // (resolves first-attempt 8s hangs on Moto G55 / MediaTek / Realme / Redmi).
            if (next.retryCount == 0 &&
                PromptUtils.getFreshScannedDevice(next.address) == null &&
                !PromptUtils.wasRecentlyNotFoundInScan(next.address)
            ) {
                ScanBLEViewModel.warmupScanForAddress(next.address)
            }

            val scannedDevice = PromptUtils.getFreshScannedDevice(next.address)
            val wasScanned = scannedDevice != null

            val stillActive = synchronized(handshakeLock) {
                if (activeHandshake?.address == next.address) {
                    startHandshakeTimeoutLocked(next, wasScanned)
                    true
                } else {
                    false
                }
            }
            if (!stillActive) return@launch

            mainHandler.post {
                val activeNow = synchronized(handshakeLock) {
                    activeHandshake?.address == next.address
                }
                if (!activeNow) return@post

                try {
                    val device = scannedDevice ?: adapter.getRemoteDevice(next.address)
                    val gatt = device.connectGatt(
                        this@BluetoothLeService,
                        false,
                        bluetoothGattCallback,
                        BluetoothDevice.TRANSPORT_LE
                    )
                    if (gatt != null) {
                        if (!connectedDevices.containsKey(next.address)) {
                            pendingGattMap[next.address] = gatt
                        }
                        DLog.i(
                            TAG,
                            "[${next.key}] Initiated GATT connection to ${next.address} (attempt ${next.retryCount + 1}, scanned=$wasScanned)"
                        )
                    } else {
                        DLog.w(TAG, "[${next.key}] connectGatt returned null for ${next.address}")
                        PromptUtils.emitConnectionFailure(next.key, next.address, GATT_LOCAL_ERROR)
                        completeActiveHandshakeIfMatching(next.address, delayNextMs = INTER_DEVICE_DELAY_MS)
                    }
                } catch (e: Exception) {
                    DLog.w(TAG, "[${next.key}] Failed to connect to ${next.address}: ${e.message}")
                    PromptUtils.emitConnectionFailure(next.key, next.address, GATT_LOCAL_ERROR)
                    completeActiveHandshakeIfMatching(next.address, delayNextMs = INTER_DEVICE_DELAY_MS)
                }
            }
        }
    }

    private fun startHandshakeTimeoutLocked(request: ConnectionRequest, wasScanned: Boolean) {
        val timeoutMs = when {
            !wasScanned -> UNCACHED_CONNECTION_TIMEOUT_MS
            request.retryCount == 0 -> FIRST_ATTEMPT_SCANNED_TIMEOUT_MS
            else -> RETRY_SCANNED_TIMEOUT_MS
        }
        handshakeTimeoutJob?.cancel()
        handshakeTimeoutJob = serviceScope.launch {
            delay(timeoutMs)
            val timedOut = synchronized(handshakeLock) {
                if (activeHandshake?.address == request.address && !connectedDevices.containsKey(request.address)) {
                    activeHandshake = null
                    handshakeTimeoutJob = null
                    true
                } else {
                    false
                }
            }
            if (timedOut) {
                DLog.w(
                    TAG,
                    "[${request.key}] Connection handshake timed out after ${timeoutMs}ms for ${request.address} (attempt ${request.retryCount + 1}, scanned=$wasScanned)"
                )
                pendingGattMap.remove(request.address)?.let { timedOutGatt ->
                    if (request.retryCount >= 1) {
                        refreshDeviceCache(timedOutGatt)
                    }
                    close(timedOutGatt)
                }

                // If the device was observed advertising, automatically retry quickly so any
                // Android 14/15 MediaTek first-attempt stall resolves seamlessly in 1 user attempt.
                if (wasScanned && request.retryCount < MAX_CONNECT_RETRIES) {
                    val nextAttempt = request.retryCount + 1
                    DLog.w(TAG, "[${request.key}] Retrying timed-out scanned device ${request.address} ($nextAttempt/$MAX_CONNECT_RETRIES)")
                    PromptUtils.emitBleEventOnly(
                        BleEvent.ConnectionError(
                            key = request.key,
                            address = request.address,
                            status = GATT_HANDSHAKE_TIMEOUT,
                            retrying = true
                        )
                    )
                    delay(RETRY_BASE_DELAY_MS * nextAttempt)
                    enqueueHandshake(request.copy(retryCount = nextAttempt))
                } else {
                    lastHandshakeFinishedAtMs = SystemClock.elapsedRealtime()
                    PromptUtils.emitConnectionFailure(
                        key = request.key,
                        normalizedAddress = request.address,
                        status = GATT_HANDSHAKE_TIMEOUT
                    )
                    delay(INTER_DEVICE_DELAY_MS)
                    processNextHandshake()
                }
            }
        }
    }

    private fun startSetupWatchdogIfMatching(address: String) {
        synchronized(handshakeLock) {
            if (activeHandshake?.address != address) return
            val request = activeHandshake ?: return
            handshakeTimeoutJob?.cancel()
            handshakeTimeoutJob = serviceScope.launch {
                delay(SETUP_TIMEOUT_MS)
                val connection = connectedDevices[address]
                if (connection != null && !connection.isConfigured) {
                    DLog.w(TAG, "[${request.key}] Setup watchdog timed out for $address; cleaning up")
                    handleDisconnectCleanup(address, connection.key, connection.gatt, GATT_HANDSHAKE_TIMEOUT)
                }
            }
        }
    }

    private fun completeActiveHandshakeIfMatching(
        address: String,
        triggerNext: Boolean = true,
        delayNextMs: Long = 0L
    ) {
        val released = synchronized(handshakeLock) {
            if (activeHandshake?.address == address) {
                handshakeTimeoutJob?.cancel()
                handshakeTimeoutJob = null
                activeHandshake = null
                true
            } else {
                false
            }
        }
        if (released) {
            lastHandshakeFinishedAtMs = SystemClock.elapsedRealtime()
            if (triggerNext) {
                if (delayNextMs > 0L) {
                    serviceScope.launch {
                        delay(delayNextMs)
                        processNextHandshake()
                    }
                } else {
                    processNextHandshake()
                }
            }
        }
    }

    private fun postGattAction(
        connection: BleDeviceConnection,
        opPrefix: String,
        onFailed: () -> Unit,
        action: () -> Boolean
    ): Boolean {
        mainHandler.post {
            if (connectedDevices[connection.address] !== connection) return@post
            val started = try {
                action()
            } catch (t: Throwable) {
                DLog.w(TAG, "[${connection.key}] $opPrefix threw: ${t.message}")
                false
            }
            if (!started) {
                DLog.w(TAG, "[${connection.key}] $opPrefix returned false")
                connection.operationQueue.onOperationCompleted(opPrefix)
                onFailed()
            }
        }
        return true
    }

    @SuppressLint("MissingPermission")
    private fun enqueueServiceDiscovery(connection: BleDeviceConnection) {
        connection.operationQueue.enqueue(
            name = "discoverServices",
            timeoutMs = DISCOVER_SERVICES_TIMEOUT_MS,
            onTimeoutOrFailure = {
                DLog.w(TAG, "[${connection.key}] discoverServices failed or timed out")
                handleServiceDiscoveryFailure(connection, GATT_HANDSHAKE_TIMEOUT)
            }
        ) {
            if (!hasConnectPermission()) return@enqueue false
            postGattAction(
                connection = connection,
                opPrefix = "discoverServices",
                onFailed = { handleServiceDiscoveryFailure(connection, GATT_LOCAL_ERROR) }
            ) {
                connection.gatt.discoverServices()
            }
        }
    }

    private fun handleServiceDiscoveryFailure(connection: BleDeviceConnection, status: Int) {
        if (connectedDevices[connection.address] !== connection || connection.isConfigured) return
        if (!connection.didRefreshCache) {
            connection.didRefreshCache = true
            DLog.w(TAG, "[${connection.key}] Refreshing GATT cache and retrying discoverServices for ${connection.address}")
            refreshDeviceCache(connection.gatt)
            serviceScope.launch {
                delay(350L)
                if (connectedDevices[connection.address] === connection && !connection.isConfigured) {
                    enqueueServiceDiscovery(connection)
                }
            }
        } else {
            DLog.e(TAG, "[${connection.key}] Service discovery failed after cache refresh (status=$status); disconnecting ${connection.address}")
            handleDisconnectCleanup(connection.address, connection.key, connection.gatt, status)
        }
    }

    internal fun configureDiscoveredServices(
        connection: BleDeviceConnection,
        services: List<BluetoothGattService?>?
    ) {
        if (services.isNullOrEmpty()) return

        val nonNullServices = services.filterNotNull()
        val allCharacteristics = ArrayList<BluetoothGattCharacteristic>()
        val nonSystemCharacteristics = ArrayList<BluetoothGattCharacteristic>()

        for (service in nonNullServices) {
            val chars = service.characteristics ?: continue
            allCharacteristics.addAll(chars)
            if (service.uuid !in SYSTEM_SERVICE_UUIDS) {
                nonSystemCharacteristics.addAll(chars)
            }
        }

        val candidateChars = if (nonSystemCharacteristics.isNotEmpty()) {
            nonSystemCharacteristics
        } else {
            allCharacteristics
        }

        // Priority 1: explicit custom UUIDs configured via PromptUtils.setCharacteristics or stored for MAC
        val (customRxUuid, customTxUuid) = resolveConfiguredUuids(connection.key, connection.address)

        var rxChar: BluetoothGattCharacteristic? = customRxUuid?.let { target ->
            allCharacteristics.firstOrNull { it.uuid.toString().equals(target, ignoreCase = true) }
        }
        var txChar: BluetoothGattCharacteristic? = customTxUuid?.let { target ->
            allCharacteristics.firstOrNull { it.uuid.toString().equals(target, ignoreCase = true) }
        }

        // Priority 2: bitmask-based auto-discovery on non-system characteristics
        if (rxChar == null) {
            rxChar = selectBestRxCharacteristic(candidateChars)
                ?: selectBestRxCharacteristic(allCharacteristics)
        }
        if (txChar == null) {
            txChar = selectBestTxCharacteristic(candidateChars)
                ?: selectBestTxCharacteristic(allCharacteristics)
        }

        connection.rxCharacteristic = rxChar
        connection.txCharacteristic = txChar

        updateLegacyCharacteristicLists(connection.key, rxChar, txChar)
        PromptUtils.mAllCharacteristic.postValue(allCharacteristics)

        DLog.i(
            TAG,
            "[${connection.key}] Resolved characteristics: RX=${rxChar?.uuid}, TX=${txChar?.uuid} (total=${allCharacteristics.size})"
        )

        PromptUtils.selectedGattFlow.value = Pair(PromptUtils.ACTION_MTU_EXCHANGE, connection.gatt)
        serviceScope.launch {
            delay(POST_DISCOVERY_DELAY_MS)
            if (connectedDevices[connection.address] === connection && !connection.isConfigured) {
                enqueueMtuRequest(connection)
            }
        }
    }

    private fun selectBestRxCharacteristic(
        characteristics: List<BluetoothGattCharacteristic>
    ): BluetoothGattCharacteristic? {
        val notifyWithCccd = characteristics.firstOrNull { char ->
            (char.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0 &&
                char.getDescriptor(CCCD_UUID) != null
        }
        if (notifyWithCccd != null) return notifyWithCccd

        val notifyAny = characteristics.firstOrNull { char ->
            (char.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0
        }
        if (notifyAny != null) return notifyAny

        return characteristics.firstOrNull { char ->
            (char.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
        }
    }

    private fun selectBestTxCharacteristic(
        characteristics: List<BluetoothGattCharacteristic>
    ): BluetoothGattCharacteristic? {
        val writeNoResp = characteristics.firstOrNull { char ->
            (char.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
        }
        if (writeNoResp != null) return writeNoResp

        return characteristics.firstOrNull { char ->
            (char.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0
        }
    }

    private fun resolveConfiguredUuids(key: String, address: String): Pair<String?, String?> {
        var rxUuid = PromptUtils.getConfiguredRxUuid(key)
        var txUuid = PromptUtils.getConfiguredTxUuid(key)

        if (rxUuid == null || txUuid == null) {
            try {
                val stored = PromptBLE.storageManager?.isMacContainsInStorage(address).orEmpty()
                if (stored.isNotEmpty()) {
                    val parts = stored.split(",")
                    if (parts.size >= 3) {
                        if (rxUuid == null && parts[1].isNotBlank()) rxUuid = parts[1].trim()
                        if (txUuid == null && parts[2].isNotBlank()) txUuid = parts[2].trim()
                    }
                }
            } catch (e: Exception) {
                DLog.w(TAG, "[$key] Failed reading persisted characteristics: ${e.message}")
            }
        }
        return Pair(rxUuid, txUuid)
    }

    @SuppressLint("MissingPermission")
    private fun enqueueMtuRequest(connection: BleDeviceConnection) {
        connection.operationQueue.enqueue(
            name = "requestMtu($PREFERRED_MTU)",
            timeoutMs = MTU_REQUEST_TIMEOUT_MS,
            onTimeoutOrFailure = {
                DLog.w(TAG, "[${connection.key}] MTU request failed or timed out; continuing with MTU ${connection.negotiatedMtu}")
                enqueueEnableNotificationsAndFinalize(connection)
            }
        ) {
            if (!hasConnectPermission()) return@enqueue false
            postGattAction(
                connection = connection,
                opPrefix = "requestMtu",
                onFailed = { enqueueEnableNotificationsAndFinalize(connection) }
            ) {
                connection.gatt.requestMtu(PREFERRED_MTU)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun enqueueEnableNotificationsAndFinalize(connection: BleDeviceConnection) {
        val shouldProceed = synchronized(connection) {
            if (connection.isConfigured || connection.isConfiguringNotifications) {
                false
            } else {
                connection.isConfiguringNotifications = true
                true
            }
        }
        if (!shouldProceed) return

        val rxChar = connection.rxCharacteristic
        if (rxChar == null) {
            finalizeDeviceConfiguration(connection)
            return
        }

        val cccd = rxChar.getDescriptor(CCCD_UUID) ?: rxChar.descriptors?.firstOrNull()
        if (cccd == null) {
            connection.operationQueue.enqueue(
                name = "setNotificationLocalOnly",
                expectsCallback = false
            ) {
                if (hasConnectPermission()) {
                    mainHandler.post {
                        if (connectedDevices[connection.address] === connection) {
                            connection.gatt.setCharacteristicNotification(rxChar, true)
                        }
                    }
                }
                finalizeDeviceConfiguration(connection)
                true
            }
            return
        }

        val descriptorValue = if ((rxChar.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) {
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        } else {
            BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        }

        connection.operationQueue.enqueue(
            name = "enableNotifications(${rxChar.uuid})",
            timeoutMs = DESCRIPTOR_WRITE_TIMEOUT_MS,
            onTimeoutOrFailure = {
                DLog.w(TAG, "[${connection.key}] Enabling notifications timed out or failed; finalizing configuration")
                finalizeDeviceConfiguration(connection)
            }
        ) {
            if (!hasConnectPermission()) return@enqueue false
            postGattAction(
                connection = connection,
                opPrefix = "enableNotifications",
                onFailed = { finalizeDeviceConfiguration(connection) }
            ) {
                connection.gatt.setCharacteristicNotification(rxChar, true)
                writeDescriptorCompat(connection.gatt, cccd, descriptorValue)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun finalizeDeviceConfiguration(connection: BleDeviceConnection) {
        val newlyConfigured = synchronized(connection) {
            if (connection.isConfigured) {
                false
            } else {
                connection.isConfigured = true
                true
            }
        }
        if (!newlyConfigured) return

        DLog.i(TAG, "[${connection.key}] BLE device fully configured (MTU=${connection.negotiatedMtu})")
        PromptUtils.emitGattEvent(
            action = PromptUtils.ACTION_BLE_CONFIGURED,
            gatt = connection.gatt,
            event = BleEvent.Configured(connection.key, connection.address, connection.gatt)
        )
        completeActiveHandshakeIfMatching(connection.address, delayNextMs = INTER_DEVICE_DELAY_MS)
    }

    @SuppressLint("MissingPermission")
    internal fun enqueueWrite(
        key: String,
        value: ByteArray,
        withResponse: Boolean? = null
    ): Boolean {
        val connection = findConnectionByKey(key)
        if (connection == null) {
            DLog.w(TAG, "[$key] Cannot write: device is not connected.")
            return false
        }
        val txChar = connection.txCharacteristic
        if (txChar == null) {
            DLog.w(TAG, "[$key] Cannot write: no writable TX characteristic found.")
            return false
        }
        if (!hasConnectPermission()) {
            DLog.w(TAG, "[$key] Cannot write: missing BLUETOOTH_CONNECT permission.")
            return false
        }

        val writeType = when (withResponse) {
            true -> BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            false -> BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            null -> {
                if ((txChar.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) {
                    BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                } else {
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                }
            }
        }

        val chunks = GattOperationQueue.chunkPayload(value, connection.negotiatedMtu)
        var allEnqueued = true
        for (index in chunks.indices) {
            val chunk = chunks[index]
            val enqueued = connection.operationQueue.enqueue(
                name = "writeCharacteristic(${index + 1}/${chunks.size}, ${chunk.size}B)"
            ) {
                if (!hasConnectPermission()) return@enqueue false
                writeCharacteristicCompat(connection.gatt, txChar, chunk, writeType)
            }
            if (!enqueued) {
                allEnqueued = false
            }
        }
        return allEnqueued
    }

    @SuppressLint("MissingPermission")
    fun disconnectDevice(keyOrAddress: String) {
        val normalized = Utils.normalizeMac(keyOrAddress)
        val address = keyToAddress[keyOrAddress] ?: normalized
        val connection = connectedDevices[address]
        if (connection != null) {
            connection.operationQueue.clear()
            if (hasConnectPermission()) {
                try {
                    connection.gatt.disconnect()
                } catch (e: Exception) {
                    DLog.e(TAG, "Error disconnecting $address: ${e.message}")
                    handleDisconnectCleanup(address, connection.key, connection.gatt, BluetoothGatt.GATT_SUCCESS)
                }
            } else {
                handleDisconnectCleanup(address, connection.key, connection.gatt, BluetoothGatt.GATT_SUCCESS)
            }
            return
        }

        var cancelledActive = false
        synchronized(handshakeLock) {
            handshakeQueue.removeAll { it.address == address || it.key == keyOrAddress }
            if (activeHandshake?.address == address || activeHandshake?.key == keyOrAddress) {
                handshakeTimeoutJob?.cancel()
                handshakeTimeoutJob = null
                activeHandshake = null
                cancelledActive = true
            }
        }
        pendingGattMap.remove(address)?.let { safeCloseGatt(it) }
        if (cancelledActive) {
            processNextHandshake()
        }
    }

    @SuppressLint("MissingPermission")
    fun disconnectAllDevices() {
        synchronized(handshakeLock) {
            handshakeTimeoutJob?.cancel()
            handshakeTimeoutJob = null
            activeHandshake = null
            handshakeQueue.clear()
        }

        val pendingSnapshot = ArrayList(pendingGattMap.values)
        pendingGattMap.clear()
        for (gatt in pendingSnapshot) {
            safeCloseGatt(gatt)
        }

        val connectedSnapshot = ArrayList(connectedDevices.values)
        connectedDevices.clear()
        for (connection in connectedSnapshot) {
            connection.operationQueue.clear()
            close(connection.gatt)
        }

        addressToKey.clear()
        keyToAddress.clear()
        synchronized(characteristicListLock) {
            selectedBluetoothGattRXCharacteristicList.clear()
            selectedBluetoothGattTXCharacteristicList.clear()
        }
    }

    fun isConnected(key: String): Boolean = findConnectionByKey(key) != null

    fun isConfigured(keyOrAddress: String): Boolean = findConnectionByKey(keyOrAddress)?.isConfigured == true

    fun getConnectedKeys(): Set<String> =
        connectedDevices.values.mapTo(LinkedHashSet()) { it.key }

    fun getNegotiatedMtu(key: String): Int =
        findConnectionByKey(key)?.negotiatedMtu ?: GattOperationQueue.DEFAULT_ATT_MTU

    // --- Legacy public methods kept for 100% backward compatibility ---

    @SuppressLint("MissingPermission")
    fun exchangeMTU(gatt: BluetoothGatt) {
        val connection = connectedDevices[Utils.normalizeMac(gatt.device.address)]
        if (connection != null) {
            enqueueMtuRequest(connection)
            return
        }
        if (!hasConnectPermission()) return
        gatt.requestMtu(512)
    }

    @SuppressLint("MissingPermission")
    fun readCharacteristic(gatt: BluetoothGatt) {
        if (!hasConnectPermission()) return
        val connection = connectedDevices[Utils.normalizeMac(gatt.device.address)]
        val rxChar = connection?.rxCharacteristic ?: synchronized(characteristicListLock) {
            selectedBluetoothGattRXCharacteristicList.lastOrNull()?.second
        } ?: return

        if (connection != null) {
            connection.operationQueue.enqueue("readCharacteristic") {
                if (!hasConnectPermission()) return@enqueue false
                gatt.readCharacteristic(rxChar)
            }
        } else {
            gatt.readCharacteristic(rxChar)
        }
    }

    @SuppressLint("MissingPermission")
    fun setCharacteristicNotification(gatt: BluetoothGatt) {
        if (!hasConnectPermission()) return
        val connection = connectedDevices[Utils.normalizeMac(gatt.device.address)]
        val rxChar = connection?.rxCharacteristic ?: synchronized(characteristicListLock) {
            selectedBluetoothGattRXCharacteristicList.lastOrNull()?.second
        } ?: return
        gatt.setCharacteristicNotification(rxChar, true)
    }

    fun writeCharacteristics(gatt: BluetoothGatt) {
        val connection = connectedDevices[Utils.normalizeMac(gatt.device.address)]
        if (connection != null) {
            finalizeDeviceConfiguration(connection)
        } else {
            PromptUtils.selectedGattFlow.value = Pair(PromptUtils.ACTION_BLE_CONFIGURED, gatt)
        }
    }

    @SuppressLint("MissingPermission")
    fun writeDesciptor(gatt: BluetoothGatt) {
        if (!hasConnectPermission()) return
        val connection = connectedDevices[Utils.normalizeMac(gatt.device.address)]
        if (connection != null) {
            enqueueEnableNotificationsAndFinalize(connection)
            return
        }
        val rxChar = synchronized(characteristicListLock) {
            selectedBluetoothGattRXCharacteristicList.lastOrNull()?.second
        } ?: return
        val descriptor = rxChar.getDescriptor(CCCD_UUID) ?: rxChar.descriptors?.firstOrNull() ?: return
        writeDescriptorCompat(gatt, descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
    }

    fun write(gatt: BluetoothGatt) {
        // Legacy no-op method retained for source/binary compatibility
    }

    // --- Internal helpers ---

    private fun findConnectionByKey(key: String): BleDeviceConnection? {
        val mappedAddress = keyToAddress[key]
        if (mappedAddress != null) {
            connectedDevices[mappedAddress]?.let { return it }
        }
        val normalized = Utils.normalizeMac(key)
        connectedDevices[normalized]?.let { return it }
        return connectedDevices.values.firstOrNull { it.key == key }
    }

    private fun resolveKeyForAddress(normalizedAddress: String): String {
        return addressToKey[normalizedAddress]
            ?: PromptUtils.getKeyForAddress(normalizedAddress)
            ?: normalizedAddress
    }

    private fun updateLegacyCharacteristicLists(
        key: String,
        rxChar: BluetoothGattCharacteristic?,
        txChar: BluetoothGattCharacteristic?
    ) {
        synchronized(characteristicListLock) {
            selectedBluetoothGattRXCharacteristicList.removeAll { it.first == key }
            selectedBluetoothGattTXCharacteristicList.removeAll { it.first == key }
            if (rxChar != null) {
                selectedBluetoothGattRXCharacteristicList.add(Pair(key, rxChar))
            }
            if (txChar != null) {
                selectedBluetoothGattTXCharacteristicList.add(Pair(key, txChar))
            }
        }
    }

    private fun removeCharacteristicsForKey(key: String) {
        synchronized(characteristicListLock) {
            selectedBluetoothGattRXCharacteristicList.removeAll { it.first == key }
            selectedBluetoothGattTXCharacteristicList.removeAll { it.first == key }
        }
    }

    @SuppressLint("MissingPermission")
    private fun writeCharacteristicCompat(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray,
        writeType: Int
    ): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(characteristic, value, writeType) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            characteristic.writeType = writeType
            @Suppress("DEPRECATION")
            characteristic.value = value
            @Suppress("DEPRECATION")
            gatt.writeCharacteristic(characteristic)
        }
    }

    @SuppressLint("MissingPermission")
    private fun writeDescriptorCompat(
        gatt: BluetoothGatt,
        descriptor: BluetoothGattDescriptor,
        value: ByteArray
    ): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            descriptor.value = value
            @Suppress("DEPRECATION")
            gatt.writeDescriptor(descriptor)
        }
    }

    private fun isTransientHandshakeError(status: Int): Boolean {
        return status == GATT_ERROR_133 ||
            status == GATT_CONNECTION_TIMEOUT_147 ||
            status == GATT_ERROR_257 ||
            status == GATT_CONN_TIMEOUT ||
            status == GATT_CONN_FAIL_ESTABLISH ||
            status == GATT_CONN_TERMINATE_LOCAL_HOST ||
            status == GATT_CONN_TERMINATE_PEER_USER
    }

    private fun refreshDeviceCache(gatt: BluetoothGatt): Boolean {
        return try {
            val refreshMethod = gatt.javaClass.getMethod("refresh")
            (refreshMethod.invoke(gatt) as? Boolean) ?: false
        } catch (e: Exception) {
            DLog.d(TAG, "GATT cache refresh unavailable: ${e.message}")
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun close(gatt: BluetoothGatt) {
        if (!hasConnectPermission()) return
        val closeRunnable = Runnable {
            try {
                gatt.disconnect()
            } catch (e: Exception) {
                DLog.e(TAG, "Error during GATT disconnect: ${e.message}")
            }
            try {
                gatt.close()
            } catch (e: Exception) {
                DLog.e(TAG, "Error during GATT close: ${e.message}")
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            closeRunnable.run()
        } else {
            mainHandler.post(closeRunnable)
        }
    }

    @SuppressLint("MissingPermission")
    private fun safeCloseGatt(gatt: BluetoothGatt) {
        if (!hasConnectPermission()) return
        val closeRunnable = Runnable {
            try {
                gatt.close()
            } catch (e: Exception) {
                DLog.e(TAG, "Error during GATT close: ${e.message}")
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            closeRunnable.run()
        } else {
            mainHandler.post(closeRunnable)
        }
    }
}
