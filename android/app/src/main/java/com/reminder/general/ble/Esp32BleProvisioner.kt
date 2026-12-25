package com.reminder.general.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.UUID

data class DiscoveredEsp32(
    val name: String,
    val address: String,
    val rssi: Int,
    val device: BluetoothDevice
)

sealed interface BleProvisionState {
    data object Idle : BleProvisionState
    data object Scanning : BleProvisionState
    data class Connecting(val targetName: String) : BleProvisionState
    data class Progress(val step: String) : BleProvisionState
    data class PairedSuccess(val espDeviceId: String, val displayName: String) : BleProvisionState
    data class Error(val reason: String) : BleProvisionState
}

/**
 * BLE GATT Provisioning Client for ESP32-2432S028R ("CYD").
 * Used strictly for initial Wi-Fi SSID/Password provisioning + one-time pairing_token transfer.
 * Ongoing sync uses Wi-Fi + HTTPS.
 */
@SuppressLint("MissingPermission")
class Esp32BleProvisioner(private val context: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true }

    private val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val btAdapter: BluetoothAdapter? get() = btManager?.adapter

    private val _discoveredDevices = MutableStateFlow<List<DiscoveredEsp32>>(emptyList())
    val discoveredDevices: StateFlow<List<DiscoveredEsp32>> = _discoveredDevices.asStateFlow()

    private val _state = MutableStateFlow<BleProvisionState>(BleProvisionState.Idle)
    val state: StateFlow<BleProvisionState> = _state.asStateFlow()

    private var activeGatt: BluetoothGatt? = null
    private var scanning = false

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val dev = result.device ?: return
            val name = result.scanRecord?.deviceName ?: dev.name ?: return
            if (!name.startsWith("GRS-CYD", ignoreCase = true)) return

            val current = _discoveredDevices.value.toMutableList()
            val idx = current.indexOfFirst { it.address == dev.address }
            val entry = DiscoveredEsp32(name, dev.address, result.rssi, dev)
            if (idx >= 0) current[idx] = entry else current.add(entry)
            _discoveredDevices.value = current
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            _state.value = BleProvisionState.Error("BLE_SCAN_FAILED_$errorCode")
        }
    }

    fun startScan() {
        val scanner = btAdapter?.bluetoothLeScanner
        if (scanner == null || btAdapter?.isEnabled != true) {
            _state.value = BleProvisionState.Error("BLUETOOTH_DISABLED")
            return
        }
        stopScan()
        _discoveredDevices.value = emptyList()
        _state.value = BleProvisionState.Scanning
        scanning = true

        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(SERVICE_UUID))
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        // Scan with broad fallback in case service UUID is in scan response packet
        scanner.startScan(null, settings, scanCallback)
        scope.launch {
            delay(12_000L)
            if (scanning) {
                stopScan()
                if (_state.value is BleProvisionState.Scanning) {
                    _state.value = BleProvisionState.Idle
                }
            }
        }
    }

    fun stopScan() {
        if (scanning) {
            runCatching { btAdapter?.bluetoothLeScanner?.stopScan(scanCallback) }
            scanning = false
        }
    }

    fun provisionDevice(
        target: DiscoveredEsp32,
        wifiSsid: String,
        wifiPassword: String,
        pairingToken: String,
        supabaseUrl: String,
        supabaseAnonKey: String,
        languageCode: String
    ) {
        stopScan()
        disconnect()
        _state.value = BleProvisionState.Connecting(target.name)

        val payloadJson = buildJsonObject {
            put("v", 1)
            put("ssid", wifiSsid)
            put("pass", wifiPassword)
            put("pair_tok", pairingToken)
            put("api_url", supabaseUrl)
            put("anon_key", supabaseAnonKey)
            put("epoch", System.currentTimeMillis() / 1000L)
            put("tz", "Asia/Bangkok")
            put("lang", languageCode)
        }.toString()

        val payloadBytes = (payloadJson + "\n").toByteArray(Charsets.UTF_8)

        activeGatt = target.device.connectGatt(
            context,
            false,
            object : BluetoothGattCallback() {
                private var chunkOffset = 0
                private var chunkSize = 180

                override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                    if (newState == BluetoothProfile.STATE_CONNECTED) {
                        _state.value = BleProvisionState.Progress("BLE_CONNECTED")
                        gatt.requestMtu(256)
                    } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                        if (_state.value !is BleProvisionState.PairedSuccess &&
                            _state.value !is BleProvisionState.Error
                        ) {
                            _state.value = BleProvisionState.Error("BLE_DISCONNECTED")
                        }
                        gatt.close()
                    }
                }

                override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                    chunkSize = (mtu - 8).coerceIn(20, 220)
                    gatt.discoverServices()
                }

                override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                    val svc = gatt.getService(SERVICE_UUID)
                    if (svc == null) {
                        _state.value = BleProvisionState.Error("PROVISIONING_SERVICE_NOT_FOUND")
                        gatt.disconnect()
                        return
                    }
                    val statusChar = svc.getCharacteristic(CHAR_STATUS_UUID)
                    val cmdChar = svc.getCharacteristic(CHAR_CMD_UUID)
                    if (statusChar == null || cmdChar == null) {
                        _state.value = BleProvisionState.Error("PROVISIONING_CHARS_MISSING")
                        gatt.disconnect()
                        return
                    }

                    gatt.setCharacteristicNotification(statusChar, true)
                    val cccd = statusChar.getDescriptor(CCCD_UUID)
                    if (cccd != null) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                        } else {
                            @Suppress("DEPRECATION")
                            cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                            @Suppress("DEPRECATION")
                            gatt.writeDescriptor(cccd)
                        }
                    } else {
                        writeNextChunk(gatt, cmdChar)
                    }
                }

                override fun onDescriptorWrite(
                    gatt: BluetoothGatt,
                    descriptor: BluetoothGattDescriptor,
                    status: Int
                ) {
                    val cmdChar = gatt.getService(SERVICE_UUID)?.getCharacteristic(CHAR_CMD_UUID) ?: return
                    chunkOffset = 0
                    _state.value = BleProvisionState.Progress("SENDING_CREDENTIALS")
                    writeNextChunk(gatt, cmdChar)
                }

                override fun onCharacteristicWrite(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    status: Int
                ) {
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        _state.value = BleProvisionState.Error("BLE_WRITE_FAILED_$status")
                        return
                    }
                    if (chunkOffset < payloadBytes.size) {
                        writeNextChunk(gatt, characteristic)
                    } else {
                        _state.value = BleProvisionState.Progress("WAITING_WIFI_AND_CLOUD_PAIR")
                    }
                }

                override fun onCharacteristicChanged(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    value: ByteArray
                ) {
                    handleStatusNotification(gatt, target.name, value)
                }

                @Deprecated("Deprecated in API 33")
                override fun onCharacteristicChanged(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic
                ) {
                    @Suppress("DEPRECATION")
                    val bytes = characteristic.value ?: return
                    handleStatusNotification(gatt, target.name, bytes)
                }

                private fun writeNextChunk(
                    gatt: BluetoothGatt,
                    cmdChar: BluetoothGattCharacteristic
                ) {
                    val end = minOf(chunkOffset + chunkSize, payloadBytes.size)
                    val slice = payloadBytes.copyOfRange(chunkOffset, end)
                    chunkOffset = end
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        gatt.writeCharacteristic(
                            cmdChar,
                            slice,
                            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                        )
                    } else {
                        @Suppress("DEPRECATION")
                        cmdChar.value = slice
                        cmdChar.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                        @Suppress("DEPRECATION")
                        gatt.writeCharacteristic(cmdChar)
                    }
                }
            },
            BluetoothDevice.TRANSPORT_LE
        )
    }

    private fun handleStatusNotification(gatt: BluetoothGatt, displayName: String, bytes: ByteArray) {
        val raw = bytes.toString(Charsets.UTF_8).trim()
        val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return
        val step = obj["step"]?.jsonPrimitive?.contentOrNull ?: return
        val err = obj["err"]?.jsonPrimitive?.contentOrNull

        when (step) {
            "PAIRED_OK" -> {
                val devId = obj["device_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
                _state.value = BleProvisionState.PairedSuccess(devId, displayName)
                gatt.disconnect()
            }
            "WIFI_FAIL", "PAIR_FAIL" -> {
                _state.value = BleProvisionState.Error(err ?: step)
                gatt.disconnect()
            }
            else -> {
                _state.value = BleProvisionState.Progress(step)
            }
        }
    }

    fun resetState() {
        stopScan()
        disconnect()
        _state.value = BleProvisionState.Idle
    }

    fun disconnect() {
        runCatching {
            activeGatt?.disconnect()
            activeGatt?.close()
        }
        activeGatt = null
    }

    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
        val CHAR_CMD_UUID: UUID = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
        val CHAR_STATUS_UUID: UUID = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
