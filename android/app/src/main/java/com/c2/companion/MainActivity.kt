package com.c2.companion

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.ContextCompat
import com.c2.companion.services.C2ForegroundService
import com.c2.companion.ui.C2App
import com.c2.companion.ui.theme.C2Theme

class MainActivity : ComponentActivity() {

    private val pendingWakeCommand = mutableStateOf<String?>(null)

    private val permissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { _ ->
        // Individual components also check runtime permissions cleanly before capture/use.
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        requestStartupPermissions()
        handleWakeIntent(intent)

        val app = application as C2Application
        setContent {
            C2Theme {
                C2App(
                    store = app.store,
                    pendingWakeCommand = pendingWakeCommand.value,
                    onConsumeWakeCommand = { pendingWakeCommand.value = null },
                    onRequestRuntimePermissions = { requestStartupPermissions() },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleWakeIntent(intent)
    }

    private fun handleWakeIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(C2ForegroundService.EXTRA_WAKE_TRIGGERED, false) == true) {
            pendingWakeCommand.value = intent.getStringExtra(C2ForegroundService.EXTRA_WAKE_COMMAND).orEmpty()
        }
    }

    private fun requestStartupPermissions() {
        val needed = buildList {
            if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.RECORD_AUDIO)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (needed.isNotEmpty()) {
            permissionsLauncher.launch(needed.toTypedArray())
        }
    }
}
