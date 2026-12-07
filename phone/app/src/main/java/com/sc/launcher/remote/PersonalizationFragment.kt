package com.sc.launcher.remote

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.util.Base64
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Collections

/**
 * SC Personalization screen — all six settings, applied live on the TV:
 *  (a) lighting/glow color — preset neon swatches (same accent as /api/theme);
 *  (b) icon size — small / medium / large;
 *  (b2) icon shape — rounded / square / circle;
 *  (b2b) icon style — "neon" glow treatment vs "flat" treatment
 *      (POST /api/personalization {"iconStyle":"neon"|"flat"} — same field
 *      name as the TV app; a TV that ignores unknown fields just keeps
 *      its current style, and GET defaults a missing field to "neon");
 *  (b3) font size — small / medium / large;
 *  (c) section order — drag the home rows (hero, Quick Access, Installed
 *      Apps, wallpapers) to reorder them;
 *  (d) clock shape — digital / analog;
 *  (e) background — neon / cinematic / black / custom (custom = send a photo,
 *      same downscale + base64 flow as the Wallpaper screen);
 *  (f) menu transparency — 0–100% slider.
 *
 * Theme Store section at the top lists the TV's themes (GET /api/themes —
 * bundled themes plus the user's own wallpapers from the phone); tapping
 * one applies it live (POST /api/themes/apply). The applied theme is the
 * one whose glow + background + icon shape match the TV's current state.
 *
 * The TV's current values are loaded when the screen opens (GET
 * /api/personalization) so the phone shows the TV's actual state.
 * Only user-initiated changes are posted (partial POST /api/personalization).
 */
class PersonalizationFragment : Fragment() {

    private lateinit var glowRow: ViewGroup
    private lateinit var iconSizeGroup: RadioGroup
    private lateinit var iconShapeGroup: RadioGroup
    private lateinit var iconStyleGroup: RadioGroup
    private lateinit var fontSizeGroup: RadioGroup
    private lateinit var clockGroup: RadioGroup
    private lateinit var transparencyBar: SeekBar
    private lateinit var transparencyLabel: TextView
    private lateinit var sectionAdapter: SectionAdapter
    private lateinit var themeAdapter: ThemeAdapter
    private lateinit var themeStatus: TextView
    private lateinit var statusText: TextView

    private var sections: MutableList<String> = ArrayList(Personalization.DEFAULT_SECTION_ORDER)
    private var themes: MutableList<Theme> = ArrayList()
    private var appliedThemeId: String? = null
    private var loaded = false
    private var currentGlow: String = "#38BDF8"
    private var currentBackground: String = "neon"

    private fun activity(): MainActivity = requireActivity() as MainActivity

    private val pickPhoto = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) sendCustomBackground(uri)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        val view = inflater.inflate(R.layout.fragment_personalization, container, false)
        glowRow = view.findViewById(R.id.glow_row)
        iconSizeGroup = view.findViewById(R.id.icon_size_group)
        iconShapeGroup = view.findViewById(R.id.icon_shape_group)
        iconStyleGroup = view.findViewById(R.id.icon_style_group)
        fontSizeGroup = view.findViewById(R.id.font_size_group)
        clockGroup = view.findViewById(R.id.clock_group)
        transparencyBar = view.findViewById(R.id.transparency_bar)
        transparencyLabel = view.findViewById(R.id.transparency_label)
        transparencyLabel.text = getString(R.string.transparency_value, 85)
        themeStatus = view.findViewById(R.id.theme_status)
        statusText = view.findViewById(R.id.personalization_status)

        // Theme Store: list of the TV's themes, tap one to apply it live.
        val themeRecycler = view.findViewById<RecyclerView>(R.id.theme_recycler)
        themeRecycler.layoutManager = LinearLayoutManager(requireContext())
        themeAdapter = ThemeAdapter()
        themeRecycler.adapter = themeAdapter

        // (a) Glow presets. Swatches share the row width equally (weight 1)
        // so they fit any screen width — a fixed pixel size would be tiny
        // on high-density phones and overflow on small ones.
        val glows = listOf("#38BDF8", "#8B5CF6", "#22D3EE", "#EC4899", "#E8B84B", "#34D399")
        val swatchHeight = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, 40f, resources.displayMetrics
        ).toInt()
        val swatchMargin = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, 4f, resources.displayMetrics
        ).toInt()
        for (hex in glows) {
            val swatch = Button(requireContext()).apply {
                text = ""
                setBackgroundColor(android.graphics.Color.parseColor(hex))
                layoutParams = LinearLayout.LayoutParams(0, swatchHeight, 1f).apply {
                    marginEnd = swatchMargin
                }
            }
            swatch.setOnClickListener { postFields(JSONObject().put("glow", hex)) }
            glowRow.addView(swatch)
        }

        // (b) Icon size.
        iconSizeGroup.setOnCheckedChangeListener { _, checkedId ->
            if (!loaded) return@setOnCheckedChangeListener
            val size = when (checkedId) {
                R.id.icon_small -> "small"
                R.id.icon_large -> "large"
                else -> "medium"
            }
            postFields(JSONObject().put("iconSize", size))
        }

        // (b2) Icon shape — rounded / square / circle.
        iconShapeGroup.setOnCheckedChangeListener { _, checkedId ->
            if (!loaded) return@setOnCheckedChangeListener
            val shape = when (checkedId) {
                R.id.icon_square -> "square"
                R.id.icon_circle -> "circle"
                else -> "rounded"
            }
            postFields(JSONObject().put("iconShape", shape))
        }

        // (b2b) Icon style — neon glow treatment vs flat treatment.
        // Same field name as the TV app ("iconStyle"); a TV that does not
        // know it yet ignores the unknown field and nothing breaks.
        iconStyleGroup.setOnCheckedChangeListener { _, checkedId ->
            if (!loaded) return@setOnCheckedChangeListener
            val style = if (checkedId == R.id.icon_style_flat) "flat" else "neon"
            postFields(JSONObject().put("iconStyle", style))
        }

        // (b3) Font size — small / medium / large.
        fontSizeGroup.setOnCheckedChangeListener { _, checkedId ->
            if (!loaded) return@setOnCheckedChangeListener
            val size = when (checkedId) {
                R.id.font_small -> "small"
                R.id.font_large -> "large"
                else -> "medium"
            }
            postFields(JSONObject().put("fontSize", size))
        }

        // (c) Section order — drag rows.
        val recycler = view.findViewById<RecyclerView>(R.id.section_recycler)
        recycler.layoutManager = LinearLayoutManager(requireContext())
        sectionAdapter = SectionAdapter()
        recycler.adapter = sectionAdapter
        val touchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0
        ) {
            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                val from = viewHolder.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                Collections.swap(sections, from, to)
                sectionAdapter.notifyItemMoved(from, to)
                return true
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}
            override fun isLongPressDragEnabled(): Boolean = true
            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                postFields(JSONObject().put("sectionOrder", JSONArray(sections)))
            }
        })
        touchHelper.attachToRecyclerView(recycler)

        // (d) Clock shape.
        clockGroup.setOnCheckedChangeListener { _, checkedId ->
            if (!loaded) return@setOnCheckedChangeListener
            val clock = if (checkedId == R.id.clock_analog) "analog" else "digital"
            postFields(JSONObject().put("clock", clock))
        }

        // (e) Background.
        view.findViewById<Button>(R.id.bg_neon).setOnClickListener { setBackground("neon") }
        view.findViewById<Button>(R.id.bg_cinematic).setOnClickListener { setBackground("cinematic") }
        view.findViewById<Button>(R.id.bg_black).setOnClickListener { setBackground("black") }
        view.findViewById<Button>(R.id.bg_custom).setOnClickListener { pickPhoto.launch("image/*") }

        // (f) Menu transparency — posts when the user releases the slider.
        transparencyBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                transparencyLabel.text = getString(R.string.transparency_value, value)
            }

            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {
                if (!loaded || bar == null) return
                postFields(JSONObject().put("menuTransparency", bar.progress))
            }
        })

        return view
    }

    override fun onResume() {
        super.onResume()
        loadCurrent()
    }

    private fun loadCurrent() {
        // v1.2.14: capture the activity on the UI thread BEFORE the
        // background Thread — requireActivity() after a tab switch
        // detaches this fragment throws IllegalStateException.
        val act = activity()
        val client = act.makeClient()
        if (client == null) {
            statusText.visibility = View.GONE
            return
        }
        statusText.visibility = View.VISIBLE
        statusText.text = getString(R.string.loading)
        Thread {
            try {
                val current = client.getPersonalization()
                // Themes are best-effort: an older TV build may not have them.
                val loadedThemes = try {
                    client.getThemes()
                } catch (e: Exception) {
                    emptyList()
                }
                act.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    loaded = false
                    currentGlow = current.glow
                    currentBackground = current.background
                    sections.clear()
                    sections.addAll(current.sectionOrder)
                    sectionAdapter.notifyDataSetChanged()
                    themes.clear()
                    themes.addAll(loadedThemes)
                    appliedThemeId = loadedThemes.firstOrNull { theme ->
                        theme.glow.equals(current.glow, ignoreCase = true) &&
                            theme.background == current.background &&
                            theme.iconShape == current.iconShape
                    }?.id
                    themeAdapter.notifyDataSetChanged()
                    themeStatus.text = if (loadedThemes.isEmpty()) {
                        act.getString(R.string.themes_unavailable)
                    } else {
                        ""
                    }
                    when (current.iconSize) {
                        "small" -> iconSizeGroup.check(R.id.icon_small)
                        "large" -> iconSizeGroup.check(R.id.icon_large)
                        else -> iconSizeGroup.check(R.id.icon_medium)
                    }
                    when (current.iconShape) {
                        "square" -> iconShapeGroup.check(R.id.icon_square)
                        "circle" -> iconShapeGroup.check(R.id.icon_circle)
                        else -> iconShapeGroup.check(R.id.icon_rounded)
                    }
                    iconStyleGroup.check(
                        if (current.iconStyle == "flat") R.id.icon_style_flat
                        else R.id.icon_style_neon
                    )
                    when (current.fontSize) {
                        "small" -> fontSizeGroup.check(R.id.font_small)
                        "large" -> fontSizeGroup.check(R.id.font_large)
                        else -> fontSizeGroup.check(R.id.font_medium)
                    }
                    clockGroup.check(
                        if (current.clock == "analog") R.id.clock_analog else R.id.clock_digital
                    )
                    transparencyBar.progress = current.menuTransparency
                    transparencyLabel.text =
                        act.getString(R.string.transparency_value, current.menuTransparency)
                    markBackgroundButton(current.background)
                    statusText.text = act.getString(R.string.personalization_loaded)
                    loaded = true
                }
            } catch (e: Exception) {
                if (!isAdded) return@Thread
                act.handleApiError(e)
                act.runOnUiThread {
                    if (isAdded) statusText.text = act.getString(R.string.load_failed)
                }
            }
        }.start()
    }

    private fun markBackgroundButton(background: String) {
        val view = view ?: return
        val ids = mapOf(
            "neon" to R.id.bg_neon,
            "cinematic" to R.id.bg_cinematic,
            "black" to R.id.bg_black,
            "custom" to R.id.bg_custom
        )
        for ((key, id) in ids) {
            view.findViewById<Button>(id).isSelected = key == background
        }
    }

    private fun setBackground(background: String) {
        if (background == "custom") return
        currentBackground = background
        markBackgroundButton(background)
        postFields(JSONObject().put("background", background))
    }

    /** Posts one partial update; the change applies live on the TV. */
    private fun postFields(fields: JSONObject) {
        // v1.2.14: capture the activity on the UI thread BEFORE the
        // background Thread (see loadCurrent).
        val act = activity()
        val client = act.makeClient()
        if (client == null) {
            return
        }
        Thread {
            try {
                client.updatePersonalization(fields)
            } catch (e: Exception) {
                if (!isAdded) return@Thread
                act.handleApiError(e)
                act.showToast(act.getString(R.string.save_failed))
            }
        }.start()
    }

    /**
     * Decodes the picked image downsampled so the full-resolution bitmap
     * never sits in memory (same reason as WallpaperFragment).
     * v1.2.14: takes the ContentResolver as a parameter — this runs on a
     * background thread, where requireContext() throws if detached.
     */
    private fun decodeDownsampled(resolver: android.content.ContentResolver, uri: android.net.Uri): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > 1920 || bounds.outHeight / sample > 1080) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
    }

    /** Custom background: photo -> downscale/max 1920x1080/JPEG ~85/~2MB cap
     *  -> POST /api/wallpaper {"image":...} -> background "custom". */
    private fun sendCustomBackground(uri: android.net.Uri) {
        // v1.2.14: capture the activity and the ContentResolver on the
        // UI thread BEFORE the background Thread (see loadCurrent).
        val act = activity()
        val client = act.makeClient()
        if (client == null) {
            return
        }
        val resolver = requireContext().contentResolver
        statusText.text = getString(R.string.preparing_photo)
        Thread {
            try {
                // Decode downsampled (see WallpaperFragment): a full-size
                // phone photo decoded at full resolution can OOM the app.
                val original = decodeDownsampled(resolver, uri)
                    ?: throw IllegalStateException("cannot decode image")
                val scale = minOf(1920f / original.width, 1080f / original.height, 1.0f)
                val bitmap = if (scale < 1.0f) {
                    Bitmap.createScaledBitmap(
                        original,
                        (original.width * scale).toInt(),
                        (original.height * scale).toInt(),
                        true
                    )
                } else {
                    original
                }
                var quality = 85
                var bytes: ByteArray
                do {
                    val out = ByteArrayOutputStream()
                    bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
                    bytes = out.toByteArray()
                    quality -= 15
                } while (bytes.size > 2 * 1024 * 1024 && quality >= 40)
                if (bytes.size > 2 * 1024 * 1024) {
                    act.runOnUiThread {
                        if (!isAdded) return@runOnUiThread
                        statusText.text = act.getString(R.string.photo_too_large)
                    }
                    return@Thread
                }
                client.setWallpaperImage(Base64.encodeToString(bytes, Base64.NO_WRAP))
                client.updatePersonalization(JSONObject().put("background", "custom"))
                act.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    currentBackground = "custom"
                    markBackgroundButton("custom")
                    statusText.text = act.getString(R.string.wallpaper_applied)
                }
            } catch (e: Exception) {
                // Fragment may be gone by now — never touch the activity
                // from this background thread unless still attached.
                if (!isAdded) return@Thread
                act.handleApiError(e)
                act.runOnUiThread {
                    if (isAdded) statusText.text = act.getString(R.string.photo_failed)
                }
            }
        }.start()
    }

    // ------------------------------------------------------------ sections

    private inner class SectionAdapter : RecyclerView.Adapter<SectionViewHolder>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): SectionViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_section, parent, false)
            return SectionViewHolder(view)
        }

        override fun onBindViewHolder(holder: SectionViewHolder, position: Int) {
            holder.bind(sections[position])
        }

        override fun getItemCount(): Int = sections.size
    }

    private inner class SectionViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val labelText: TextView = view.findViewById(R.id.section_label)
        fun bind(section: String) {
            labelText.text = when (section) {
                "hero" -> getString(R.string.section_hero)
                "quick" -> getString(R.string.section_quick)
                "apps" -> getString(R.string.section_apps)
                "wallpapers" -> getString(R.string.section_wallpapers)
                else -> section
            }
        }
    }

    // ------------------------------------------------------------ Theme Store

    /** Localized label for a theme's background value ("neon"/"cinematic"/"black"/"custom"). */
    private fun backgroundLabel(background: String): String = when (background) {
        "cinematic" -> getString(R.string.level_cinematic)
        "black" -> getString(R.string.level_black)
        "custom" -> getString(R.string.bg_custom)
        else -> getString(R.string.level_neon)
    }

    /** Localized label for a theme's icon-shape value ("rounded"/"square"/"circle"). */
    private fun iconShapeLabel(shape: String): String = when (shape) {
        "square" -> getString(R.string.icon_square)
        "circle" -> getString(R.string.icon_circle)
        else -> getString(R.string.icon_rounded)
    }

    private inner class ThemeAdapter : RecyclerView.Adapter<ThemeViewHolder>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ThemeViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_theme, parent, false)
            return ThemeViewHolder(view)
        }

        override fun onBindViewHolder(holder: ThemeViewHolder, position: Int) {
            holder.bind(themes[position])
        }

        override fun getItemCount(): Int = themes.size
    }

    private inner class ThemeViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val swatch: View = view.findViewById(R.id.theme_swatch)
        private val nameText: TextView = view.findViewById(R.id.theme_name)
        private val detailText: TextView = view.findViewById(R.id.theme_detail)

        fun bind(theme: Theme) {
            val isApplied = theme.id == appliedThemeId
            nameText.text = if (isApplied) {
                getString(R.string.theme_applied_name, theme.name)
            } else {
                theme.name
            }
            detailText.text = getString(
                R.string.theme_detail,
                backgroundLabel(theme.background),
                iconShapeLabel(theme.iconShape)
            )
            try {
                swatch.setBackgroundColor(android.graphics.Color.parseColor(theme.glow))
            } catch (e: IllegalArgumentException) {
                swatch.setBackgroundColor(android.graphics.Color.parseColor("#38BDF8"))
            }
            itemView.isSelected = isApplied
            // Tap a theme to apply it live on the TV.
            itemView.setOnClickListener { applyTheme(theme) }
        }
    }

    private fun applyTheme(theme: Theme) {
        // v1.2.14: capture the activity on the UI thread BEFORE the
        // background Thread (see loadCurrent).
        val act = activity()
        val client = act.makeClient()
        if (client == null) {
            return
        }
        Thread {
            try {
                client.applyTheme(theme.id)
                act.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    act.showToast(act.getString(R.string.theme_applied, theme.name))
                }
                // Applying a theme changes glow/background/icon shape on the
                // TV — reload so every control shows the new live state.
                // v1.2.14: loadCurrent() must run on the UI thread
                // (it captures the activity up front) — never call it
                // straight from this background thread.
                act.runOnUiThread { if (isAdded) loadCurrent() }
            } catch (e: Exception) {
                if (!isAdded) return@Thread
                act.handleApiError(e)
                act.showToast(act.getString(R.string.theme_apply_failed))
            }
        }.start()
    }
}
