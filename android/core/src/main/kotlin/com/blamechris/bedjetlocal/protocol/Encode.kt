package com.blamechris.bedjetlocal.protocol

/** A command that would be invalid or unsafe to send. Nothing was built, nothing was sent. */
class CommandEncodingException(message: String) : IllegalArgumentException(message)

/**
 * Command encoding: builds byte arrays, sends nothing. Mirror of
 * `src/bedjet_local/protocol/encode.py`. Which modes may actually be *sent* is decided one
 * layer up, in the commander.
 *
 * `internal`: the app module cannot build command bytes. Its only route to the bed is the
 * controller, which goes through the commander's locks and readback.
 */
internal object Encode {
    private const val OPCODE_BUTTON = 0x01
    private const val OPCODE_TIMER = 0x02
    private const val OPCODE_TEMPERATURE = 0x03
    private const val OPCODE_FAN = 0x07

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    fun setMode(mode: CommandMode): ByteArray = bytes(OPCODE_BUTTON, mode.raw)

    fun turnOff(): ByteArray = setMode(CommandMode.OFF)

    fun setFanStep(step: Int): ByteArray {
        if (step !in FAN_STEP_MIN..FAN_STEP_MAX) {
            throw CommandEncodingException("fan step $step outside $FAN_STEP_MIN-$FAN_STEP_MAX")
        }
        return bytes(OPCODE_FAN, step)
    }

    private fun checkFanPercent(percent: Int) {
        if (percent !in FAN_PERCENT_MIN..FAN_PERCENT_MAX) {
            throw CommandEncodingException(
                "fan $percent% is outside the supported $FAN_PERCENT_MIN-$FAN_PERCENT_MAX% range",
            )
        }
    }

    // Math.rint is round-half-even, which is what Python's round() does. No integer percent
    // lands on a tie, but the temperature path does, and the vectors pin both.
    private fun fanPercentToStep(percent: Int): Int =
        Math.rint((percent - FAN_PERCENT_MIN).toDouble() / FAN_PERCENT_STEP).toInt()

    /** The percent the device will actually adopt. Out of range is refused, never snapped inward. */
    fun snapFanPercent(percent: Int): Int {
        checkFanPercent(percent)
        return fanStepToPercent(fanPercentToStep(percent))
    }

    fun setFanPercent(percent: Int): ByteArray {
        checkFanPercent(percent)
        return setFanStep(fanPercentToStep(percent))
    }

    private fun targetRaw(celsius: Double): Int {
        if (!celsius.isFinite()) throw CommandEncodingException("target is not a number")
        val raw = Math.rint(celsius * TEMP_SCALE)
        if (raw < 0 || raw > 0xFF) {
            throw CommandEncodingException("target $celsius C does not fit in one byte")
        }
        return raw.toInt()
    }

    /** [celsius] on the wire's 0.5 C grid. Range is the device's call; see [setTemperature]. */
    fun snapTargetC(celsius: Double): Double = targetRaw(celsius) / TEMP_SCALE

    /**
     * [minC]/[maxC] are the bounds **the device reported for its current mode**. They are
     * required: the range moves with the mode (RL-013). Out of range throws, never clamps.
     */
    fun setTemperature(celsius: Double, minC: Double?, maxC: Double?): ByteArray {
        if (minC == null || maxC == null) {
            throw CommandEncodingException("device-reported bounds are required (RL-013)")
        }
        if (!celsius.isFinite() || celsius < minC || celsius > maxC) {
            throw CommandEncodingException(
                "target $celsius C is outside the $minC-$maxC C range the device reports " +
                    "for its current mode",
            )
        }
        return bytes(OPCODE_TEMPERATURE, targetRaw(celsius))
    }

    /**
     * [maxRuntimeS] is the device-reported maximum for the current mode. Stricter than Python,
     * where it is optional: here a timer is never built without it.
     */
    fun setTimer(hours: Int, minutes: Int, maxRuntimeS: Int?): ByteArray {
        if (hours !in 0..23 || minutes !in 0..59) {
            throw CommandEncodingException("invalid timer $hours:$minutes")
        }
        if (maxRuntimeS == null) {
            throw CommandEncodingException("the device-reported maximum runtime is required")
        }
        if (hours * 3600 + minutes * 60 > maxRuntimeS) {
            throw CommandEncodingException(
                "timer $hours:${"%02d".format(java.util.Locale.ROOT, minutes)} exceeds the ${maxRuntimeS / 60} minute " +
                    "maximum the device reports for its current mode",
            )
        }
        return bytes(OPCODE_TIMER, hours, minutes)
    }
}
