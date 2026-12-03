package com.sc.launcher.remote

import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import androidx.fragment.app.Fragment

/**
 * Full remote: D-pad (up/down/left/right + OK), Back, Home,
 * Volume up/down and Mute. Every button sends POST /api/key and gives
 * haptic feedback. Hold-to-repeat is intentionally not in v1.
 */
class RemoteFragment : Fragment() {

    private fun activity(): MainActivity = requireActivity() as MainActivity

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        val view = inflater.inflate(R.layout.fragment_remote, container, false)
        bindKey(view, R.id.btn_up, "up")
        bindKey(view, R.id.btn_down, "down")
        bindKey(view, R.id.btn_left, "left")
        bindKey(view, R.id.btn_right, "right")
        bindKey(view, R.id.btn_ok, "ok")
        bindKey(view, R.id.btn_back, "back")
        bindKey(view, R.id.btn_home, "home")
        bindKey(view, R.id.btn_vol_up, "vol_up")
        bindKey(view, R.id.btn_vol_down, "vol_down")
        bindKey(view, R.id.btn_mute, "mute")
        return view
    }

    private fun bindKey(view: View, buttonId: Int, key: String) {
        view.findViewById<Button>(buttonId).setOnClickListener { button ->
            button.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            activity().sendKey(key)
        }
    }
}
