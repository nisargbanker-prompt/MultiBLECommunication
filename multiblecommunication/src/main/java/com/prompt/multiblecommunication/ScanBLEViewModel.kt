package com.prompt.multiblecommunication

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.ActivityCompat
import com.prompt.multiblecommunication.PromptUtils.asyncDevices
import com.prompt.multiblecommunication.PromptUtils.bluetoothService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "ScanBLEViewModel"

internal object ScanBLEViewModel {

    private val scanScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val isScanning = AtomicBoolean(false)
    private val scanResultMap = ConcurrentHashMap<String, ScanResult>()

    @Volatile
    private var scanTimeoutJob: Job? = null

    private const val DEFAULT_SCAN_PERIOD_MS = 10_000L

    private fun getBluetoothAdapter(): BluetoothAdapter? {
        BluetoothLeService.bluetoothAdapter?.let { return it }
        val context = PromptBLE.context ?: return null
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return manager?.adapter?.also { BluetoothLeService.bluetoothAdapter = it }
    }

    private fun getScanner(): BluetoothLeScanner? {
        val adapter = getBluetoothAdapter()
        if (adapter == null || !adapter.isEnabled) {
            DLog.w(TAG, "BluetoothAdapter is null or disabled; cannot obtain BluetoothLeScanner.")
            return null
        }
        return adapter.bluetoothLeScanner
    }

    private fun hasScanPermission(): Boolean {
        val context = PromptBLE.context ?: return false
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ActivityCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_SCAN
            ) == PackageManager.PERMISSION_GRANTED
    }

    private fun hasConnectPermission(): Boolean {
        val context = PromptBLE.context ?: return false
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ActivityCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
    }

    @SuppressLint("MissingPermission")
    fun scanLeDevice(scanPeriodMs: Long = PromptUtils.scanPeriodMs.takeIf { it > 0L } ?: DEFAULT_SCAN_PERIOD_MS) {
        if (!hasScanPermission()) {
            DLog.w(TAG, "Missing BLUETOOTH_SCAN permission.")
            return
        }

        if (isScanning.get()) {
            stopScan()
            return
        }

        val scanner = getScanner()
        if (scanner == null) {
            DLog.e(TAG, "Cannot start BLE scan: BluetoothLeScanner unavailable.")
            return
        }

        clearScanCache()

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
            .setNumOfMatches(ScanSettings.MATCH_NUM_MAX_ADVERTISEMENT)
            .setReportDelay(0L)
            .build()

        scanTimeoutJob?.cancel()
        if (!isScanning.compareAndSet(false, true)) {
            return
        }

        try {
            scanner.startScan(null, settings, leScanCallback)
            PromptUtils.emitGattEvent(
                action = PromptUtils.START_SCAN,
                gatt = null,
                event = BleEvent.ScanStarted
            )
            scanTimeoutJob = scanScope.launch {
                delay(scanPeriodMs)
                stopScan()
            }
        } catch (e: Exception) {
            isScanning.set(false)
            DLog.e(TAG, "Failed to start BLE scan: ${e.message}")
        }
    }

    private val leScanCallback: ScanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            processScanResult(result)
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            for (result in results) {
                processScanResult(result)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            DLog.e(TAG, "BLE scan failed with errorCode=$errorCode")
            scanTimeoutJob?.cancel()
            scanTimeoutJob = null
            isScanning.set(false)
            PromptUtils.emitBleEventOnly(BleEvent.ScanFailed(errorCode))
            PromptUtils.selectedGattFlow.value = Pair(PromptUtils.STOP_SCAN, null)
        }
    }

    @SuppressLint("MissingPermission")
    private fun processScanResult(result: ScanResult) {
        val device = result.device ?: return
        val normalizedAddress = Utils.normalizeMac(device.address)
        PromptUtils.cacheScannedDevice(normalizedAddress, device)
        val isNewDevice = scanResultMap.put(normalizedAddress, result) == null

        if (!isNewDevice) {
            return
        }

        // Prefer ScanRecord device name (does not require BLUETOOTH_CONNECT on Android 12+)
        val deviceName = result.scanRecord?.deviceName ?: if (hasConnectPermission()) {
            try {
                device.name
            } catch (_: SecurityException) {
                null
            }
        } else {
            null
        }

        PromptUtils.addScanResult(result)

        if (!deviceName.isNullOrEmpty()) {
            val added = PromptUtils.addDiscoveredDevice(device)
            if (added) {
                asyncDevices.postValue(device)

                val preSelected = PromptUtils.mPreSelectedDevice
                if (preSelected.isNotEmpty() &&
                    Utils.normalizeMac(preSelected) == normalizedAddress
                ) {
                    stopScan()
                    PromptUtils.mPreSelectedDeviceBleObject.postValue(device)
                    clearScanCache()
                }
            }
        }
    }

    /**
     * Runs a short, low-latency unfiltered BLE scan to warm up the controller's address-type cache
     * for [macAddresses] (both Public and Static Random) and returns the normalized MACs seen.
     * Stops immediately as soon as all unconnected target devices are observed, or after [timeoutMs].
     */
    @SuppressLint("MissingPermission")
    suspend fun preScanTargetDevices(
        macAddresses: Collection<String>,
        timeoutMs: Long = 2_500L
    ): Set<String> {
        val remainingTargets = macAddresses
            .map { Utils.normalizeMac(it) }
            .filter { it.isNotEmpty() && !(bluetoothService?.isConfigured(it) ?: false) }
            .toSet()

        if (remainingTargets.isEmpty()) {
            return emptySet()
        }

        if (!hasScanPermission()) {
            DLog.w(TAG, "preScanTargetDevices skipped: missing BLUETOOTH_SCAN permission")
            return emptySet()
        }

        val scanner = getScanner() ?: return emptySet()

        // Ensure any regular scan is stopped before starting targeted pre-scan
        if (stopScanIfRunning()) {
            delay(150L)
        }

        val foundMacs = ConcurrentHashMap.newKeySet<String>()
        val allFoundDeferred = CompletableDeferred<Unit>()

        val preScanCallback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                handlePreScanResult(result)
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                for (result in results) {
                    handlePreScanResult(result)
                }
            }

            override fun onScanFailed(errorCode: Int) {
                DLog.w(TAG, "preScanTargetDevices failed with errorCode=$errorCode")
                allFoundDeferred.complete(Unit)
            }

            private fun handlePreScanResult(result: ScanResult) {
                val device = result.device ?: return
                val normalized = Utils.normalizeMac(device.address)
                PromptUtils.cacheScannedDevice(normalized, device)
                if (normalized in remainingTargets) {
                    foundMacs.add(normalized)
                    if (foundMacs.size >= remainingTargets.size) {
                        allFoundDeferred.complete(Unit)
                    }
                }
            }
        }

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
            .setNumOfMatches(ScanSettings.MATCH_NUM_MAX_ADVERTISEMENT)
            .setReportDelay(0L)
            .build()

        var started = false
        try {
            // Unfiltered scan guarantees both Public and Static Random MACs are received on
            // Motorola (MediaTek), Realme, and Redmi BLE stacks.
            scanner.startScan(null, settings, preScanCallback)
            started = true
            DLog.i(TAG, "preScanTargetDevices started for ${remainingTargets.size} device(s)")
            withTimeoutOrNull(timeoutMs) {
                allFoundDeferred.await()
            }
        } catch (e: Exception) {
            DLog.w(TAG, "preScanTargetDevices error: ${e.message}")
        } finally {
            if (started) {
                try {
                    scanner.stopScan(preScanCallback)
                } catch (e: Exception) {
                    DLog.w(TAG, "Error stopping preScanTargetDevices: ${e.message}")
                }
            }
        }

        if (started) {
            for (target in remainingTargets) {
                if (target !in foundMacs) {
                    PromptUtils.markNotFoundInScan(target)
                }
            }
            // Allow MediaTek / Realme / Redmi HCI controller to finish disabling scan before connectGatt
            delay(250L)
        }

        DLog.i(TAG, "preScanTargetDevices finished: found ${foundMacs.size}/${remainingTargets.size}")
        return foundMacs.toSet()
    }

    /**
     * Runs an automatic short low-latency BLE warmup scan for [targetAddress] when a caller
     * initiates a direct MAC connection without running [preScanTargetDevices] first.
     *
     * Caches every advertising BLE device observed during the brief window so sibling devices
     * (BLE2/BLE3/BLE4) in a multi-BLE setup are discovered in the same single scan.
     */
    @SuppressLint("MissingPermission")
    suspend fun warmupScanForAddress(
        targetAddress: String,
        minWindowMs: Long = 600L,
        maxTimeoutMs: Long = 1_800L
    ): Boolean {
        val normalizedTarget = Utils.normalizeMac(targetAddress)
        if (normalizedTarget.isEmpty()) return false
        if (PromptUtils.getFreshScannedDevice(normalizedTarget) != null) return true
        if (!hasScanPermission()) {
            DLog.w(TAG, "warmupScanForAddress skipped: missing BLUETOOTH_SCAN permission")
            return false
        }

        val scanner = getScanner() ?: return false

        if (stopScanIfRunning()) {
            delay(200L)
        }

        val targetFoundDeferred = CompletableDeferred<Unit>()
        val startedAtMs = SystemClock.elapsedRealtime()
        var foundTarget = false

        val warmupCallback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                handleResult(result)
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                for (result in results) {
                    handleResult(result)
                }
            }

            override fun onScanFailed(errorCode: Int) {
                DLog.w(TAG, "warmupScanForAddress failed with errorCode=$errorCode")
                targetFoundDeferred.complete(Unit)
            }

            private fun handleResult(result: ScanResult) {
                val device = result.device ?: return
                val normalized = Utils.normalizeMac(device.address)
                PromptUtils.cacheScannedDevice(normalized, device)
                if (normalized == normalizedTarget) {
                    foundTarget = true
                    targetFoundDeferred.complete(Unit)
                }
            }
        }

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
            .setNumOfMatches(ScanSettings.MATCH_NUM_MAX_ADVERTISEMENT)
            .setReportDelay(0L)
            .build()

        var started = false
        try {
            scanner.startScan(null, settings, warmupCallback)
            started = true
            DLog.i(TAG, "warmupScanForAddress started for $normalizedTarget")
            withTimeoutOrNull(maxTimeoutMs) {
                targetFoundDeferred.await()
            }
            if (foundTarget && minWindowMs > 0L) {
                val elapsed = SystemClock.elapsedRealtime() - startedAtMs
                val remainingWindow = minWindowMs - elapsed
                if (remainingWindow > 0L) {
                    delay(remainingWindow)
                }
            }
        } catch (e: Exception) {
            DLog.w(TAG, "warmupScanForAddress error: ${e.message}")
        } finally {
            if (started) {
                try {
                    scanner.stopScan(warmupCallback)
                } catch (e: Exception) {
                    DLog.w(TAG, "Error stopping warmupScanForAddress: ${e.message}")
                }
            }
        }

        if (started) {
            if (!foundTarget) {
                PromptUtils.markNotFoundInScan(normalizedTarget)
            }
            // Wait for MediaTek / Realme / Redmi HCI controller to complete scan disable before connectGatt
            delay(250L)
        }

        DLog.i(TAG, "warmupScanForAddress finished for $normalizedTarget (found=$foundTarget)")
        return foundTarget
    }

    @SuppressLint("MissingPermission")
    fun stopScanIfRunning(): Boolean {
        scanTimeoutJob?.cancel()
        scanTimeoutJob = null

        if (!isScanning.compareAndSet(true, false)) {
            return false
        }

        if (!hasScanPermission()) {
            DLog.w(TAG, "Missing BLUETOOTH_SCAN permission while stopping scan.")
            return true
        }

        try {
            getScanner()?.stopScan(leScanCallback)
        } catch (e: Exception) {
            DLog.w(TAG, "Error stopping BLE scan: ${e.message}")
        }

        PromptUtils.emitGattEvent(
            action = PromptUtils.STOP_SCAN,
            gatt = null,
            event = BleEvent.ScanStopped
        )
        return true
    }

    @SuppressLint("MissingPermission")
    fun stopScan() {
        stopScanIfRunning()
    }

    fun clearScanCache() {
        scanResultMap.clear()
        PromptUtils.clearScanCollections()
    }

    val serviceConnection: ServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(
            componentName: ComponentName,
            service: IBinder
        ) {
            val bleService = (service as? BluetoothLeService.LocalBinder)?.getService()
            bluetoothService = bleService
            if (bleService != null) {
                if (!bleService.initialize()) {
                    DLog.e(TAG, "Unable to initialize Bluetooth")
                } else {
                    PromptUtils.flushPendingConnections()
                }
            }
        }

        override fun onServiceDisconnected(componentName: ComponentName) {
            bluetoothService = null
            PromptUtils.onServiceDisconnectedUnexpectedly()
        }
    }

    fun displayGattServices(gattServices: List<BluetoothGattService?>?, gatt: BluetoothGatt) {
        val service = bluetoothService ?: return
        val address = Utils.normalizeMac(gatt.device.address)
        val services = gattServices ?: service.getSupportedGattServices(gatt)
        if (!services.isNullOrEmpty()) {
            val key = PromptUtils.getKeyForAddress(address) ?: address
            DLog.d(TAG, "[$key] Legacy displayGattServices invoked (${services.size} services)")
        }
    }

    fun exchangeMTU(gatt: BluetoothGatt) {
        bluetoothService?.exchangeMTU(gatt)
    }

    fun writeData(key: String, value: ByteArray, withResponse: Boolean? = null): Boolean {
        val service = bluetoothService
        if (service == null) {
            DLog.w(TAG, "[$key] Cannot write data: BluetoothLeService is not bound.")
            return false
        }
        return service.enqueueWrite(key, value, withResponse)
    }
}
