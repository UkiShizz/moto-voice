package com.motovoice.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build

class AudioRouteManager(context: Context) {
    private val audioManager = context.applicationContext.getSystemService(AudioManager::class.java)

    fun startCommunicationMode(): String {
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        return runCatching { selectBestDevice() }.getOrDefault("Системное устройство")
    }

    fun selectBestDevice(): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val available = audioManager.availableCommunicationDevices
            val selected = available.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                ?: available.firstOrNull { it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET }
                ?: available.firstOrNull { it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES }
                ?: available.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
                ?: available.firstOrNull()
            if (selected != null && audioManager.setCommunicationDevice(selected)) {
                selected.productName.toString()
            } else {
                "Устройство по умолчанию"
            }
        } else {
            @Suppress("DEPRECATION")
            if (audioManager.isBluetoothScoAvailableOffCall) {
                @Suppress("DEPRECATION")
                audioManager.startBluetoothSco()
                @Suppress("DEPRECATION")
                audioManager.isBluetoothScoOn = true
                "Bluetooth / системное устройство"
            } else {
                "Системное устройство"
            }
        }
    }

    fun stop() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                audioManager.stopBluetoothSco()
                @Suppress("DEPRECATION")
                run { audioManager.isBluetoothScoOn = false }
            }
        }
        audioManager.mode = AudioManager.MODE_NORMAL
    }
}
