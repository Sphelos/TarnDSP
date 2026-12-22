package me.timschneeberger.rootlessjamesdsp.preference

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.TypedArray
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.annotation.DrawableRes
import androidx.preference.ListPreference
import androidx.preference.Preference.SummaryProvider
import androidx.preference.PreferenceViewHolder
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.model.preset.Preset
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.dpToPx
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.resolveColorAttribute
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.toast
import timber.log.Timber
import java.io.File
import java.io.InputStream


class FileLibraryPreference(context: Context, attrs: AttributeSet?) :
    ListPreference(context, attrs,
        androidx.preference.R.attr.dialogPreferenceStyle,
        androidx.preference.R.attr.preferenceFragmentListStyle
    ) {

    private val externalFilesDir: File? by lazy { context.getExternalFilesDir(null) }
    var directory: File? = null
    @DrawableRes
    var trailingActionIconRes: Int? = null
    var trailingActionContentDescription: CharSequence? = null
    var onTrailingActionClick: (() -> Unit)? = null
    var type: String = "unknown"
        set(value) {
            field = value

            summaryProvider = SummaryProvider<ListPreference> { pref ->
                val entryText = pref.entry
                val currentValue = pref.value
                val displayText = when {
                    !entryText.isNullOrBlank() -> entryText
                    !currentValue.isNullOrBlank() -> currentValue.substringAfterLast('/').substringBeforeLast('.')
                    else -> null
                }
                if (displayText.isNullOrBlank())
                    if (isLiveprog()) context.getString(R.string.liveprog_no_script_selected)
                    else context.getString(R.string.filelibrary_no_file_selected)
                else
                    displayText
            }

            directory = externalFilesDir?.let { File(it, type) }
        }

    init {
        val styled = context.obtainStyledAttributes(attrs, R.styleable.FileLibraryPreference)
        try {
            type = styled.getString(R.styleable.FileLibraryPreference_type) ?: "unknown"
        } finally {
            styled.recycle()
        }
    }

    override fun onGetDefaultValue(a: TypedArray, index: Int): Any {
        return a.getString(index) as String
    }

    override fun onSetInitialValue(defaultValue: Any?) {
        // Convert old full path convention to new relative paths
        val init = getPersistedString((defaultValue as? String) ?: "")
        val root = externalFilesDir
        value = if (init.startsWith("/") && root != null)
            File(init).toRelativeString(root)
        else
            init
    }

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        val widgetFrame = holder.findViewById(android.R.id.widget_frame) as? ViewGroup ?: return
        val existing = widgetFrame.findViewWithTag<ImageButton>(TAG_TRAILING_ACTION)
        val iconRes = trailingActionIconRes
        val clickAction = onTrailingActionClick
        if (iconRes == null || clickAction == null) {
            existing?.visibility = View.GONE
            return
        }
        val btn = existing ?: ImageButton(context).apply {
            tag = TAG_TRAILING_ACTION
            setBackgroundResource(R.drawable.ripple_control_4dp)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            isFocusable = true
            isClickable = true
            setPadding(7.dpToPx, 7.dpToPx, 7.dpToPx, 7.dpToPx)
            layoutParams = LinearLayout.LayoutParams(36.dpToPx, 36.dpToPx).apply {
                gravity = Gravity.CENTER_VERTICAL
                marginStart = 4.dpToPx
            }
        }.also {
            widgetFrame.addView(it)
        }
        widgetFrame.visibility = View.VISIBLE
        btn.visibility = View.VISIBLE
        btn.setImageResource(iconRes)
        btn.imageTintList = ColorStateList.valueOf(
            context.resolveColorAttribute(com.google.android.material.R.attr.colorOnSurfaceVariant)
        )
        btn.contentDescription = trailingActionContentDescription
        btn.tooltipText = trailingActionContentDescription
        btn.setOnClickListener { clickAction() }
    }

    override fun onClick() {
        refresh()
        super.onClick()
    }

    fun showDialog() {
        refresh()
        preferenceManager.showDialog(this)
    }

    fun refresh() {
        val dir = directory
        if (dir == null || externalFilesDir == null) {
            context.toast(context.getString(R.string.filelibrary_access_fail), false)
            return
        }

        if (type.lowercase() != "unknown" && !dir.exists()) {
            dir.mkdirs()
        }

        initFileList()
    }

    private fun initFileList() {
        val dir = directory ?: return
        val root = externalFilesDir ?: return
        val result = hashMapOf<String, String>()
        dir.list()?.forEach {
            if (hasCorrectExtension(it)) {
                val name = it.substringBeforeLast('.')
                val path = File(dir, it).toRelativeString(root)
                result[name] = path
            }
        }

        val sorted = result.toSortedMap()
        entries = sorted.keys.toTypedArray()
        entryValues = sorted.values.toTypedArray()
    }

    fun hasCorrectExtension(it: String): Boolean {
        return (isIrs() && hasIrsExtension(it)) ||
                (isVdc() && hasVdcExtension(it)) ||
                (isLiveprog() && hasLiveprogExtension(it)) ||
                (isPreset() && hasPresetExtension(it))
    }

    fun hasValidContent(stream: InputStream): Boolean {
        return if (isPreset())
            Preset.validate(stream)
        else
            true
    }

    fun isLiveprog(): Boolean {
        return type.lowercase() == "liveprog"
    }
    fun isVdc(): Boolean {
        return type.lowercase() == "ddc"
    }
    fun isIrs(): Boolean {
        return type.lowercase() == "convolver"
    }
    fun isPreset(): Boolean {
        return type.lowercase() == "presets"
    }

    companion object {
        private const val TAG_TRAILING_ACTION = "tarndsp_file_pref_trailing_action"
        val types = mapOf(
            "Convolver" to listOf(".flac", ".wav", ".irs"),
            "Liveprog" to listOf(".eel"),
            "DDC" to listOf(".vdc"),
            "Presets" to listOf(".tar")
        )

        fun hasIrsExtension(it: String): Boolean {
            return types["Convolver"]!!.any { ext -> it.endsWith(ext) }
        }
        fun hasLiveprogExtension(it: String): Boolean {
            return types["Liveprog"]!!.any { ext -> it.endsWith(ext) }
        }
        fun hasVdcExtension(it: String): Boolean {
            return types["DDC"]!!.any { ext -> it.endsWith(ext) }
        }
        fun hasPresetExtension(it: String): Boolean {
            return types["Presets"]!!.any { ext -> it.endsWith(ext, ignoreCase = true) }
        }


        /**
         * If path starts at root, it is already a full path.
         * If path is relative to the external files dir, it needs to be changed to use a full path.
         */
        fun createFullPathCompat(context: Context, path: String): String {
            return if(path.startsWith("/"))
                path
            else {
                val externalDir = context.getExternalFilesDir(null)
                externalDir ?: Timber.e("getExternalFilesDir returned null")
                externalDir?.let { it.absolutePath + "/" + path } ?: ""
            }
        }
        fun createFullPathNullCompat(context: Context, path: String?): String? {
            path ?: return null
            return createFullPathCompat(context, path)
        }
    }
}