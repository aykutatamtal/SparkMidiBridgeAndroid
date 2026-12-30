package com.rpforge.sparkmidibridge

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.media.midi.MidiDevice
import android.media.midi.MidiDeviceInfo
import android.media.midi.MidiManager
import android.media.midi.MidiOutputPort
import android.media.midi.MidiReceiver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid

/**
 * Discovers USB and Bluetooth (BLE) MIDI input devices on Android via MidiManager,
 * opens BLE MIDI devices via openBluetoothDevice, and forwards normalized MIDI messages.
 */
@SuppressLint("MissingPermission")
class MidiBridgeManager(
    private val context: Context,
    private val onDevicesChanged: (List<String>) -> Unit,
    private val onPedalStatusChanged: (Boolean, String) -> Unit,
    private val onMidiMessage: (String) -> Unit,
    private val onLog: (String) -> Unit
) {
    companion object {
        val BLE_MIDI_SERVICE_UUID: ParcelUuid =
            ParcelUuid.fromString("03B80E5A-EDE8-4B33-A751-6CE34EC4C700")
        private val KNOWN_PEDAL_KEYWORDS = listOf(
            "chocolate", "footctrl", "mvave", "m-vave", "cuvave"
        )
        private const val BLE_SCAN_DURATION_MS = 6000L
    }

    private val handler = Handler(Looper.getMainLooper())
    private val midiManager: MidiManager? =
        context.getSystemService(Context.MIDI_SERVICE) as? MidiManager
    private val bluetoothManager: BluetoothManager? =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter?
        get() = bluetoothManager?.adapter
    private val bleScanner: BluetoothLeScanner?
        get() = bluetoothAdapter?.bluetoothLeScanner

    private val availableDevices = mutableMapOf<String, MidiDeviceInfo>()
    private val discoveredBleDevices = mutableMapOf<String, BluetoothDevice>() // address -> device
    private val openingBleAddresses = mutableSetOf<String>()

    private var selectedDeviceLabel: String = "Auto-detect"
    private var activeDeviceLabel: String? = null
    private var openDevice: MidiDevice? = null
    private var openPort: MidiOutputPort? = null
    private var isStarted = false
    private var isBleScanning = false

    private val receiver = object : MidiReceiver() {
        override fun onSend(msg: ByteArray, offset: Int, count: Int, timestamp: Long) {
            if (count <= 0) return
            val status = msg[offset].toInt() and 0xFF
            if (status >= 0xF8) return

            val type = status and 0xF0
            val channel = (status and 0x0F) + 1
            val data1 = if (count > 1) msg[offset + 1].toInt() and 0x7F else 0
            val data2 = if (count > 2) msg[offset + 2].toInt() and 0x7F else 0

            val key = when (type) {
                0xC0 -> "CH$channel PC $data1"
                0xB0 -> "CH$channel CC $data1 ($data2)"
                0x90 -> {
                    if (data2 == 0) return
                    "CH$channel NOTE $data1"
                }
                0x80 -> return
                else -> "RAW ${status.toString(16).uppercase()}:$data1:$data2"
            }

            handler.post {
                onMidiMessage(key)
            }
        }
    }

    private val deviceCallback = object : MidiManager.DeviceCallback() {
        override fun onDeviceAdded(device: MidiDeviceInfo) {
            refreshSystemMidiDevices()
        }

        override fun onDeviceRemoved(device: MidiDeviceInfo) {
            refreshSystemMidiDevices()
        }
    }

    fun start() {
        if (isStarted) return
        val mgr = midiManager
        if (mgr == null) {
            onLog("Android MIDI service not supported on this device.")
            onPedalStatusChanged(false, "PEDAL: UNSUPPORTED")
            return
        }
        isStarted = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            mgr.registerDeviceCallback(
                MidiManager.TRANSPORT_MIDI_BYTE_STREAM,
                { r -> handler.post(r) },
                deviceCallback
            )
        } else {
            @Suppress("DEPRECATION")
            mgr.registerDeviceCallback(deviceCallback, handler)
        }
        refreshDevices()
    }

    fun stop() {
        if (!isStarted) return
        isStarted = false
        stopBleMidiScan()
        try {
            midiManager?.unregisterDeviceCallback(deviceCallback)
        } catch (_: Exception) {
        }
        closeCurrentPort()
    }

    fun setSelectedDevice(label: String) {
        if (label == selectedDeviceLabel && openPort != null) return
        selectedDeviceLabel = label
        closeCurrentPort()
        connectMatchingDevice()
    }

    fun refreshDevices() {
        refreshSystemMidiDevices()
        if (openPort == null && openingBleAddresses.isEmpty()) {
            tryBondedBleMidiDevices()
            if (openPort == null && openingBleAddresses.isEmpty()) {
                // Delay BLE MIDI scan slightly so it doesn't collide with Spark BLE scan at startup
                handler.postDelayed({
                    if (isStarted && openPort == null && openingBleAddresses.isEmpty()) {
                        startBleMidiScan()
                    }
                }, 4500L)
            }
        }
    }

    private fun refreshSystemMidiDevices() {
        val mgr = midiManager ?: return
        availableDevices.clear()

        val infos: Collection<MidiDeviceInfo> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            mgr.getDevicesForTransport(MidiManager.TRANSPORT_MIDI_BYTE_STREAM)
        } else {
            @Suppress("DEPRECATION")
            mgr.devices.toList()
        }

        for (info in infos) {
            if (info.outputPortCount <= 0) continue
            val props = info.properties
            val name = props.getString(MidiDeviceInfo.PROPERTY_NAME)
                ?: props.getString(MidiDeviceInfo.PROPERTY_PRODUCT)
                ?: "MIDI Device ${info.id}"

            val prefix = when (info.type) {
                MidiDeviceInfo.TYPE_USB -> "[USB]"
                MidiDeviceInfo.TYPE_BLUETOOTH -> "[BLE]"
                else -> "[MIDI]"
            }
            val label = "$prefix $name"
            availableDevices[label] = info
        }

        val list = listOf("Auto-detect") + availableDevices.keys.toList()
        onDevicesChanged(list)

        if (activeDeviceLabel != null && !availableDevices.containsKey(activeDeviceLabel)) {
            onLog("MIDI device disconnected: $activeDeviceLabel")
            closeCurrentPort()
        }

        if (openPort == null && openingBleAddresses.isEmpty()) {
            connectMatchingDevice()
        }
    }

    private fun tryBondedBleMidiDevices() {
        val adapter = bluetoothAdapter ?: return
        if (!adapter.isEnabled) return
        try {
            val bonded = adapter.bondedDevices ?: return
            for (btDevice in bonded) {
                val name = btDevice.name ?: continue
                val lower = name.lowercase()
                if (KNOWN_PEDAL_KEYWORDS.any { lower.contains(it) }) {
                    val addr = btDevice.address ?: continue
                    if (!openingBleAddresses.contains(addr) && openPort == null) {
                        discoveredBleDevices[addr] = btDevice
                        onLog("Found paired pedal: $name ($addr)")
                        openBleMidiDevice(btDevice)
                        break
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun startBleMidiScan() {
        val adapter = bluetoothAdapter
        val scanner = bleScanner
        if (adapter == null || !adapter.isEnabled || scanner == null) return
        if (isBleScanning) return

        isBleScanning = true
        onLog("Scanning for BLE MIDI pedals...")

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        // Scan without restrictive filter so pedals that omit UUID in primary adv packet still match
        try {
            scanner.startScan(emptyList<ScanFilter>(), settings, bleScanCallback)
            handler.postDelayed({
                stopBleMidiScan()
            }, BLE_SCAN_DURATION_MS)
        } catch (e: Exception) {
            isBleScanning = false
            onLog("BLE MIDI scan error: ${e.message}")
        }
    }

    private fun stopBleMidiScan() {
        if (!isBleScanning) return
        isBleScanning = false
        try {
            bleScanner?.stopScan(bleScanCallback)
        } catch (_: Exception) {
        }
    }

    private val bleScanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (!isStarted || openPort != null) return
            val btDevice = result.device ?: return
            val addr = btDevice.address ?: return
            if (openingBleAddresses.contains(addr)) return

            val serviceUuids = result.scanRecord?.serviceUuids.orEmpty()
            val hasMidiService = serviceUuids.any { it == BLE_MIDI_SERVICE_UUID }
            val name = btDevice.name ?: result.scanRecord?.deviceName ?: ""
            val lower = name.lowercase()
            val matchesName = KNOWN_PEDAL_KEYWORDS.any { lower.contains(it) }

            if (!hasMidiService && !matchesName) return

            stopBleMidiScan()
            discoveredBleDevices[addr] = btDevice
            onLog("Found BLE MIDI pedal: ${name.ifEmpty { addr }}")
            openBleMidiDevice(btDevice)
        }
    }

    private fun openBleMidiDevice(btDevice: BluetoothDevice) {
        val mgr = midiManager ?: return
        val addr = btDevice.address ?: return
        if (openingBleAddresses.contains(addr) || openPort != null) return
        openingBleAddresses.add(addr)

        val label = "[BLE] ${btDevice.name ?: addr}"
        onLog("Opening BLE MIDI: $label...")

        try {
            mgr.openBluetoothDevice(btDevice, { device ->
                openingBleAddresses.remove(addr)
                if (device == null) {
                    onLog("Could not open BLE MIDI: $label")
                    return@openBluetoothDevice
                }
                val port = device.openOutputPort(0)
                if (port == null) {
                    device.close()
                    onLog("No MIDI output port on: $label")
                    return@openBluetoothDevice
                }

                closeCurrentPort()
                openDevice = device
                openPort = port
                activeDeviceLabel = label
                port.connect(receiver)

                onLog("Linked $label")
                onPedalStatusChanged(true, "PEDAL: LINKED")
                refreshSystemMidiDevices()
            }, handler)
        } catch (e: Exception) {
            openingBleAddresses.remove(addr)
            onLog("BLE MIDI open error: ${e.message}")
        }
    }

    private fun connectMatchingDevice() {
        val targetEntry = if (selectedDeviceLabel == "Auto-detect") {
            availableDevices.entries.firstOrNull()
        } else {
            availableDevices.entries.firstOrNull { it.key == selectedDeviceLabel }
        }

        if (targetEntry == null) {
            onPedalStatusChanged(false, "PEDAL: DISCONNECTED")
            return
        }

        val (label, info) = targetEntry
        val mgr = midiManager ?: return

        try {
            mgr.openDevice(info, { device ->
                if (device == null) {
                    onLog("Failed to open MIDI device: $label")
                    onPedalStatusChanged(false, "PEDAL: DISCONNECTED")
                    return@openDevice
                }

                val port = device.openOutputPort(0)
                if (port == null) {
                    device.close()
                    onLog("Failed to open MIDI port 0 on: $label")
                    onPedalStatusChanged(false, "PEDAL: DISCONNECTED")
                    return@openDevice
                }

                closeCurrentPort()
                openDevice = device
                openPort = port
                activeDeviceLabel = label
                port.connect(receiver)

                onLog("Linked $label")
                onPedalStatusChanged(true, "PEDAL: LINKED")
            }, handler)
        } catch (e: Exception) {
            onLog("MIDI open error: ${e.message}")
            onPedalStatusChanged(false, "PEDAL: DISCONNECTED")
        }
    }

    private fun closeCurrentPort() {
        try {
            openPort?.disconnect(receiver)
            openPort?.close()
        } catch (_: Exception) {
        }
        try {
            openDevice?.close()
        } catch (_: Exception) {
        }
        openPort = null
        openDevice = null
        activeDeviceLabel = null
        onPedalStatusChanged(false, "PEDAL: DISCONNECTED")
    }
}
