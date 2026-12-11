package com.yacpktool.android.cpk

/**
 * Satu entri file di dalam arsip CPK (satu baris TOC, atau satu entri ITOC).
 *
 * @param dirName nama folder di dalam arsip ("" untuk root, separator '/').
 * @param fileName nama file.
 * @param fileSize ukuran tersimpan di dalam CPK (byte).
 * @param extractSize ukuran asli file setelah diekstrak (byte).
 * @param fileOffset offset absolut payload di dalam file .cpk.
 * @param id ID entri (baris TOC) atau -1 bila tidak ada.
 * @param fromItoc true bila entri ini berasal dari tabel ITOC
 *   (tanpa nama — hanya ID), bukan dari TOC.
 */
data class CpkEntry(
    val dirName: String,
    val fileName: String,
    val fileSize: Long,
    val extractSize: Long,
    val fileOffset: Long,
    val id: Long = -1,
    val fromItoc: Boolean = false,
    /** Kolom UserString TOC bila ada (penanda enkripsi CRI_CFATTR). */
    val userString: String? = null,
) {
    /** Jalur lengkap di dalam arsip, mis. "data_win32/char/1roc.xfbin". */
    val fullPath: String
        get() = if (dirName.isEmpty()) fileName else "$dirName/$fileName"

    /** True bila entri ini tersimpan terkompresi (CRILAYLA). */
    val compressed: Boolean
        get() = fileSize < extractSize

    /** Nama tampilan: entri ITOC hanya punya ID. */
    val displayName: String
        get() = if (fromItoc) "ID $id" else fullPath
}

/**
 * Informasi header arsip CPK (satu baris tabel CpkHeader).
 *
 * Offset tabel yang tidak ada bernilai [ABSENT] (0xFFFFFFFFFFFFFFFF).
 * Sumber: CriPakTools CPK.cs (CpkHeader) + vgmstream src/meta/cpk.c.
 */
data class CpkHeader(
    val tocOffset: Long,
    val etocOffset: Long,
    val itocOffset: Long,
    val gtocOffset: Long,
    val contentOffset: Long,
    val files: Long,
    val align: Int,
    val tocSize: Long,
    val enabledPackedSize: Long,
    val enabledDataSize: Long,
    /** True bila tabel header disimpan ter-mask (perlu unmask). */
    val headerMasked: Boolean,
    /** True bila tabel TOC disimpan ter-mask. */
    val tocMasked: Boolean,
) {
    companion object {
        const val ABSENT: Long = -1L // 0xFFFFFFFFFFFFFFFF sebagai i64
    }

    val hasToc: Boolean get() = tocOffset != ABSENT
    val hasEtoc: Boolean get() = etocOffset != ABSENT
    val hasItoc: Boolean get() = itocOffset != ABSENT
    val hasGtoc: Boolean get() = gtocOffset != ABSENT
}

/** Hasil parsing lengkap sebuah arsip CPK. */
data class CpkArchive(
    val header: CpkHeader,
    val entries: List<CpkEntry>,
    /** Nama tabel header (normalnya "CpkHeader"). */
    val headerTableName: String,
)
