package com.blamechris.bedjetlocal.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import com.blamechris.bedjetlocal.protocol.Gatt
import com.blamechris.bedjetlocal.transport.Transport
import com.blamechris.bedjetlocal.transport.TransportException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * The only class in the app that touches `BluetoothGatt` (ADR-0008). Everything above it sees
 * [Transport] and cannot tell it from the simulated bed.
 *
 * What it guarantees, and why:
 * - **It connects to one exact address.** [connect] scans for the BedJet service, accepts only
 *   the result whose address is the one asked for, and connects to that device object. The
 *   address is matched here rather than in the scan filter, because an address filter assumes
 *   a public address type and can miss a unit that uses a static random one. Nothing is ever
 *   picked by name or signal. A unit that is not advertising (unplugged, out of range, or
 *   possibly held by another client: RL-009 is open) fails within [SCAN_TIMEOUT_MS] instead of
 *   hanging in the stack's own connect timeout.
 * - **One GATT operation at a time.** Android rejects or silently drops overlapping
 *   operations, so every read, write and descriptor write takes [opMutex] and waits for its
 *   own callback. An operation is not abandoned on cancellation: the wait is bounded by
 *   [OP_TIMEOUT_MS] instead, so the next caller never starts while the stack is still busy.
 * - **An operation that times out ends the link.** A late callback could otherwise be taken
 *   for the answer to the next operation. The controller reconnects.
 * - **The write type comes from the characteristic's own properties** (RL-018).
 * - Notifications and read responses arrive through different callbacks here, so the
 *   CoreBluetooth discriminator (#6) is not needed.
 * - **Every callback runs on the main thread.** The link is opened with a main-thread handler,
 *   so notifications and [onLinkLost] reach the reader and the controller on the one thread
 *   they are confined to, never on a Bluetooth binder thread.
 * - **One link at a time.** [connect] throws while a link is open or opening; it never
 *   replaces one. The caller disconnects first.
 *
 * It cannot be exercised in CI: there is no radio. Its first proof is the attended run.
 */
@SuppressLint("MissingPermission") // checked in requirePermissions(); lint cannot follow it
class AndroidBleTransport(context: Context) : Transport {
    private val appContext = context.applicationContext
    private val opMutex = Mutex()
    private val connectMutex = Mutex()
    private val stateLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())

    private sealed interface Pending {
        val done: CompletableDeferred<ByteArray>

        class Read(override val done: CompletableDeferred<ByteArray>) : Pending

        class Write(override val done: CompletableDeferred<ByteArray>) : Pending

        class Descriptor(override val done: CompletableDeferred<ByteArray>) : Pending
    }

    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var linkUp = false
    @Volatile private var linkAddress: String? = null
    private val pending = AtomicReference<Pending?>(null)
    private val subscribers = ConcurrentHashMap<UUID, (ByteArray) -> Unit>()

    @Volatile override var onLinkLost: (() -> Unit)? = null
    override val isConnected: Boolean get() = linkUp
    override val connectedAddress: String? get() = linkAddress.takeIf { linkUp }

    private fun adapter(): BluetoothAdapter {
        val manager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = manager?.adapter ?: throw TransportException("This phone has no Bluetooth.")
        if (!adapter.isEnabled) throw TransportException("Bluetooth is switched off.")
        return adapter
    }

    private fun requirePermissions() {
        for (permission in listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)) {
            if (appContext.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                throw TransportException("The Nearby devices permission has not been granted.")
            }
        }
    }

    override suspend fun connect(address: String) {
        if (!connectMutex.tryLock()) throw TransportException("A connection attempt is already under way.")
        try {
            connectLocked(address)
        } finally {
            connectMutex.unlock()
        }
    }

    private suspend fun connectLocked(address: String) {
        val wanted = address.uppercase()
        if (!BluetoothAdapter.checkBluetoothAddress(wanted)) {
            throw TransportException("'$address' is not a Bluetooth address.")
        }
        requirePermissions()
        val adapter = adapter()
        if (synchronized(stateLock) { gatt != null }) {
            throw TransportException("This transport already has a link. Disconnect first.")
        }

        val device = findAdvertising(adapter, wanted)
        // Belt and braces: the scan callback already demanded this exact address.
        if (!device.address.equals(wanted, ignoreCase = true)) {
            throw TransportException("The scan returned a different device. Not connecting.")
        }

        val ready = CompletableDeferred<Unit>()
        val callback = Callback(ready)
        val opened = device.connectGatt(
            appContext,
            false,
            callback,
            BluetoothDevice.TRANSPORT_LE,
            BluetoothDevice.PHY_LE_1M_MASK,
            mainHandler,
        )
            ?: throw TransportException("The Bluetooth stack refused to open a connection.")
        synchronized(stateLock) { gatt = opened }
        try {
            withTimeout(CONNECT_TIMEOUT_MS) { ready.await() }
        } catch (e: TimeoutCancellationException) {
            closeLink(notify = false)
            throw TransportException("The connection attempt timed out.")
        } catch (e: CancellationException) {
            closeLink(notify = false)
            throw e
        } catch (e: Exception) {
            closeLink(notify = false)
            throw e
        }
        synchronized(stateLock) {
            // The link can drop between the callback that completed `ready` and this line.
            if (gatt !== opened) throw TransportException("The connection dropped as it opened.")
            linkAddress = opened.device.address
            linkUp = true
        }
    }

    /** Scan for exactly [address] advertising the BedJet service. Connects to nothing. */
    private suspend fun findAdvertising(adapter: BluetoothAdapter, address: String): BluetoothDevice {
        val scanner = adapter.bluetoothLeScanner ?: throw TransportException("Bluetooth is switched off.")
        val found = CompletableDeferred<BluetoothDevice>()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (result.device.address.equals(address, ignoreCase = true)) found.complete(result.device)
            }

            override fun onScanFailed(errorCode: Int) {
                found.completeExceptionally(TransportException("The Bluetooth scan failed (code $errorCode)."))
            }
        }
        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(UUID.fromString(Gatt.SERVICE_UUID)))
            .build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(listOf(filter), settings, callback)
        try {
            return withTimeout(SCAN_TIMEOUT_MS) { found.await() }
        } catch (e: TimeoutCancellationException) {
            throw TransportException("Your BedJet is not advertising.")
        } finally {
            try {
                scanner.stopScan(callback)
            } catch (_: Exception) {
                // Bluetooth was switched off mid-scan; there is nothing left to stop.
            }
        }
    }

    override suspend fun disconnect() {
        closeLink(notify = false)
    }

    /**
     * Tear the link down from any state. `disconnect()` then `close()`: close alone can leave
     * the peripheral's single slot occupied until the stack's supervision timeout.
     */
    private fun closeLink(notify: Boolean) {
        val old: BluetoothGatt?
        val wasUp: Boolean
        synchronized(stateLock) {
            old = gatt
            gatt = null
            wasUp = linkUp
            linkUp = false
            linkAddress = null
        }
        subscribers.clear()
        pending.getAndSet(null)?.done?.completeExceptionally(TransportException("The link was closed."))
        if (old != null) {
            try {
                old.disconnect()
            } catch (_: Exception) {
            }
            try {
                old.close()
            } catch (_: Exception) {
            }
        }
        if (notify && wasUp) onLinkLost?.invoke()
    }

    private fun characteristic(uuid: String): Pair<BluetoothGatt, BluetoothGattCharacteristic> {
        val live = gatt?.takeIf { linkUp } ?: throw TransportException("Not connected.")
        val found = live.getService(UUID.fromString(Gatt.SERVICE_UUID))
            ?.getCharacteristic(UUID.fromString(uuid))
            ?: throw TransportException("The device has no characteristic $uuid.")
        return live to found
    }

    /**
     * Run one GATT operation and wait for its callback. Deliberately not cancellable once
     * started (bounded by [OP_TIMEOUT_MS]): see the class comment.
     */
    private suspend fun operation(
        make: (CompletableDeferred<ByteArray>) -> Pending,
        start: () -> Boolean,
    ): ByteArray = opMutex.withLock {
        withContext(NonCancellable) {
            val slot = make(CompletableDeferred())
            pending.set(slot)
            val accepted = try {
                start()
            } catch (e: Exception) {
                pending.compareAndSet(slot, null)
                throw TransportException("The Bluetooth stack rejected the operation.", e)
            }
            if (!accepted) {
                pending.compareAndSet(slot, null)
                throw TransportException("The Bluetooth stack refused the operation.")
            }
            try {
                withTimeout(OP_TIMEOUT_MS) { slot.done.await() }
            } catch (e: TimeoutCancellationException) {
                closeLink(notify = true)
                throw TransportException("The bed did not answer within ${OP_TIMEOUT_MS / 1000} s.")
            } finally {
                pending.compareAndSet(slot, null)
            }
        }
    }

    override suspend fun read(characteristic: String): ByteArray {
        val (live, target) = characteristic(characteristic)
        return operation({ Pending.Read(it) }) { live.readCharacteristic(target) }
    }

    @Suppress("DEPRECATION") // the pre-33 write API is the only one on Android 12
    override suspend fun write(characteristic: String, data: ByteArray) {
        val (live, target) = characteristic(characteristic)
        // RL-018: `write` and `write-without-response` are separate properties. The command
        // characteristic declares `write` only, which means write-with-response.
        val writeType = when {
            target.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0 ->
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            target.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0 ->
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            else -> throw TransportException("Characteristic $characteristic is not writable.")
        }
        val payload = data.copyOf()
        operation({ Pending.Write(it) }) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                live.writeCharacteristic(target, payload, writeType) == BluetoothStatusCodes.SUCCESS
            } else {
                target.writeType = writeType
                target.value = payload
                live.writeCharacteristic(target)
            }
        }
    }

    @Suppress("DEPRECATION")
    override suspend fun subscribe(characteristic: String, onValue: (ByteArray) -> Unit) {
        val (live, target) = characteristic(characteristic)
        val descriptor = target.getDescriptor(CCCD)
            ?: throw TransportException("Characteristic $characteristic cannot notify.")
        subscribers[target.uuid] = onValue
        try {
            if (!live.setCharacteristicNotification(target, true)) {
                throw TransportException("The Bluetooth stack refused to enable notifications.")
            }
            val enable = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            operation({ Pending.Descriptor(it) }) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    live.writeDescriptor(descriptor, enable) == BluetoothStatusCodes.SUCCESS
                } else {
                    descriptor.value = enable
                    live.writeDescriptor(descriptor)
                }
            }
        } catch (e: Exception) {
            subscribers.remove(target.uuid)
            throw e
        }
    }

    override suspend fun unsubscribe(characteristic: String) {
        // The link is released straight after this in every caller, which ends the
        // subscription on the device. Stop delivering; spend no GATT operation on it.
        subscribers.remove(UUID.fromString(characteristic))
    }

    private inner class Callback(private val ready: CompletableDeferred<Unit>) : BluetoothGattCallback() {
        /** Callbacks from a link we have already replaced or closed are ignored. */
        private fun current(source: BluetoothGatt): Boolean = source === gatt

        override fun onConnectionStateChange(source: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                if (!source.discoverServices()) {
                    ready.completeExceptionally(TransportException("Service discovery could not start."))
                }
                return
            }
            if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                val error = TransportException("The connection ended (status $status).")
                if (!ready.isCompleted) {
                    ready.completeExceptionally(error)
                } else if (current(source)) {
                    closeLink(notify = true)
                }
            }
        }

        override fun onServicesDiscovered(source: BluetoothGatt, status: Int) {
            val service = source.getService(UUID.fromString(Gatt.SERVICE_UUID))
            val complete = status == BluetoothGatt.GATT_SUCCESS &&
                service?.getCharacteristic(UUID.fromString(Gatt.STATUS_UUID)) != null &&
                service.getCharacteristic(UUID.fromString(Gatt.COMMAND_UUID)) != null
            if (complete) {
                ready.complete(Unit)
            } else {
                ready.completeExceptionally(
                    TransportException("That device does not offer the BedJet service (status $status)."),
                )
            }
        }

        private inline fun <reified T : Pending> finish(source: BluetoothGatt, status: Int, value: ByteArray) {
            if (!current(source)) return
            val slot = pending.get() as? T ?: return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                slot.done.complete(value)
            } else {
                slot.done.completeExceptionally(TransportException("GATT error $status."))
            }
        }

        // Android 13+ hands the value to the callback. Android 12 leaves it on the
        // characteristic, where it must be copied before the next operation overwrites it.
        override fun onCharacteristicRead(
            source: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int,
        ) = finish<Pending.Read>(source, status, value.copyOf())

        @Deprecated("Android 12 path")
        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(
            source: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                finish<Pending.Read>(source, status, characteristic.value?.copyOf() ?: ByteArray(0))
            }
        }

        override fun onCharacteristicWrite(
            source: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) = finish<Pending.Write>(source, status, ByteArray(0))

        override fun onDescriptorWrite(source: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) =
            finish<Pending.Descriptor>(source, status, ByteArray(0))

        override fun onCharacteristicChanged(
            source: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            if (current(source)) subscribers[characteristic.uuid]?.invoke(value.copyOf())
        }

        @Deprecated("Android 12 path")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(source: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU && current(source)) {
                characteristic.value?.copyOf()?.let { subscribers[characteristic.uuid]?.invoke(it) }
            }
        }
    }

    companion object {
        const val SCAN_TIMEOUT_MS = 8_000L
        const val CONNECT_TIMEOUT_MS = 12_000L
        const val OP_TIMEOUT_MS = 5_000L
        private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
