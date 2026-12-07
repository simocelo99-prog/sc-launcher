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
 * WAKE ORDER (v1.4.10): the NECext POWER code first — the bundled
 * remote (GB326WJN7) family speaks NECext, not the classic Sharp
 * protocol, so the classic codes below could never wake these TVs
 * (field failure 2026-12-06: "None of the IR codes worked"). The
 * classic toggle / discrete-ON codes stay ONLY as later fallback
 * sweep entries. The field test cycles through [WAKE_CODES] if the
 * first one does not wake the TV; the code that works is remembered
 * (see [IrPower]). Discrete Power OFF is NOT in the wake cycle —
 * turning the TV off is the Device Admin API's job (POST
 * /api/power/off) — but it IS in the OFF cycle ([OFF_CODES],
 * v1.4.14): when the TV is ON and the network power-off fails, the
 * IR path must turn it OFF, and the discrete OFF is the only code
 * that can do that without risk of toggling the TV back on. The
 * discrete Power ON is NEVER in the off cycle.
 *
 * NECext POWER (v1.4.10, first wake attempt):
 *  - Protocol NECext, 38 kHz; address 0x7F00 (bytes 00 7F);
 *    POWER command 0x0A (inverse 0xF5); full frame 00 7F 0A F5.
 *  - Sources: Flipper-IRDB Sharp_Aquos_32BG3E.ir (POWER = NECext,
 *    address 00 7F, command 0A F5) + an Egyptian TV-repair
 *    technician's post (user code 007F, POWER 0AF5) — independent
 *    corroboration. CAVEAT: the IR file is for a Sharp Aquos
 *    32BG3E, not the exact 4T-C65FL6EX / 4T-C65DL6EX — same remote
 *    family / platform, so a high-confidence candidate, NOT a
 *    model-exact verified code. Field test decides.
 *  - One code set covers BOTH models (same GB326 remote family);
 *    no separate DL6EX code is needed. POWER is a toggle; this set
 *    has no discrete on/off.
 *  - Pattern: leader 9 ms mark + 4.5 ms space; bit mark 560 us,
 *    0 = 560 us space, 1 = 1690 us space; 32 bits LSB-first per
 *    byte; final 560 us mark + 40 ms gap. Copied verbatim from the
 *    research file (see NECEXT_POWER_PATTERN); do not re-derive.
 *  - NOT included: the unverified IRPlus "Sharp-GJ210" lead
 *    (WINLIRC_NEC1 0xBD 0x807F) — a different model family.
 *
 * NECext BUTTON MAP (same address 00 7F, 38 kHz) — comment only,
 * for future use; no behavior change (v1.4.10):
 * POWER 0A/F5, MUTE 50/AF, VOL+ 1E/E1, VOL- 5F/A0, CH+ 1F/E0,
 * CH- 5C/A3, Source 53/AC, Menu 57/A8, Up 5E/A1, Down 56/A9,
 * Left 5B/A4, Right 58/A7, OK 5A/A5, Exit 4E/B1, Info 0B/F4.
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
        val description: String,
        /**
         * Raw ConsumerIrManager pattern (microseconds) for codes that
         * are NOT Sharp-protocol codes (the NECext code below) —
         * transmitted verbatim by [patternFor]. Null for classic
         * Sharp (device, function) codes. device/function are unused
         * (-1) when this is set. Never compared for equality, so the
         * array's reference equality is irrelevant here.
         */
        val rawPattern: IntArray? = null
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

    /**
     * NECext POWER pattern (v1.4.10) — ConsumerIrManager.transmit()
     * microseconds at 38,000 Hz, copied VERBATIM from the research
     * file (~/workspace/goals/sc-launcher/hidden_files/
     * ir-power-code-fl6ex-dl6ex.md). 68 elements: leader 9000/4500,
     * 32 bits (560 mark + 560/1690 space, LSB-first per byte:
     * 00 7F 0A F5), final 560 mark + 40000 gap. Do not re-derive.
     */
    val NECEXT_POWER_PATTERN: IntArray = intArrayOf(
        9000, 4500,
        // Byte 0x00: 0,0,0,0,0,0,0,0
        560, 560, 560, 560, 560, 560, 560, 560,
        560, 560, 560, 560, 560, 560, 560, 560,
        // Byte 0x7F: 1,1,1,1,1,1,1,0
        560, 1690, 560, 1690, 560, 1690, 560, 1690,
        560, 1690, 560, 1690, 560, 1690, 560, 560,
        // Byte 0x0A: 0,1,0,1,0,0,0,0
        560, 560, 560, 1690, 560, 560, 560, 1690,
        560, 560, 560, 560, 560, 560, 560, 560,
        // Byte 0xF5: 1,0,1,0,1,1,1,1
        560, 1690, 560, 560, 560, 1690, 560, 560,
        560, 1690, 560, 1690, 560, 1690, 560, 1690,
        // Final mark + gap
        560, 40000
    )

    /**
     * NECext POWER toggle (v1.4.10, FIRST wake attempt) for the
     * GB326WJN7 remote family (Sharp 4T-C65FL6EX + 4T-C65DL6EX).
     * Not a Sharp-protocol code — device/function are unused (-1);
     * the raw pattern above is transmitted verbatim.
     */
    val POWER_NECEXT = IrCode(
        id = "power_necext",
        device = -1,
        function = -1,
        description = "Power toggle (NECext, GB326 remote family)",
        rawPattern = NECEXT_POWER_PATTERN
    )

    /** Wake cycle order: NECext first, then the classic Sharp codes
     *  ONLY as fallbacks (they never woke these TVs — see header). */
    val WAKE_CODES: List<IrCode> = listOf(POWER_NECEXT, POWER_TOGGLE, POWER_ON)

    /**
     * Power-off cycle order (v1.4.14): the toggles first (NECext,
     * then the classic toggle), then the discrete Power OFF last —
     * the only code that turns the TV off without any risk of
     * toggling it back on. Discrete Power ON is deliberately NOT
     * here: sending it while turning the TV off would defeat the
     * purpose. The off sweep stops only when the TV stops answering
     * ping — never on a ping success (see RemoteFragment).
     */
    val OFF_CODES: List<IrCode> = listOf(POWER_NECEXT, POWER_TOGGLE, POWER_OFF)

    /**
     * Build the ConsumerIrManager pattern (microseconds, alternating
     * on/off starting with on) for one code: the 15-bit frame, then
     * its inverted repeat, each followed by a trailing mark + gap.
     * For POWER_ON this reproduces the published Pronto hex exactly.
     * A code with a raw pattern (POWER_NECEXT) is returned verbatim
     * (a fresh copy) — it is never re-encoded.
     */
    fun patternFor(code: IrCode): IntArray {
        code.rawPattern?.let { return it.copyOf() }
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
