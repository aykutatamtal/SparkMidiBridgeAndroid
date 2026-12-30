package com.rpforge.sparkmidibridge

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.util.UUID

/**
 * Manages BLE discovery, GATT connection, and preset command transmission
 * for Positive Grid Spark amplifiers (Spark 40, Spark 2, Spark MINI, Spark GO).
 */
@SuppressLint("MissingPermission")
class SparkBleManager(
    private val context: Context,
    private val onStatusChanged: (SparkStatus, String) -> Unit,
    private val onLog: (String) -> Unit
) {
    enum class SparkStatus {
        DISCONNECTED,
        SCANNING,
        CONNECTING,
        ONLINE
    }

    companion object {
        val WRITE_UUID: UUID = UUID.fromString("0000ffc1-0000-1000-8000-00805f9b34fb")
        val NOTIFY_UUID: UUID = UUID.fromString("0000ffc2-0000-1000-8000-00805f9b34fb")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        val SPARK_MAC_PREFIXES = listOf("F7:EB:ED", "08:EB:ED")
        private const val SCAN_INTERVAL_MS = 5000L
        private const val SCAN_DURATION_MS = 4000L
    }

    private val handler = Handler(Looper.getMainLooper())
    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? get() = bluetoothManager.adapter
    private val scanner: BluetoothLeScanner? get() = bluetoothAdapter?.bluetoothLeScanner

    private var gatt: BluetoothGatt? = null
    private var writeCharacteristic: BluetoothGattCharacteristic? = null
    private var isScanning = false
    private var isRunning = false
    private var isConnectingOrConnected = false
    private var isGoOrMini = false
    private var detectedModelName = "SPARK"
    private var seq = 0
    private var maxWriteChunk = 20

    fun start() {
        if (isRunning) return
        isRunning = true
        scheduleNextScan(0L)
    }

    fun stop() {
        isRunning = false
        handler.removeCallbacksAndMessages(null)
        stopScan()
        disconnect()
    }

    private fun scheduleNextScan(delayMs: Long) {
        if (!isRunning) return
        handler.postDelayed({
            if (isRunning && !isConnectingOrConnected) {
                startScan()
            }
        }, delayMs)
    }

    private fun startScan() {
        val adapter = bluetoothAdapter
        val leScanner = scanner
        if (adapter == null || !adapter.isEnabled || leScanner == null) {
            onStatusChanged(SparkStatus.DISCONNECTED, "SPARK: BT OFF")
            scheduleNextScan(SCAN_INTERVAL_MS)
            return
        }

        if (isScanning) return
        isScanning = true
        onStatusChanged(SparkStatus.SCANNING, "SPARK: SCANNING")

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        try {
            leScanner.startScan(null, settings, scanCallback)
            handler.postDelayed({
                if (isScanning) {
                    stopScan()
                    if (!isConnectingOrConnected) {
                        onStatusChanged(SparkStatus.DISCONNECTED, "SPARK: DISCONNECTED")
                        scheduleNextScan(SCAN_INTERVAL_MS)
                    }
                }
            }, SCAN_DURATION_MS)
        } catch (e: Exception) {
            isScanning = false
            onLog("Spark scan error: ${e.message}")
            onStatusChanged(SparkStatus.DISCONNECTED, "SPARK: DISCONNECTED")
            scheduleNextScan(SCAN_INTERVAL_MS)
        }
    }

    private fun stopScan() {
        if (!isScanning) return
        isScanning = false
        try {
            scanner?.stopScan(scanCallback)
        } catch (_: Exception) {
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (!isRunning || isConnectingOrConnected) return
            val device = result.device ?: return
            val name = device.name ?: result.scanRecord?.deviceName ?: ""
            val addr = device.address?.uppercase() ?: ""

            val isSparkName = name.lowercase().contains("spark")
            val isSparkMac = SPARK_MAC_PREFIXES.any { addr.startsWith(it) }
            if (!isSparkName && !isSparkMac) return

            stopScan()
            isConnectingOrConnected = true

            val lower = name.lowercase()
            isGoOrMini = lower.contains("go") || lower.contains("mini")
            detectedModelName = when {
                lower.contains("go") -> "SPARK GO"
                lower.contains("mini") -> "SPARK MINI"
                lower.contains("2") -> "SPARK 2"
                else -> "SPARK 40"
            }

            onLog("Connecting to: ${name.ifEmpty { "Spark" }} ($addr)...")
            onStatusChanged(SparkStatus.CONNECTING, "$detectedModelName: CONNECTING")
            connectToDevice(device)
        }
    }

    private fun connectToDevice(device: BluetoothDevice) {
        try {
            gatt?.close()
            gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } catch (e: Exception) {
            isConnectingOrConnected = false
            onLog("Spark connect error: ${e.message}")
            onStatusChanged(SparkStatus.DISCONNECTED, "SPARK: DISCONNECTED")
            scheduleNextScan(3000L)
        }
    }

    private fun disconnect() {
        writeCharacteristic = null
        isConnectingOrConnected = false
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (_: Exception) {
        }
        gatt = null
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                seq = 0
                maxWriteChunk = 20
                if (!gatt.requestMtu(512)) {
                    gatt.discoverServices()
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                handler.post {
                    disconnect()
                    onStatusChanged(SparkStatus.DISCONNECTED, "SPARK: DISCONNECTED")
                    onLog("Spark disconnected.")
                    scheduleNextScan(2000L)
                }
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS && mtu > 23) {
                maxWriteChunk = mtu - 3
            }
            onLog("Spark MTU=$mtu (chunk=$maxWriteChunk)")
            gatt.discoverServices()
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                handler.post {
                    disconnect()
                    scheduleNextScan(3000L)
                }
                return
            }

            var foundWrite: BluetoothGattCharacteristic? = null
            var foundNotify: BluetoothGattCharacteristic? = null

            for (service in gatt.services) {
                for (char in service.characteristics) {
                    if (char.uuid == WRITE_UUID) foundWrite = char
                    if (char.uuid == NOTIFY_UUID) foundNotify = char
                }
            }

            if (foundWrite == null) {
                handler.post {
                    onLog("Spark write characteristic not found.")
                    disconnect()
                    scheduleNextScan(5000L)
                }
                return
            }

            writeCharacteristic = foundWrite
            onLog("Spark write props=${foundWrite.properties}")

            if (foundNotify != null) {
                gatt.setCharacteristicNotification(foundNotify, true)
                val cccd = foundNotify.getDescriptor(CCCD_UUID)
                if (cccd != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                    } else {
                        @Suppress("DEPRECATION")
                        cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        @Suppress("DEPRECATION")
                        gatt.writeDescriptor(cccd)
                    }
                }
            }

            handler.post {
                onStatusChanged(SparkStatus.ONLINE, "$detectedModelName: ONLINE")
                onLog("Connection established with $detectedModelName.")
            }
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                onLog("GATT write callback error: status=$status")
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            @Suppress("DEPRECATION")
            val data = characteristic.value ?: return
            val hex = data.joinToString(" ") { "%02X".format(it) }
            onLog("Spark RX: $hex")
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            val hex = value.joinToString(" ") { "%02X".format(it) }
            onLog("Spark RX: $hex")
        }
    }

    /**
     * Builds the Spark BLE packet with the 16-byte BLE header (including 9-zero padding)
     * and F0/F7 framing.
     */
    private fun buildSparkPacket(payload: ByteArray): ByteArray {
        seq = (seq + 1) % 255
        val msg = ByteArray(4 + payload.size)
        msg[0] = 0xF0.toByte()
        msg[1] = 0x01.toByte()
        msg[2] = seq.toByte()
        System.arraycopy(payload, 0, msg, 3, payload.size)
        msg[msg.size - 1] = 0xF7.toByte()

        val totalLen = (msg.size + 16).toByte()
        val header = byteArrayOf(
            0x01, 0xFE.toByte(), 0x00, 0x00, 0x53, 0xFE.toByte(), totalLen,
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00
        )
        return header + msg
    }

    fun sendPreset(presetIndex: Int) {
        val currentGatt = gatt
        val char = writeCharacteristic
        if (currentGatt == null || char == null) {
            onLog("Action: PRESET ${presetIndex + 1} -> Spark not connected")
            return
        }

        val dirByte: Byte = if (isGoOrMini) 0x00 else 0x15
        val payload = byteArrayOf(
            dirByte,
            0x01,
            0x38,
            0x00,
            0x00,
            presetIndex.toByte()
        )
        val packet = buildSparkPacket(payload)

        val writeType = if ((char.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        }

        val hex = packet.joinToString(" ") { "%02X".format(it) }
        onLog("TX (type=$writeType): $hex")

        try {
            var offset = 0
            var allOk = true
            while (offset < packet.size) {
                val end = minOf(offset + maxWriteChunk, packet.size)
                val chunk = packet.copyOfRange(offset, end)
                val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    currentGatt.writeCharacteristic(
                        char,
                        chunk,
                        writeType
                    ) == BluetoothGatt.GATT_SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    char.value = chunk
                    @Suppress("DEPRECATION")
                    char.writeType = writeType
                    @Suppress("DEPRECATION")
                    currentGatt.writeCharacteristic(char)
                }
                if (!ok) {
                    allOk = false
                    break
                }
                offset = end
                if (offset < packet.size) {
                    Thread.sleep(15)
                }
            }
            if (allOk) {
                onLog("Action: PRESET ${presetIndex + 1} -> Sent")
            } else {
                onLog("Send Error: GATT write returned false")
            }
        } catch (e: Exception) {
            onLog("Send Error: ${e.message}")
        }
    }
}
