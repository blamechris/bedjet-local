package com.blamechris.bedjetlocal

import com.blamechris.bedjetlocal.device.Power
import com.blamechris.bedjetlocal.protocol.Gatt
import com.blamechris.bedjetlocal.protocol.MIN_TRUSTED_LENGTH
import com.blamechris.bedjetlocal.protocol.StatusMode
import com.blamechris.bedjetlocal.service.StatusReader
import com.blamechris.bedjetlocal.transport.FakeBedJet
import com.blamechris.bedjetlocal.transport.Transport
import com.blamechris.bedjetlocal.transport.TransportException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A transport whose notifications and reads the test scripts by hand. */
private class ScriptedTransport : Transport {
    var notify: ((ByteArray) -> Unit)? = null
    var reads = 0
    var nextRead = CompletableDeferred<ByteArray>()
    override var onLinkLost: (() -> Unit)? = null
    override val isConnected = true
    override val connectedAddress: String? = null
    override suspend fun connect(address: String) = Unit
    override suspend fun disconnect() = Unit
    override suspend fun read(characteristic: String): ByteArray {
        reads++
        return nextRead.await()
    }
    override suspend fun write(characteristic: String, data: ByteArray) = error("the reader never writes")
    override suspend fun subscribe(characteristic: String, onValue: (ByteArray) -> Unit) {
        assertEquals(Gatt.STATUS_UUID, characteristic)
        notify = onValue
    }
    override suspend fun unsubscribe(characteristic: String) {
        notify = null
    }
}

class ReaderTest {
    private val head = Fixtures.COOL.copyOfRange(0, 20)
    private val tail = Fixtures.COOL.copyOfRange(20, 31)

    @Test
    fun `a split notification is completed by one read and published`() = runTest {
        val transport = ScriptedTransport()
        val reader = StatusReader(transport, backgroundScope) { testScheduler.currentTime }
        reader.start()
        transport.notify!!(head)
        runCurrent()
        assertNull("a head alone is not a reading", reader.readings.value)
        transport.nextRead.complete(tail)
        runCurrent()
        val reading = reader.readings.value!!
        assertArrayEquals(Fixtures.COOL, reading.packet.raw)
        assertEquals(StatusMode.COOL, reading.state.mode)
        assertEquals(Power.ON, reading.state.power)
        assertEquals(50, reading.state.fanPercent)
        assertEquals(24.0, reading.state.targetTempC)
    }

    @Test
    fun `RL-017 - a stray tail fragment is never published as state`() = runTest {
        val transport = ScriptedTransport()
        val reader = StatusReader(transport, backgroundScope) { testScheduler.currentTime }
        reader.start()
        transport.notify!!(Fixtures.CORRUPT_TAIL)
        runCurrent()
        assertNull(reader.readings.value)
        assertEquals(1, reader.rejectedNotAPacket)
        assertEquals("no read is spent on a non-packet", 0, transport.reads)
    }

    @Test
    fun `a head joined to a wrong tail fails its checksum and is dropped`() = runTest {
        val transport = ScriptedTransport()
        val reader = StatusReader(transport, backgroundScope) { testScheduler.currentTime }
        reader.start()
        transport.notify!!(head)
        runCurrent()
        transport.nextRead.complete(Fixtures.OFF_STANDBY.copyOfRange(20, 31))
        runCurrent()
        assertNull(reader.readings.value)
        assertEquals(1, reader.rejectedChecksum)
    }

    @Test
    fun `only one follow-up read is in flight - later heads are dropped meanwhile`() = runTest {
        val transport = ScriptedTransport()
        val reader = StatusReader(transport, backgroundScope) { testScheduler.currentTime }
        reader.start()
        repeat(3) { transport.notify!!(head) }
        runCurrent()
        assertEquals(1, transport.reads)
        assertEquals(2, reader.droppedWhileBusy)
    }

    @Test
    fun `a whole notification is published without a read`() = runTest {
        val transport = ScriptedTransport()
        val reader = StatusReader(transport, backgroundScope) { testScheduler.currentTime }
        reader.start()
        transport.notify!!(Fixtures.OFF_STANDBY)
        runCurrent()
        assertEquals(Power.OFF, reader.readings.value!!.state.power)
        assertTrue(reader.readings.value!!.state.fanIsStale)
        assertEquals(0, transport.reads)
    }

    @Test
    fun `a follow-up read that fails or hangs publishes nothing and frees the reader`() = runTest {
        val transport = ScriptedTransport()
        val reader = StatusReader(transport, backgroundScope) { testScheduler.currentTime }
        reader.start()
        transport.notify!!(head)
        runCurrent()
        transport.nextRead.completeExceptionally(TransportException("read failed"))
        runCurrent()
        assertNull(reader.readings.value)
        assertEquals(1, reader.failedReads)

        transport.nextRead = CompletableDeferred() // never completes: a hung read
        transport.notify!!(head)
        advanceTimeBy(StatusReader.FOLLOW_UP_READ_TIMEOUT_MS + 1)
        assertEquals(2, reader.failedReads)

        transport.nextRead = CompletableDeferred(tail)
        transport.notify!!(head)
        runCurrent()
        assertEquals(StatusMode.COOL, reader.readings.value!!.state.mode)
    }

    @Test
    fun `a packet declaring fewer bytes than the fields we read is not state, whatever its checksum`() = runTest {
        val transport = ScriptedTransport()
        val reader = StatusReader(transport, backgroundScope) { testScheduler.currentTime }
        reader.start()
        // Declares 7 payload bytes, so its checksum covers bytes 0-10 only and passes.
        val body = hex("01 56 07 01 00 00 00 30 30 00")
        val short = body + com.blamechris.bedjetlocal.protocol.computeChecksum(body).toByte()
        val packet = com.blamechris.bedjetlocal.protocol.Decode.decodeStatus(short)
        assertTrue("its checksum passes", packet.checksumOk == true && packet.isComplete)
        assertFalse("the packet layer itself does not trust it (#57)", packet.isTrustworthy)
        transport.notify!!(short)
        runCurrent()
        assertNull(reader.readings.value)
        assertEquals(1, reader.rejectedChecksum)
    }

    @Test
    fun `the shortest trusted packet is the one whose checksum covers every field read`() = runTest {
        // A real packet cut to [total] bytes: the length byte rewritten, the checksum recomputed.
        fun cut(total: Int): ByteArray {
            val body = Fixtures.COOL.copyOfRange(0, total - 1)
            body[2] = (total - (Fixtures.COOL.size - Fixtures.COOL[2])).toByte()
            return body + com.blamechris.bedjetlocal.protocol.computeChecksum(body).toByte()
        }
        val transport = ScriptedTransport()
        val reader = StatusReader(transport, backgroundScope) { testScheduler.currentTime }
        reader.start()
        val under = cut(MIN_TRUSTED_LENGTH - 1)
        val decoded = com.blamechris.bedjetlocal.protocol.Decode.decodeStatus(under)
        assertTrue("its checksum passes", decoded.checksumOk == true && decoded.isComplete)
        // ...but its checksum byte sits where the last field is read: never trustworthy (#57).
        assertFalse(decoded.isTrustworthy)
        assertNull("a field outside the checked fields is not read", decoded.ambientTempC)
        transport.notify!!(under)
        runCurrent()
        assertNull(reader.readings.value)
        transport.notify!!(cut(MIN_TRUSTED_LENGTH))
        runCurrent()
        assertEquals(StatusMode.COOL, reader.readings.value!!.state.mode)
    }

    @Test
    fun `nothing is published after stop`() = runTest {
        val transport = ScriptedTransport()
        val reader = StatusReader(transport, backgroundScope) { testScheduler.currentTime }
        reader.start()
        val callback = transport.notify!!
        reader.stop()
        callback(Fixtures.OFF_STANDBY)
        runCurrent()
        assertNull(reader.readings.value)
    }

    @Test
    fun `the simulated bed reproduces a real captured packet byte for byte`() = runTest {
        val bed = FakeBedJet(backgroundScope)
        bed.presetRunning(StatusMode.COOL, fanPercent = 50)
        bed.remainingS = 9 * 3600 + 59 * 60 + 25
        bed.actualC = 22.5
        bed.ambientC = 20.5
        assertArrayEquals(Fixtures.COOL, bed.packet())
    }

    @Test
    fun `the reader follows the simulated bed, split packets and all`() = runTest {
        val bed = FakeBedJet(backgroundScope)
        bed.connect(FakeBedJet.DEFAULT_ADDRESS)
        val reader = StatusReader(bed, backgroundScope) { testScheduler.currentTime }
        reader.start()
        val first = reader.readings.filterNotNull().first()
        assertEquals(Power.OFF, first.state.power)
        assertEquals(10.0, first.state.minTargetC)
        assertEquals(40.0, first.state.maxTargetC)

        bed.corruptReads = true
        val seq = reader.readings.value!!.seq
        advanceTimeBy(3_000)
        assertEquals("corrupt tails publish nothing", seq, reader.readings.value!!.seq)
        assertTrue(reader.rejectedChecksum > 0)
    }
}
