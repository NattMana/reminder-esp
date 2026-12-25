package com.reminder.general

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.material3.MaterialTheme
import com.reminder.general.ui.MainScreen
import com.reminder.general.ui.MainViewModel

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels {
        val c = (applicationContext as ReminderApp).container
        MainViewModel.factory(
            dao = c.dao,
            repository = c.reminderRepository,
            prefs = c.preferences,
            apiClient = c.apiClient,
            syncManager = c.syncManager,
            bleProvisioner = c.bleProvisioner
        )
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { /* Permissions handled gracefully */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        requestNotificationPermissionIfNeeded()
        handleDeepLinkIfPresent(intent)

        setContent {
            MaterialTheme {
                MainScreen(
                    viewModel = viewModel,
                    onRequestBlePermissions = ::requestBlePermissionsIfNeeded
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDeepLinkIfPresent(intent)
    }

    private fun handleDeepLinkIfPresent(intent: Intent?) {
        val uri = intent?.data ?: return
        if (uri.scheme == "com.reminder.general" && uri.host == "auth-callback") {
            // Clear consumed OAuth callback URI so configuration changes don't replay single-use PKCE codes
            intent.data = null
            viewModel.handleOAuthRedirect(uri)
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissionLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
        }
    }

    private fun requestBlePermissionsIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissionLauncher.launch(
                arrayOf(
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_CONNECT
                )
            )
        } else {
            permissionLauncher.launch(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
            )
        }
    }
}
