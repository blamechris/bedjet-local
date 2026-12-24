package com.blamechris.bedjetlocal.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.ParcelUuid
import android.os.SystemClock
import com.blamechris.bedjetlocal.control.Candidate
import com.blamechris.bedjetlocal.control.Scanner
import com.blamechris.bedjetlocal.protocol.Gatt
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import java.util.UUID

/**
 * Lists units advertising the BedJet service, for the pairing screen only. Scanning connects
 * to nothing and takes nobody's slot. The caller must hold the Nearby devices permission.
 */
@SuppressLint("MissingPermission")
class AndroidScanner(context: Context) : Scanner {
    private val appContext = context.applicationContext

    override fun scan(): Flow<Candidate> = callbackFlow {
        val manager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val scanner = manager?.adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner
        if (scanner == null) {
            close(IllegalStateException("Bluetooth is switched off."))
            return@callbackFlow
        }
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                trySend(
                    Candidate(
                        address = result.device.address,
                        name = result.scanRecord?.deviceName,
                        rssi = result.rssi,
                        lastSeenMs = SystemClock.elapsedRealtime(),
                    ),
                )
            }

            override fun onScanFailed(errorCode: Int) {
                close(IllegalStateException("The Bluetooth scan failed (code $errorCode)."))
            }
        }
        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(UUID.fromString(Gatt.SERVICE_UUID)))
            .build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(listOf(filter), settings, callback)
        awaitClose {
            try {
                scanner.stopScan(callback)
            } catch (_: Exception) {
            }
        }
    }
}
