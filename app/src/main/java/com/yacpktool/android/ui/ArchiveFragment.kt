package com.yacpktool.android.ui

import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.recyclerview.widget.LinearLayoutManager
import com.yacpktool.android.R
import com.yacpktool.android.cpk.CpkEntry
import com.yacpktool.android.databinding.FragmentArchiveBinding

/**
 * Tab Arsip: daftar isi .cpk (nama, ukuran, status kompresi),
 * cari, pilih, ekstrak terpilih / semua (ke folder SAF),
 * tekan lama satu entri untuk mengekstraknya ke satu file.
 */
class ArchiveFragment : Fragment() {

    private var _binding: FragmentArchiveBinding? = null
    private val binding get() = _binding!!
    private val viewModel: CpkViewModel by activityViewModels()

    private val selected = mutableSetOf<CpkEntry>()
    private lateinit var adapter: EntryAdapter
    private var allEntries: List<CpkEntry> = emptyList()
    private var filteredCount: Int = 0
    private var query: String = ""
    private var pendingSingle: CpkEntry? = null

    private enum class ExtractMode { ALL, SELECTED }

    private var extractMode = ExtractMode.ALL

    private val openTreeLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
            if (uri == null) return@registerForActivityResult
            val entries = when (extractMode) {
                ExtractMode.ALL -> allEntries
                ExtractMode.SELECTED -> selected.toList()
            }
            if (entries.isEmpty()) {
                Toast.makeText(requireContext(), R.string.extract_nothing, Toast.LENGTH_SHORT).show()
                return@registerForActivityResult
            }
            viewModel.extractEntries(entries, uri)
        }

    private val createFileLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri: Uri? ->
            val entry = pendingSingle ?: return@registerForActivityResult
            if (uri != null) viewModel.extractSingle(entry, uri)
        }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentArchiveBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        adapter = EntryAdapter(
            selected = selected,
            onSelectionChanged = { updateResultCount() },
        ) { entry ->
            pendingSingle = entry
            createFileLauncher.launch(entry.fileName)
        }
        binding.entriesRecycler.layoutManager = LinearLayoutManager(requireContext())
        binding.entriesRecycler.adapter = adapter

        binding.searchEdit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString().orEmpty()
                applyFilter()
            }
        })

        binding.uncompressedOnlyCheck.setOnCheckedChangeListener { _, _ -> applyFilter() }
        binding.selectAllButton.setOnClickListener { adapter.selectAll() }
        binding.clearSelectionButton.setOnClickListener { adapter.clearSelection() }
        binding.extractSelectedButton.setOnClickListener {
            if (selected.isEmpty()) {
                Toast.makeText(requireContext(), R.string.extract_nothing, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            extractMode = ExtractMode.SELECTED
            openTreeLauncher.launch(null)
        }
        binding.extractAllButton.setOnClickListener {
            extractMode = ExtractMode.ALL
            openTreeLauncher.launch(null)
        }

        viewModel.archiveLive.observe(viewLifecycleOwner) { archive ->
            allEntries = archive?.entries ?: emptyList()
            // Arsip berganti: centang entri arsip lama gugur. Penyaringan
            // pencarian tidak memangkas pilihan (lihat EntryAdapter).
            selected.retainAll(allEntries.toSet())
            applyFilter()
            binding.archiveInfoText.text = if (archive == null) {
                getString(R.string.archive_empty)
            } else {
                val compressed = archive.entries.count { it.compressed }
                val totalRaw = archive.entries.sumOf { it.extractSize }
                val totalStored = archive.entries.sumOf { it.fileSize }
                val userStrings = archive.entries.mapNotNull { it.userString }
                    .filter { it.isNotEmpty() }.distinct()
                val base = getString(
                    R.string.archive_info,
                    archive.entries.size,
                    compressed,
                    EntryAdapter.formatSize(totalRaw),
                    EntryAdapter.formatSize(totalStored),
                )
                if (userStrings.isEmpty()) base
                else base + "\nUserString: " + userStrings.joinToString(" | ")
            }
        }
    }

    private fun applyFilter() {
        val q = query.trim()
        var filtered = if (q.isEmpty()) {
            allEntries
        } else {
            allEntries.filter { it.displayName.contains(q, ignoreCase = true) }
        }
        if (_binding?.uncompressedOnlyCheck?.isChecked == true) {
            filtered = filtered.filter { !it.compressed }
        }
        adapter.submitList(filtered)
        filteredCount = filtered.size
        updateResultCount()
        binding.emptyText.visibility =
            if (filtered.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun updateResultCount() {
        if (_binding == null) return
        binding.resultCountText.text = getString(
            R.string.archive_result_count,
            filteredCount,
            allEntries.size,
            selected.size,
        )
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
