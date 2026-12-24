package com.blamechris.bedjetlocal.transport

/** The link failed, or an operation on it did. Says nothing about the device's state. */
class TransportException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * The read-only half of a BLE link: open it, listen, read, close. It has no way to send a
 * command, so code that is given only this type cannot write to the bed, and the compiler
 * says so. The pairing inspector and the status reader take this type (ADR-0008 decision 3).
 *
 * The contract for implementations is the one on [Transport].
 */
interface ReadOnlyTransport {
    /** Connect to exactly [address]. Never scans for, or falls back to, another device. */
    suspend fun connect(address: String)

    /** Release the link. Safe to call when not connected. Does not change the device's state. */
    suspend fun disconnect()

    val isConnected: Boolean

    /** The address of the open link, or null. The commander checks it before every write. */
    val connectedAddress: String?

    suspend fun read(characteristic: String): ByteArray

    suspend fun subscribe(characteristic: String, onValue: (ByteArray) -> Unit)

    suspend fun unsubscribe(characteristic: String)

    /**
     * Called (on any thread) when an established link is lost without [disconnect].
     *
     * One slot, shared by every user of this transport (the controller and the pairing
     * inspector). A user sets its own handler when it opens the link, and gives the slot up
     * with [releaseLinkLost], never by writing null: that way one user's release cannot
     * silence a handler another user has set since.
     */
    var onLinkLost: (() -> Unit)?
}

/**
 * Give up the [ReadOnlyTransport.onLinkLost] slot, but only if it still holds [mine], the
 * handler this caller set. If another user has set its own handler since, that handler is
 * left alone. Users of the slot run on one thread, so the check and the clear cannot be split
 * by another user's write.
 */
fun ReadOnlyTransport.releaseLinkLost(mine: () -> Unit) {
    if (onLinkLost === mine) onLinkLost = null
}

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
interface Transport : ReadOnlyTransport {
    suspend fun write(characteristic: String, data: ByteArray)
}

/**
 * A view of this transport that cannot write, even by casting: the object handed out is not a
 * [Transport]. It shares this transport's one link, so the rule that pairing and control never
 * overlap still holds (a second [connect] is refused).
 */
fun Transport.readOnly(): ReadOnlyTransport = ReadOnlyView(this)

private class ReadOnlyView(private val inner: Transport) : ReadOnlyTransport {
    override suspend fun connect(address: String) = inner.connect(address)

    override suspend fun disconnect() = inner.disconnect()

    override val isConnected: Boolean get() = inner.isConnected

    override val connectedAddress: String? get() = inner.connectedAddress

    override suspend fun read(characteristic: String): ByteArray = inner.read(characteristic)

    override suspend fun subscribe(characteristic: String, onValue: (ByteArray) -> Unit) =
        inner.subscribe(characteristic, onValue)

    override suspend fun unsubscribe(characteristic: String) = inner.unsubscribe(characteristic)

    override var onLinkLost: (() -> Unit)?
        get() = inner.onLinkLost
        set(value) {
            inner.onLinkLost = value
        }
}
