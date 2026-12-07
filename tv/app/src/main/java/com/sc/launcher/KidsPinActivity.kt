package com.sc.launcher

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

/**
 * Kids Mode PIN entry — fully D-pad operable: a 3x4 digit grid plus
 * Delete and Confirm, all focusable with the glowing frame.
 *
 * Modes (intent extra "mode"):
 * - "exit" (default): enter PIN to leave Kids Mode.
 * - "disable": same as exit, used from Settings > Kids Mode.
 * - "change": enter current PIN, then a new PIN (two steps).
 * - "unlock": enter PIN to open one PIN-locked app (extras "package"
 *   + "label"); on a correct PIN the app launches, on a wrong PIN the
 *   prompt stays. Back cancels without launching.
 * - "remove_lock" (v1.4.18): enter the app-lock PIN to REMOVE the
 *   lock from one app (extras "package" + "label"); on a correct PIN
 *   the lock is removed and RESULT_OK is returned, on a wrong PIN the
 *   prompt stays and the lock stays. The tile menu must use this mode
 *   — never setLocked(pkg, false) directly from a menu entry.
 * - "lock_app" (v1.4.18): enter the app-lock PIN to ADD a lock to one
 *   app (same extras + result contract as "remove_lock"). Locking
 *   also goes through the PIN — a child who finds the menu cannot
 *   lock apps the parent then cannot open without the PIN either.
 * - "vault" (v1.4.9): enter PIN to open the Hidden Apps vault; on a
 *   correct PIN HiddenAppsActivity opens, on a wrong PIN the prompt
 *   stays. Back cancels without opening. v1.4.10: the vault PIN is
 *   INDEPENDENT of the master PIN (Prefs.vaultPin, default 0000) —
 *   it is no longer the same PIN as Kids Mode / per-app lock.
 * - "change_vault" (v1.4.10): change the vault PIN — enter the
 *   current vault PIN, then the new PIN twice (the two entries must
 *   match). The Kids Mode exit PIN and the per-app lock PIN are
 *   unchanged by this mode ("change" still owns those).
 *
 * The PIN is stored in SharedPreferences (parental lock, not
 * high-security storage — see Prefs).
 */
class KidsPinActivity : AppCompatActivity(), RemoteBus.Listener {

    private lateinit var prefs: Prefs
    private lateinit var repo: AppRepository
    private var mode: String = "exit"
    private var step = 0 // change: 0 = current PIN, 1 = new PIN.
        // change_vault: 0 = current vault PIN, 1 = new vault PIN,
        // 2 = confirm new vault PIN (must match step 1).
    private var firstPin: String = ""
    private val entered = StringBuilder()
    private var unlockPackage: String = ""
    private var unlockLabel: String = ""

    private lateinit var dots: TextView
    private lateinit var titleView: TextView

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(TvLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mode = intent.getStringExtra("mode") ?: "exit"
        unlockPackage = intent.getStringExtra("package") ?: ""
        unlockLabel = intent.getStringExtra("label") ?: ""
        prefs = Prefs(this)
        repo = AppRepository(this, prefs)
        FocusHelper.accent = prefs.accentColor
        FocusHelper.performanceMode = prefs.performanceMode

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#04081A"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        titleView = TextView(this).apply {
            text = when (mode) {
                "change" -> getString(R.string.pin_enter_current)
                "change_vault" -> getString(R.string.pin_enter_current_vault)
                "unlock" -> getString(R.string.pin_enter_unlock, unlockLabel.ifBlank { getString(R.string.pin_this_app) })
                "remove_lock" -> getString(R.string.pin_enter_remove_lock, unlockLabel.ifBlank { getString(R.string.pin_this_app) })
                "lock_app" -> getString(R.string.pin_enter_lock, unlockLabel.ifBlank { getString(R.string.pin_this_app) })
                "vault" -> getString(R.string.pin_enter_vault)
                else -> getString(R.string.pin_enter_exit)
            }
            textSize = 28f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }
        root.addView(titleView)
        dots = TextView(this).apply {
            text = "○ ○ ○ ○"
            textSize = 40f
            setTextColor(Color.parseColor("#D4AF37"))
            gravity = Gravity.CENTER
            setPadding(0, 24, 0, 32)
        }
        root.addView(dots)

        val grid = GridLayout(this).apply {
            columnCount = 3
            rowCount = 4
        }
        val keys = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "⌫", "0", "✓")
        var first: TextView? = null
        for (key in keys) {
            val cell = TextView(this).apply {
                text = key
                textSize = 32f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                setPadding(48, 28, 48, 28)
                isFocusable = true
                isFocusableInTouchMode = true
                layoutParams = GridLayout.LayoutParams().apply {
                    width = GridLayout.LayoutParams.WRAP_CONTENT
                    height = GridLayout.LayoutParams.WRAP_CONTENT
                    setMargins(8, 8, 8, 8)
                }
            }
            FocusHelper.attach(cell, 16f)
            cell.setOnClickListener { onKey(key) }
            grid.addView(cell)
            if (first == null) first = cell
        }
        root.addView(grid)
        setContentView(root)
        grid.post { first?.requestFocus() }
    }

    override fun onResume() {
        super.onResume()
        // PHONE DIGITS REACH THE PIN SCREEN (v1.3.8 routing fix):
        // the RemoteBus listener lives in MainActivity, which clears
        // it when it pauses — so phone keys never reached this screen
        // and number-pad digits could not type a PIN. While the PIN
        // screen is foreground it registers ITSELF as the listener
        // (same pattern as MainActivity: set in onResume, cleared in
        // onPause only if still ours), so the handoff is clean in
        // both directions.
        RemoteBus.listener = this
    }

    override fun onPause() {
        super.onPause()
        if (RemoteBus.listener == this) RemoteBus.listener = null
    }

    /**
     * Phone remote on the PIN screen: digits type the PIN directly
     * (same onKey() as the physical number keys and the on-screen
     * grid). Arrows move between grid cells via the same
     * RemoteBus.moveFocus() fallback MainActivity uses for synthetic
     * keys (events injected at the Activity level never get the
     * framework's default focus movement); OK clicks the focused
     * cell; Back cancels; Home leaves the screen.
     */
    override fun onRemoteKey(key: String) {
        when (key) {
            "0", "1", "2", "3", "4", "5", "6", "7", "8", "9" -> onKey(key)
            "up" -> RemoteBus.moveFocus(window.decorView, View.FOCUS_UP)
            "down" -> RemoteBus.moveFocus(window.decorView, View.FOCUS_DOWN)
            "left" -> RemoteBus.moveFocus(window.decorView, View.FOCUS_LEFT)
            "right" -> RemoteBus.moveFocus(window.decorView, View.FOCUS_RIGHT)
            "ok" -> window.decorView.findFocus()?.performClick()
            "back" -> onBackPressedDispatcher.onBackPressed()
        }
    }

    override fun onHomeRequested() {
        // Same as Back: leave the PIN screen without unlocking.
        finish()
    }

    // v1.3.5: the physical remote's number keys type the PIN directly
    // (0-9 + numpad, DEL removes the last digit). The on-screen grid
    // stays fully working with arrows + OK — this only adds the keys
    // nothing on screen handled before. Repeats are ignored so a held
    // key cannot type the same digit twice. Works in every mode
    // (exit / disable / change / unlock / vault / change_vault) —
    // they all run through onKey() here. D-pad and OK fall through to
    // the focused key.
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val digit = when (keyCode) {
            KeyEvent.KEYCODE_0, KeyEvent.KEYCODE_NUMPAD_0 -> "0"
            KeyEvent.KEYCODE_1, KeyEvent.KEYCODE_NUMPAD_1 -> "1"
            KeyEvent.KEYCODE_2, KeyEvent.KEYCODE_NUMPAD_2 -> "2"
            KeyEvent.KEYCODE_3, KeyEvent.KEYCODE_NUMPAD_3 -> "3"
            KeyEvent.KEYCODE_4, KeyEvent.KEYCODE_NUMPAD_4 -> "4"
            KeyEvent.KEYCODE_5, KeyEvent.KEYCODE_NUMPAD_5 -> "5"
            KeyEvent.KEYCODE_6, KeyEvent.KEYCODE_NUMPAD_6 -> "6"
            KeyEvent.KEYCODE_7, KeyEvent.KEYCODE_NUMPAD_7 -> "7"
            KeyEvent.KEYCODE_8, KeyEvent.KEYCODE_NUMPAD_8 -> "8"
            KeyEvent.KEYCODE_9, KeyEvent.KEYCODE_NUMPAD_9 -> "9"
            else -> null
        }
        if (digit != null) {
            if (event.repeatCount == 0) onKey(digit)
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_DEL ||
            keyCode == KeyEvent.KEYCODE_FORWARD_DEL
        ) {
            if (event.repeatCount == 0) onKey("⌫")
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun onKey(key: String) {
        when (key) {
            "⌫" -> {
                if (entered.isNotEmpty()) entered.deleteCharAt(entered.length - 1)
            }
            "✓" -> confirm()
            else -> {
                if (entered.length < 4) entered.append(key)
                if (entered.length == 4) confirm()
            }
        }
        updateDots()
    }

    private fun updateDots() {
        dots.text = (0 until 4).joinToString(" ") {
            if (it < entered.length) "●" else "○"
        }
    }

    private fun confirm() {
        val pin = entered.toString()
        if (pin.length != 4) {
            Toast.makeText(this, getString(R.string.pin_enter_4_digits), Toast.LENGTH_SHORT).show()
            return
        }
        when (mode) {
            "change" -> {
                if (step == 0) {
                    if (pin != prefs.kidsPin) {
                        wrongPin()
                        return
                    }
                    firstPin = pin
                    step = 1
                    entered.clear()
                    updateDots()
                    titleView.text = getString(R.string.pin_enter_new)
                    Toast.makeText(this, getString(R.string.pin_now_enter_new), Toast.LENGTH_SHORT).show()
                } else {
                    prefs.kidsPin = pin
                    Toast.makeText(this, getString(R.string.pin_changed), Toast.LENGTH_SHORT).show()
                    finish()
                }
            }
            "unlock" -> {
                if (pin == prefs.kidsPin) {
                    if (unlockPackage.isNotBlank() && !repo.launch(unlockPackage)) {
                        Toast.makeText(this, getString(R.string.app_not_installed), Toast.LENGTH_SHORT).show()
                    }
                    finish()
                } else {
                    wrongPin()
                }
            }
            // v1.4.18 PIN GATE for lock changes: the tile menu routes
            // lock/unlock through here so the parent PIN is verified
            // BEFORE any lock state changes. Correct PIN → the lock
            // is changed, toast, RESULT_OK so the caller refreshes.
            // Wrong PIN → wrongPin() (prompt stays, lock untouched).
            // Back → finish() with no result (lock untouched).
            "remove_lock" -> {
                if (pin == prefs.kidsPin) {
                    if (unlockPackage.isNotBlank()) prefs.setLocked(unlockPackage, false)
                    Toast.makeText(this, getString(R.string.toast_app_unlocked, unlockLabel.ifBlank { unlockPackage }), Toast.LENGTH_SHORT).show()
                    setResult(RESULT_OK)
                    finish()
                } else {
                    wrongPin()
                }
            }
            "lock_app" -> {
                if (pin == prefs.kidsPin) {
                    if (unlockPackage.isNotBlank()) prefs.setLocked(unlockPackage, true)
                    Toast.makeText(this, getString(R.string.toast_app_locked, unlockLabel.ifBlank { unlockPackage }), Toast.LENGTH_SHORT).show()
                    setResult(RESULT_OK)
                    finish()
                } else {
                    wrongPin()
                }
            }
            "vault" -> {
                // v1.4.10: the vault PIN is independent of the Kids /
                // per-app lock PIN — check vaultPin, never kidsPin.
                if (pin == prefs.vaultPin) {
                    startActivity(Intent(this, HiddenAppsActivity::class.java))
                    finish()
                } else {
                    wrongPin()
                }
            }
            "change_vault" -> {
                when (step) {
                    0 -> {
                        if (pin != prefs.vaultPin) {
                            wrongPin()
                            return
                        }
                        step = 1
                        entered.clear()
                        updateDots()
                        titleView.text = getString(R.string.pin_enter_new_vault)
                        Toast.makeText(this, getString(R.string.pin_now_enter_new), Toast.LENGTH_SHORT).show()
                    }
                    1 -> {
                        firstPin = pin
                        step = 2
                        entered.clear()
                        updateDots()
                        titleView.text = getString(R.string.pin_confirm_new_vault)
                    }
                    else -> {
                        if (pin != firstPin) {
                            // Mismatch: back to entering the new PIN
                            // (not the current one — that already
                            // passed), so the user retypes the new
                            // PIN and confirms it again.
                            Toast.makeText(this, getString(R.string.pin_mismatch), Toast.LENGTH_SHORT).show()
                            firstPin = ""
                            step = 1
                            entered.clear()
                            updateDots()
                            titleView.text = getString(R.string.pin_enter_new_vault)
                            return
                        }
                        prefs.vaultPin = pin
                        Toast.makeText(this, getString(R.string.pin_vault_changed), Toast.LENGTH_SHORT).show()
                        finish()
                    }
                }
            }
            else -> {
                if (pin == prefs.kidsPin) {
                    prefs.kidsMode = false
                    Toast.makeText(this, getString(R.string.kids_off), Toast.LENGTH_SHORT).show()
                    // Return to the normal home.
                    val home = Intent(this, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    }
                    startActivity(home)
                    finish()
                } else {
                    wrongPin()
                }
            }
        }
    }

    private fun wrongPin() {
        entered.clear()
        updateDots()
        Toast.makeText(this, getString(R.string.toast_wrong_pin), Toast.LENGTH_SHORT).show()
    }
}
