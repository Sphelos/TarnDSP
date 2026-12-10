package me.timschneeberger.rootlessjamesdsp.utils

import android.content.Context
import android.content.res.ColorStateList
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.dpToPx
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.resolveColorAttribute
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.toast
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences

/**
 * Simple, tactile dialog for editing, randomizing, and saving favorite background texture seeds.
 */
object TextureSeedDialog {

    fun show(context: Context, prefs: Preferences.App, onUpdated: () -> Unit) {
        val pad = 20.dpToPx
        val primary = context.resolveColorAttribute(com.google.android.material.R.attr.colorPrimary)
        val surface = context.resolveColorAttribute(com.google.android.material.R.attr.colorSurface)
        val outline = context.resolveColorAttribute(com.google.android.material.R.attr.colorOutlineVariant)
        val onSurface = context.resolveColorAttribute(com.google.android.material.R.attr.colorOnSurface)
        val onSurfaceVar = context.resolveColorAttribute(com.google.android.material.R.attr.colorOnSurfaceVariant)
        val primaryContainer = context.resolveColorAttribute(com.google.android.material.R.attr.colorPrimaryContainer)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, 12.dpToPx, pad, 4.dpToPx)
        }

        val hintLabel = TextView(context).apply {
            text = context.getString(R.string.bg_texture_seed_dialog_hint)
            setTextColor(onSurfaceVar)
            textSize = 12.5f
        }
        root.addView(hintLabel)

        val inputRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = 12.dpToPx }
        }

        val seedInput = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "0"
            setText(SurfaceTextureEngine.currentSeed(prefs).toString())
            setSelectAllOnFocus(true)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        inputRow.addView(seedInput)

        val rollBtn = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = context.getString(R.string.bg_texture_seed_roll)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = 8.dpToPx }
        }
        inputRow.addView(rollBtn)
        root.addView(inputRow)

        val actionRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = 8.dpToPx }
        }

        val saveBtn = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = context.getString(R.string.bg_texture_seed_save)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val resetBtn = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = context.getString(R.string.bg_texture_seed_reset)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = 8.dpToPx
            }
        }
        actionRow.addView(saveBtn)
        actionRow.addView(resetBtn)
        root.addView(actionRow)

        val savedHeader = TextView(context).apply {
            text = context.getString(R.string.bg_texture_seed_saved_header)
            setTextColor(onSurfaceVar)
            textSize = 11.5f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = 14.dpToPx }
        }
        root.addView(savedHeader)

        val savedChips = ChipGroup(context).apply {
            chipSpacingHorizontal = 6.dpToPx
            chipSpacingVertical = 6.dpToPx
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = 6.dpToPx }
        }
        root.addView(savedChips)

        fun applySeed(seed: Int) {
            val clamped = seed.coerceIn(0, 999999)
            prefs.set(R.string.key_appearance_bg_texture_seed, clamped)
            seedInput.setText(clamped.toString())
            onUpdated()
        }

        fun rebuildSavedChips() {
            savedChips.removeAllViews()
            val saved = SurfaceTextureEngine.loadSavedSeeds(prefs)
            savedHeader.visibility = if (saved.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE
            savedChips.visibility = if (saved.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE
            val activeSeed = SurfaceTextureEngine.currentSeed(prefs)
            saved.forEach { s ->
                val active = s == activeSeed
                val chip = Chip(context).apply {
                    text = "#$s"
                    isCloseIconVisible = true
                    chipStrokeWidth = 1.dpToPx.toFloat()
                    chipStrokeColor = ColorStateList.valueOf(if (active) primary else outline)
                    chipBackgroundColor = ColorStateList.valueOf(if (active) primaryContainer else surface)
                    setTextColor(if (active) primary else onSurface)
                    setOnClickListener {
                        applySeed(s)
                        rebuildSavedChips()
                    }
                    setOnCloseIconClickListener {
                        SurfaceTextureEngine.removeSavedSeed(prefs, s)
                        rebuildSavedChips()
                        onUpdated()
                    }
                }
                savedChips.addView(chip)
            }
        }

        rollBtn.setOnClickListener {
            val next = SurfaceTextureEngine.rollRandomSeed(prefs)
            seedInput.setText(next.toString())
            rebuildSavedChips()
            onUpdated()
        }

        saveBtn.setOnClickListener {
            val entered = seedInput.text?.toString()?.trim()?.toIntOrNull()
                ?: SurfaceTextureEngine.currentSeed(prefs)
            applySeed(entered)
            val added = SurfaceTextureEngine.saveSeed(prefs, entered)
            rebuildSavedChips()
            onUpdated()
            if (added) {
                context.toast(context.getString(R.string.bg_texture_seed_saved_toast, entered), false)
            }
        }

        resetBtn.setOnClickListener {
            applySeed(0)
            rebuildSavedChips()
        }

        rebuildSavedChips()

        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.appearance_bg_texture_seed_title)
            .setView(root)
            .setPositiveButton(R.string.custom_theme_apply) { _, _ ->
                val entered = seedInput.text?.toString()?.trim()?.toIntOrNull()
                if (entered != null) {
                    applySeed(entered)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
