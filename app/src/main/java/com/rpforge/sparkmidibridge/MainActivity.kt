package com.rpforge.sparkmidibridge

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private data class LearnSlot(
        val actionKey: String,
        val labelView: TextView,
        val button: Button,
        val defaultColorHex: String
    )

    private lateinit var midiSpinner: Spinner
    private lateinit var refreshBtn: Button
    private lateinit var pedalStatusLbl: TextView
    private lateinit var sparkStatusLbl: TextView
    private lateinit var looperStatusLbl: TextView
    private lateinit var saveBtn: Button
    private lateinit var logScroll: ScrollView
    private lateinit var logText: TextView

    private lateinit var learnSlots: List<LearnSlot>

    private lateinit var sparkManager: SparkBleManager
    private lateinit var midiManager: MidiBridgeManager

    private val midiMap = mutableMapOf<String, String>() // midiKey -> actionKey
    private var learnTarget: String? = null
    private var deviceList = listOf("Auto-detect")
    private var currentSpinnerSelection = "Auto-detect"

    companion object {
        private const val PREFS_NAME = "spark_config"
        private const val KEY_MIDI_MAP = "midi_map"

        private const val ACTION_LOOPER_REC_DUB = "LOOPER REC_DUB"
        private const val ACTION_LOOPER_PLAY_STOP = "LOOPER PLAY_STOP"
        private const val ACTION_LOOPER_UNDO_REDO = "LOOPER UNDO_REDO"
        private const val ACTION_LOOPER_CLEAR = "LOOPER CLEAR"
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val allGranted = results.values.all { it }
        if (allGranted) {
            startBridge()
        } else {
            appendLog("Bluetooth permissions are required to connect to Spark.")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        midiSpinner = findViewById(R.id.midiSpinner)
        refreshBtn = findViewById(R.id.refreshBtn)
        pedalStatusLbl = findViewById(R.id.pedalStatusLbl)
        sparkStatusLbl = findViewById(R.id.sparkStatusLbl)
        looperStatusLbl = findViewById(R.id.looperStatusLbl)
        saveBtn = findViewById(R.id.saveBtn)
        logScroll = findViewById(R.id.logScroll)
        logText = findViewById(R.id.logText)

        learnSlots = listOf(
            LearnSlot("PRESET 1", findViewById(R.id.presetLbl1), findViewById(R.id.learnBtn1), "#3498DB"),
            LearnSlot("PRESET 2", findViewById(R.id.presetLbl2), findViewById(R.id.learnBtn2), "#3498DB"),
            LearnSlot("PRESET 3", findViewById(R.id.presetLbl3), findViewById(R.id.learnBtn3), "#3498DB"),
            LearnSlot("PRESET 4", findViewById(R.id.presetLbl4), findViewById(R.id.learnBtn4), "#3498DB"),
            LearnSlot("PRESET 5", findViewById(R.id.presetLbl5), findViewById(R.id.learnBtn5), "#3498DB"),
            LearnSlot("PRESET 6", findViewById(R.id.presetLbl6), findViewById(R.id.learnBtn6), "#3498DB"),
            LearnSlot("PRESET 7", findViewById(R.id.presetLbl7), findViewById(R.id.learnBtn7), "#3498DB"),
            LearnSlot("PRESET 8", findViewById(R.id.presetLbl8), findViewById(R.id.learnBtn8), "#3498DB"),
            LearnSlot(ACTION_LOOPER_REC_DUB, findViewById(R.id.looperLblRecDub), findViewById(R.id.learnBtnRecDub), "#8E44AD"),
            LearnSlot(ACTION_LOOPER_PLAY_STOP, findViewById(R.id.looperLblPlayStop), findViewById(R.id.learnBtnPlayStop), "#8E44AD"),
            LearnSlot(ACTION_LOOPER_UNDO_REDO, findViewById(R.id.looperLblUndoRedo), findViewById(R.id.learnBtnUndoRedo), "#8E44AD"),
            LearnSlot(ACTION_LOOPER_CLEAR, findViewById(R.id.looperLblClear), findViewById(R.id.learnBtnClear), "#8E44AD")
        )

        loadConfig()
        refreshUiLabels()

        sparkManager = SparkBleManager(
            context = this,
            onStatusChanged = { status, text ->
                runOnUiThread {
                    sparkStatusLbl.text = text
                    sparkStatusLbl.setTextColor(
                        when (status) {
                            SparkBleManager.SparkStatus.ONLINE -> Color.parseColor("#27AE60")
                            SparkBleManager.SparkStatus.SCANNING,
                            SparkBleManager.SparkStatus.CONNECTING -> Color.parseColor("#F39C12")
                            SparkBleManager.SparkStatus.DISCONNECTED -> Color.parseColor("#C0392B")
                        }
                    )
                }
            },
            onLooperStateChanged = { state ->
                runOnUiThread {
                    val (label, color) = when (state) {
                        SparkBleManager.LooperState.EMPTY -> "LOOP: EMPTY" to "#7F8C8D"
                        SparkBleManager.LooperState.COUNT_IN -> "LOOP: COUNT" to "#F39C12"
                        SparkBleManager.LooperState.RECORDING -> "LOOP: REC" to "#C0392B"
                        SparkBleManager.LooperState.DUBBING -> "LOOP: DUB" to "#8E44AD"
                        SparkBleManager.LooperState.PLAYING -> "LOOP: PLAY" to "#27AE60"
                        SparkBleManager.LooperState.STOPPED -> "LOOP: STOP" to "#2C3E50"
                    }
                    looperStatusLbl.text = label
                    looperStatusLbl.setTextColor(Color.parseColor(color))
                }
            },
            onLog = { msg -> appendLog(msg) }
        )

        midiManager = MidiBridgeManager(
            context = this,
            onDevicesChanged = { devices ->
                runOnUiThread {
                    if (devices == deviceList) return@runOnUiThread
                    deviceList = devices
                    val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, devices)
                    adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
                    midiSpinner.adapter = adapter
                    val idx = devices.indexOf(currentSpinnerSelection)
                    if (idx >= 0) {
                        midiSpinner.setSelection(idx, false)
                    }
                }
            },
            onPedalStatusChanged = { linked, text ->
                runOnUiThread {
                    pedalStatusLbl.text = text
                    pedalStatusLbl.setTextColor(
                        if (linked) Color.parseColor("#27AE60") else Color.parseColor("#C0392B")
                    )
                }
            },
            onMidiMessage = { midiKey -> runOnUiThread { processMidiInput(midiKey) } },
            onLog = { msg -> appendLog(msg) }
        )

        midiSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                if (pos < 0 || pos >= deviceList.size) return
                val chosen = deviceList[pos]
                if (chosen == currentSpinnerSelection) return
                currentSpinnerSelection = chosen
                midiManager.setSelectedDevice(chosen)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        refreshBtn.setOnClickListener {
            appendLog("Refreshing MIDI devices...")
            midiManager.refreshDevices()
        }

        learnSlots.forEach { slot ->
            slot.button.setOnClickListener { startLearn(slot) }
        }

        saveBtn.setOnClickListener { saveConfig() }

        ensurePermissionsAndStart()
    }

    override fun onDestroy() {
        super.onDestroy()
        sparkManager.stop()
        midiManager.stop()
    }

    private fun ensurePermissionsAndStart() {
        val needed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT
            )
        } else {
            arrayOf(
                Manifest.permission.BLUETOOTH,
                Manifest.permission.BLUETOOTH_ADMIN,
                Manifest.permission.ACCESS_FINE_LOCATION
            )
        }

        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            startBridge()
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun startBridge() {
        try {
            sparkManager.start()
        } catch (e: Exception) {
            appendLog("Spark start error: ${e.message}")
        }
        try {
            midiManager.start()
        } catch (e: Exception) {
            appendLog("MIDI start error: ${e.message}")
        }
    }

    private fun startLearn(slot: LearnSlot) {
        if (learnTarget == slot.actionKey) {
            learnTarget = null
            resetLearnButtons()
            appendLog("Learn cancelled.")
            return
        }
        learnTarget = slot.actionKey
        resetLearnButtons()
        slot.button.text = "CANCEL"
        slot.button.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#E67E22"))
        appendLog("Press a pedal button to learn ${slot.actionKey}...")
    }

    private fun resetLearnButtons() {
        learnSlots.forEach { slot ->
            slot.button.text = "LEARN"
            slot.button.backgroundTintList = ColorStateList.valueOf(Color.parseColor(slot.defaultColorHex))
        }
    }

    private fun processMidiInput(midiKey: String) {
        val target = learnTarget
        if (target != null) {
            midiMap.entries.removeIf { it.value == target }
            midiMap[midiKey] = target
            appendLog("Learned: $midiKey -> $target")
            learnTarget = null
            resetLearnButtons()
            refreshUiLabels()
            return
        }

        val action = midiMap[midiKey] ?: return
        when {
            action.startsWith("PRESET ") -> {
                val presetIdx = action.removePrefix("PRESET ").toIntOrNull()?.minus(1)
                if (presetIdx != null && presetIdx in 0..7) {
                    sparkManager.sendPreset(presetIdx)
                }
            }
            action == ACTION_LOOPER_REC_DUB -> sparkManager.triggerLooperRecDub()
            action == ACTION_LOOPER_PLAY_STOP -> sparkManager.triggerLooperPlayStop()
            action == ACTION_LOOPER_UNDO_REDO -> sparkManager.triggerLooperUndoRedo()
            action == ACTION_LOOPER_CLEAR -> sparkManager.triggerLooperClear()
        }
    }

    private fun refreshUiLabels() {
        for (slot in learnSlots) {
            val mapped = midiMap.entries.filter { it.value == slot.actionKey }.map { it.key }
            slot.labelView.text = if (mapped.isEmpty()) "Not set" else mapped.joinToString(", ")
        }
    }

    private fun loadConfig() {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val raw = prefs.getString(KEY_MIDI_MAP, null) ?: return
        try {
            val obj = JSONObject(raw)
            midiMap.clear()
            for (key in obj.keys()) {
                midiMap[key] = obj.getString(key)
            }
        } catch (_: Exception) {
        }
    }

    private fun saveConfig() {
        val obj = JSONObject()
        for ((k, v) in midiMap) {
            obj.put(k, v)
        }
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .edit()
            .putString(KEY_MIDI_MAP, obj.toString())
            .apply()
        Toast.makeText(this, "Saved!", Toast.LENGTH_SHORT).show()
        appendLog("Configuration saved.")
    }

    private fun appendLog(msg: String) {
        runOnUiThread {
            logText.append("$msg\n")
            logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
        }
    }
}
