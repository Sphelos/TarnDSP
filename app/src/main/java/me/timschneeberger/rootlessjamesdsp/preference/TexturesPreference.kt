package me.timschneeberger.rootlessjamesdsp.preference

import android.content.Context
import android.util.AttributeSet
import androidx.preference.ListPreference
import androidx.preference.PreferenceViewHolder
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.adapter.TexturesPreferenceAdapter
import me.timschneeberger.rootlessjamesdsp.utils.SurfaceTextureEngine
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.dpToPx

class TexturesPreference @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : ListPreference(context, attrs), TexturesPreferenceAdapter.OnItemClickListener {

    private var recycler: RecyclerView? = null
    private val adapter = TexturesPreferenceAdapter(this)

    var lastScrollPosition: Int? = null

    var styles: List<SurfaceTextureEngine.Style> = emptyList()
        set(value) {
            field = value
            adapter.setItems(value)
        }

    init {
        layoutResource = R.layout.preference_textures_list
    }

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)

        recycler = holder.findViewById(R.id.textures_list) as? RecyclerView
        recycler?.layoutManager = LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
        recycler?.adapter = adapter

        recycler?.addOnScrollListener(
            object : RecyclerView.OnScrollListener() {
                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    super.onScrolled(recyclerView, dx, dy)
                    lastScrollPosition = recyclerView.computeHorizontalScrollOffset()
                }
            },
        )
        val saved = lastScrollPosition
        if (saved != null && saved > 0) {
            scrollToOffset(saved)
        } else {
            val selectedIdx = styles.indexOfFirst { it.prefValue == value }
            if (selectedIdx > 0) {
                recycler?.scrollToPosition(selectedIdx)
            }
        }
    }

    fun refreshPreviews() {
        adapter.refreshPreviews()
    }

    override fun onItemClick(position: Int) {
        if (position !in styles.indices) return
        val newPrefValue = styles[position].prefValue
        if (callChangeListener(newPrefValue)) {
            value = newPrefValue
            adapter.refreshPreviews()
        }
    }

    override fun onClick() {
        // Handled directly by horizontal carousel cards
    }

    private fun scrollToOffset(lX: Int) {
        recycler?.let {
            (it.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(
                lX / 114.dpToPx,
                -lX % 114.dpToPx,
            )
            lastScrollPosition = it.computeHorizontalScrollOffset()
        }
    }
}
