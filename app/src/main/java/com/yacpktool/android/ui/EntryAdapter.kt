package com.yacpktool.android.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.yacpktool.android.cpk.CpkEntry
import com.yacpktool.android.databinding.ItemEntryBinding

/**
 * Daftar entri arsip: nama file, ukuran asli vs tersimpan, badge
 * CRILAYLA bila terkompresi, kotak centang untuk memilih.
 */
class EntryAdapter(
    private var entries: List<CpkEntry> = emptyList(),
    private val selected: MutableSet<CpkEntry> = mutableSetOf(),
    private val onLongClick: (CpkEntry) -> Unit = {},
) : RecyclerView.Adapter<EntryAdapter.ViewHolder>() {

    fun submitList(newEntries: List<CpkEntry>) {
        entries = newEntries
        selected.retainAll(newEntries.toSet())
        notifyDataSetChanged()
    }

    fun selectAll() {
        selected.clear()
        selected.addAll(entries)
        notifyDataSetChanged()
    }

    fun clearSelection() {
        selected.clear()
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemEntryBinding.inflate(
            LayoutInflater.from(parent.context), parent, false,
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(entries[position])
    }

    override fun getItemCount(): Int = entries.size

    inner class ViewHolder(private val binding: ItemEntryBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(entry: CpkEntry) {
            binding.entryNameText.text = entry.displayName
            binding.entrySizeText.text = if (entry.compressed) {
                "Asli: ${formatSize(entry.extractSize)}  ·  Tersimpan: ${formatSize(entry.fileSize)} (terkompresi)"
            } else {
                "Ukuran: ${formatSize(entry.fileSize)}"
            }
            binding.crilaylaBadge.visibility =
                if (entry.compressed) android.view.View.VISIBLE else android.view.View.GONE
            binding.entryCheckBox.isChecked = entry in selected
            binding.entryCheckBox.setOnCheckedChangeListener { _, checked ->
                if (checked) selected.add(entry) else selected.remove(entry)
            }
            binding.root.setOnClickListener {
                binding.entryCheckBox.isChecked = !binding.entryCheckBox.isChecked
            }
            binding.root.setOnLongClickListener {
                onLongClick(entry)
                true
            }
        }
    }

    companion object {
        fun formatSize(bytes: Long): String {
            if (bytes < 1024) return "$bytes B"
            val units = arrayOf("KB", "MB", "GB")
            var value = bytes.toDouble() / 1024.0
            var unit = 0
            while (value >= 1024.0 && unit < units.size - 1) {
                value /= 1024.0
                unit++
            }
            return "%,.1f %s".format(value, units[unit])
        }
    }
}
