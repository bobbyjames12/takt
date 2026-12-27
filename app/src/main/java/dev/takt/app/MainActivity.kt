package dev.takt.app

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import dev.takt.app.ui.TaktApp
import dev.takt.app.ui.TaktViewModel
import dev.takt.app.ui.theme.TaktColors
import dev.takt.app.ui.theme.TaktTheme

class MainActivity : ComponentActivity() {

    private val viewModel: TaktViewModel by viewModels()

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results.values.any { it }) {
            viewModel.ensureBackgroundSyncStarted()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        if (savedInstanceState == null) {
            requestWearablePermissions()
        }
        setContent {
            TaktTheme {
                // Full edge-to-edge pure OLED canvas so atmospheric top washes bleed behind status bar
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(TaktColors.Background)
                ) {
                    TaktApp(vm = viewModel)
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        viewModel.refreshCurrentDate()
        (application as TaktApplication).whoopClient.setRealtimeHrDemand("ui", true)
        viewModel.ensureBackgroundSyncStarted()
    }

    override fun onStop() {
        (application as TaktApplication).whoopClient.setRealtimeHrDemand("ui", false)
        super.onStop()
    }

    private fun requestWearablePermissions() {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms.add(Manifest.permission.BLUETOOTH_SCAN)
            perms.add(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            perms.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }
}
