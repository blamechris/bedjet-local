package com.blamechris.bedjetlocal.transport

/** The link failed, or an operation on it did. Says nothing about the device's state. */
class TransportException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Everything the layers above need from a BLE link, and nothing more. The narrow waist: the
 * Android `BluetoothGatt` transport and the simulated bed both satisfy it, so everything
 * above this file is testable with no radio.
 *
 * Contract for implementations:
 * - one GATT operation at a time; callers may call concurrently and are serialised;
 * - [write] picks the write type from the characteristic's declared properties (RL-018: a
 *   without-response write to a `write`-only characteristic is silently discarded);
 * - the [subscribe] callback may run on any thread and is handed an array it owns;
 * - a cancelled caller never leaves an operation half-tracked;
 * - every operation ends within a bounded time, by throwing if it must;
 * - [connect] throws if a link is already open or opening. One transport serves one link, so
 *   two users of the same transport can never silently swap the device under each other.
 */
interface Transport {
    /** Connect to exactly [address]. Never scans for, or falls back to, another device. */
    suspend fun connect(address: String)

    /** Release the link. Safe to call when not connected. Does not change the device's state. */
    suspend fun disconnect()

    val isConnected: Boolean

    /** The address of the open link, or null. The commander checks it before every write. */
    val connectedAddress: String?

    suspend fun read(characteristic: String): ByteArray

    suspend fun write(characteristic: String, data: ByteArray)

    suspend fun subscribe(characteristic: String, onValue: (ByteArray) -> Unit)

    suspend fun unsubscribe(characteristic: String)

    /** Called (on any thread) when an established link is lost without [disconnect]. */
    var onLinkLost: (() -> Unit)?
}
