package com.motovoice.mesh

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability

object MeshPrerequisites {
    fun requiredRuntimePermissions(): Array<String> = buildList {
        add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            add(Manifest.permission.BLUETOOTH_CONNECT)
            add(Manifest.permission.BLUETOOTH_SCAN)
            add(Manifest.permission.BLUETOOTH_ADVERTISE)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.NEARBY_WIFI_DEVICES)
            add(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }.toTypedArray()

    @SuppressLint("MissingPermission")
    fun problem(context: Context): String? {
        val missing = requiredRuntimePermissions().filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            return "Нужны разрешения «Устройства поблизости», Bluetooth и микрофон"
        }
        if (GoogleApiAvailability.getInstance()
                .isGooglePlayServicesAvailable(context) != ConnectionResult.SUCCESS
        ) {
            return "Для прямой mesh-связи нужны Google Play Services"
        }
        val bluetooth = context.getSystemService(BluetoothManager::class.java).adapter
        if (bluetooth == null || !bluetooth.isEnabled) {
            return "Включи Bluetooth для прямого поиска участников"
        }
        val wifi = context.getSystemService(WifiManager::class.java)
        if (!wifi.isWifiEnabled) {
            return "Включи Wi‑Fi. Подключаться к точке доступа не нужно"
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.S_V2) {
            val location = context.getSystemService(LocationManager::class.java)
            val locationEnabled = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                location.isLocationEnabled
            } else {
                location.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                    location.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
            }
            if (!locationEnabled) {
                return "Включи геолокацию: Android требует её для поиска устройств поблизости"
            }
        }
        return null
    }
}
