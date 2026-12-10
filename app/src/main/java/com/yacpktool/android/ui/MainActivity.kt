package com.yacpktool.android.ui

import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import androidx.viewpager2.adapter.FragmentStateAdapter
import com.google.android.material.tabs.TabLayoutMediator
import com.yacpktool.android.R
import com.yacpktool.android.databinding.ActivityMainBinding

/**
 * Activity utama: buka file .cpk lewat SAF, tiga tab
 * (Arsip / Pack / Ganti). Semua operasi file ada di CpkViewModel.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val cpkViewModel: CpkViewModel by viewModels()

    private val openDocumentLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) cpkViewModel.openCpk(uri)
        }

    private val createBackupLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri: Uri? ->
            if (uri == null) return@registerForActivityResult
            cpkViewModel.exportBackup(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.viewPager.adapter = TabsAdapter(this)
        TabLayoutMediator(binding.tabLayout, binding.viewPager) { tab, position ->
            tab.text = when (position) {
                0 -> getString(R.string.tab_archive)
                1 -> getString(R.string.tab_pack)
                else -> getString(R.string.tab_replace)
            }
        }.attach()

        binding.openFileButton.setOnClickListener {
            openDocumentLauncher.launch(arrayOf("*/*"))
        }

        cpkViewModel.archiveLive.observe(this) { archive ->
            val name = cpkViewModel.sourceNameLive.value
            binding.fileInfoText.text = if (archive == null || name == null) {
                getString(R.string.no_file_open)
            } else {
                val header = archive.header
                val compressed = archive.entries.count { it.compressed }
                getString(
                    R.string.file_opened,
                    name,
                    archive.entries.size,
                    compressed,
                    header.align,
                )
            }
        }
        cpkViewModel.statusLive.observe(this) { status ->
            if (status.isNotEmpty()) binding.statusText.text = status
        }
        cpkViewModel.progressLive.observe(this) { progress ->
            binding.progressBar.visibility =
                if (progress != null && progress >= 0) android.view.View.VISIBLE
                else android.view.View.GONE
            if (progress != null && progress >= 0) binding.progressBar.progress = progress
        }
    }

    /** Minta pengguna memilih file .cpk (dipanggil dari tab mana saja). */
    fun requestOpenFile() {
        openDocumentLauncher.launch(arrayOf("*/*"))
    }

    /** Minta pengguna memilih lokasi untuk mengekspor file cadangan. */
    fun requestExportBackup() {
        val backup = cpkViewModel.backupLive.value
        if (backup == null) {
            Toast.makeText(this, R.string.backup_none, Toast.LENGTH_SHORT).show()
            return
        }
        createBackupLauncher.launch(backup.name)
    }

    private class TabsAdapter(activity: AppCompatActivity) : FragmentStateAdapter(activity) {
        override fun getItemCount(): Int = 3
        override fun createFragment(position: Int): Fragment = when (position) {
            0 -> ArchiveFragment()
            1 -> PackFragment()
            else -> ReplaceFragment()
        }
    }
}
