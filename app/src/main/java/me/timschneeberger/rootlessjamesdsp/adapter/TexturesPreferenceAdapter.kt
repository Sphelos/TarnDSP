package me.timschneeberger.rootlessjamesdsp.adapter

import android.annotation.SuppressLint
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import me.timschneeberger.rootlessjamesdsp.databinding.PreferenceTextureItemBinding
import me.timschneeberger.rootlessjamesdsp.utils.SurfaceTextureEngine
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.getResourceColor
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

class TexturesPreferenceAdapter(private val clickListener: OnItemClickListener) :
    RecyclerView.Adapter<TexturesPreferenceAdapter.TextureViewHolder>(), KoinComponent {

    private var styles = emptyList<SurfaceTextureEngine.Style>()
    private val preferences: Preferences.App by inject()

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TextureViewHolder {
        val binding = PreferenceTextureItemBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false,
        )
        return TextureViewHolder(binding)
    }

    override fun getItemCount(): Int = styles.size

    override fun onBindViewHolder(holder: TextureViewHolder, position: Int) {
        holder.bind(styles[position])
    }

    @SuppressLint("NotifyDataSetChanged")
    fun setItems(styles: List<SurfaceTextureEngine.Style>) {
        this.styles = styles
        notifyDataSetChanged()
    }

    @SuppressLint("NotifyDataSetChanged")
    fun refreshPreviews() {
        notifyDataSetChanged()
    }

    inner class TextureViewHolder(private val itemBinding: PreferenceTextureItemBinding) :
        RecyclerView.ViewHolder(itemBinding.root) {

        private val selectedColor =
            itemBinding.root.context.getResourceColor(com.google.android.material.R.attr.colorPrimary)
        private val unselectedColor =
            itemBinding.root.context.getResourceColor(com.google.android.material.R.attr.colorOutlineVariant)

        fun bind(style: SurfaceTextureEngine.Style) {
            val ctx = itemBinding.root.context
            itemBinding.name.text = ctx.getString(style.titleResId)
            itemBinding.texturePreview.background =
                SurfaceTextureEngine.createPreviewDrawable(ctx, style, preferences)

            val selectedStyle = SurfaceTextureEngine.currentStyle(preferences)
            val isSelected = selectedStyle == style
            itemBinding.textureCard.isChecked = isSelected
            itemBinding.textureCard.strokeColor = if (isSelected) selectedColor else unselectedColor

            listOf(itemBinding.root, itemBinding.textureCard).forEach { v ->
                v.setOnClickListener {
                    val pos = bindingAdapterPosition
                    if (pos != RecyclerView.NO_POSITION) {
                        clickListener.onItemClick(pos)
                    }
                }
            }
        }
    }

    interface OnItemClickListener {
        fun onItemClick(position: Int)
    }
}
