package me.timschneeberger.rootlessjamesdsp.utils

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.model.preference.AppTheme
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.dpToPx
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.toast
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences

/**
 * Tactile matte palette studio dialog for the single customizable & saveable theme.
 * Lets users customize Accent, Secondary, and Canvas colors via curated mineral swatches,
 * Hue/Saturation/Lightness sliders, or Hex input, and save/load named custom combos.
 */
object CustomThemeDialog {

    private val mineralSwatches = intArrayOf(
        0xFFD4B28B.toInt(), // Summerwood
        0xFF223F37.toInt(), // Immortal Wreath
        0xFF699B7A.toInt(), // Woodland Sage
        0xFFA1AB74.toInt(), // Lichen
        0xFFFF8449.toInt(), // Tangerine
        0xFF0F445C.toInt(), // Sailor Blue
        0xFF2F9F96.toInt(), // River Teal
        0xFFDF923A.toInt(), // Ochre Amber
        0xFF9C69A8.toInt(), // Amethyst
        0xFFC97AA8.toInt(), // Hydrangea Rose
        0xFFB56E55.toInt(), // Terracotta Clay
        0xFF6E88A8.toInt(), // Slate Cobalt
        0xFF14181A.toInt(), // Matte Obsidian
        0xFF1D232A.toInt(), // Charcoal Slate
        0xFF211C24.toInt(), // Deep Plum
        0xFF15221D.toInt(), // Forest Ink
    )

    fun show(context: Context, prefs: Preferences.App, onApplied: () -> Unit) {
        val current = CustomThemeEngine.currentPalette(prefs)
        val colors = intArrayOf(
            CustomThemeEngine.parseHexSafe(current.accentHex, Color.parseColor(CustomThemeEngine.DEFAULT_ACCENT)),
            CustomThemeEngine.parseHexSafe(current.secondaryHex, Color.parseColor(CustomThemeEngine.DEFAULT_SECONDARY)),
            CustomThemeEngine.parseHexSafe(current.canvasHex, Color.parseColor(CustomThemeEngine.DEFAULT_CANVAS)),
        )
        var activeRole = 0 // 0=Accent, 1=Secondary, 2=Canvas
        var updatingUi = false

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(20.dpToPx, 12.dpToPx, 20.dpToPx, 8.dpToPx)
        }

        // 1. Live miniature preview card
        val previewCard = MaterialCardView(context).apply {
            radius = 14.dpToPx.toFloat()
            cardElevation = 0f
            strokeWidth = 1.dpToPx
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 14.dpToPx }
        }
        val previewCanvas = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(14.dpToPx, 12.dpToPx, 14.dpToPx, 12.dpToPx)
        }
        val previewInnerCard = MaterialCardView(context).apply {
            radius = 10.dpToPx.toFloat()
            cardElevation = 0f
            strokeWidth = 1.dpToPx
        }
        val previewInnerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(12.dpToPx, 10.dpToPx, 12.dpToPx, 10.dpToPx)
        }
        val previewTitle = TextView(context).apply {
            text = context.getString(R.string.custom_theme_preview_title)
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val previewPill = TextView(context).apply {
            text = context.getString(R.string.custom_theme_preview_badge)
            textSize = 11f
            setPadding(10.dpToPx, 4.dpToPx, 10.dpToPx, 4.dpToPx)
        }
        previewInnerRow.addView(previewTitle)
        previewInnerRow.addView(previewPill)
        previewInnerCard.addView(previewInnerRow)
        val previewSub = TextView(context).apply {
            text = context.getString(R.string.custom_theme_preview_sub)
            textSize = 11f
            setPadding(2.dpToPx, 8.dpToPx, 2.dpToPx, 0)
        }
        previewCanvas.addView(previewInnerCard)
        previewCanvas.addView(previewSub)
        previewCard.addView(previewCanvas)
        root.addView(previewCard)

        // 2. Role selector chips
        val roleGroup = ChipGroup(context).apply {
            isSingleSelection = true
            isSelectionRequired = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 10.dpToPx }
        }
        val roleLabels = listOf(
            R.string.custom_theme_role_accent,
            R.string.custom_theme_role_secondary,
            R.string.custom_theme_role_canvas,
        )
        val roleChips = roleLabels.mapIndexed { idx, resId ->
            Chip(context).apply {
                id = View.generateViewId()
                text = context.getString(resId)
                isCheckable = true
                isChecked = idx == 0
                roleGroup.addView(this)
            }
        }
        root.addView(roleGroup)

        // 3. Curated mineral swatches strip
        val swatchScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 12.dpToPx }
        }
        val swatchRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        swatchScroll.addView(swatchRow)
        root.addView(swatchScroll)

        // 4. Hex input + HSL sliders
        val hexInput = EditText(context).apply {
            hint = "#D4B28B"
            isSingleLine = true
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 8.dpToPx }
        }
        root.addView(hexInput)

        fun makeSliderRow(label: String, maxVal: Int): Pair<LinearLayout, SeekBar> {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 3.dpToPx, 0, 3.dpToPx)
            }
            val tv = TextView(context).apply {
                text = label
                textSize = 12f
                minWidth = 72.dpToPx
            }
            val sb = SeekBar(context).apply {
                max = maxVal
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            row.addView(tv)
            row.addView(sb)
            return row to sb
        }

        val (hueRow, hueSeek) = makeSliderRow(context.getString(R.string.custom_theme_hue), 360)
        val (satRow, satSeek) = makeSliderRow(context.getString(R.string.custom_theme_saturation), 100)
        val (litRow, litSeek) = makeSliderRow(context.getString(R.string.custom_theme_lightness), 100)
        root.addView(hueRow)
        root.addView(satRow)
        root.addView(litRow)

        // 5. Saved custom presets bar
        val savedHeader = TextView(context).apply {
            text = context.getString(R.string.custom_theme_saved_header)
            textSize = 12f
            setPadding(0, 12.dpToPx, 0, 4.dpToPx)
        }
        val savedScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
        }
        val savedRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        savedScroll.addView(savedRow)
        root.addView(savedHeader)
        root.addView(savedScroll)

        fun updatePreviewAndControls(syncSliders: Boolean, syncHex: Boolean) {
            updatingUi = true
            val dark = CustomThemeEngine.isDarkMode(context)
            val amoled = prefs.get<Boolean>(R.string.key_appearance_pure_black)
            val map = CustomThemeEngine.buildColorMapFromSeeds(colors[0], colors[1], colors[2], dark, amoled)

            val bg = map[R.color.custom_background]!!
            val surf = map[R.color.custom_surface]!!
            val onSurf = map[R.color.custom_onSurface]!!
            val onSurfVar = map[R.color.custom_onSurfaceVariant]!!
            val primary = map[R.color.custom_primary]!!
            val onPrimary = map[R.color.custom_onPrimary]!!
            val outline = map[R.color.custom_outlineVariant]!!

            previewCard.strokeColor = outline
            previewCanvas.setBackgroundColor(bg)
            previewInnerCard.setCardBackgroundColor(surf)
            previewInnerCard.strokeColor = outline
            previewTitle.setTextColor(onSurf)
            previewSub.setTextColor(onSurfVar)
            previewPill.setTextColor(onPrimary)
            previewPill.background = GradientDrawable().apply {
                cornerRadius = 10.dpToPx.toFloat()
                setColor(primary)
            }

            val activeColor = colors[activeRole]
            if (syncSliders) {
                val hsl = FloatArray(3)
                ColorUtils.colorToHSL(activeColor, hsl)
                hueSeek.progress = hsl[0].toInt().coerceIn(0, 360)
                satSeek.progress = (hsl[1] * 100f).toInt().coerceIn(0, 100)
                litSeek.progress = (hsl[2] * 100f).toInt().coerceIn(0, 100)
            }
            if (syncHex) {
                val formatted = CustomThemeEngine.formatHex(activeColor)
                if (hexInput.text.toString() != formatted) {
                    hexInput.setText(formatted)
                    hexInput.setSelection(formatted.length)
                }
            }
            updatingUi = false
        }

        fun rebuildSavedChips() {
            savedRow.removeAllViews()
            val presets = CustomThemeEngine.loadSavedPresets(prefs)
            CustomThemeEngine.CURATED_PRESETS.forEach { preset ->
                val chip = Chip(context).apply {
                    text = preset.name
                    isCheckable = false
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { marginEnd = 6.dpToPx }
                    setOnClickListener {
                        colors[0] = CustomThemeEngine.parseHexSafe(preset.accentHex, colors[0])
                        colors[1] = CustomThemeEngine.parseHexSafe(preset.secondaryHex, colors[1])
                        colors[2] = CustomThemeEngine.parseHexSafe(preset.canvasHex, colors[2])
                        updatePreviewAndControls(syncSliders = true, syncHex = true)
                    }
                }
                savedRow.addView(chip)
            }
            val saveBtn = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = context.getString(R.string.custom_theme_save_preset)
                textSize = 12f
                minHeight = 34.dpToPx
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = 8.dpToPx }
                setOnClickListener {
                    val nameInput = EditText(context).apply {
                        hint = context.getString(R.string.custom_theme_preset_name_hint)
                        isSingleLine = true
                    }
                    val padBox = LinearLayout(context).apply {
                        setPadding(20.dpToPx, 8.dpToPx, 20.dpToPx, 0)
                        addView(nameInput, LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ))
                    }
                    MaterialAlertDialogBuilder(context)
                        .setTitle(R.string.custom_theme_save_preset)
                        .setView(padBox)
                        .setPositiveButton(android.R.string.ok) { _, _ ->
                            val name = nameInput.text.toString().trim()
                            if (name.isNotEmpty()) {
                                CustomThemeEngine.saveNamedPreset(
                                    prefs,
                                    CustomThemeEngine.CustomPalette(
                                        name = name,
                                        accentHex = CustomThemeEngine.formatHex(colors[0]),
                                        secondaryHex = CustomThemeEngine.formatHex(colors[1]),
                                        canvasHex = CustomThemeEngine.formatHex(colors[2]),
                                    )
                                )
                                rebuildSavedChips()
                                context.toast(context.getString(R.string.custom_theme_saved_toast, name), false)
                            }
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                }
            }
            savedRow.addView(saveBtn)

            presets.forEach { preset ->
                val chip = Chip(context).apply {
                    text = preset.name
                    isCloseIconVisible = true
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = 6.dpToPx }
                    setOnClickListener {
                        colors[0] = CustomThemeEngine.parseHexSafe(preset.accentHex, colors[0])
                        colors[1] = CustomThemeEngine.parseHexSafe(preset.secondaryHex, colors[1])
                        colors[2] = CustomThemeEngine.parseHexSafe(preset.canvasHex, colors[2])
                        updatePreviewAndControls(syncSliders = true, syncHex = true)
                    }
                    setOnCloseIconClickListener {
                        CustomThemeEngine.deleteNamedPreset(prefs, preset.name)
                        rebuildSavedChips()
                    }
                }
                savedRow.addView(chip)
            }
        }

        // Populate mineral swatches
        mineralSwatches.forEach { swatchColor ->
            val dot = View(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(swatchColor)
                    setStroke(1.dpToPx, 0x44888888)
                }
                layoutParams = LinearLayout.LayoutParams(30.dpToPx, 30.dpToPx).apply {
                    marginEnd = 8.dpToPx
                }
                setOnClickListener {
                    colors[activeRole] = swatchColor
                    updatePreviewAndControls(syncSliders = true, syncHex = true)
                }
            }
            swatchRow.addView(dot)
        }

        roleChips.forEachIndexed { idx, chip ->
            chip.setOnClickListener {
                activeRole = idx
                updatePreviewAndControls(syncSliders = true, syncHex = true)
            }
        }

        val sliderListener = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (updatingUi || !fromUser) return
                colors[activeRole] = ColorUtils.HSLToColor(
                    floatArrayOf(hueSeek.progress.toFloat(), satSeek.progress / 100f, litSeek.progress / 100f)
                )
                updatePreviewAndControls(syncSliders = false, syncHex = true)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        }
        hueSeek.setOnSeekBarChangeListener(sliderListener)
        satSeek.setOnSeekBarChangeListener(sliderListener)
        litSeek.setOnSeekBarChangeListener(sliderListener)

        hexInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (updatingUi) return
                val text = s?.toString()?.trim().orEmpty()
                if (text.length == 7 && text.startsWith("#")) {
                    try {
                        colors[activeRole] = Color.parseColor(text) or (0xFF shl 24)
                        updatePreviewAndControls(syncSliders = true, syncHex = false)
                    } catch (_: Exception) {}
                }
            }
        })

        rebuildSavedChips()
        updatePreviewAndControls(syncSliders = true, syncHex = true)

        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.custom_theme_dialog_title)
            .setView(root)
            .setPositiveButton(R.string.custom_theme_apply) { _, _ ->
                CustomThemeEngine.saveActivePalette(
                    prefs,
                    CustomThemeEngine.formatHex(colors[0]),
                    CustomThemeEngine.formatHex(colors[1]),
                    CustomThemeEngine.formatHex(colors[2]),
                )
                prefs.set(R.string.key_appearance_app_theme, AppTheme.CUSTOM.name)
                onApplied()
            }
            .setNeutralButton(R.string.custom_theme_reset) { _, _ ->
                CustomThemeEngine.saveActivePalette(
                    prefs,
                    CustomThemeEngine.DEFAULT_ACCENT,
                    CustomThemeEngine.DEFAULT_SECONDARY,
                    CustomThemeEngine.DEFAULT_CANVAS,
                )
                prefs.set(R.string.key_appearance_app_theme, AppTheme.CUSTOM.name)
                onApplied()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
