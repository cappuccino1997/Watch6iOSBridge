package com.nlstudio.watch6bridge

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.ContextCompat
import com.nlstudio.watch6bridge.service.BridgeForegroundService
import com.nlstudio.watch6bridge.ui.WatchBridgeApp

class MainActivity : ComponentActivity() {

    private val permissionsGrantedState = mutableStateOf(false)

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        val granted = hasCoreBluetoothPermissions()
        permissionsGrantedState.value = granted
        if (granted) {
            BridgeForegroundService.dispatch(this, BridgeForegroundService.ACTION_START)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val granted = hasCoreBluetoothPermissions()
        permissionsGrantedState.value = granted
        if (granted) {
            BridgeForegroundService.dispatch(this, BridgeForegroundService.ACTION_START)
        } else {
            requestAllPermissions()
        }

        setContent {
            WatchBridgeApp(
                permissionsGranted = permissionsGrantedState.value,
                onRequestPermissions = { requestAllPermissions() }
            )
        }
    }

    private fun requiredPermissions(): Array<String> {
        val list = mutableListOf(
            Manifest.permission.BODY_SENSORS,
            Manifest.permission.ACTIVITY_RECOGNITION
        )
        try {
            packageManager.getPermissionInfo("android.permission.health.READ_HEART_RATE", 0)
            list.add("android.permission.health.READ_HEART_RATE")
        } catch (_: Throwable) {
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            list.add(Manifest.permission.BLUETOOTH_CONNECT)
            list.add(Manifest.permission.BLUETOOTH_ADVERTISE)
            list.add(Manifest.permission.BLUETOOTH_SCAN)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return list.toTypedArray()
    }

    private fun hasCoreBluetoothPermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun requestAllPermissions() {
        permissionLauncher.launch(requiredPermissions())
    }
}
