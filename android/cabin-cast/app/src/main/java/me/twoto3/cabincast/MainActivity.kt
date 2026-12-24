package me.twoto3.cabincast

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import me.twoto3.cabincast.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private val handler = Handler(Looper.getMainLooper())
    private var pendingStart = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        if (pendingStart) launchCapture()
    }

    private val captureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        pendingStart = false
        if (result.resultCode != RESULT_OK || result.data == null) {
            binding.status.text = "Screen capture was not allowed. Casting did not start."
            return@registerForActivityResult
        }
        val intent = Intent(this, CastForegroundService::class.java)
            .setAction(CastForegroundService.ACTION_START)
            .putExtra(CastForegroundService.EXTRA_RESULT_CODE, result.resultCode)
            .putExtra(CastForegroundService.EXTRA_RESULT_DATA, result.data)
        ContextCompat.startForegroundService(this, intent)
        binding.cast.text = "Stop Casting"
        refresh()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.viewerUrl.text = BuildConfig.VIEWER_URL
        binding.hotspot.setOnClickListener { openHotspotSettings() }
        binding.cast.setOnClickListener {
            if (CastForegroundService.running) stopCasting() else requestStart()
        }
        refresh()
    }

    override fun onResume() {
        super.onResume()
        handler.post(ticker)
    }

    override fun onPause() {
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 700)
        }
    }

    private fun requestStart() {
        pendingStart = true
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed += Manifest.permission.RECORD_AUDIO
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed += Manifest.permission.POST_NOTIFICATIONS
        }
        if (needed.isNotEmpty()) permissionLauncher.launch(needed.toTypedArray()) else launchCapture()
    }

    private fun launchCapture() {
        val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        captureLauncher.launch(mgr.createScreenCaptureIntent())
    }

    private fun stopCasting() {
        startService(Intent(this, CastForegroundService::class.java).setAction(CastForegroundService.ACTION_STOP))
        binding.cast.text = "Start Casting"
        refresh()
    }

    private fun openHotspotSettings() {
        val intent = Intent("android.settings.TETHER_SETTINGS")
        try {
            startActivity(intent)
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS))
        }
    }

    private fun refresh() {
        val ip = HotspotAddress.findIpv4()
        binding.status.text = CastForegroundService.statusText
        binding.code.text = if (CastForegroundService.running) CastForegroundService.sessionCode else "----"
        binding.localUrl.text = when {
            CastForegroundService.running && CastForegroundService.localUrl.isNotBlank() -> CastForegroundService.localUrl
            ip != null -> "http://$ip:${BuildConfig.LOCAL_PORT}"
            else -> "Turn on the hotspot to show this address."
        }
        binding.cast.text = if (CastForegroundService.running) "Stop Casting" else "Start Casting"
    }
}
