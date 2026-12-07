package me.timschneeberger.rootlessjamesdsp.adapter

import android.annotation.SuppressLint
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.view.ContextThemeWrapper
import androidx.recyclerview.widget.RecyclerView
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.databinding.PreferenceThemeItemBinding
import me.timschneeberger.rootlessjamesdsp.delegates.ThemingDelegate
import me.timschneeberger.rootlessjamesdsp.model.preference.AppTheme
import me.timschneeberger.rootlessjamesdsp.utils.CustomThemeEngine
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.getResourceColor
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

class ThemesPreferenceAdapter(private val clickListener: OnItemClickListener) :
    RecyclerView.Adapter<ThemesPreferenceAdapter.ThemeViewHolder>(), KoinComponent {

    private var themes = emptyList<AppTheme>()
    private val preferences: Preferences.App by inject()

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ThemeViewHolder {
        val theme = themes[viewType]
        val isAmoled = preferences.get<Boolean>(R.string.key_appearance_pure_black)
        val themeResIds = ThemingDelegate.getThemeResIds(theme, isAmoled)
        val baseContext = if (theme == AppTheme.CUSTOM) {
            CustomThemeEngine.wrapPreviewContext(parent.context, preferences, isAmoled)
        } else {
            parent.context
        }
        val themedContext = themeResIds.fold(baseContext) { context, themeResId ->
            ContextThemeWrapper(context, themeResId)
        }

        val itemBinding = PreferenceThemeItemBinding.inflate(LayoutInflater.from(themedContext), parent, false)
        return ThemeViewHolder(itemBinding)
    }

    override fun getItemViewType(position: Int): Int = position

    override fun getItemCount(): Int = themes.size

    override fun onBindViewHolder(holder: ThemeViewHolder, position: Int) {
        holder.bind(themes[position])
    }

    @SuppressLint("NotifyDataSetChanged")
    fun setItems(themes: List<AppTheme>) {
        this.themes = themes
        notifyDataSetChanged()
    }

    inner class ThemeViewHolder(private val itemBinding: PreferenceThemeItemBinding) :
        RecyclerView.ViewHolder(itemBinding.root) {

        private val view: View = itemBinding.root
        private val selectedColor = view.context.getResourceColor(com.google.android.material.R.attr.colorPrimary)
        private val unselectedColor = view.context.getResourceColor(com.google.android.material.R.attr.colorOutlineVariant)

        fun bind(appTheme: AppTheme) {
            itemBinding.name.text = view.context.getString(appTheme.titleResId)
            itemBinding.badges.clipToOutline = true

            val storedAppTheme = AppTheme.fromNameSafe(preferences.get<String>(R.string.key_appearance_app_theme))
            val isSelected = storedAppTheme == appTheme
            itemBinding.themeCard.isChecked = isSelected
            itemBinding.themeCard.strokeColor = if (isSelected) selectedColor else unselectedColor

            listOf(itemBinding.root, itemBinding.themeCard).forEach {
                it.setOnClickListener {
                    clickListener.onItemClick(bindingAdapterPosition)
                }
            }
        }
    }

    interface OnItemClickListener {
        fun onItemClick(position: Int)
    }
}
