package com.prompt.multiblecommunication

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.core.app.ActivityCompat
import androidx.lifecycle.MutableLiveData
import com.prompt.multiblecommunication.BluetoothLeService.Companion.bluetoothAdapter
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

object PromptUtils {

    const val ACTION_GATT_CONNECTED =
        "com.example.bluetooth.le.ACTION_GATT_CONNECTED"
    const val ACTION_GATT_DISCONNECTED =
        "com.example.bluetooth.le.ACTION_GATT_DISCONNECTED"
    const val ACTION_GATT_SERVICES_DISCOVERED =
        "com.example.bluetooth.le.ACTION_GATT_SERVICES_DISCOVERED"
    const val ACTION_DATA_AVAILABLE =
        "com.example.bluetooth.le.ACTION_DATA_AVAILABLE"
    const val ACTION_MTU_EXCHANGE =
        "android.bluetooth.device.action.mtuExchange"
    const val START_SCAN = "start_scan"
    const val STOP_SCAN = "stop_scan"
    const val ACTION_BLE_CONFIGURED =
        "ble_configure"

    const val TAG: String = "PromptUtils"

    /** Configurable BLE scan timeout in milliseconds (default 10s). */
    @Volatile
    var scanPeriodMs: Long = 10_000L

    var mutableDataFromBLE = MutableLiveData<Pair<String, String>>()

    var mutableDisconnectedBLE = MutableLiveData<String>()

    var selectedGattFlow: MutableStateFlow<Pair<String, BluetoothGatt?>> =
        MutableStateFlow(Pair("", null as BluetoothGatt?))

    private val _bleEventFlow = MutableSharedFlow<BleEvent>(
        replay = 0,
        extraBufferCapacity = 128,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    /**
     * Lossless buffered event stream for multi-BLE lifecycle and data callbacks.
     * Prefer collecting [bleEventFlow] over [selectedGattFlow] when managing multiple devices
     * simultaneously, as [MutableStateFlow] conflates rapid emissions.
     */
    val bleEventFlow: SharedFlow<BleEvent> = _bleEventFlow.asSharedFlow()

    private val _lifecycleEventFlow = MutableSharedFlow<BleEvent>(
        replay = 0,
        extraBufferCapacity = 128,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    /**
     * Dedicated lifecycle-only event stream (excludes high-frequency [BleEvent.DataReceived]
     * packets so connection/configuration/disconnect events can never be evicted by data traffic).
     */
    val lifecycleEventFlow: SharedFlow<BleEvent> = _lifecycleEventFlow.asSharedFlow()

    var selectedGattList = ArrayList<Pair<String, BluetoothGatt>>()

    var gattServicesList = ArrayList<Pair<String, String>>()

    var gattRxCharacteristicList = ArrayList<Pair<String, String>>()

    var gattTxCharacteristicList = ArrayList<Pair<String, String>>()

    @Volatile
    var bluetoothService: BluetoothLeService? = null

    var deviceSet: MutableSet<BluetoothDevice> = mutableSetOf()

    var allDeviceList = ArrayList<BluetoothDevice>()

    val scanResults = mutableListOf<ScanResult>()

    var asyncDevices = MutableLiveData<BluetoothDevice>()

    var selectedBluettothDeviceList = ArrayList<BluetoothDevice>()

    @Volatile
    var bleKey: String = ""

    @Volatile
    var bleName: String = "No Device Found"

    @Volatile
    var bleAddress = "No Device Found"

    @Volatile
    var gattServiceIntent: Intent? = null

    var selectedGattLiveData: MutableLiveData<BluetoothGatt> = MutableLiveData()

    @Volatile
    var mPreSelectedDevice = ""

    var mPreSelectedDeviceBleObject = MutableLiveData<BluetoothDevice>()

    var mAllCharacteristic = MutableLiveData<List<BluetoothGattCharacteristic>>()

    // Internal synchronization & multi-device registries
    private data class ScannedDeviceEntry(
        val device: BluetoothDevice,
        val seenAtMs: Long
    )

    private const val SCAN_CACHE_TTL_MS = 60_000L
    private const val NOT_FOUND_CACHE_TTL_MS = 15_000L

    private val collectionsLock = Any()
    private val serviceBindLock = Any()
    private val addressToKeyMap = ConcurrentHashMap<String, String>()
    private val keyToRxUuidMap = ConcurrentHashMap<String, String>()
    private val keyToTxUuidMap = ConcurrentHashMap<String, String>()
    private val scannedDeviceCache = ConcurrentHashMap<String, ScannedDeviceEntry>()
    private val recentlyNotFoundCache = ConcurrentHashMap<String, Long>()
    private val pendingConnections = ConcurrentLinkedQueue<Pair<String, String>>()

    @Volatile
    private var isServiceBound: Boolean = false

    @Volatile
    private var boundAppContext: Context? = null

    fun setOnClickOfBluetoothDevice(key: String, bluetoothDevice: BluetoothDevice) {
        val address = Utils.normalizeMac(bluetoothDevice.address)
        bleKey = key
        bleAddress = address
        addressToKeyMap[address] = key

        DLog.d("bleKey", "setOnClickOfBluetoothDevice: $key ($address)")

        synchronized(collectionsLock) {
            if (selectedBluettothDeviceList.none { Utils.normalizeMac(it.address) == address }) {
                selectedBluettothDeviceList.add(bluetoothDevice)
            }
        }

        val service = bluetoothService
        if (service == null) {
            enqueuePendingConnection(key, address)
            PromptBLE.context?.let { startBLEService(it) }
                ?: run {
                    DLog.e(TAG, "PromptBLE.init(context) must be called before connecting.")
                    emitConnectionFailure(key, address, status = -2)
                }
        } else {
            if (!service.initialize()) {
                DLog.e(TAG, "Unable to initialize Bluetooth")
                emitConnectionFailure(key, address, status = -2)
                return
            }
            service.connect(key, address)
        }
    }

    fun setCharacteristics(key: String, rxCharacteristic: String, txCharacteristic: String) {
        bleKey = key
        if (rxCharacteristic.isNotBlank()) {
            keyToRxUuidMap[key] = rxCharacteristic.trim()
        }
        if (txCharacteristic.isNotBlank()) {
            keyToTxUuidMap[key] = txCharacteristic.trim()
        }
        synchronized(collectionsLock) {
            gattRxCharacteristicList.removeAll { it.first == key }
            gattTxCharacteristicList.removeAll { it.first == key }
            gattRxCharacteristicList.add(Pair(key, rxCharacteristic))
            gattTxCharacteristicList.add(Pair(key, txCharacteristic))
        }
    }

    fun startBLEService(context: Context) {
        val appContext = PromptBLE.context ?: context.applicationContext.also {
            PromptBLE.context = it
        }
        synchronized(serviceBindLock) {
            if (isServiceBound && bluetoothService != null) {
                return
            }
            val intent = Intent(appContext, BluetoothLeService::class.java)
            gattServiceIntent = intent
            boundAppContext = appContext
            val bound = appContext.bindService(
                intent,
                ScanBLEViewModel.serviceConnection,
                Context.BIND_AUTO_CREATE
            )
            isServiceBound = bound
            if (!bound) {
                DLog.e(TAG, "Failed to bind BluetoothLeService.")
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun connectPreSelectedDevice(key: String, preSelectedDevice: String = "") {
        if (preSelectedDevice.isEmpty()) return
        val normalizedMac = Utils.normalizeMac(preSelectedDevice)
        mPreSelectedDevice = normalizedMac

        val adapter = resolveBluetoothAdapter()
        if (adapter == null) {
            DLog.w(TAG, "BluetoothAdapter not initialized")
            emitConnectionFailure(key, normalizedMac, status = -2)
            return
        }

        if (!hasConnectPermission()) {
            DLog.w(TAG, "Missing BLUETOOTH_CONNECT permission.")
            emitConnectionFailure(key, normalizedMac, status = -2)
            return
        }

        if (!BluetoothAdapter.checkBluetoothAddress(normalizedMac)) {
            DLog.w(TAG, "Invalid Bluetooth MAC address: $preSelectedDevice")
            emitConnectionFailure(key, normalizedMac, status = -2)
            return
        }

        try {
            val device = getFreshScannedDevice(normalizedMac) ?: adapter.getRemoteDevice(normalizedMac)
            setOnClickOfBluetoothDevice(key, device)
        } catch (exception: IllegalArgumentException) {
            DLog.w(TAG, "Device not found with provided address ($normalizedMac). Unable to connect.")
            emitConnectionFailure(key, normalizedMac, status = -2)
        }
    }

    /**
     * Performs a brief low-latency BLE pre-scan to warm up the Android Bluetooth stack's address
     * type cache (Public vs Random) for [macAddresses] before initiating GATT connections.
     *
     * This resolves first-attempt GATT 133 / timeout failures on MediaTek, Motorola, Realme, and
     * Redmi devices when connecting to saved MAC addresses directly. Returns the set of normalized
     * MAC addresses observed during the scan (stops early as soon as all targets are found).
     */
    suspend fun preScanTargetDevices(
        macAddresses: Collection<String>,
        timeoutMs: Long = 2_500L
    ): Set<String> {
        return ScanBLEViewModel.preScanTargetDevices(macAddresses, timeoutMs)
    }

    @SuppressLint("MissingPermission")
    fun scanBLEDevices(preSelectedDevice: String = "") {
        if (preSelectedDevice.isNotEmpty()) {
            val normalizedMac = Utils.normalizeMac(preSelectedDevice)
            if (normalizedMac != mPreSelectedDevice) {
                mPreSelectedDevice = normalizedMac

                val adapter = resolveBluetoothAdapter()
                if (adapter == null) {
                    DLog.w(TAG, "BluetoothAdapter not initialized")
                    return
                }
                if (!hasConnectPermission()) {
                    DLog.w(TAG, "Missing BLUETOOTH_CONNECT permission.")
                    return
                }
                if (!BluetoothAdapter.checkBluetoothAddress(normalizedMac)) {
                    DLog.w(TAG, "Invalid Bluetooth MAC address: $preSelectedDevice")
                    return
                }
                try {
                    val device = adapter.getRemoteDevice(normalizedMac)
                    mPreSelectedDeviceBleObject.postValue(device)
                } catch (exception: IllegalArgumentException) {
                    DLog.w(TAG, "Device not found with provided address ($normalizedMac).")
                }
                return
            }
        }
        ScanBLEViewModel.scanLeDevice(scanPeriodMs)
    }

    fun stopBLEScan() {
        ScanBLEViewModel.stopScan()
    }

    fun startGattServices() {
        val lastGatt = synchronized(collectionsLock) { selectedGattList.lastOrNull()?.second } ?: return
        val service = bluetoothService ?: return
        ScanBLEViewModel.displayGattServices(service.getSupportedGattServices(lastGatt), lastGatt)
    }

    fun exchangeMTU() {
        val lastGatt = synchronized(collectionsLock) { selectedGattList.lastOrNull()?.second } ?: return
        ScanBLEViewModel.exchangeMTU(lastGatt)
    }

    fun getDeviceList(): ArrayList<BluetoothDevice> {
        synchronized(collectionsLock) {
            return ArrayList(allDeviceList)
        }
    }

    fun getCharacteristicsList(
        key: String,
        preSelectedDevice: String = ""
    ) {
        connectPreSelectedDevice(key, preSelectedDevice)
    }

    fun updateCharacteristics(
        mac: String,
        readCharacteristics: String,
        writeCharacteristics: String
    ) {
        try {
            PromptBLE.storageManager?.updateFile(
                Utils.fileName,
                "${Utils.normalizeMac(mac)},$readCharacteristics,$writeCharacteristics"
            )
        } catch (e: Exception) {
            DLog.e(TAG, "Failed to update characteristics storage: ${e.message}")
        }
    }

    fun getServicesList() {
        // Retained for backward compatibility
    }

    fun writeData(key: String, value: ByteArray) {
        ScanBLEViewModel.writeData(key, value)
    }

    fun writeData(key: String, value: ByteArray, withResponse: Boolean): Boolean {
        return ScanBLEViewModel.writeData(key, value, withResponse)
    }

    fun tare(key: String, tare: Int) {
        writeData(key, tare.to2ByteArray())
    }

    /** Disconnects a single BLE device by its assigned [key] (or MAC address). */
    fun disconnect(key: String) {
        pendingConnections.removeIf { it.first == key || it.second == Utils.normalizeMac(key) }
        bluetoothService?.disconnectDevice(key)
    }

    /** Returns true if the device associated with [key] is currently connected. */
    fun isConnected(key: String): Boolean {
        return bluetoothService?.isConnected(key) ?: false
    }

    /** Returns true if the device associated with [keyOrAddress] is connected and fully configured. */
    fun isConfigured(keyOrAddress: String): Boolean {
        return bluetoothService?.isConfigured(keyOrAddress) ?: false
    }

    /** Returns the set of currently connected device keys. */
    fun getConnectedKeys(): Set<String> {
        return bluetoothService?.getConnectedKeys() ?: emptySet()
    }

    /** Returns the negotiated ATT MTU for the device associated with [key] (defaults to 23). */
    fun getNegotiatedMtu(key: String): Int {
        return bluetoothService?.getNegotiatedMtu(key) ?: GattOperationQueue.DEFAULT_ATT_MTU
    }

    fun disconnectAll() {
        ScanBLEViewModel.stopScan()
        pendingConnections.clear()
        addressToKeyMap.clear()
        scannedDeviceCache.clear()
        recentlyNotFoundCache.clear()

        bluetoothService?.disconnectAllDevices()

        synchronized(serviceBindLock) {
            if (isServiceBound) {
                try {
                    boundAppContext?.unbindService(ScanBLEViewModel.serviceConnection)
                } catch (e: IllegalArgumentException) {
                    DLog.w(TAG, "Service was not bound during unbindService: ${e.message}")
                }
                isServiceBound = false
            }
            gattServiceIntent?.let { intent ->
                try {
                    boundAppContext?.stopService(intent)
                } catch (e: Exception) {
                    DLog.w(TAG, "Error stopping BLE service: ${e.message}")
                }
            }
            gattServiceIntent = null
            boundAppContext = null
            bluetoothService = null
        }

        synchronized(collectionsLock) {
            selectedGattList.clear()
            selectedBluettothDeviceList.clear()
            deviceSet.clear()
            allDeviceList.clear()
            scanResults.clear()
        }

        mAllCharacteristic.postValue(null)
        selectedGattFlow.value = Pair("", null)
        mutableDisconnectedBLE.postValue(null)
    }

    fun Int.to2ByteArray(): ByteArray = byteArrayOf(toByte(), shr(8).toByte())

    // --- Internal coordination helpers ---

    internal fun cacheScannedDevice(normalizedAddress: String, device: BluetoothDevice) {
        val now = SystemClock.elapsedRealtime()
        scannedDeviceCache[normalizedAddress] = ScannedDeviceEntry(device, now)
        recentlyNotFoundCache.remove(normalizedAddress)
    }

    internal fun getFreshScannedDevice(normalizedAddress: String): BluetoothDevice? {
        val entry = scannedDeviceCache[normalizedAddress] ?: return null
        val ageMs = SystemClock.elapsedRealtime() - entry.seenAtMs
        return if (ageMs in 0..SCAN_CACHE_TTL_MS) {
            entry.device
        } else {
            scannedDeviceCache.remove(normalizedAddress, entry)
            null
        }
    }

    internal fun markNotFoundInScan(normalizedAddress: String) {
        if (getFreshScannedDevice(normalizedAddress) == null) {
            recentlyNotFoundCache[normalizedAddress] = SystemClock.elapsedRealtime()
        }
    }

    internal fun wasRecentlyNotFoundInScan(normalizedAddress: String): Boolean {
        val timestamp = recentlyNotFoundCache[normalizedAddress] ?: return false
        val ageMs = SystemClock.elapsedRealtime() - timestamp
        return if (ageMs in 0..NOT_FOUND_CACHE_TTL_MS) {
            true
        } else {
            recentlyNotFoundCache.remove(normalizedAddress, timestamp)
            false
        }
    }

    internal fun getKeyForAddress(normalizedAddress: String): String? =
        addressToKeyMap[normalizedAddress]

    internal fun getConfiguredRxUuid(key: String): String? = keyToRxUuidMap[key]

    internal fun getConfiguredTxUuid(key: String): String? = keyToTxUuidMap[key]

    internal fun emitGattEvent(action: String, gatt: BluetoothGatt?, event: BleEvent) {
        _bleEventFlow.tryEmit(event)
        if (event !is BleEvent.DataReceived) {
            _lifecycleEventFlow.tryEmit(event)
            selectedGattFlow.value = Pair(action, gatt)
        }
    }

    internal fun emitBleEventOnly(event: BleEvent) {
        _bleEventFlow.tryEmit(event)
        if (event !is BleEvent.DataReceived) {
            _lifecycleEventFlow.tryEmit(event)
        }
    }

    internal fun emitConnectionFailure(
        key: String,
        normalizedAddress: String,
        status: Int,
        gatt: BluetoothGatt? = null
    ) {
        val errorEvent = BleEvent.ConnectionError(
            key = key,
            address = normalizedAddress,
            status = status,
            retrying = false
        )
        _bleEventFlow.tryEmit(errorEvent)
        _lifecycleEventFlow.tryEmit(errorEvent)
        selectedGattFlow.value = Pair(ACTION_GATT_DISCONNECTED, gatt)
    }

    internal fun putSelectedGatt(key: String, gatt: BluetoothGatt) {
        val address = Utils.normalizeMac(gatt.device.address)
        synchronized(collectionsLock) {
            selectedGattList.removeAll {
                it.first == key || Utils.normalizeMac(it.second.device.address) == address
            }
            selectedGattList.add(Pair(key, gatt))
        }
    }

    internal fun removeSelectedGatt(key: String, gatt: BluetoothGatt) {
        val address = Utils.normalizeMac(gatt.device.address)
        synchronized(collectionsLock) {
            selectedGattList.removeAll {
                it.second === gatt ||
                    it.first == key ||
                    Utils.normalizeMac(it.second.device.address) == address
            }
        }
    }

    internal fun removeSelectedDevice(device: BluetoothDevice) {
        val address = Utils.normalizeMac(device.address)
        synchronized(collectionsLock) {
            selectedBluettothDeviceList.removeAll { Utils.normalizeMac(it.address) == address }
        }
    }

    internal fun addScanResult(result: ScanResult) {
        synchronized(collectionsLock) {
            scanResults.add(result)
        }
    }

    internal fun addDiscoveredDevice(device: BluetoothDevice): Boolean {
        synchronized(collectionsLock) {
            if (deviceSet.add(device)) {
                allDeviceList.add(device)
                return true
            }
            return false
        }
    }

    internal fun clearScanCollections() {
        synchronized(collectionsLock) {
            deviceSet.clear()
            allDeviceList.clear()
            scanResults.clear()
        }
    }

    private fun enqueuePendingConnection(key: String, normalizedAddress: String) {
        pendingConnections.removeIf { it.second == normalizedAddress }
        pendingConnections.add(Pair(key, normalizedAddress))
    }

    internal fun flushPendingConnections() {
        val service = bluetoothService ?: return
        while (true) {
            val next = pendingConnections.poll() ?: break
            service.connect(next.first, next.second)
        }
    }

    internal fun onServiceDisconnectedUnexpectedly() {
        synchronized(serviceBindLock) {
            isServiceBound = false
        }
    }

    private fun resolveBluetoothAdapter(): BluetoothAdapter? {
        bluetoothAdapter?.let { return it }
        val context = PromptBLE.context ?: return null
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return manager?.adapter?.also { bluetoothAdapter = it }
    }

    private fun hasConnectPermission(): Boolean {
        val context = PromptBLE.context ?: return false
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ActivityCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
    }
}
