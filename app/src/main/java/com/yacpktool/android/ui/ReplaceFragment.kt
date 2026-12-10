package com.yacpktool.android.ui

import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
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
 * Tab Ganti: ganti satu file di dalam .cpk (seperti -R upstream,
 * eksperimental). Aplikasi selalu mencadangkan .cpk asli dulu,
 * membangun CPK baru di file temp, memverifikasi TOC-nya, baru
 * menulis ke dokumen asal. Cadangan bisa dipulihkan / diekspor.
 */
class ReplaceFragment : Fragment() {

    private var _binding: FragmentReplaceBinding? = null
    private val binding get() = _binding!!
    private val viewModel: CpkViewModel by activityViewModels()

    private var entries: List<CpkEntry> = emptyList()
    private var selectedEntry: CpkEntry? = null
    private var replacementUri: Uri? = null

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
                selectedEntry = entries.getOrNull(position)
                updateReplaceButton()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {
                selectedEntry = null
                updateReplaceButton()
            }
        }

        binding.pickReplacementButton.setOnClickListener {
            openReplacementLauncher.launch(arrayOf("*/*"))
        }
        binding.replaceButton.setOnClickListener {
            val target = selectedEntry
            val replacement = replacementUri
            if (target == null || replacement == null) {
                Toast.makeText(requireContext(), R.string.replace_incomplete, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            viewModel.replaceEntry(target, replacement)
        }
        binding.restoreButton.setOnClickListener {
            viewModel.restoreBackup()
        }
        binding.exportBackupButton.setOnClickListener {
            (activity as? MainActivity)?.requestExportBackup()
        }

        viewModel.archiveLive.observe(viewLifecycleOwner) { archive ->
            entries = archive?.entries ?: emptyList()
            val adapter = ArrayAdapter(
                requireContext(),
                android.R.layout.simple_spinner_item,
                entries.map { it.displayName },
            )
            adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            binding.entrySpinner.adapter = adapter
            binding.entrySpinner.isEnabled = entries.isNotEmpty()
            binding.pickReplacementButton.isEnabled = entries.isNotEmpty()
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

    private fun updateReplaceButton() {
        binding.replaceButton.isEnabled = selectedEntry != null && replacementUri != null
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
