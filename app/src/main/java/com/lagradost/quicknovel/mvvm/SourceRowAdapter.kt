package com.lagradost.quicknovel.ui.result

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import coil3.load
import coil3.request.crossfade
import com.google.android.material.button.MaterialButton
import com.lagradost.quicknovel.R

class SourceRow(
    val key: String,
    val title: String,
    val subtitle: String?,
    val image: String?,
    val action: String,
    val enabled: Boolean,
    val onAction: () -> Unit
)

class SourceRowAdapter : RecyclerView.Adapter<SourceRowAdapter.VH>() {

    private var rows = emptyList<SourceRow>()

    fun submit(r: List<SourceRow>) {
        rows = r
        notifyDataSetChanged()
    }

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val img: ImageView = v.findViewById(R.id.row_image)
        val title: TextView = v.findViewById(R.id.row_title)
        val subtitle: TextView = v.findViewById(R.id.row_subtitle)
        val action: MaterialButton = v.findViewById(R.id.row_action)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = VH(
        LayoutInflater.from(parent.context)
            .inflate(R.layout.item_character_source, parent, false)
    )

    override fun onBindViewHolder(h: VH, i: Int) {
        val r = rows[i]
        h.title.text = r.title
        h.subtitle.text = r.subtitle
        h.subtitle.isVisible = r.subtitle != null
        h.img.load(r.image) { crossfade(true) }
        h.action.text = r.action
        h.action.isEnabled = r.enabled
        h.action.setOnClickListener { r.onAction() }
    }

    override fun getItemCount() = rows.size
}