package com.yacpktool.android.cpk

import java.io.InputStream
import java.io.OutputStream

/**
 * Penulis arsip CPK CRIWARE (codec none — semua entri disimpan mentah).
 *
 * Layout file yang dihasilkan (sama seperti yang dibuat CpkMaker):
 * ```
 * 0x000  paket "CPK " (16 byte header + tabel CpkHeader)
 *        padding nol sampai 0x800, dengan "(c)CRI" di 0x800-6
 * 0x800  paket "TOC " (16 byte header + tabel TOC)
 *        padding nol sampai ContentOffset (kelipatan Align)
 * ...    payload file, masing-masing dimulai di kelipatan Align
 * ```
 * FileOffset yang disimpan di TOC = offset absolut - 0x800 (aturan
 * pembaca: offset absolut = FileOffset + min(ContentOffset,
 * min(TocOffset, 0x800)) = FileOffset + 0x800 di sini).
 *
 * Verifikasi: round-trip Python terhadap writer ini lolos (bangun ->
 * parse -> ekstrak, termasuk entri CRILAYLA yang dibawa dari arsip
 * asal saat replace). Lihat BUILD-V1-REPORT.md.
 *
 * Yang BELUM ada di v1: kompresi CRILAYLA saat pack (tidak ada
 * encoder CRILAYLA yang terverifikasi dari sumber publik — hanya
 * decoder), tabel ETOC/ITOC/GTOC saat menulis (pembaca lain tetap
 * bisa membaca hasil pack karena TOC lengkap).
 */
object CpkWriter {

    const val HEADER_PAD = 0x800
    const val DEFAULT_ALIGN = 2048

    /** Satu file yang akan dimasukkan ke CPK. */
    data class PackEntry(
        val dir: String,
        val name: String,
        val id: Int,
        /** Ukuran payload tersimpan (untuk pack: = ukuran file asli). */
        val storedSize: Long,
        /** Ukuran file asli (untuk pack: = storedSize). */
        val extractSize: Long,
        /** Buka stream payload tersimpan (dipanggil sekali saat menulis). */
        val openStored: () -> InputStream,
    )

    /**
     * Bangun CPK lengkap dan tulis ke [out] (streaming — payload file
     * disalin per chunk 64 KB, tidak dimuat ke memori sekaligus).
     * @throws IllegalArgumentException bila entri tidak valid.
     */
    fun build(out: OutputStream, entries: List<PackEntry>, align: Int = DEFAULT_ALIGN) {
        require(align in 1..32768 && (align and (align - 1)) == 0) {
            "Align harus pangkat 2 antara 1-32768 (dapat $align)"
        }
        val ids = entries.map { it.id }
        require(ids.size == ids.toSet().size) { "ID entri duplikat" }
        for (e in entries) {
            require(e.storedSize in 0..0xFFFFFFFFL) { "Ukuran tersimpan '${e.name}' di luar u32" }
            require(e.extractSize in 0..0xFFFFFFFFL) { "Ukuran asli '${e.name}' di luar u32" }
            require(e.storedSize <= e.extractSize) {
                "Entri '${e.name}': storedSize (${e.storedSize}) > extractSize (${e.extractSize})"
            }
        }

        // --- Pass 1: bangun TOC dummy untuk mengukur ukurannya ---
        val tocColumns = listOf(
            UtfTable.Column("DirName", UtfTable.Type.STRING, UtfTable.Storage.PERROW),
            UtfTable.Column("FileName", UtfTable.Type.STRING, UtfTable.Storage.PERROW),
            UtfTable.Column("FileSize", UtfTable.Type.U32, UtfTable.Storage.PERROW),
            UtfTable.Column("ExtractSize", UtfTable.Type.U32, UtfTable.Storage.PERROW),
            UtfTable.Column("FileOffset", UtfTable.Type.U64, UtfTable.Storage.PERROW),
            UtfTable.Column("ID", UtfTable.Type.U32, UtfTable.Storage.PERROW),
        )
        fun tocRows(offsets: List<Long>): List<Map<String, Any?>> =
            entries.mapIndexed { idx, e ->
                mapOf<String, Any?>(
                    "DirName" to e.dir,
                    "FileName" to e.name,
                    "FileSize" to e.storedSize,
                    "ExtractSize" to e.extractSize,
                    "FileOffset" to offsets[idx],
                    "ID" to e.id.toLong(),
                )
            }
        val dummyToc = UtfTable.build("CpkTocInfo", tocColumns, tocRows(List(entries.size) { 0L }))
        val tocOffset = HEADER_PAD.toLong()
        val contentOffset = CpkReader.alignUp(
            HEADER_PAD.toLong() + 16 + dummyToc.size, align,
        )

        // --- Pass 2: hitung offset file ---
        val addOffset = minOf(contentOffset, minOf(tocOffset, 0x800L)) // = 0x800
        var cursor = contentOffset
        val absoluteOffsets = ArrayList<Long>(entries.size)
        for (e in entries) {
            absoluteOffsets.add(cursor)
            cursor += CpkReader.alignUp(e.storedSize, align)
        }
        val realToc = UtfTable.build(
            "CpkTocInfo", tocColumns,
            tocRows(absoluteOffsets.map { it - addOffset }),
        )
        require(realToc.size == dummyToc.size) {
            "Ukuran TOC berubah antara pass 1 dan 2 (${dummyToc.size} -> ${realToc.size})"
        }

        // --- Tabel header ---
        val headerColumns = listOf(
            UtfTable.Column("TocOffset", UtfTable.Type.U64, UtfTable.Storage.PERROW),
            UtfTable.Column("EtocOffset", UtfTable.Type.U64, UtfTable.Storage.PERROW),
            UtfTable.Column("ItocOffset", UtfTable.Type.U64, UtfTable.Storage.PERROW),
            UtfTable.Column("GtocOffset", UtfTable.Type.U64, UtfTable.Storage.PERROW),
            UtfTable.Column("ContentOffset", UtfTable.Type.U64, UtfTable.Storage.PERROW),
            UtfTable.Column("Files", UtfTable.Type.U32, UtfTable.Storage.PERROW),
            UtfTable.Column("Align", UtfTable.Type.U16, UtfTable.Storage.PERROW),
            UtfTable.Column("TocSize", UtfTable.Type.U32, UtfTable.Storage.PERROW),
            UtfTable.Column("EnabledPackedSize", UtfTable.Type.U64, UtfTable.Storage.PERROW),
            UtfTable.Column("EnabledDataSize", UtfTable.Type.U64, UtfTable.Storage.PERROW),
        )
        val headerTable = UtfTable.build(
            "CpkHeader", headerColumns,
            listOf(
                mapOf<String, Any?>(
                    "TocOffset" to tocOffset,
                    "EtocOffset" to CpkHeader.ABSENT,
                    "ItocOffset" to CpkHeader.ABSENT,
                    "GtocOffset" to CpkHeader.ABSENT,
                    "ContentOffset" to contentOffset,
                    "Files" to entries.size.toLong(),
                    "Align" to align.toLong(),
                    "TocSize" to realToc.size.toLong(),
                    "EnabledPackedSize" to entries.sumOf { it.extractSize },
                    "EnabledDataSize" to entries.sumOf { it.storedSize },
                ),
            ),
        )

        // --- Tulis ---
        val counting = CountingOutputStream(out)
        writePacket(counting, "CPK ", headerTable)
        // Padding sampai 0x800 dengan "(c)CRI" di 6 byte terakhir.
        val headerPadLen = (HEADER_PAD - counting.count).toInt()
        require(headerPadLen >= 6) { "Paket header melebihi 0x800 byte" }
        counting.write(ByteArray(headerPadLen - 6))
        counting.write("(c)CRI".toByteArray(Charsets.US_ASCII))
        require(counting.count == HEADER_PAD.toLong()) { "Header tidak berakhir di 0x800" }

        writePacket(counting, "TOC ", realToc)
        val tocPadLen = (contentOffset - counting.count).toInt()
        require(tocPadLen >= 0) { "Paket TOC melebihi ContentOffset" }
        counting.write(ByteArray(tocPadLen))
        require(counting.count == contentOffset) { "TOC tidak berakhir di ContentOffset" }

        val chunk = ByteArray(64 * 1024)
        for ((idx, e) in entries.withIndex()) {
            require(counting.count == absoluteOffsets[idx]) {
                "Cursor tulis tidak di offset entri '${e.name}'"
            }
            var remaining = e.storedSize
            e.openStored().use { input ->
                while (remaining > 0) {
                    val toRead = minOf(remaining, chunk.size.toLong()).toInt()
                    val read = input.read(chunk, 0, toRead)
                    require(read > 0) { "Stream entri '${e.name}' habis sebelum ${e.storedSize} byte" }
                    counting.write(chunk, 0, read)
                    remaining -= read
                }
            }
            require(remaining == 0L) { "Entri '${e.name}' kurang dari ${e.storedSize} byte" }
            val pad = CpkReader.alignUp(e.storedSize, align) - e.storedSize
            if (pad > 0) counting.write(ByteArray(pad.toInt()))
        }
        counting.flush()
    }

    /** Tulis satu paket: 16 byte header (magic, 0xFF LE, ukuran LE) + tabel. */
    private fun writePacket(out: OutputStream, magic: String, tableBytes: ByteArray) {
        require(magic.length == 4) { "Magic paket harus 4 karakter" }
        out.write(magic.toByteArray(Charsets.US_ASCII))
        out.write(byteArrayOf(0xFF.toByte(), 0, 0, 0)) // u32 LE 0xFF
        val size = tableBytes.size.toLong()
        for (shift in 0 until 64 step 8) out.write(((size ushr shift) and 0xFF).toInt())
        out.write(tableBytes)
    }

    /** OutputStream yang menghitung byte yang lewat. */
    private class CountingOutputStream(private val inner: OutputStream) : OutputStream() {
        var count: Long = 0
            private set

        override fun write(b: Int) {
            inner.write(b); count++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            inner.write(b, off, len); count += len
        }

        override fun flush() = inner.flush()
        override fun close() = inner.close()
    }
}
