package com.yacpktool.android.cpk

import java.io.InputStream
import java.io.OutputStream

/**
 * Pembaca arsip CPK CRIWARE.
 *
 * Sumber format (publik):
 * - Gist "Valkyria Chronicles 3: file formats" (cualquiercosa327):
 *   packet header 16 byte, tabel @UTF, header CpkHeader, TOC, (c)CRI.
 * - vgmstream src/meta/cpk.c + src/util/cri_utf.c: urutan tabel,
 *   aturan offset file (FileOffset + min(ContentOffset, min(TocOffset, 0x800))),
 *   parsing ITOC berurutan dari ContentOffset.
 * - CriPakTools LibCPK/CPK.cs: ReadUTF, DecryptUTF, ReadTOC, ReadITOC,
 *   aturan yang sama untuk offset file.
 * - Filepeek CPK Viewer (filepeek.io/cpk): struktur sampel.
 *
 * Yang DIPAKAI v1: header CpkHeader + TOC (+ ETOC bila ada, ITOC bila
 * ada). Yang belum dipakai: GTOC (tabel grup — hanya dicatat
 * keberadaannya) dan tabel "CPK_HDR" internal CriPakTools.
 *
 * CATATAN KEJUJURAN: struktur di atas terverifikasi terhadap sampel
 * Filepeek + round-trip Python (lihat BUILD-V1-REPORT.md), tetapi
 * belum diuji terhadap .cpk Storm 4 asli — terutama tabel ITOC dan
 * tabel yang ter-mask.
 */
object CpkReader {

    /** Sumber data acak (bisa file di memori atau file descriptor SAF). */
    interface DataSource {
        val size: Long
        fun readAt(offset: Long, length: Int): ByteArray
    }

    /** DataSource di atas ByteArray (untuk pengujian / file kecil). */
    class ByteArrayDataSource(private val bytes: ByteArray) : DataSource {
        override val size: Long get() = bytes.size.toLong()
        override fun readAt(offset: Long, length: Int): ByteArray {
            require(offset >= 0 && offset + length <= bytes.size) {
                "Baca di luar file (offset=$offset len=$length size=${bytes.size})"
            }
            return bytes.copyOfRange(offset.toInt(), offset.toInt() + length)
        }
    }

    private const val MAX_TABLE_BYTES = 512 * 1024 * 1024 // 512 MB — pelindung stream rusak
    private const val MAX_STORED_ENTRY = 256 * 1024 * 1024 // 256 MB untuk dekompresi CRILAYLA
    private const val COPY_CHUNK = 64 * 1024

    /**
     * Parse header + TOC (+ ITOC/ETOC bila ada) dari [source].
     * Tidak membaca payload file — hanya tabel metadata.
     */
    fun parse(source: DataSource): CpkArchive {
        require(source.size >= 0x800) { "File terlalu kecil untuk menjadi arsip CPK (${source.size} byte)" }

        // --- Paket header (offset 0) ---
        val (headerTable, headerMasked) = readPacketTable(source, 0, "CPK ")
        require(headerTable.name == "CpkHeader") {
            "Nama tabel header bukan CpkHeader: ${headerTable.name}"
        }
        require(headerTable.rows.size == 1) { "Tabel CpkHeader harus punya tepat 1 baris" }

        fun offsetOf(col: String): Long =
            headerTable.longValue(0, col) ?: CpkHeader.ABSENT
        val header = CpkHeader(
            tocOffset = offsetOf("TocOffset"),
            etocOffset = offsetOf("EtocOffset"),
            itocOffset = offsetOf("ItocOffset"),
            gtocOffset = offsetOf("GtocOffset"),
            contentOffset = headerTable.longValue(0, "ContentOffset")
                ?: error("CpkHeader tidak punya ContentOffset"),
            files = headerTable.longValue(0, "Files")
                ?: error("CpkHeader tidak punya Files"),
            align = (headerTable.longValue(0, "Align") ?: 2048L).toInt().coerceIn(1, 32768),
            tocSize = headerTable.longValue(0, "TocSize") ?: 0L,
            enabledPackedSize = headerTable.longValue(0, "EnabledPackedSize") ?: 0L,
            enabledDataSize = headerTable.longValue(0, "EnabledDataSize") ?: 0L,
            headerMasked = headerMasked,
            tocMasked = false, // diisi setelah TOC dibaca
        )

        val entries = ArrayList<CpkEntry>()
        var tocMasked = false

        // --- TOC ---
        if (header.hasToc) {
            val (tocTable, masked) = readPacketTable(source, header.tocOffset, "TOC ")
            tocMasked = masked
            // Nama tabel TOC asli CRIWARE adalah "CpkTocInfo" (terverifikasi
            // di data1.cpk Storm 4, 2026-12-11); "TOC" diterima untuk arsip
            // hasil pack versi lama aplikasi ini.
            require(tocTable.name == "CpkTocInfo" || tocTable.name == "TOC") {
                "Nama tabel TOC tidak dikenal: ${tocTable.name}"
            }
            val addOffset = minOf(header.contentOffset, minOf(header.tocOffset, 0x800L))
            for (r in tocTable.rows.indices) {
                val dir = tocTable.stringValue(r, "DirName") ?: ""
                val name = tocTable.stringValue(r, "FileName")
                    ?: error("Baris TOC $r tidak punya FileName")
                val fileSize = tocTable.longValue(r, "FileSize")
                    ?: error("Baris TOC $r tidak punya FileSize")
                val extractSize = tocTable.longValue(r, "ExtractSize") ?: fileSize
                val fileOffset = tocTable.longValue(r, "FileOffset")
                    ?: error("Baris TOC $r tidak punya FileOffset")
                val id = tocTable.longValue(r, "ID") ?: r.toLong()
                val abs = fileOffset + addOffset
                require(abs >= 0 && fileSize >= 0 && abs + fileSize <= source.size) {
                    "TOC tidak konsisten: entri '$dir/$name' di luar file (offset=$abs size=$fileSize)"
                }
                entries.add(
                    CpkEntry(
                        dir, name, fileSize, extractSize, abs, id,
                        userString = tocTable.stringValue(r, "UserString"),
                    ),
                )
            }

            // --- ETOC (best-effort): LocalDir per baris, urutan sama dengan TOC ---
            if (header.hasEtoc) {
                try {
                    val (etocTable, _) = readPacketTable(source, header.etocOffset, "ETOC")
                    for (r in etocTable.rows.indices) {
                        if (r >= entries.size) break
                        val localDir = etocTable.stringValue(r, "LocalDir")
                        if (!localDir.isNullOrEmpty()) {
                            val old = entries[r]
                            entries[r] = old.copy(dirName = localDir)
                        }
                    }
                } catch (e: Exception) {
                    // ETOC rusak/aneh: abaikan, TOC tetap jadi sumber utama.
                }
            }
        }

        // --- ITOC (bila tidak ada TOC, atau sebagai pelengkap) ---
        if (header.hasItoc) {
            val itocEntries = readItoc(source, header)
            if (entries.isEmpty()) {
                entries.addAll(itocEntries)
            }
            // Bila TOC sudah ada, ITOC diabaikan (TOC lebih lengkap: ada nama file).
        }

        require(entries.isNotEmpty() || header.files == 0L) {
            "Arsip CPK tidak berisi entri apa pun (TOC/ITOC tidak ditemukan)"
        }

        return CpkArchive(
            header = header.copy(tocMasked = tocMasked),
            entries = entries,
            headerTableName = headerTable.name,
        )
    }

    /**
     * Baca satu paket tabel di [offset]: header paket 16 byte
     * (magic, u32 LE 0xFF, u64 LE ukuran) + tabel @UTF (di-unmask bila perlu).
     * Mengembalikan tabel + apakah tabel itu ter-mask.
     */
    private fun readPacketTable(source: DataSource, offset: Long, expectedMagic: String): Pair<UtfTable.Table, Boolean> {
        require(offset >= 0 && offset + 16 <= source.size) {
            "Offset paket di luar file: $offset"
        }
        val packetHeader = source.readAt(offset, 16)
        val magic = packetHeader.copyOfRange(0, 4).toString(Charsets.US_ASCII)
        require(magic == expectedMagic) {
            "Magic paket di offset $offset bukan '$expectedMagic' (dapat '$magic')"
        }
        val marker = UtfTable.readI32LE(packetHeader, 4)
        require(marker == 0xFF) { "Marker paket di offset $offset bukan 0xFF (dapat 0x${marker.toString(16)})" }
        val packetSize = UtfTable.readI64LE(packetHeader, 8)
        require(packetSize in 8..MAX_TABLE_BYTES) {
            "Ukuran paket tidak masuk akal di offset $offset: $packetSize"
        }
        require(offset + 16 + packetSize <= source.size) {
            "Paket di offset $offset terpotong (butuh ${16 + packetSize} byte)"
        }
        val body = source.readAt(offset + 16, packetSize.toInt())
        val unmasked: ByteArray
        val masked: Boolean
        if (UtfMask.isUtf(body)) {
            unmasked = body
            masked = false
        } else {
            unmasked = UtfMask.apply(body)
            masked = true
            require(UtfMask.isUtf(unmasked)) {
                "Tabel di offset $offset bukan @UTF (juga setelah unmask)"
            }
        }
        return UtfTable.parse(unmasked, 0) to masked
    }

    /**
     * Baca tabel ITOC: satu baris CpkItocInfo dengan blob DataL/DataH
     * (sub-tabel @UTF CpkItocL/CpkItocH). Offset file dihitung
     * berurutan dari ContentOffset, masing-masing di-align (aturan
     * vgmstream cpk.c / CriPakTools ReadITOC). Urutan: semua entri
     * DataL dulu (dalam urutan baris), lalu DataH.
     */
    private fun readItoc(source: DataSource, header: CpkHeader): List<CpkEntry> {
        val (infoTable, _) = readPacketTable(source, header.itocOffset, "ITOC")
        require(infoTable.rows.size == 1) { "Tabel ITOC harus punya tepat 1 baris" }
        val entries = ArrayList<CpkEntry>()
        var cursor = header.contentOffset
        for (blobCol in listOf("DataL", "DataH")) {
            val blob = infoTable.value(0, blobCol) as? ByteArray ?: continue
            val sub = UtfTable.parse(blob, 0)
            val isHigh = blobCol == "DataH"
            for (r in sub.rows.indices) {
                val id = sub.longValue(r, "ID") ?: r.toLong()
                val fileSize = sub.longValue(r, "FileSize")
                    ?: error("Baris ITOC $r tidak punya FileSize")
                val extractSize = sub.longValue(r, "ExtractSize") ?: fileSize
                require(cursor >= 0 && cursor + fileSize <= source.size) {
                    "ITOC tidak konsisten: entri ID $id di luar file"
                }
                entries.add(
                    CpkEntry(
                        dirName = "",
                        fileName = id.toString(),
                        fileSize = fileSize,
                        extractSize = extractSize,
                        fileOffset = cursor,
                        id = id,
                        fromItoc = true,
                    ),
                )
                cursor += alignUp(fileSize, header.align)
            }
        }
        return entries
    }

    /** Align ke kelipatan [align] (align pangkat 2). */
    fun alignUp(value: Long, align: Int): Long {
        val a = align.toLong()
        return (value + a - 1) / a * a
    }

    // ------------------------------------------------------------------
    // Ekstraksi entri
    // ------------------------------------------------------------------

    /**
     * Koreksi offset terakhir yang ditemukan pemindaian magic CRILAYLA
     * (untuk diagnostik konvensi offset arsip), null bila tidak ada.
     */
    var lastOffsetCorrection: Long? = null

    /** Laporan pemindaian magic terakhir (untuk pesan error diagnostik). */
    var lastScanReport: String? = null

    /**
     * Jumlah entri yang didekripsi CC2 (Naruto Storm) pada operasi
     * ekstrak berjalan — direset CpkViewModel sebelum ekstrak, dibaca
     * sesudahnya untuk status. Lihat [Cc2Crypto].
     */
    var lastCc2DecryptedCount: Int = 0

    /**
     * Baca payload tersimpan satu entri (mentah). Untuk entri
     * terkompresi, kembalikan hasil dekompresi CRILAYLA (dan validasi
     * ukurannya terhadap ExtractSize).
     */
    fun readEntryBytes(source: DataSource, entry: CpkEntry): ByteArray {
        require(entry.fileSize <= MAX_STORED_ENTRY) {
            "Entri '${entry.displayName}' terlalu besar untuk dibaca sekaligus (${entry.fileSize} byte)"
        }
        val stored = source.readAt(entry.fileOffset, entry.fileSize.toInt())
        if (!entry.compressed || Crilayla.isCompressed(stored) ||
            Cc2Crypto.isCc2Encrypted(stored)
        ) {
            // Jalur utama: plaintext, CRILAYLA polos, atau payload
            // terenkripsi CC2 (Naruto Storm) yang didekripsi di
            // decodeStored sebelum CRILAYLA.
            return decodeStored(entry, stored)
        }
        // Magic tidak ada di offset hasil hitungan: konvensi offset
        // arsip ini mungkin berbeda (mis. repack versi Lite). Pindai
        // jendela ±8 MB mencari header CRILAYLA yang ukuran hasil
        // dekompresinya cocok persis dengan ExtractSize entri ini.
        val healed = scanForCrilayla(source, entry)
        if (healed != null) {
            val (delta, blob) = healed
            lastOffsetCorrection = delta
            return decodeStored(entry, blob)
        }
        return decodeStored(entry, stored) // melempar error informatif
    }

    /** Cari blob CRILAYLA entri ini di sekitar offset hitungan. */
    private fun scanForCrilayla(source: DataSource, entry: CpkEntry): Pair<Long, ByteArray>? {
        val window = 8L * 1024 * 1024
        val start = maxOf(0L, entry.fileOffset - window)
        val end = minOf(source.size, entry.fileOffset + window)
        if (end - start < 16) return null
        val buf = source.readAt(start, (end - start).toInt())
        val magic = "CRILAYLA".toByteArray(Charsets.US_ASCII)
        val candidates = ArrayList<String>()
        var i = 0
        while (i + 16 <= buf.size) {
            var match = true
            for (j in magic.indices) {
                if (buf[i + j] != magic[j]) { match = false; break }
            }
            if (match) {
                val uncompressed = UtfTable.readI32LE(buf, i + 8).toLong()
                val foundOffset = start + i
                val delta = foundOffset - entry.fileOffset
                if (candidates.size < 8) {
                    candidates.add("delta=$delta ukuran=$uncompressed")
                }
                if (uncompressed + 0x100 == entry.extractSize ||
                    uncompressed == entry.extractSize
                ) {
                    if (foundOffset + entry.fileSize <= source.size) {
                        val blob = source.readAt(foundOffset, entry.fileSize.toInt())
                        lastScanReport = null
                        return delta to blob
                    }
                }
            }
            i++
        }
        lastScanReport = if (candidates.isEmpty()) {
            "tidak ada magic CRILAYLA dalam ±8 MB dari offset hitungan"
        } else {
            "magic CRILAYLA terdekat: " + candidates.joinToString("; ")
        }
        return null
    }

    /** Alirkan payload satu entri ke [out] (chunk 64 KB untuk entri mentah). */
    fun streamEntry(source: DataSource, entry: CpkEntry, out: OutputStream) {
        if (entry.compressed) {
            out.write(readEntryBytes(source, entry))
            return
        }
        // Entri tak terkompresi pun bisa terenkripsi CC2 (mis. xfbin
        // NUCC di arsip Naruto Storm): deteksi dari 4 byte pertama,
        // lalu alirkan lewat XOR streaming agar entri besar tidak
        // dimuat penuh ke memori.
        val head = if (entry.fileSize >= 4) {
            source.readAt(entry.fileOffset, 4)
        } else {
            ByteArray(0)
        }
        val encrypted = Cc2Crypto.isCc2Encrypted(head)
        if (encrypted) lastCc2DecryptedCount++
        val raw = openStoredStream(source, entry)
        val input = if (encrypted) Cc2Crypto.XorInputStream(raw) else raw
        input.use {
            val buf = ByteArray(COPY_CHUNK)
            var read: Int
            while (it.read(buf).also { r -> read = r } != -1) {
                out.write(buf, 0, read)
            }
        }
    }

    /**
     * True bila payload tersimpan [entry] terdeteksi terenkripsi CC2
     * (dari 4 byte pertamanya) — dipakai replace agar file pengganti
     * dienkripsi ulang dengan cara yang sama.
     */
    fun isEntryCc2Encrypted(source: DataSource, entry: CpkEntry): Boolean =
        entry.fileSize >= 4 &&
            Cc2Crypto.isCc2Encrypted(source.readAt(entry.fileOffset, 4))

    /**
     * Buka stream baca atas payload TERSIMPAN satu entri (chunk 64 KB
     * via [DataSource.readAt]) — dipakai saat replace agar entri yang
     * tidak disentuh disalin tanpa dimuat penuh ke memori.
     */
    fun openStoredStream(source: DataSource, entry: CpkEntry): InputStream =
        StoredInputStream(source, entry.fileOffset, entry.fileSize)

    private class StoredInputStream(
        private val source: DataSource,
        private val start: Long,
        private val length: Long,
    ) : InputStream() {
        private var pos: Long = 0
        private var buf: ByteArray = ByteArray(0)
        private var bufPos: Int = 0

        override fun read(): Int {
            val b = ByteArray(1)
            return if (read(b, 0, 1) == -1) -1 else b[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (pos >= length) return -1
            if (bufPos >= buf.size) {
                val toRead = minOf(length - pos, COPY_CHUNK.toLong()).toInt()
                buf = source.readAt(start + pos, toRead)
                bufPos = 0
            }
            val n = minOf(len, buf.size - bufPos)
            buf.copyInto(b, off, bufPos, bufPos + n)
            bufPos += n
            pos += n
            return n
        }
    }

    /**
     * Dekode payload tersimpan: dekripsi CC2 dulu bila terdeteksi
     * (Naruto Storm), lalu CRILAYLA bila fileSize < extractSize.
     */
    fun decodeStored(entry: CpkEntry, stored: ByteArray): ByteArray {
        val plain = if (Cc2Crypto.isCc2Encrypted(stored)) {
            lastCc2DecryptedCount++
            Cc2Crypto.cc2Xor(stored)
        } else {
            stored
        }
        if (!entry.compressed) return plain
        require(Crilayla.isCompressed(plain)) {
            val head = plain.copyOfRange(0, minOf(8, plain.size))
                .joinToString(" ") { "%02X".format(it) }
            val scan = lastScanReport?.let { " Pemindaian: $it." } ?: ""
            "Entri '${entry.displayName}' ditandai terkompresi tapi bukan CRILAYLA (8 byte pertama: $head).$scan"
        }
        val decoded = Crilayla.decompress(plain)
        require(decoded.size.toLong() == entry.extractSize) {
            "CRILAYLA: ukuran hasil ${decoded.size} tidak cocok dengan ExtractSize ${entry.extractSize} untuk '${entry.displayName}'"
        }
        return decoded
    }
}
