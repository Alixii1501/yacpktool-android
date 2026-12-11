package com.yacpktool.android.ui

import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.documentfile.provider.DocumentFile
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import com.yacpktool.android.R
import com.yacpktool.android.databinding.FragmentPackBinding

/**
 * Tab Pack: pilih folder sumber (SAF tree), hitung file, lalu pack
 * menjadi .cpk baru (codec none, align 2048) via CreateDocument.
 */
class PackFragment : Fragment() {

    private var _binding: FragmentPackBinding? = null
    private val binding get() = _binding!!
    private val viewModel: CpkViewModel by activityViewModels()

    private var folderUri: Uri? = null
    private var folderName: String = ""

    private val openFolderLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
            if (uri == null) return@registerForActivityResult
            folderUri = uri
            val doc = DocumentFile.fromTreeUri(requireContext(), uri)
            folderName = doc?.name ?: uri.lastPathSegment ?: "folder"
            binding.folderInfoText.text = getString(R.string.pack_folder_chosen, folderName)
            binding.outputNameEdit.setText("$folderName.cpk")
            binding.packButton.isEnabled = true
            viewModel.countFilesInFolder(uri) { count ->
                binding.folderInfoText.text = getString(
                    R.string.pack_folder_chosen_count, folderName, count,
                )
            }
        }

    private val createCpkLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri: Uri? ->
            val folder = folderUri ?: return@registerForActivityResult
            if (uri != null) viewModel.packFolder(folder, uri, binding.cc2CheckBox.isChecked)
        }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentPackBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.pickFolderButton.setOnClickListener {
            openFolderLauncher.launch(null)
        }
        binding.packButton.setOnClickListener {
            if (folderUri == null) {
                Toast.makeText(requireContext(), R.string.pack_no_folder, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val outputName = binding.outputNameEdit.text?.toString()?.trim().orEmpty()
            var fileName = if (outputName.isEmpty()) "$folderName.cpk" else outputName
            if (!fileName.endsWith(".cpk", ignoreCase = true)) fileName += ".cpk"
            createCpkLauncher.launch(fileName)
        }
        binding.packButton.isEnabled = false
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
