package com.yacpktool.android.ui

import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.OpenableColumns
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import com.yacpktool.android.R
import com.yacpktool.android.cpk.CpkEntry
import com.yacpktool.android.databinding.FragmentReplaceBinding

/**
 * Tab Patch: patch in-place satu entri di dalam .cpk (v11) —
 * payload pengganti ditimpa di offset asli entri tanpa membangun
 * ulang arsip. Jalur "Ganti" bangun-ulang lama dinonaktifkan karena
 * hasilnya terbukti membuat game infinite loading. Aplikasi selalu
 * mencadangkan .cpk asli dulu, mem-patch salinan temp,
 * memverifikasinya, baru menulis ke dokumen asal. Cadangan bisa
 * dipulihkan / diekspor.
 */
class ReplaceFragment : Fragment() {

    private var _binding: FragmentReplaceBinding? = null
    private val binding get() = _binding!!
    private val viewModel: CpkViewModel by activityViewModels()

    private var allEntries: List<CpkEntry> = emptyList()
    private var filteredEntries: List<CpkEntry> = emptyList()
    private var query: String = ""
    private var selectedEntry: CpkEntry? = null
    private var replacementUri: Uri? = null

    // Posisi Spinner yang dipasang programatis saat filter diterapkan
    // (adapter baru memicu callback posisi 0, setSelection memicu callback
    // posisi terpilih). Callback untuk posisi-posisi ini segera setelah
    // filter diabaikan supaya entri terpilih tidak tertimpa hasil
    // saringan pertama; pilihan manual user sesudahnya tetap diterima.
    private val programmaticPositions = mutableSetOf<Int>()
    private var programmaticAtMs: Long = 0L

    private val openReplacementLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri == null) return@registerForActivityResult
            replacementUri = uri
            val (name, size) = queryNameAndSize(uri)
            binding.replacementInfoText.text = getString(
                R.string.replace_file_chosen,
                name ?: uri.lastPathSegment ?: "?",
                EntryAdapter.formatSize(size),
            )
            updateReplaceButton()
        }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentReplaceBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.entrySpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: AdapterView<*>?,
                view: View?,
                position: Int,
                id: Long,
            ) {
                val entry = filteredEntries.getOrNull(position)
                val programmatic = position in programmaticPositions &&
                    SystemClock.uptimeMillis() - programmaticAtMs < 1000L
                if (programmatic) {
                    // Callback dari pemasangan adapter/seleksi programatis
                    // saat menyaring: pilihan user dipertahankan apa adanya.
                    programmaticPositions.remove(position)
                    return
                }
                if (entry != null) {
                    selectedEntry = entry
                    updateSelectedEntryText()
                    updateReplaceButton()
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {
                // Hasil saringan kosong bukan berarti pilihan dibatalkan:
                // entri terpilih tetap dipertahankan.
            }
        }

        binding.entrySearchEdit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString().orEmpty()
                applyEntryFilter()
            }
        })

        binding.pickReplacementButton.setOnClickListener {
            openReplacementLauncher.launch(arrayOf("*/*"))
        }
        binding.patchButton.setOnClickListener {
            val target = selectedEntry
            val replacement = replacementUri
            if (target == null || replacement == null) {
                Toast.makeText(requireContext(), R.string.replace_incomplete, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            viewModel.patchEntry(target, replacement)
        }
        binding.restoreButton.setOnClickListener {
            viewModel.restoreBackup()
        }
        binding.exportBackupButton.setOnClickListener {
            (activity as? MainActivity)?.requestExportBackup()
        }

        viewModel.archiveLive.observe(viewLifecycleOwner) { archive ->
            allEntries = archive?.entries ?: emptyList()
            // Arsip baru: pilihan lama yang tidak ada di arsip ini gugur.
            if (selectedEntry !in allEntries) selectedEntry = null
            applyEntryFilter()
            binding.pickReplacementButton.isEnabled = allEntries.isNotEmpty()
            updateReplaceButton()
        }
        viewModel.backupLive.observe(viewLifecycleOwner) { backup ->
            binding.restoreButton.isEnabled = backup != null
            binding.exportBackupButton.isEnabled = backup != null
            binding.backupInfoText.text = if (backup != null) {
                getString(R.string.replace_backup_info, backup.name)
            } else {
                getString(R.string.replace_backup_none)
            }
        }
    }

    /**
     * Saring daftar entri Spinner menurut kata pencarian (substring pada
     * jalur lengkap, tidak peka huruf besar/kecil; kosong = semua).
     * Entri terpilih TIDAK diubah oleh penyaringan: bila masih ada di
     * hasil saringan, Spinner diarahkan ke posisinya; bila tidak, pilihan
     * tetap dipertahankan dan ditampilkan di teks "Terpilih:".
     */
    private fun applyEntryFilter() {
        val q = query.trim()
        filteredEntries = if (q.isEmpty()) {
            allEntries
        } else {
            allEntries.filter { it.displayName.contains(q, ignoreCase = true) }
        }
        if (selectedEntry == null) {
            selectedEntry = filteredEntries.firstOrNull()
        }
        val adapter = ArrayAdapter(
            requireContext(),
            android.R.layout.simple_spinner_item,
            filteredEntries.map { it.displayName },
        )
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        val selectedIndex = filteredEntries.indexOf(selectedEntry)
        programmaticPositions.clear()
        programmaticPositions.add(0)
        if (selectedIndex > 0) programmaticPositions.add(selectedIndex)
        programmaticAtMs = SystemClock.uptimeMillis()
        binding.entrySpinner.adapter = adapter
        if (selectedIndex > 0) binding.entrySpinner.setSelection(selectedIndex)
        binding.entrySpinner.isEnabled = filteredEntries.isNotEmpty()
        binding.entrySearchCountText.text = when {
            allEntries.isEmpty() -> ""
            filteredEntries.isEmpty() -> getString(R.string.entry_search_none)
            else -> getString(
                R.string.entry_search_count,
                filteredEntries.size,
                allEntries.size,
            )
        }
        updateSelectedEntryText()
        updateReplaceButton()
    }

    private fun updateSelectedEntryText() {
        val selected = selectedEntry
        binding.selectedEntryText.text = if (selected == null) {
            getString(R.string.entry_none_selected)
        } else {
            getString(R.string.entry_selected, selected.displayName)
        }
    }

    private fun updateReplaceButton() {
        binding.patchButton.isEnabled = selectedEntry != null && replacementUri != null
    }

    private fun queryNameAndSize(uri: Uri): Pair<String?, Long> {
        return try {
            requireContext().contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null, null, null,
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return null to 0L
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                val name = if (nameIdx >= 0) cursor.getString(nameIdx) else null
                val size = if (sizeIdx >= 0) cursor.getLong(sizeIdx) else 0L
                name to size
            } ?: (null to 0L)
        } catch (_: Exception) {
            null to 0L
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
