package com.sc.launcher.remote

/**
 * Sharp TV power IR codes for the IR wake (v1.3.8, phone-side only).
 *
 * SOURCES (verified public sources, no code invented):
 *  - RemoteCentral, "Sharp discretes - again!" (rc-custom thread 9854)
 *    and "Full Set Of Discrete IR for Sharp Aquos models" (rc-touch
 *    thread 3012): Pronto hex for Power ON (device 17, function 74)
 *    and Power OFF (device 17, function 75). The two threads agree
 *    byte-for-byte on the Power ON code.
 *  - JP1 / hifi-remote.com, "Sharp Aquos TV Discrete codes" (t=1222):
 *    the official Sharp command list — Sharp:01:022 POWER (toggle),
 *    Sharp:17:074 Power On, Sharp:17:075 Power Off — with a user
 *    confirming "The Power On and Power Off codes work fine."
 *    ("Generally the TV uses code 0093 which is for Sharp device 1.")
 *
 * PROTOCOL (decoded from the published Pronto hex, not assumed):
 * Sharp protocol, 38 kHz carrier. One frame is 15 bits — device (5
 * bits, MSB first), function (8 bits, LSB first), trailing bits "10"
 * — then the same 15 bits sent again fully inverted (trailing "01").
 * Verified: decoding the Power ON Pronto hex gives device 17,
 * function 0x4A (74); Power OFF gives device 17, function 0x4B (75).
 * Bit timings come straight from the Pronto hex (1 Pronto unit =
 * 26.30 us at the 0x006D carrier word): mark 263 us (0x000A),
 * space 789 us for a 0 (0x001E), 1841 us for a 1 (0x0046), and a
 * 43,572 us gap (0x0679) after each frame's trailing mark.
 * The encoder was verified against both published Pronto strings:
 * patternFor(POWER_ON) and patternFor(POWER_OFF) reproduce them
 * exactly (microsecond-for-microsecond after Pronto rounding).
 *
 * WAKE ORDER: the toggle first — it is the code the bundled remote
 * (GB326WJ7 / GB326WJN7) power key itself sends, so it is the code
 * the Sharp 4T is guaranteed to understand — then the discrete Power
 * ON (device 17), which some Sharp models ignore. The field test
 * cycles through [WAKE_CODES] if the first one does not wake the TV;
 * the code that works is remembered (see [IrPower]) and tried first
 * next time. Discrete Power OFF is bundled for completeness but is
 * NOT in the wake cycle — turning the TV off is the Device Admin
 * API's job (POST /api/power/off).
 */
object SharpIrCodes {

    const val CARRIER_FREQUENCY_HZ = 38000

    // Pronto-derived timings (microseconds) — see the header comment.
    private const val MARK_US = 263
    private const val SPACE_ZERO_US = 789
    private const val SPACE_ONE_US = 1841
    private const val FRAME_GAP_US = 43572

    /** One Sharp power command: (device, function) in the Sharp protocol. */
    data class IrCode(
        val id: String,
        val device: Int,
        val function: Int,
        val description: String
    )

    /** The bundled remote's own power key: toggle (JP1 Sharp:01:022). */
    val POWER_TOGGLE = IrCode(
        id = "power_toggle",
        device = 1,
        function = 22,
        description = "Power toggle (bundled remote key)"
    )

    /** Discrete Power ON (RemoteCentral / JP1 Sharp:17:074). */
    val POWER_ON = IrCode(
        id = "power_on",
        device = 17,
        function = 74,
        description = "Power ON (discrete)"
    )

    /** Discrete Power OFF (RemoteCentral / JP1 Sharp:17:075). */
    val POWER_OFF = IrCode(
        id = "power_off",
        device = 17,
        function = 75,
        description = "Power OFF (discrete)"
    )

    /** Wake cycle order: toggle first, then discrete ON. */
    val WAKE_CODES: List<IrCode> = listOf(POWER_TOGGLE, POWER_ON)

    /**
     * Build the ConsumerIrManager pattern (microseconds, alternating
     * on/off starting with on) for one code: the 15-bit frame, then
     * its inverted repeat, each followed by a trailing mark + gap.
     * For POWER_ON this reproduces the published Pronto hex exactly.
     */
    fun patternFor(code: IrCode): IntArray {
        val bits = frameBits(code.device, code.function)
        val out = ArrayList<Int>(64)
        appendFrame(out, bits)
        appendFrame(out, bits.map { !it })
        return out.toIntArray()
    }

    /** The 15-bit Sharp frame: device MSB-first, function LSB-first, "10". */
    private fun frameBits(device: Int, function: Int): List<Boolean> {
        val bits = ArrayList<Boolean>(15)
        for (i in 4 downTo 0) bits.add(device and (1 shl i) != 0)
        for (i in 0 until 8) bits.add(function and (1 shl i) != 0)
        bits.add(true)
        bits.add(false)
        return bits
    }

    private fun appendFrame(out: MutableList<Int>, bits: List<Boolean>) {
        for (bit in bits) {
            out.add(MARK_US)
            out.add(if (bit) SPACE_ONE_US else SPACE_ZERO_US)
        }
        out.add(MARK_US)
        out.add(FRAME_GAP_US)
    }
}
