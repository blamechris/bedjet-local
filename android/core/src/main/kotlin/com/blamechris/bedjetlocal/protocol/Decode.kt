package com.blamechris.bedjetlocal.protocol

/**
 * Status decoding: bytes in, [StatusPacket] out. Pure. Never throws on malformed input.
 * Mirror of `src/bedjet_local/protocol/decode.py`.
 */
object Decode {
    private fun u8(data: ByteArray, offset: Int): Int? =
        if (offset < data.size) data[offset].toInt() and 0xFF else null

    private fun temp(data: ByteArray, offset: Int): Double? = u8(data, offset)?.let(::tempByteToC)

    fun decodeStatus(full: ByteArray): StatusPacket {
        if (full.isEmpty()) return StatusPacket(raw = full, anomalies = listOf("empty packet"))
        var data = full
        val anomalies = mutableListOf<String>()

        val packetFormat = u8(data, Offset.PACKET_FORMAT)
        var packetType = u8(data, Offset.PACKET_TYPE)
        val declaredLength = u8(data, Offset.PAYLOAD_LENGTH)

        if (packetFormat != null &&
            packetFormat != PACKET_FORMAT_V3_HOME && packetFormat != PACKET_FORMAT_DEBUG
        ) {
            anomalies += "unexpected packet format 0x%02x".format(java.util.Locale.ROOT, packetFormat)
        }
        if (declaredLength != null && data.size < declaredLength + HEADER_LENGTH) {
            anomalies += "incomplete packet: header declares ${declaredLength + HEADER_LENGTH} " +
                "bytes, got ${data.size}"
        }
        // Fields are read only from bytes the checksum covers (#57). Once the whole declared
        // packet is here, that is the declared region minus its last byte, the checksum.
        // Bytes beyond the declared length are never read as fields, however many arrived.
        if (declaredLength != null && full.size >= declaredLength + HEADER_LENGTH) {
            val fieldEnd = maxOf(declaredLength + HEADER_LENGTH - 1, 0)
            if (fieldEnd < FIELDS_END) {
                anomalies += "header declares ${declaredLength + HEADER_LENGTH} bytes, which ends " +
                    "the checked fields at offset ${fieldEnd - 1}; nothing past it is read"
            }
            data = full.copyOfRange(0, fieldEnd)
            // A zero payload length puts the checksum where the packet type is read.
            if (fieldEnd <= Offset.PACKET_TYPE) packetType = null
        }
        if (full.size < MIN_STATUS_LENGTH) {
            anomalies += "packet too short: ${full.size} bytes"
            return StatusPacket(
                raw = full,
                packetFormat = packetFormat,
                packetType = packetType,
                declaredLength = declaredLength,
                anomalies = anomalies,
            )
        }

        val hours = u8(data, Offset.TIME_HOURS)
        val minutes = u8(data, Offset.TIME_MINUTES)
        val seconds = u8(data, Offset.TIME_SECONDS)
        var timeRemainingS: Int? = null
        if (hours != null && minutes != null && seconds != null) {
            timeRemainingS = hours * 3600 + minutes * 60 + seconds
            if (minutes > 59 || seconds > 59) anomalies += "implausible time remaining"
        }

        // Bytes 13-14 are the range the device permits in its CURRENT mode (RL-013).
        val minTempC = temp(data, Offset.MIN_TEMP)
        val maxTempC = temp(data, Offset.MAX_TEMP)
        val actualTempC = temp(data, Offset.ACTUAL_TEMP)
        val targetTempC = temp(data, Offset.TARGET_TEMP)
        val ambientTempC = temp(data, Offset.AMBIENT_TEMP)

        for ((label, value) in listOf(
            "actual" to actualTempC, "target" to targetTempC, "ambient" to ambientTempC,
        )) {
            if (value != null && (value < ABSOLUTE_MIN_C || value > ABSOLUTE_MAX_C)) {
                anomalies += "$label temperature $value C is outside the sanity envelope"
            }
        }
        if (targetTempC != null && minTempC != null && maxTempC != null &&
            (targetTempC < minTempC || targetTempC > maxTempC)
        ) {
            anomalies += "target $targetTempC C is outside the range the device reports for " +
                "this mode ($minTempC-$maxTempC C)"
        }

        val modeRaw = u8(data, Offset.MODE)
        val mode = modeRaw?.let(StatusMode::fromRaw)
        if (modeRaw != null && mode == null) {
            anomalies += "status mode 0x%02x is not a verified mode".format(java.util.Locale.ROOT, modeRaw)
        }

        val fanStep = u8(data, Offset.FAN_STEP)
        var fanPercent: Int? = null
        if (fanStep != null) {
            if (fanStep in FAN_STEP_MIN..FAN_STEP_MAX) {
                fanPercent = fanStepToPercent(fanStep)
            } else {
                anomalies += "fan step $fanStep outside $FAN_STEP_MIN-$FAN_STEP_MAX"
            }
        }

        var checksumOk: Boolean? = null
        if (declaredLength != null && full.size >= declaredLength + HEADER_LENGTH) {
            checksumOk = verifyChecksum(full.copyOfRange(0, declaredLength + HEADER_LENGTH))
            if (!checksumOk) {
                anomalies += "checksum mismatch: the packet is corrupt or mis-reassembled"
            }
        }

        val turboElapsedS =
            if (Offset.TURBO_ELAPSED + 1 < data.size) {
                // Big-endian, unusual for BLE; the data says so (RL-013).
                (u8(data, Offset.TURBO_ELAPSED)!! shl 8) or u8(data, Offset.TURBO_ELAPSED + 1)!!
            } else {
                null
            }
        val maxH = u8(data, Offset.MAX_RUNTIME_HOURS)
        val maxM = u8(data, Offset.MAX_RUNTIME_MINUTES)
        val maxRuntimeS = if (maxH != null && maxM != null) maxH * 3600 + maxM * 60 else null

        return StatusPacket(
            raw = full,
            packetFormat = packetFormat,
            packetType = packetType,
            declaredLength = declaredLength,
            timeRemainingS = timeRemainingS,
            actualTempC = actualTempC,
            targetTempC = targetTempC,
            ambientTempC = ambientTempC,
            mode = mode,
            modeRaw = modeRaw,
            fanStep = fanStep,
            fanPercent = fanPercent,
            minTempC = minTempC,
            maxTempC = maxTempC,
            maxRuntimeS = maxRuntimeS,
            turboElapsedS = turboElapsedS,
            checksumOk = checksumOk,
            anomalies = anomalies,
        )
    }

    /**
     * Whether [data] plausibly begins a status packet. A stray tail fragment has no header;
     * decoding it reads meaning into offsets that hold something else (RL-017).
     */
    fun looksLikePacketStart(data: ByteArray): Boolean {
        if (data.size <= Offset.PACKET_FORMAT) return false
        val format = data[Offset.PACKET_FORMAT].toInt() and 0xFF
        return format == PACKET_FORMAT_V3_HOME || format == PACKET_FORMAT_DEBUG
    }

    /** Join a partial notification with the follow-up read (RL-012). */
    fun reassemble(first: ByteArray, remainder: ByteArray): ByteArray = first + remainder
}
