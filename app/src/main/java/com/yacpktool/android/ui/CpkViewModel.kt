package com.yacpktool.android.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import com.yacpktool.android.R
import com.yacpktool.android.cpk.Cc2Crypto
import com.yacpktool.android.cpk.CpkEntry
import com.yacpktool.android.cpk.CpkReader
import com.yacpktool.android.cpk.CpkWriter
import com.yacpktool.android.cpk.Crilayla
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/**
 * State bersama tiga tab: arsip .cpk yang sedang dibuka + semua
 * operasi file (ekstrak / pack / patch). Semua IO jalan di
 * Dispatchers.IO; UI mengamati LiveData.
 *
 * Akses file .cpk memakai ParcelFileDescriptor (positional read via
 * FileChannel) — arsip tidak dimuat penuh ke memori. Entri yang
 * diekstrak dialirkan per chunk 64 KB, kecuali entri CRILAYLA yang
 * harus didekompresi dulu di memori (dibatasi 256 MB oleh CpkReader).
 */
class CpkViewModel(application: Application) : AndroidViewModel(application) {

    private val app: Application = application

    val archiveLive: LiveData<com.yacpktool.android.cpk.CpkArchive?> get() = _archiveLive
    private val _archiveLive = MutableLiveData<com.yacpktool.android.cpk.CpkArchive?>()

    val sourceNameLive: LiveData<String?> get() = _sourceNameLive
    private val _sourceNameLive = MutableLiveData<String?>()

    val statusLive: LiveData<String> get() = _statusLive
    private val _statusLive = MutableLiveData("")

    /** -1 = tidak ada progres berjalan, 0..100 = persen. */
    val progressLive: LiveData<Int> get() = _progressLive
    private val _progressLive = MutableLiveData(-1)

    val busyLive: LiveData<Boolean> get() = _busyLive
    private val _busyLive = MutableLiveData(false)

    /** File cadangan terakhir (dibuat otomatis sebelum patch). */
    val backupLive: LiveData<File?> get() = _backupLive
    private val _backupLive = MutableLiveData<File?>()

    private var sourceUri: Uri? = null
    private var sourceFd: ParcelFileDescriptor? = null
    private var source: CpkReader.DataSource? = null

    // ------------------------------------------------------------------
    // Buka arsip
    // ------------------------------------------------------------------

    fun openCpk(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            _busyLive.postValue(true)
            _progressLive.postValue(-1)
            runCatching {
                takePermissions(uri)
                reloadSource(uri)
            }.onFailure { e ->
                closeSource()
                _archiveLive.postValue(null)
                _sourceNameLive.postValue(null)
                _statusLive.postValue(app.getString(R.string.file_open_failed, e.message ?: "?"))
            }
            _busyLive.postValue(false)
        }
    }

    /** (Baca ulang) arsip dari [uri]: buka fd baru, parse header + TOC. */
    private fun reloadSource(uri: Uri) {
        closeSource()
        val pfd = app.contentResolver.openFileDescriptor(uri, "r")
            ?: error("Tidak bisa membuka file")
        val size = pfd.statSize
        val src = FdDataSource(pfd, size)
        val parsed = CpkReader.parse(src)
        val name = queryDisplayName(uri) ?: uri.lastPathSegment ?: "file.cpk"
        sourceUri = uri
        sourceFd = pfd
        source = src
        _archiveLive.postValue(parsed)
        _sourceNameLive.postValue(name)
        _statusLive.postValue(
            app.getString(R.string.archive_opened, name, parsed.entries.size),
        )
    }

    private fun closeSource() {
        try {
            sourceFd?.close()
        } catch (_: Exception) {
        }
        sourceFd = null
        source = null
        sourceUri = null
    }

    private fun takePermissions(uri: Uri) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        try {
            app.contentResolver.takePersistableUriPermission(uri, flags)
        } catch (_: Exception) {
            // Tidak semua provider mendukung persistable permission;
            // akses sekali ini tetap berlaku selama aplikasi hidup.
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        return try {
            app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) cursor.getString(idx) else null
                    } else null
                }
        } catch (_: Exception) {
            null
        }
    }

    // ------------------------------------------------------------------
    // Ekstrak
    // ------------------------------------------------------------------

    /** Ekstrak [entries] ke folder tujuan [destTreeUri] (SAF tree). */
    fun extractEntries(entries: List<CpkEntry>, destTreeUri: Uri) {
        val src = source ?: return
        viewModelScope.launch(Dispatchers.IO) {
            _busyLive.postValue(true)
            runCatching {
                CpkReader.lastOffsetCorrection = null
                CpkReader.lastCc2DecryptedCount = 0
                val root = DocumentFile.fromTreeUri(app, destTreeUri)
                    ?: error("Tidak bisa membuka folder tujuan")
                var done = 0
                var failed = 0
                var firstError: String? = null
                for (entry in entries) {
                    try {
                        val dir = ensureDirs(root, entry.dirName)
                        val existing = dir.findFile(entry.fileName)
                        if (existing != null && existing.isFile) existing.delete()
                        val outFile = dir.createFile("application/octet-stream", entry.fileName)
                            ?: error("Tidak bisa membuat file ${entry.fileName}")
                        app.contentResolver.openOutputStream(outFile.uri, "wt")?.use { out ->
                            CpkReader.streamEntry(src, entry, out)
                        } ?: error("Tidak bisa menulis ${entry.fileName}")
                    } catch (e: Exception) {
                        failed++
                        // Simpan payload mentah untuk analisis format
                        // (mis. arsip repack terenkripsi/kompresi lain).
                        var rawNote = ""
                        runCatching {
                            val dir = ensureDirs(root, entry.dirName)
                            val rawName = entry.fileName + ".raw.bin"
                            dir.findFile(rawName)?.delete()
                            val rawFile = dir.createFile("application/octet-stream", rawName)
                            if (rawFile != null) {
                                app.contentResolver.openOutputStream(rawFile.uri, "wt")?.use { out ->
                                    var remaining = entry.fileSize
                                    var pos = entry.fileOffset
                                    while (remaining > 0) {
                                        val chunk = minOf(remaining, 65536L).toInt()
                                        out.write(src.readAt(pos, chunk))
                                        pos += chunk
                                        remaining -= chunk
                                    }
                                }
                                rawNote = " Payload mentah disimpan sebagai $rawName untuk analisis."
                            }
                        }
                        if (firstError == null) {
                            firstError = "${entry.displayName}: ${e.message ?: e.javaClass.simpleName}$rawNote"
                        }
                        _statusLive.postValue(
                            app.getString(R.string.extract_one_failed, entry.displayName, e.message ?: "?"),
                        )
                    }
                    done++
                    _progressLive.postValue(done * 100 / entries.size)
                }
                val summary = app.getString(R.string.extract_done, done - failed, failed)
                val cc2Count = CpkReader.lastCc2DecryptedCount
                val withCc2 = if (cc2Count > 0) {
                    app.getString(R.string.extract_cc2_decrypted, summary, cc2Count)
                } else {
                    summary
                }
                val correction = CpkReader.lastOffsetCorrection
                val withCorrection = if (correction != null) {
                    app.getString(R.string.extract_offset_corrected, withCc2, correction)
                } else {
                    withCc2
                }
                _statusLive.postValue(
                    if (firstError != null) {
                        app.getString(R.string.extract_done_with_error, withCorrection, firstError)
                    } else {
                        withCorrection
                    },
                )
            }.onFailure { e ->
                _statusLive.postValue(app.getString(R.string.extract_failed, e.message ?: "?"))
            }
            _progressLive.postValue(-1)
            _busyLive.postValue(false)
        }
    }

    /** Ekstrak satu entri ke file tujuan [destUri] (CreateDocument). */
    fun extractSingle(entry: CpkEntry, destUri: Uri) {
        val src = source ?: return
        viewModelScope.launch(Dispatchers.IO) {
            _busyLive.postValue(true)
            runCatching {
                CpkReader.lastCc2DecryptedCount = 0
                app.contentResolver.openOutputStream(destUri, "wt")?.use { out ->
                    CpkReader.streamEntry(src, entry, out)
                } ?: error("Tidak bisa membuka file tujuan")
                val doneMsg = app.getString(R.string.extract_single_done, entry.displayName)
                _statusLive.postValue(
                    if (CpkReader.lastCc2DecryptedCount > 0) {
                        app.getString(
                            R.string.extract_cc2_decrypted, doneMsg,
                            CpkReader.lastCc2DecryptedCount,
                        )
                    } else {
                        doneMsg
                    },
                )
            }.onFailure { e ->
                _statusLive.postValue(app.getString(R.string.extract_failed, e.message ?: "?"))
            }
            _busyLive.postValue(false)
        }
    }

    /** Buat (atau cari) subfolder [dirName] di bawah [root], per segmen '/'. */
    private fun ensureDirs(root: DocumentFile, dirName: String): DocumentFile {
        var current = root
        for (segment in dirName.split('/')) {
            if (segment.isEmpty() || segment == ".") continue
            val found = current.findFile(segment)
            current = if (found != null && found.isDirectory) {
                found
            } else {
                current.createDirectory(segment)
                    ?: error("Tidak bisa membuat folder $segment")
            }
        }
        return current
    }

    // ------------------------------------------------------------------
    // Pack
    // ------------------------------------------------------------------

    /**
     * Pack isi folder [folderTreeUri] menjadi .cpk baru (codec none,
     * align 2048), ditulis ke [outputUri]. Bila [encryptCc2] true,
     * payload tiap entri dienkripsi CC2 (Naruto Storm) agar game
     * bisa membacanya.
     */
    fun packFolder(folderTreeUri: Uri, outputUri: Uri, encryptCc2: Boolean = false) {
        viewModelScope.launch(Dispatchers.IO) {
            _busyLive.postValue(true)
            _progressLive.postValue(0)
            runCatching {
                val root = DocumentFile.fromTreeUri(app, folderTreeUri)
                    ?: error("Tidak bisa membuka folder sumber")
                val collected = ArrayList<Pair<String, DocumentFile>>()
                collectFiles(root, "", collected)
                require(collected.isNotEmpty()) { "Folder sumber kosong" }
                require(collected.size <= MAX_PACK_FILES) {
                    "Terlalu banyak file (${collected.size}, maks $MAX_PACK_FILES)"
                }
                _statusLive.postValue(
                    app.getString(R.string.pack_collecting, collected.size),
                )
                val packEntries = collected.mapIndexed { idx, (relPath, file) ->
                    val dir = relPath.substringBeforeLast('/', "")
                    val name = relPath.substringAfterLast('/')
                    CpkWriter.PackEntry(
                        dir = dir,
                        name = name,
                        id = idx,
                        storedSize = file.length(),
                        extractSize = file.length(),
                        openStored = {
                            val input = app.contentResolver.openInputStream(file.uri)
                                ?: error("Tidak bisa membaca $relPath")
                            if (encryptCc2) Cc2Crypto.XorInputStream(input) else input
                        },
                    )
                }
                app.contentResolver.openOutputStream(outputUri, "wt")?.use { out ->
                    CpkWriter.build(out, packEntries, CpkWriter.DEFAULT_ALIGN)
                } ?: error("Tidak bisa membuka file tujuan")
                _statusLive.postValue(
                    if (encryptCc2) {
                        app.getString(R.string.pack_done_cc2, packEntries.size)
                    } else {
                        app.getString(R.string.pack_done, packEntries.size)
                    },
                )
            }.onFailure { e ->
                _statusLive.postValue(app.getString(R.string.pack_failed, e.message ?: "?"))
            }
            _progressLive.postValue(-1)
            _busyLive.postValue(false)
        }
    }

    /** Hitung jumlah file di folder (rekursif) — untuk info di UI Pack. */
    fun countFilesInFolder(folderTreeUri: Uri, onResult: (Int) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val root = DocumentFile.fromTreeUri(app, folderTreeUri)
            val collected = ArrayList<Pair<String, DocumentFile>>()
            if (root != null) {
                runCatching { collectFiles(root, "", collected) }
            }
            launch(Dispatchers.Main) { onResult(collected.size) }
        }
    }

    private fun collectFiles(
        dir: DocumentFile,
        prefix: String,
        out: MutableList<Pair<String, DocumentFile>>,
    ) {
        for (child in dir.listFiles()) {
            val name = child.name ?: continue
            if (child.isDirectory) {
                collectFiles(child, "$prefix$name/", out)
            } else if (child.isFile) {
                out.add("$prefix$name" to child)
            }
            if (out.size > MAX_PACK_FILES) return
        }
    }

    // ------------------------------------------------------------------
    // Patch in-place satu entri (v11)
    // ------------------------------------------------------------------

    /**
     * Patch [target] di dalam .cpk dengan file [replacementUri] TANPA
     * membangun ulang arsip: payload pengganti (CRILAYLA bila entri
     * asli terkompresi, mentah bila tidak; dienkripsi ulang CC2 bila
     * entri asli terdeteksi terenkripsi) ditimpa di offset asli entri,
     * sisa ruang entri di-nol-kan. Header, TOC, dan offset lain tidak
     * disentuh sama sekali dan ukuran file hasil sama persis — jalur
     * "Ganti" bangun-ulang lama terbukti membuat game infinite
     * loading (2026-12-12) dan sudah dinonaktifkan.
     *
     * Syarat (ditolak dengan pesan jelas, tidak ada yang disentuh):
     * ukuran file pengganti sama persis dengan ExtractSize asli, dan
     * payload hasil kompres+enkripsi <= FileSize tersimpan asli.
     *
     * Urutan aman: 1) validasi + bangun payload + verifikasi payload
     * terdekode balik sama persis, 2) cadangan .cpk asli, 3) salin
     * .cpk ke temp dan patch di temp, 4) verifikasi temp (ukuran
     * sama, daftar entri utuh, entri target terdekode = pengganti),
     * 5) tulis temp ke dokumen asal, 6) verifikasi ukuran asal
     * pasca-tulis + dekode ulang entri dari asal. Bila langkah 5/6
     * gagal, status melaporkan dengan jelas dan cadangan tetap ada
     * untuk Pulihkan.
     */
    fun patchEntry(target: CpkEntry, replacementUri: Uri) {
        val archive = _archiveLive.value ?: return
        val src = source ?: return
        val uri = sourceUri ?: return
        val sourceName = _sourceNameLive.value ?: "file.cpk"
        if (_busyLive.value == true) return
        _busyLive.value = true
        viewModelScope.launch(Dispatchers.IO) {
            _progressLive.postValue(-1)
            var tempFile: File? = null
            runCatching {
                // 1) Validasi ukuran pengganti = ExtractSize asli.
                val replacementSize = app.contentResolver
                    .openFileDescriptor(replacementUri, "r")?.use { it.statSize }
                    ?: error("Tidak bisa membaca file pengganti")
                require(replacementSize == target.extractSize) {
                    app.getString(
                        R.string.patch_size_mismatch,
                        replacementSize,
                        target.extractSize,
                    )
                }
                require(replacementSize <= Crilayla.MAX_COMPRESS_SIZE) {
                    app.getString(
                        R.string.patch_entry_too_large,
                        replacementSize,
                        Crilayla.MAX_COMPRESS_SIZE,
                    )
                }
                require(target.fileSize <= Crilayla.MAX_COMPRESS_SIZE + 32768L) {
                    app.getString(
                        R.string.patch_entry_too_large,
                        target.fileSize,
                        Crilayla.MAX_COMPRESS_SIZE,
                    )
                }
                require(target.fileOffset >= 0 && target.fileSize >= 0 &&
                    target.fileOffset + target.fileSize <= src.size) {
                    "Entri target di luar file (offset=${target.fileOffset} size=${target.fileSize})"
                }

                // Pastikan offset entri benar-benar menunjuk payload-nya
                // (bukan hasil koreksi pemindaian): payload asli di
                // offset itu harus terdekode menjadi ExtractSize byte.
                // Bila tidak, patch di offset itu berbahaya — tolak.
                val originalStored = src.readAt(target.fileOffset, target.fileSize.toInt())
                val originalDecoded = decodeStoredStrict(target, originalStored)
                require(originalDecoded.size.toLong() == target.extractSize) {
                    "Payload asli entri tidak terdekode di offset-nya " +
                        "(${originalDecoded.size} != ${target.extractSize}); patch dibatalkan"
                }
                val targetCc2 = Cc2Crypto.isCc2Encrypted(originalStored)

                // 2) Baca pengganti, bangun payload, cek muat.
                _statusLive.postValue(
                    app.getString(
                        if (target.compressed) {
                            R.string.patch_compressing
                        } else {
                            R.string.patch_preparing
                        },
                    ),
                )
                val replacement = app.contentResolver.openInputStream(replacementUri)?.use {
                    it.readBytes()
                } ?: error("Tidak bisa membaca file pengganti")
                require(replacement.size.toLong() == target.extractSize) {
                    app.getString(
                        R.string.patch_size_mismatch,
                        replacement.size.toLong(),
                        target.extractSize,
                    )
                }
                val plainPayload = if (target.compressed) {
                    Crilayla.compress(replacement)
                } else {
                    replacement
                }
                val payload = if (targetCc2) Cc2Crypto.cc2Xor(plainPayload) else plainPayload
                require(payload.size.toLong() <= target.fileSize) {
                    app.getString(
                        R.string.patch_too_big,
                        payload.size.toLong(),
                        target.fileSize,
                    )
                }
                // Payload harus terdekode balik persis file pengganti
                // sebelum apa pun disentuh.
                val roundTrip = decodeStoredStrict(target, payload)
                require(roundTrip.contentEquals(replacement)) {
                    "Verifikasi payload gagal: hasil dekode tidak sama dengan file pengganti"
                }

                // 3) Cadangan .cpk asli (setelah semua validasi lulus,
                // agar penolakan tidak menimpa cadangan sebelumnya).
                _statusLive.postValue(app.getString(R.string.replace_backing_up))
                val backupsDir = File(app.getExternalFilesDir(null), "backups")
                if (!backupsDir.exists()) backupsDir.mkdirs()
                val backup = File(backupsDir, "$sourceName.backup")
                if (backup.exists()) backup.delete()
                app.contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(backup).use { input.copyTo(it) }
                } ?: error("Tidak bisa membaca file .cpk asli")
                require(backup.length() == src.size) {
                    "Cadangan tidak utuh (${backup.length()} != ${src.size} byte); patch dibatalkan"
                }
                _backupLive.postValue(backup)

                // 4) Salin .cpk ke temp, patch payload di offset asli.
                _statusLive.postValue(app.getString(R.string.patch_copying))
                val temp = File(app.cacheDir, "patch-${System.currentTimeMillis()}.cpk")
                tempFile = temp
                app.contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(temp).use { input.copyTo(it) }
                } ?: error("Tidak bisa membaca file .cpk asli")
                require(temp.length() == src.size) {
                    "Salinan temp tidak utuh (${temp.length()} != ${src.size} byte); patch dibatalkan"
                }
                RandomAccessFile(temp, "rw").use { raf ->
                    raf.seek(target.fileOffset)
                    raf.write(payload)
                    // Nol-kan sisa ruang entri (padding seperti arsip asli).
                    var remaining = target.fileSize - payload.size
                    val zeros = ByteArray(64 * 1024)
                    while (remaining > 0) {
                        val chunk = minOf(remaining, zeros.size.toLong()).toInt()
                        raf.write(zeros, 0, chunk)
                        remaining -= chunk
                    }
                }
                require(temp.length() == src.size) {
                    "Ukuran hasil patch berubah (${temp.length()} != ${src.size} byte); patch dibatalkan"
                }

                // 5) Verifikasi temp sebelum menulis ke asal.
                _statusLive.postValue(app.getString(R.string.patch_verifying))
                val tempSource = FileDataSource(temp)
                val verified = CpkReader.parse(tempSource)
                require(verified.entries.size == archive.entries.size) {
                    "Verifikasi gagal: jumlah entri berubah " +
                        "(${archive.entries.size} -> ${verified.entries.size})"
                }
                val targetIndex = archive.entries.indexOf(target)
                val verifiedTarget = verified.entries.getOrNull(targetIndex)
                    ?: error("Verifikasi gagal: entri target hilang")
                require(
                    verifiedTarget.fileOffset == target.fileOffset &&
                        verifiedTarget.fileSize == target.fileSize &&
                        verifiedTarget.extractSize == target.extractSize,
                ) { "Verifikasi gagal: metadata entri target berubah" }
                val verifiedDecoded = decodeStoredStrict(
                    verifiedTarget,
                    tempSource.readAt(verifiedTarget.fileOffset, verifiedTarget.fileSize.toInt()),
                )
                require(verifiedDecoded.contentEquals(replacement)) {
                    "Verifikasi gagal: entri hasil patch tidak sama dengan file pengganti"
                }

                // 6) Tulis temp ke dokumen asal, lalu verifikasi asal.
                _statusLive.postValue(app.getString(R.string.patch_writing))
                app.contentResolver.openOutputStream(uri, "wt")?.use { out ->
                    FileInputStream(temp).use { it.copyTo(out) }
                } ?: error("Tidak bisa membuka file .cpk untuk ditulis")
                val writtenSize = app.contentResolver
                    .openFileDescriptor(uri, "r")?.use { it.statSize }
                    ?: error("Tidak bisa memeriksa ukuran file .cpk setelah ditulis")
                require(writtenSize == src.size) {
                    app.getString(R.string.patch_write_size_mismatch, writtenSize, src.size)
                }
                reloadSource(uri)
                val reloaded = _archiveLive.value
                    ?: error("Arsip tidak terbaca setelah patch")
                val reloadedTarget = reloaded.entries.getOrNull(targetIndex)
                    ?: error("Entri target hilang setelah patch")
                val reloadedDecoded = decodeStoredStrict(
                    reloadedTarget,
                    source!!.readAt(reloadedTarget.fileOffset, reloadedTarget.fileSize.toInt()),
                )
                require(reloadedDecoded.contentEquals(replacement)) {
                    "Verifikasi pasca-tulis gagal: entri di file asal tidak sama " +
                        "dengan file pengganti. Pulihkan dari cadangan."
                }
                _statusLive.postValue(
                    if (targetCc2) {
                        app.getString(
                            R.string.patch_done_cc2,
                            target.displayName,
                            payload.size.toLong(),
                            target.fileSize,
                        )
                    } else {
                        app.getString(
                            R.string.patch_done,
                            target.displayName,
                            payload.size.toLong(),
                            target.fileSize,
                        )
                    },
                )
            }.onFailure { e ->
                _statusLive.postValue(app.getString(R.string.patch_failed, e.message ?: "?"))
            }
            tempFile?.delete()
            _progressLive.postValue(-1)
            _busyLive.postValue(false)
        }
    }

    /**
     * Dekode payload tersimpan [stored] milik [entry] secara ketat
     * (tanpa pemindaian koreksi offset): dekripsi CC2 bila terdeteksi,
     * dekompresi CRILAYLA bila entri terkompresi; untuk entri mentah
     * kembalikan [CpkEntry.extractSize] byte pertama (sisanya padding).
     */
    private fun decodeStoredStrict(entry: CpkEntry, stored: ByteArray): ByteArray {
        val decoded = CpkReader.decodeStored(entry, stored)
        return if (!entry.compressed && decoded.size.toLong() > entry.extractSize) {
            decoded.copyOf(entry.extractSize.toInt())
        } else {
            decoded
        }
    }

    /**
     * Pulihkan file .cpk dari cadangan terakhir, lalu verifikasi
     * ukuran file asal sama persis dengan cadangan (menutup celah
     * penyalinan SAF terpotong yang dicurigai 2026-12-12).
     */
    fun restoreBackup() {
        val backup = _backupLive.value ?: return
        val uri = sourceUri ?: return
        if (_busyLive.value == true) return
        _busyLive.value = true
        viewModelScope.launch(Dispatchers.IO) {
            _progressLive.postValue(-1)
            runCatching {
                require(backup.exists()) { "File cadangan tidak ditemukan" }
                val backupSize = backup.length()
                require(backupSize > 0) { "File cadangan kosong" }
                _statusLive.postValue(app.getString(R.string.restore_copying))
                app.contentResolver.openOutputStream(uri, "wt")?.use { out ->
                    FileInputStream(backup).use { it.copyTo(out) }
                } ?: error("Tidak bisa membuka file .cpk untuk ditulis")
                val writtenSize = app.contentResolver
                    .openFileDescriptor(uri, "r")?.use { it.statSize }
                    ?: error("Tidak bisa memeriksa ukuran file .cpk setelah dipulihkan")
                require(writtenSize == backupSize) {
                    app.getString(R.string.restore_size_mismatch, writtenSize, backupSize)
                }
                reloadSource(uri)
                _statusLive.postValue(app.getString(R.string.restore_done))
            }.onFailure { e ->
                _statusLive.postValue(app.getString(R.string.restore_failed, e.message ?: "?"))
            }
            _progressLive.postValue(-1)
            _busyLive.postValue(false)
        }
    }

    /** Ekspor file cadangan ke [destUri] (CreateDocument). */
    fun exportBackup(destUri: Uri) {
        val backup = _backupLive.value ?: return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                app.contentResolver.openOutputStream(destUri, "wt")?.use { out ->
                    FileInputStream(backup).use { it.copyTo(out) }
                } ?: error("Tidak bisa membuka file tujuan")
                _statusLive.postValue(app.getString(R.string.backup_saved))
            }.onFailure { e ->
                _statusLive.postValue(app.getString(R.string.backup_export_failed, e.message ?: "?"))
            }
        }
    }

    companion object {
        const val MAX_PACK_FILES = 100_000
    }

    // ------------------------------------------------------------------
    // DataSource di atas file descriptor / file biasa
    // ------------------------------------------------------------------

    /** DataSource di atas ParcelFileDescriptor (positional read). */
    private class FdDataSource(
        pfd: ParcelFileDescriptor,
        override val size: Long,
    ) : CpkReader.DataSource {
        private val channel = FileInputStream(pfd.fileDescriptor).channel

        override fun readAt(offset: Long, length: Int): ByteArray {
            val buf = ByteBuffer.allocate(length)
            var readTotal = 0
            synchronized(channel) {
                while (readTotal < length) {
                    val n = channel.read(buf, offset + readTotal)
                    if (n < 0) break
                    readTotal += n
                }
            }
            require(readTotal == length) {
                "Baca file terpotong di offset $offset (dapat $readTotal dari $length byte)"
            }
            return buf.array()
        }
    }

    /** DataSource di atas File biasa (untuk verifikasi file temp). */
    private class FileDataSource(private val file: File) : CpkReader.DataSource {
        override val size: Long get() = file.length()
        private val raf = RandomAccessFile(file, "r")

        override fun readAt(offset: Long, length: Int): ByteArray {
            val buf = ByteArray(length)
            synchronized(raf) {
                raf.seek(offset)
                var readTotal = 0
                while (readTotal < length) {
                    val n = raf.read(buf, readTotal, length - readTotal)
                    if (n < 0) break
                    readTotal += n
                }
                require(readTotal == length) {
                    "Baca file terpotong di offset $offset (dapat $readTotal dari $length byte)"
                }
            }
            return buf
        }
    }
}
