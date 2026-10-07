package com.motovoice.mesh

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertisingSet
import android.bluetooth.le.AdvertisingSetCallback
import android.bluetooth.le.AdvertisingSetParameters
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

@SuppressLint("MissingPermission")
class BleCodedMeshLink(
    context: Context,
    private val roomId: String,
    private val participantId: String,
    private val onPacket: (ByteArray) -> Unit,
    private val onStatus: (String) -> Unit,
    private val onPeerCount: (Int) -> Unit,
    private val onSignalStrength: (Int?) -> Unit,
) {
    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(BluetoothManager::class.java)
    private val adapter = manager.adapter
    private var server: BluetoothGattServer? = null
    private var characteristic: BluetoothGattCharacteristic? = null
    private var advertisingSet: AdvertisingSet? = null
    private var scanner: BluetoothLeScanner? = null
    private val centralGatts = ConcurrentHashMap<String, BluetoothGatt>()
    private val centralCharacteristics = ConcurrentHashMap<String, BluetoothGattCharacteristic>()
    private val serverDevices = ConcurrentHashMap.newKeySet<BluetoothDevice>()
    private val negotiatedMtu = ConcurrentHashMap<String, Int>()
    private val signalStrengths = ConcurrentHashMap<String, Int>()

    val supported: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            adapter.isLeCodedPhySupported &&
            adapter.isLeExtendedAdvertisingSupported

    fun start() {
        if (!supported) {
            onStatus("BLE Long Range не поддерживается прошивкой")
            return
        }
        startGattServer()
        startAdvertising()
        startScanning()
        onStatus("BLE Long Range активен")
    }

    private fun startGattServer() {
        val dataCharacteristic = BluetoothGattCharacteristic(
            DATA_CHARACTERISTIC_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE or
                BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE or
                BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_WRITE,
        )
        dataCharacteristic.addDescriptor(
            BluetoothGattDescriptor(
                CLIENT_CONFIG_UUID,
                BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
            ),
        )
        characteristic = dataCharacteristic
        server = manager.openGattServer(appContext, serverCallback)?.apply {
            addService(
                BluetoothGattService(
                    SERVICE_UUID,
                    BluetoothGattService.SERVICE_TYPE_PRIMARY,
                ).apply { addCharacteristic(dataCharacteristic) },
            )
        }
    }

    private val serverCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                serverDevices += device
                negotiatedMtu[device.address] = DEFAULT_MTU
                reportPeerCount()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                serverDevices -= device
                negotiatedMtu.remove(device.address)
                signalStrengths.remove(device.address)
                reportPeerCount()
                reportSignalStrength()
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            negotiatedMtu[device.address] = mtu
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray,
        ) {
            if (characteristic.uuid == DATA_CHARACTERISTIC_UUID && offset == 0) {
                onPacket(value)
            }
            if (responseNeeded) {
                server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray,
        ) {
            if (responseNeeded) {
                server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, value)
            }
        }
    }

    private fun startAdvertising() {
        val advertiser = adapter.bluetoothLeAdvertiser ?: return
        val parameters = AdvertisingSetParameters.Builder()
            .setLegacyMode(false)
            .setConnectable(true)
            .setScannable(false)
            .setPrimaryPhy(BluetoothDevice.PHY_LE_CODED)
            .setSecondaryPhy(BluetoothDevice.PHY_LE_CODED)
            .setInterval(AdvertisingSetParameters.INTERVAL_MEDIUM)
            .setTxPowerLevel(AdvertisingSetParameters.TX_POWER_HIGH)
            .build()
        val data = AdvertiseData.Builder()
            .addServiceUuid(ParcelUuid(SERVICE_UUID))
            .addServiceData(ParcelUuid(SERVICE_UUID), identityBytes())
            .setIncludeDeviceName(false)
            .build()
        advertiser.startAdvertisingSet(parameters, data, null, null, null, advertisingCallback)
    }

    private val advertisingCallback = object : AdvertisingSetCallback() {
        override fun onAdvertisingSetStarted(
            advertisingSet: AdvertisingSet?,
            txPower: Int,
            status: Int,
        ) {
            if (status == ADVERTISE_SUCCESS) {
                this@BleCodedMeshLink.advertisingSet = advertisingSet
            } else {
                onStatus("BLE Long Range: ошибка рекламы $status")
            }
        }
    }

    private fun startScanning() {
        scanner = adapter.bluetoothLeScanner?.also { leScanner ->
            val filter = ScanFilter.Builder()
                .setServiceUuid(ParcelUuid(SERVICE_UUID))
                .build()
            val settings = ScanSettings.Builder()
                .setLegacy(false)
                .setPhy(ScanSettings.PHY_LE_ALL_SUPPORTED)
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()
            leScanner.startScan(listOf(filter), settings, scanCallback)
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val identity = result.scanRecord?.getServiceData(ParcelUuid(SERVICE_UUID)) ?: return
            val remote = decodeIdentity(identity) ?: return
            if (remote.first != roomId || remote.second == participantId) return
            signalStrengths[result.device.address] = result.rssi
            reportSignalStrength()
            if (participantId < remote.second && !centralGatts.containsKey(result.device.address)) {
                val gatt = result.device.connectGatt(
                    appContext,
                    false,
                    gattCallback,
                    BluetoothDevice.TRANSPORT_LE,
                    BluetoothDevice.PHY_LE_CODED_MASK,
                )
                centralGatts[result.device.address] = gatt
            }
        }

        override fun onScanFailed(errorCode: Int) {
            onStatus("BLE Long Range: ошибка поиска $errorCode")
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                negotiatedMtu[gatt.device.address] = DEFAULT_MTU
                gatt.setPreferredPhy(
                    BluetoothDevice.PHY_LE_CODED_MASK,
                    BluetoothDevice.PHY_LE_CODED_MASK,
                    BluetoothDevice.PHY_OPTION_S8,
                )
                gatt.requestMtu(MAX_MTU)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                centralCharacteristics.remove(gatt.device.address)
                negotiatedMtu.remove(gatt.device.address)
                centralGatts.remove(gatt.device.address)
                signalStrengths.remove(gatt.device.address)
                gatt.close()
                reportPeerCount()
                reportSignalStrength()
            }
        }

        override fun onReadRemoteRssi(gatt: BluetoothGatt, rssi: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                signalStrengths[gatt.device.address] = rssi
                reportSignalStrength()
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) negotiatedMtu[gatt.device.address] = mtu
            gatt.discoverServices()
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) return
            val remoteCharacteristic = gatt.getService(SERVICE_UUID)
                ?.getCharacteristic(DATA_CHARACTERISTIC_UUID) ?: return
            centralCharacteristics[gatt.device.address] = remoteCharacteristic
            reportPeerCount()
            gatt.setCharacteristicNotification(remoteCharacteristic, true)
            remoteCharacteristic.getDescriptor(CLIENT_CONFIG_UUID)?.let { descriptor ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    gatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                } else {
                    @Suppress("DEPRECATION")
                    descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    @Suppress("DEPRECATION")
                    gatt.writeDescriptor(descriptor)
                }
            }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            if (characteristic.uuid == DATA_CHARACTERISTIC_UUID) onPacket(value)
        }

        @Deprecated("Legacy callback for Android 12 and lower")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            @Suppress("DEPRECATION")
            if (characteristic.uuid == DATA_CHARACTERISTIC_UUID) onPacket(characteristic.value)
        }
    }

    fun send(packet: ByteArray) {
        centralGatts.forEach { (address, gatt) ->
            val remoteCharacteristic = centralCharacteristics[address] ?: return@forEach
            if (packet.size > (negotiatedMtu[address] ?: DEFAULT_MTU) - 3) return@forEach
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeCharacteristic(
                    remoteCharacteristic,
                    packet,
                    BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE,
                )
            } else {
                @Suppress("DEPRECATION")
                remoteCharacteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                @Suppress("DEPRECATION")
                remoteCharacteristic.value = packet
                @Suppress("DEPRECATION")
                gatt.writeCharacteristic(remoteCharacteristic)
            }
        }
        val localCharacteristic = characteristic ?: return
        serverDevices.forEach { device ->
            if (packet.size > (negotiatedMtu[device.address] ?: DEFAULT_MTU) - 3) return@forEach
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                server?.notifyCharacteristicChanged(device, localCharacteristic, false, packet)
            } else {
                @Suppress("DEPRECATION")
                localCharacteristic.value = packet
                @Suppress("DEPRECATION")
                server?.notifyCharacteristicChanged(device, localCharacteristic, false)
            }
        }
    }

    fun close() {
        scanner?.stopScan(scanCallback)
        adapter.bluetoothLeAdvertiser?.stopAdvertisingSet(advertisingCallback)
        centralGatts.values.forEach {
            it.disconnect()
            it.close()
        }
        centralGatts.clear()
        centralCharacteristics.clear()
        serverDevices.clear()
        signalStrengths.clear()
        server?.close()
        server = null
        onPeerCount(0)
        onSignalStrength(null)
    }

    private fun identityBytes(): ByteArray {
        val room = UUID.fromString(roomId)
        val participant = UUID.fromString(participantId)
        return ByteBuffer.allocate(32)
            .putLong(room.mostSignificantBits)
            .putLong(room.leastSignificantBits)
            .putLong(participant.mostSignificantBits)
            .putLong(participant.leastSignificantBits)
            .array()
    }

    private fun decodeIdentity(bytes: ByteArray): Pair<String, String>? = runCatching {
        require(bytes.size == 32)
        val buffer = ByteBuffer.wrap(bytes)
        val room = UUID(buffer.long, buffer.long).toString()
        val participant = UUID(buffer.long, buffer.long).toString()
        room to participant
    }.getOrNull()

    private fun reportPeerCount() {
        val addresses = serverDevices.mapTo(mutableSetOf()) { it.address }
        addresses += centralCharacteristics.keys
        onPeerCount(addresses.size)
    }

    private fun reportSignalStrength() {
        val connectedAddresses = serverDevices.mapTo(mutableSetOf()) { it.address }
        connectedAddresses += centralCharacteristics.keys
        onSignalStrength(connectedAddresses.mapNotNull(signalStrengths::get).maxOrNull())
    }

    companion object {
        private val SERVICE_UUID = UUID.fromString("9db52880-a287-4f2f-a9ad-1d690b2a73f1")
        private val DATA_CHARACTERISTIC_UUID =
            UUID.fromString("9db52881-a287-4f2f-a9ad-1d690b2a73f1")
        private val CLIENT_CONFIG_UUID =
            UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val DEFAULT_MTU = 23
        private const val MAX_MTU = 517
        private const val ADVERTISE_SUCCESS = 0
    }
}
