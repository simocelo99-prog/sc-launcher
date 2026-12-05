package com.sc.launcher.remote

import android.content.Context
import android.hardware.ConsumerIrManager

/**
 * IR wake for the Sharp TV (v1.3.8, phone-side only, no TV code).
 *
 * The user's phone (RedMagic 11 Pro) has an IR blaster, so the POWER
 * button can WAKE the TV as well as put it to sleep:
 *  - TV awake/reachable -> POST /api/power/off (Device Admin lockNow).
 *  - TV asleep/unreachable -> transmit a Sharp power IR code.
 *
 * The emitter is checked at runtime with hasIrEmitter(): a phone
 * without a blaster simply reports so (see the RemoteFragment wake
 * flow) and the POWER button keeps its Device-Admin-only behavior.
 * The working variant is remembered in SharedPreferences so the next
 * wake starts with the code that worked last time.
 */
object IrPower {

    private const val PREFS = "sc_launcher_ir"
    private const val KEY_VARIANT = "power_variant_index"

    /** True when this phone has an IR emitter (API 19+). */
    fun hasIrEmitter(context: Context): Boolean {
        val ir = context.getSystemService(Context.CONSUMER_IR_SERVICE)
            as? ConsumerIrManager ?: return false
        return try {
            ir.hasIrEmitter()
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Transmit one Sharp power code at 38 kHz. False when there is no
     * IR emitter or the transmit threw — the caller shows the
     * no-emitter message, never a dead button.
     */
    fun transmit(context: Context, code: SharpIrCodes.IrCode): Boolean {
        val ir = context.getSystemService(Context.CONSUMER_IR_SERVICE)
            as? ConsumerIrManager ?: return false
        if (!ir.hasIrEmitter()) return false
        return try {
            ir.transmit(
                SharpIrCodes.CARRIER_FREQUENCY_HZ,
                SharpIrCodes.patternFor(code)
            )
            true
        } catch (e: Exception) {
            false
        }
    }

    /** Index into [SharpIrCodes.WAKE_CODES] that worked last time. */
    fun savedVariantIndex(context: Context): Int {
        val index = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_VARIANT, 0)
        return index.coerceIn(0, SharpIrCodes.WAKE_CODES.size - 1)
    }

    /** Remember the variant that woke the TV, so it is tried first. */
    fun saveVariantIndex(context: Context, index: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt(KEY_VARIANT, index.coerceIn(0, SharpIrCodes.WAKE_CODES.size - 1))
            .apply()
    }
}
