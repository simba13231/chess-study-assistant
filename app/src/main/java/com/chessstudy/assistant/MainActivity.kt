package com.chessstudy.assistant

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var txtStatus: TextView
    private lateinit var btnSide: Button
    private lateinit var btnFlip: Button
    private lateinit var switchScan: SwitchCompat
    private var updatingSwitch = false

    private val projectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK && result.data != null) {
                val intent = Intent(this, CaptureService::class.java).apply {
                    action = CaptureService.ACTION_START
                    putExtra(CaptureService.EXTRA_RESULT_CODE, result.resultCode)
                    putExtra(CaptureService.EXTRA_DATA, result.data)
                }
                ContextCompat.startForegroundService(this, intent)
                txtStatus.text = "Status: starting capture..."
            } else {
                txtStatus.text = "Status: screen capture was not allowed"
            }
        }

    private val notifPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* optional */ }

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val s = intent?.getStringExtra(CaptureService.EXTRA_STATUS) ?: return
            txtStatus.text = s
            syncSwitch()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        txtStatus = findViewById(R.id.txtStatus)
        btnSide = findViewById(R.id.btnSide)
        btnFlip = findViewById(R.id.btnFlip)
        switchScan = findViewById(R.id.switchScan)

        val prefs = getSharedPreferences("chess_assistant_prefs", MODE_PRIVATE)
        OverlayState.whiteToMove = prefs.getBoolean("white", true)
        OverlayState.flipped = prefs.getBoolean("flipped", false)
        OverlayState.scanningOn = prefs.getBoolean("scan_on", true)
        updateSideButton()
        updateFlipButton()
        syncSwitch()

        switchScan.setOnCheckedChangeListener { _, checked ->
            if (updatingSwitch) return@setOnCheckedChangeListener
            OverlayState.scanningOn = checked
            getSharedPreferences("chess_assistant_prefs", MODE_PRIVATE)
                .edit().putBoolean("scan_on", checked).apply()
            val i = Intent(this, CaptureService::class.java).apply {
                action = CaptureService.ACTION_SET_SCAN
                putExtra(CaptureService.EXTRA_SCAN, checked)
            }
            startService(i)
            txtStatus.text = if (checked) "Status: scanning every 3 seconds" else "Status: scanning off"
        }

        findViewById<Button>(R.id.btnOverlay).setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                val i = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                startActivity(i)
            } else {
                Toast.makeText(this, "Overlay permission already allowed", Toast.LENGTH_SHORT).show()
            }
        }

        findViewById<Button>(R.id.btnStart).setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "Allow the floating overlay first (step 1)", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            // Kill any earlier run first, so only one capture session and one overlay exist.
            stopService(Intent(this, CaptureService::class.java))
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projectionLauncher.launch(mpm.createScreenCaptureIntent())
        }

        findViewById<Button>(R.id.btnStop).setOnClickListener {
            val i = Intent(this, CaptureService::class.java).setAction(CaptureService.ACTION_STOP)
            startService(i)
            txtStatus.text = "Status: stopped"
        }

        btnSide.setOnClickListener {
            val next = !OverlayState.whiteToMove
            OverlayState.whiteToMove = next
            getSharedPreferences("chess_assistant_prefs", MODE_PRIVATE).edit().putBoolean("white", next).apply()
            updateSideButton()
            val i = Intent(this, CaptureService::class.java).apply {
                action = CaptureService.ACTION_SET_SIDE
                putExtra(CaptureService.EXTRA_WHITE, next)
            }
            startService(i)
        }

        btnFlip.setOnClickListener {
            val next = !OverlayState.flipped
            OverlayState.flipped = next
            getSharedPreferences("chess_assistant_prefs", MODE_PRIVATE).edit().putBoolean("flipped", next).apply()
            updateFlipButton()
            val i = Intent(this, CaptureService::class.java).apply {
                action = CaptureService.ACTION_SET_FLIP
                putExtra(CaptureService.EXTRA_FLIP, next)
            }
            startService(i)
        }

        findViewById<Button>(R.id.btnAnalyze).setOnClickListener {
            val i = Intent(this, CaptureService::class.java).setAction(CaptureService.ACTION_SCAN)
            startService(i)
        }
    }

    private fun syncSwitch() {
        updatingSwitch = true
        switchScan.isChecked = OverlayState.scanningOn
        updatingSwitch = false
    }

    private fun updateSideButton() {
        btnSide.text = if (OverlayState.whiteToMove) "Side to move: White" else "Side to move: Black"
    }

    private fun updateFlipButton() {
        btnFlip.text = if (OverlayState.flipped) "Board: Black at bottom" else "Board: White at bottom"
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(CaptureService.ACTION_STATUS)
        ContextCompat.registerReceiver(this, statusReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onResume() {
        super.onResume()
        syncSwitch()
    }

    override fun onStop() {
        try {
            unregisterReceiver(statusReceiver)
        } catch (e: Exception) {
        }
        super.onStop()
    }
}
