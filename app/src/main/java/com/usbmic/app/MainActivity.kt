package com.usbmic.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.ProgressBar
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.switchmaterial.SwitchMaterial

class MainActivity : AppCompatActivity() {

    private lateinit var btnPower: MaterialButton
    private lateinit var btnMute: MaterialButton
    private lateinit var tvStatus: TextView
    private lateinit var tvDiag: TextView
    private lateinit var tvError: TextView
    private lateinit var tvGainValue: TextView
    private lateinit var seekGain: SeekBar
    private lateinit var pbLevel: ProgressBar
    private lateinit var rgSource: RadioGroup
    private lateinit var switchKeepAdb: SwitchMaterial

    private var selectedGainDb: Float = 0f
    private var selectedSource: UsbMicService.MicSource = UsbMicService.MicSource.VOICE

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants[Manifest.permission.RECORD_AUDIO] == true) {
            startMicService()
        } else {
            tvError.visibility = View.VISIBLE
            tvError.text = "Нужно разрешение на использование микрофона"
        }
    }

    private val stateListener: (UsbMicService.MicState) -> Unit = { state ->
        runOnUiThread { renderState(state) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        btnPower = findViewById(R.id.btnPower)
        btnMute = findViewById(R.id.btnMute)
        tvStatus = findViewById(R.id.tvStatus)
        tvDiag = findViewById(R.id.tvDiag)
        tvError = findViewById(R.id.tvError)
        tvGainValue = findViewById(R.id.tvGainValue)
        seekGain = findViewById(R.id.seekGain)
        pbLevel = findViewById(R.id.pbLevel)
        rgSource = findViewById(R.id.rgSource)
        switchKeepAdb = findViewById(R.id.switchKeepAdb)

        // Gain slider: 0..36 -> -12 dB .. +24 dB
        seekGain.max = 36
        seekGain.progress = 12
        updateGainLabel(0f)

        seekGain.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                selectedGainDb = (progress - 12).toFloat()
                updateGainLabel(selectedGainDb)
                if (fromUser && UsbMicService.currentState.isRunning) {
                    sendConfigUpdate()
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        rgSource.setOnCheckedChangeListener { _, checkedId ->
            selectedSource = when (checkedId) {
                R.id.rbStandard -> UsbMicService.MicSource.STANDARD
                R.id.rbRaw -> UsbMicService.MicSource.RAW
                else -> UsbMicService.MicSource.VOICE
            }
            if (UsbMicService.currentState.isRunning) {
                sendConfigUpdate()
            }
        }

        btnPower.setOnClickListener {
            val state = UsbMicService.currentState
            if (state.isRunning || state.isStarting) {
                val intent = Intent(this, UsbMicService::class.java).setAction(UsbMicService.ACTION_STOP)
                startService(intent)
            } else {
                ensurePermissionsAndStart()
            }
        }

        btnMute.setOnClickListener {
            if (UsbMicService.currentState.isRunning) {
                val intent = Intent(this, UsbMicService::class.java).setAction(UsbMicService.ACTION_TOGGLE_MUTE)
                startService(intent)
            }
        }

        runDiagnostics()
    }

    override fun onStart() {
        super.onStart()
        UsbMicService.addListener(stateListener)
    }

    override fun onStop() {
        super.onStop()
        UsbMicService.removeListener(stateListener)
    }

    private fun runDiagnostics() {
        tvDiag.text = "Проверка Root и USB Audio 2.0..."
        Thread {
            val diag = UsbGadgetManager.checkDiagnostics()
            val text = buildString {
                append("Root: ").append(if (diag.hasRoot) "OK" else "НЕТ")
                append("  •  UAC2: ").append(if (diag.hasUac2) "Поддерживается" else "Нет в ядре")
                if (diag.udcName.isNotEmpty()) {
                    append("\nUSB контроллер: ").append(diag.udcName)
                }
            }
            runOnUiThread { tvDiag.text = text }
        }.start()
    }

    private fun ensurePermissionsAndStart() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            permLauncher.launch(needed.toTypedArray())
        } else {
            startMicService()
        }
    }

    private fun startMicService() {
        val intent = Intent(this, UsbMicService::class.java).apply {
            action = UsbMicService.ACTION_START
            putExtra(UsbMicService.EXTRA_GAIN_DB, selectedGainDb)
            putExtra(UsbMicService.EXTRA_SOURCE, selectedSource.name)
            putExtra(UsbMicService.EXTRA_KEEP_ADB, switchKeepAdb.isChecked)
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun sendConfigUpdate() {
        val intent = Intent(this, UsbMicService::class.java).apply {
            action = UsbMicService.ACTION_UPDATE_CONFIG
            putExtra(UsbMicService.EXTRA_GAIN_DB, selectedGainDb)
            putExtra(UsbMicService.EXTRA_SOURCE, selectedSource.name)
        }
        startService(intent)
    }

    private fun updateGainLabel(db: Float) {
        val sign = if (db > 0) "+" else ""
        tvGainValue.text = "${sign}${db.toInt()} дБ"
    }

    private fun renderState(state: UsbMicService.MicState) {
        tvStatus.text = state.statusText
        pbLevel.progress = state.levelPercent

        if (state.errorText.isNullOrBlank()) {
            tvError.visibility = View.GONE
        } else {
            tvError.visibility = View.VISIBLE
            tvError.text = state.errorText
        }

        val active = state.isRunning || state.isStarting
        btnPower.text = when {
            state.isStarting -> "ЗАПУСК..."
            state.isRunning -> "ВЫКЛЮЧИТЬ"
            else -> "ВКЛЮЧИТЬ МИКРОФОН"
        }
        val powerColor = if (active) R.color.accent_red else R.color.accent_green
        btnPower.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, powerColor))

        btnMute.isEnabled = state.isRunning
        btnMute.alpha = if (state.isRunning) 1.0f else 0.4f
        btnMute.text = if (state.isMuted) "МИКРОФОН ЗАГЛУШЁН (MUTE)" else "ЗАГЛУШИТЬ (MUTE)"
        val muteColor = if (state.isMuted) R.color.accent_amber else R.color.card_surface_light
        btnMute.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, muteColor))

        switchKeepAdb.isEnabled = !active
    }
}
