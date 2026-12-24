package com.blamechris.bedjetlocal.protocol

/**
 * BedJet V3 protocol constants: the Kotlin mirror of `src/bedjet_local/protocol/constants.py`.
 *
 * `docs/protocol/PROTOCOL.md` is the authority and Python is its executable shadow; this file
 * follows both. Provenance tags (VERIFIED / UPSTREAM / HYPOTHESIS) live there, not here.
 * Agreement with Python is tested against `tests/vectors/protocol-vectors.json`.
 */
object Gatt {
    const val SERVICE_UUID = "00001000-bed0-0080-aa55-4265644a6574"
    const val STATUS_UUID = "00002000-bed0-0080-aa55-4265644a6574"
    const val COMMAND_UUID = "00002004-bed0-0080-aa55-4265644a6574"
}

/** Byte offsets into a reassembled status packet. */
internal object Offset {
    const val IS_PARTIAL = 0
    const val PACKET_FORMAT = 1
    const val PAYLOAD_LENGTH = 2
    const val PACKET_TYPE = 3
    const val TIME_HOURS = 4
    const val TIME_MINUTES = 5
    const val TIME_SECONDS = 6
    const val ACTUAL_TEMP = 7
    const val TARGET_TEMP = 8
    const val MODE = 9
    const val FAN_STEP = 10
    const val MAX_RUNTIME_HOURS = 11
    const val MAX_RUNTIME_MINUTES = 12
    const val MIN_TEMP = 13
    const val MAX_TEMP = 14
    const val TURBO_ELAPSED = 15
    const val AMBIENT_TEMP = 17
}

internal const val HEADER_LENGTH = 4
internal const val MIN_STATUS_LENGTH = 11

/**
 * The shortest declared packet (header included) whose checksum covers every field anything
 * acts on; the last is the ambient temperature at offset 17. The checksum is the last
 * declared byte, so a declared total of 18 would put the checksum byte itself where ambient
 * is read (#57). Fields from offset 18 are informational and decode as null on a shorter
 * declaration. Mirror of `MIN_TRUSTED_LENGTH` in Python.
 */
const val MIN_TRUSTED_LENGTH = 19

/** One past the last field offset the Python decoder knows (`Offset.NOTIFY_CODE`). */
internal const val FIELDS_END = 30
internal const val PACKET_FORMAT_V3_HOME = 0x56
internal const val PACKET_FORMAT_DEBUG = 0x05

/**
 * Mode as reported in a **status packet**. Not the same enum as [CommandMode]: the two are
 * offset, and every value they share means a different real mode in each (RL-014).
 * `0x03` is predicted to be extended heat and has never been observed, so it is absent.
 */
enum class StatusMode(val raw: Int) {
    STANDBY(0x00),
    HEAT(0x01),
    TURBO(0x02),
    COOL(0x04),
    DRY(0x05),
    ;

    companion object {
        fun fromRaw(raw: Int): StatusMode? = entries.firstOrNull { it.raw == raw }
    }
}

/** Mode operand of the `0x01` **command**. Never use it to decode status. */
enum class CommandMode(val raw: Int) {
    OFF(0x01),
    COOL(0x02),
    HEAT(0x03),
    TURBO(0x04),
    DRY(0x05),
    EXTENDED_HEAT(0x06),
}

const val TEMP_SCALE = 2.0
internal const val ABSOLUTE_MIN_C = 5.0
internal const val ABSOLUTE_MAX_C = 50.0
const val FAN_STEP_MIN = 0
const val FAN_STEP_MAX = 19
const val FAN_PERCENT_BASE = 5
const val FAN_PERCENT_STEP = 5
const val FAN_PERCENT_MIN = FAN_PERCENT_BASE
const val FAN_PERCENT_MAX = FAN_PERCENT_BASE + FAN_STEP_MAX * FAN_PERCENT_STEP

fun fanStepToPercent(step: Int): Int = FAN_PERCENT_BASE + FAN_PERCENT_STEP * step

fun tempByteToC(raw: Int): Double = raw / TEMP_SCALE

/** Exact conversion, for display only. */
fun cToF(celsius: Double): Double = celsius * 9.0 / 5.0 + 32.0

fun fToC(fahrenheit: Double): Double = (fahrenheit - 32.0) * 5.0 / 9.0

/** Checksum byte for [body] (the packet without its final byte): the whole sums to 0 mod 256. */
fun computeChecksum(body: ByteArray): Int = (-body.sumOf { it.toInt() and 0xFF }) and 0xFF

fun verifyChecksum(packet: ByteArray): Boolean =
    packet.isNotEmpty() && packet.sumOf { it.toInt() and 0xFF } % 256 == 0

fun ByteArray.toHex(separator: String = " "): String =
    joinToString(separator) { "%02x".format(java.util.Locale.ROOT, it.toInt() and 0xFF) }
