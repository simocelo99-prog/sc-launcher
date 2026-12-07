package com.sc.launcher.remote

import android.content.Context
import android.hardware.ConsumerIrManager
import android.util.Log

/**
 * IR wake for the Sharp TV (v1.3.8, phone-side only, no TV code).
 *
 * The user's phone (RedMagic 11 Pro) has an IR blaster, so the POWER
 * button can WAKE the TV as well as put it to sleep:
 *  - TV awake/reachable -> POST /api/power/off (Device Admin lockNow).
 *  - TV asleep/unreachable -> transmit a power IR code: NECext first
 *    (v1.4.10, the GB326 remote family's real protocol), then the
 *    classic Sharp codes only as fallbacks (see SharpIrCodes).
 *
 * The emitter is checked at runtime with hasIrEmitter(): a phone
 * without a blaster simply reports so (see the RemoteFragment wake
 * flow) and the POWER button keeps its Device-Admin-only behavior.
 * The working variant is remembered in SharedPreferences (see
 * [saveVariantIndex]) as the record of what worked — but a fresh
 * wake cycle still always starts with the NECext code
 * (WAKE_CODES[0], v1.4.10); the remembered index does not change
 * the next cycle's starting code.
 */
object IrPower {

    private const val TAG = "IrPower"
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
     * Transmit one wake power code at 38 kHz — the NECext raw pattern
     * or a classic Sharp code (see SharpIrCodes.patternFor). False
     * when there is no IR emitter or the transmit threw — the caller
     * shows the no-emitter message, never a dead button.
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
            // v1.4.11: log the failure — the caller only sees false,
            // and "the blaster never fired" vs "transmit threw" are
            // different causes in the next field test.
            Log.w(TAG, "IR transmit failed for ${code.id}", e)
            false
        }
    }

    /**
     * Index into [SharpIrCodes.WAKE_CODES] that worked last time.
     * Kept as the record of what worked; RemoteFragment.startIrPower
     * does NOT read this — a fresh wake cycle always starts at
     * WAKE_CODES[0] (NECext, v1.4.10). Only wake-mode successes are
     * saved here, never off-mode ones (OFF_CODES has a different
     * order — see RemoteFragment.attemptIrPower, v1.4.14).
     */
    fun savedVariantIndex(context: Context): Int {
        val index = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_VARIANT, 0)
        return index.coerceIn(0, SharpIrCodes.WAKE_CODES.size - 1)
    }

    /** Remember the variant that woke the TV (record of what worked). */
    fun saveVariantIndex(context: Context, index: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt(KEY_VARIANT, index.coerceIn(0, SharpIrCodes.WAKE_CODES.size - 1))
            .apply()
    }
}
