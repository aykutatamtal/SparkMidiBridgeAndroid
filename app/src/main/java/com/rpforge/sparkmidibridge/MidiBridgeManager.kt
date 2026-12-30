package com.rpforge.sparkmidibridge

import android.content.Context
import android.media.midi.MidiDevice
import android.media.midi.MidiDeviceInfo
import android.media.midi.MidiManager
import android.media.midi.MidiOutputPort
import android.media.midi.MidiReceiver
import android.os.Build
import android.os.Handler
import android.os.Looper

/**
 * Discovers USB and Bluetooth MIDI input devices on Android via MidiManager,
 * opens their output ports, and forwards normalized MIDI messages to the bridge.
 */
class MidiBridgeManager(
    private val context: Context,
    private val onDevicesChanged: (List<String>) -> Unit,
    private val onPedalStatusChanged: (Boolean, String) -> Unit,
    private val onMidiMessage: (String) -> Unit,
    private val onLog: (String) -> Unit
) {
    private val handler = Handler(Looper.getMainLooper())
    private val midiManager: MidiManager? =
        context.getSystemService(Context.MIDI_SERVICE) as? MidiManager

    private val availableDevices = mutableMapOf<String, MidiDeviceInfo>()
    private var selectedDeviceLabel: String = "Auto-detect"
    private var activeDeviceLabel: String? = null
    private var openDevice: MidiDevice? = null
    private var openPort: MidiOutputPort? = null
    private var isStarted = false

    private val receiver = object : MidiReceiver() {
        override fun onSend(msg: ByteArray, offset: Int, count: Int, timestamp: Long) {
            if (count <= 0) return
            val status = msg[offset].toInt() and 0xFF
            // Ignore MIDI clock / active sensing / system real-time messages
            if (status >= 0xF8) return

            val type = status and 0xF0
            val channel = (status and 0x0F) + 1
            val data1 = if (count > 1) msg[offset + 1].toInt() and 0x7F else 0
            val data2 = if (count > 2) msg[offset + 2].toInt() and 0x7F else 0

            val key = when (type) {
                0xC0 -> "CH$channel PC $data1"
                0xB0 -> {
                    // Ignore CC release (value 0) if it's a momentary switch, or keep exact value
                    "CH$channel CC $data1 ($data2)"
                }
                0x90 -> {
                    if (data2 == 0) return // Note-on with velocity 0 is Note-off
                    "CH$channel NOTE $data1"
                }
                0x80 -> return // Ignore Note-off
                else -> "RAW ${status.toString(16).uppercase()}:$data1:$data2"
            }

            handler.post {
                onMidiMessage(key)
            }
        }
    }

    private val deviceCallback = object : MidiManager.DeviceCallback() {
        override fun onDeviceAdded(device: MidiDeviceInfo) {
            refreshDevices()
        }

        override fun onDeviceRemoved(device: MidiDeviceInfo) {
            refreshDevices()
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
        try {
            midiManager?.unregisterDeviceCallback(deviceCallback)
        } catch (_: Exception) {
        }
        closeCurrentPort()
    }

    fun setSelectedDevice(label: String) {
        selectedDeviceLabel = label
        closeCurrentPort()
        connectMatchingDevice()
    }

    fun refreshDevices() {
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

        if (openPort == null) {
            connectMatchingDevice()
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
