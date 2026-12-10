package com.yacpktool.android.cpk

/**
 * Tabel @UTF (Universal Table Format) CRIWARE — struktur metadata di
 * dalam arsip CPK: satu tabel berisi skema kolom + baris + string.
 *
 * Referensi yang dipakai (semuanya sumber publik):
 * - vgmstream src/util/cri_utf.c (pembaca @UTF paling teliti: membedakan
 *   versi 0 dan 1 untuk rows_offset).
 * - CriPakTools LibCPK/CPK.cs, class UTF (ReadUTF, COLUMN_FLAGS,
 *   TypeData.UpdateTypedData).
 * - Gist "Valkyria Chronicles 3: file formats" (cualquiercosa327):
 *   deskripsi packet header, table info, column schema, storage flags.
 *
 * Layout tabel (semua big-endian, kecuali packet header di luar tabel):
 * ```
 * 0x00  char[4]  "@UTF"
 * 0x04  u32      table_size (= ukuran tabel total - 8)
 * 0x08  u16      version (0 atau 1)
 * 0x0A  u16      rows_offset (versi 1; versi 0 memakai u32 di 0x08)
 * 0x0C  u32      strings_offset
 * 0x10  u32      data_offset
 * 0x14  u32      table_name (offset string, relatif ke strings_offset)
 * 0x18  u16      num_columns
 * 0x1A  u16      row_length (byte per baris)
 * 0x1C  u32      num_rows
 * 0x20  skema kolom: per kolom 1 byte flags + u32 name offset;
 *       kolom CONSTANT menyimpan nilainya langsung di skema.
 *       lalu: row data, string data (NUL-terminated), data lain.
 * ```
 * Semua offset di header tabel relatif terhadap (awal tabel + 8).
 *
 * Flags kolom: 4 bit atas = penyimpanan, 4 bit bawah = tipe data.
 * Penyimpanan: 0x10 ZERO (nilai 0 untuk semua baris), 0x30 CONSTANT
 * (satu nilai untuk semua baris, tersimpan di skema), 0x50 PERROW
 * (nilai tiap baris tersimpan di row data). Tipe: 0x00 u8, 0x01 s8,
 * 0x02 u16, 0x03 s16, 0x04 u32, 0x05 s32, 0x06 u64, 0x07 s64,
 * 0x08 float, 0x09 double, 0x0A string (u32 offset ke strings),
 * 0x0B vldata (u32 offset ke data + u32 panjang).
 */
object UtfTable {

    enum class Type(val code: Int, val size: Int) {
        U8(0x00, 1), S8(0x01, 1),
        U16(0x02, 2), S16(0x03, 2),
        U32(0x04, 4), S32(0x05, 4),
        U64(0x06, 8), S64(0x07, 8),
        FLOAT(0x08, 4), DOUBLE(0x09, 8),
        STRING(0x0A, 4), VLDATA(0x0B, 8);

        companion object {
            fun fromCode(code: Int): Type =
                values().firstOrNull { it.code == code }
                    ?: error("Tipe kolom @UTF tidak dikenal: 0x${code.toString(16)}")
        }
    }

    enum class Storage(val code: Int) {
        NONE(0x00), ZERO(0x10), CONSTANT(0x30), PERROW(0x50);

        companion object {
            fun fromCode(code: Int): Storage =
                values().firstOrNull { it.code == code }
                    ?: error("Storage kolom @UTF tidak dikenal: 0x${code.toString(16)}")
        }
    }

    /**
     * Satu kolom. Untuk CONSTANT, [constValue] berisi nilainya
     * (Long untuk angka, String untuk string); untuk PERROW nilainya
     * ada di tiap baris.
     */
    data class Column(
        val name: String,
        val type: Type,
        val storage: Storage,
        val constValue: Any? = null,
    )

    /** Satu tabel: nama + kolom + baris (map nama kolom -> nilai). */
    data class Table(
        val name: String,
        val columns: List<Column>,
        val rows: List<Map<String, Any?>>,
    ) {
        /** Ambil nilai kolom [columnName] di baris [row] (null bila tak ada). */
        fun value(row: Int, columnName: String): Any? {
            if (row !in rows.indices) return null
            return rows[row][columnName]
        }

        fun longValue(row: Int, columnName: String): Long? =
            when (val v = value(row, columnName)) {
                is Number -> v.toLong()
                else -> null
            }

        fun stringValue(row: Int, columnName: String): String? =
            value(row, columnName) as? String
    }

    // ------------------------------------------------------------------
    // Pembaca
    // ------------------------------------------------------------------

    /** Parse satu tabel @UTF dari [bytes] mulai offset [base]. */
    fun parse(bytes: ByteArray, base: Int = 0): Table {
        fun need(pos: Int, len: Int) {
            require(pos >= 0 && pos + len <= bytes.size) {
                "Tabel @UTF terpotong (butuh $len byte di $pos)"
            }
        }
        need(base, 32)
        require(bytes[base] == '@'.code.toByte() && bytes[base + 1] == 'U'.code.toByte() &&
            bytes[base + 2] == 'T'.code.toByte() && bytes[base + 3] == 'F'.code.toByte()) {
            "Magic @UTF tidak ditemukan di offset $base"
        }
        val tableSize = readU32BE(bytes, base + 4).toInt() + 8
        require(tableSize in 32..bytes.size - base) { "Ukuran tabel @UTF tidak masuk akal: $tableSize" }

        val version = readU16BE(bytes, base + 8)
        require(version == 0 || version == 1) { "Versi @UTF tidak dikenal: $version" }
        // vgmstream: versi 0 memakai rows_offset u32 di 0x08, versi 1
        // memakai u16 di 0x0A. (CriPakTools selalu membaca u32 — itu
        // salah untuk tabel versi 1, karena 16 bit atasnya adalah versi.)
        val rowsOffset = (if (version == 0) readU32BE(bytes, base + 8).toInt()
            else readU16BE(bytes, base + 10)) + 8
        val stringsOffset = readU32BE(bytes, base + 12).toInt() + 8
        val dataOffset = readU32BE(bytes, base + 16).toInt() + 8
        val nameOffset = readU32BE(bytes, base + 20).toInt()
        val numColumns = readU16BE(bytes, base + 24)
        val rowLength = readU16BE(bytes, base + 26)
        val numRows = readU32BE(bytes, base + 28).toInt()
        require(numColumns in 1..256) { "Jumlah kolom @UTF tidak masuk akal: $numColumns" }
        require(numRows >= 0 && numRows <= 128000) { "Jumlah baris @UTF tidak masuk akal: $numRows" }
        require(rowsOffset in 32..tableSize && stringsOffset in rowsOffset..tableSize &&
            dataOffset in stringsOffset..tableSize) {
            "Offset seksi @UTF tidak berurutan (rows=$rowsOffset strings=$stringsOffset data=$dataOffset size=$tableSize)"
        }

        fun readString(offsetInStrings: Int): String {
            val start = base + stringsOffset + offsetInStrings
            require(start in base until base + tableSize) { "Offset string di luar tabel: $offsetInStrings" }
            var end = start
            while (end < base + tableSize && bytes[end] != 0.toByte()) end++
            return bytes.copyOfRange(start, end).toString(Charsets.UTF_8)
        }

        // Skema kolom.
        var schemaPos = base + 32
        val columns = ArrayList<Column>(numColumns)
        for (i in 0 until numColumns) {
            need(schemaPos, 5)
            val flags = bytes[schemaPos].toInt() and 0xFF
            val storage = Storage.fromCode(flags and 0xF0)
            val type = Type.fromCode(flags and 0x0F)
            val nameOff = readU32BE(bytes, schemaPos + 1).toInt()
            schemaPos += 5
            val name = readString(nameOff)
            var constValue: Any? = null
            if (storage == Storage.CONSTANT) {
                need(schemaPos, type.size)
                constValue = readTyped(bytes, schemaPos, type) { off ->
                    readString(off)
                } ?: readBlob(bytes, schemaPos, type, base, dataOffset, tableSize)
                schemaPos += type.size
            }
            columns.add(Column(name, type, storage, constValue))
        }

        // Baris.
        val rows = ArrayList<Map<String, Any?>>(numRows)
        for (r in 0 until numRows) {
            val rowStart = base + rowsOffset + r * rowLength
            need(rowStart, rowLength)
            var pos = rowStart
            val row = LinkedHashMap<String, Any?>()
            for (col in columns) {
                when (col.storage) {
                    Storage.NONE, Storage.ZERO -> row[col.name] = null
                    Storage.CONSTANT -> row[col.name] = col.constValue
                    Storage.PERROW -> {
                        need(pos, col.type.size)
                        row[col.name] = readTyped(bytes, pos, col.type) { off ->
                            readString(off)
                        } ?: readBlob(bytes, pos, col.type, base, dataOffset, tableSize)
                        pos += col.type.size
                    }
                }
            }
            rows.add(row)
        }

        return Table(readString(nameOffset), columns, rows)
    }

    /** Baca satu nilai bertipe dari [bytes] di [pos] (big-endian). */
    private fun readTyped(
        bytes: ByteArray,
        pos: Int,
        type: Type,
        readStringAt: (Int) -> String,
    ): Any? = when (type) {
        Type.U8 -> bytes[pos].toInt() and 0xFF
        Type.S8 -> bytes[pos].toInt()
        Type.U16 -> readU16BE(bytes, pos)
        Type.S16 -> readU16BE(bytes, pos).let { if (it >= 0x8000) it - 0x10000 else it }
        Type.U32 -> readU32BE(bytes, pos)
        Type.S32 -> readU32BE(bytes, pos).toInt()
        Type.U64 -> readU64BE(bytes, pos)
        Type.S64 -> readU64BE(bytes, pos).toLong()
        Type.FLOAT -> java.lang.Float.intBitsToFloat(readU32BE(bytes, pos).toInt())
        Type.DOUBLE -> java.lang.Double.longBitsToDouble(readU64BE(bytes, pos))
        Type.STRING -> readStringAt(readU32BE(bytes, pos).toInt())
        Type.VLDATA -> null // ditangani readBlob
    }

    /** Baca blob VLDATA: u32 offset (relatif ke data section) + u32 panjang. */
    private fun readBlob(
        bytes: ByteArray,
        pos: Int,
        type: Type,
        base: Int,
        dataOffset: Int,
        tableSize: Int,
    ): Any? {
        if (type != Type.VLDATA) return null
        val blobOff = readU32BE(bytes, pos).toInt()
        val blobLen = readU32BE(bytes, pos + 4).toInt()
        val start = base + dataOffset + blobOff
        require(blobOff >= 0 && blobLen >= 0 && start + blobLen <= base + tableSize) {
            "Blob VLDATA di luar tabel (off=$blobOff len=$blobLen)"
        }
        return bytes.copyOfRange(start, start + blobLen)
    }

    // ------------------------------------------------------------------
    // Penulis
    // ------------------------------------------------------------------

    /**
     * Bangun satu tabel @UTF versi 1 dari [columns] dan [rows].
     * Mendukung kolom PERROW dan CONSTANT (bukan VLDATA — tabel yang
     * ditulis aplikasi ini tidak memakainya). String di-intern ke
     * string section (nama tabel dulu, lalu nama kolom, lalu nilai).
     */
    fun build(name: String, columns: List<Column>, rows: List<Map<String, Any?>>): ByteArray {
        require(columns.isNotEmpty() && columns.size <= 256) { "Jumlah kolom tidak valid" }
        require(rows.size <= 128000) { "Jumlah baris tidak valid" }

        // String section (dedup).
        val strings = ArrayList<Byte>()
        val interned = LinkedHashMap<String, Int>()
        fun intern(s: String): Int {
            return interned.getOrPut(s) {
                val off = strings.size
                strings.addAll(s.toByteArray(Charsets.UTF_8).toList())
                strings.add(0)
                off
            }
        }
        val nameOff = intern(name)
        val colNameOffs = columns.map { intern(it.name) }
        // Nilai string (PERROW + CONSTANT) harus di-intern sebelum
        // skema/row ditulis, karena offset-nya dipakai di sana.
        val stringValueOffs = HashMap<String, Int>()
        fun stringOff(value: String): Int = intern(value)
        // String kosong selalu tersedia (sel string null -> "").
        stringValueOffs[""] = intern("")
        for (col in columns) {
            if (col.type == Type.STRING && col.storage == Storage.CONSTANT) {
                val v = col.constValue as? String
                if (v != null) stringValueOffs.getOrPut(v) { stringOff(v) }
            }
        }
        for (row in rows) {
            for (col in columns) {
                if (col.type != Type.STRING || col.storage != Storage.PERROW) continue
                val v = row[col.name] as? String
                if (v != null) stringValueOffs.getOrPut(v) { stringOff(v) }
            }
        }

        val rowLength = columns.filter { it.storage == Storage.PERROW }.sumOf { it.type.size }
        // Skema.
        val schema = ArrayList<Byte>()
        fun putU32BE(list: MutableList<Byte>, v: Long) {
            list.add(((v ushr 24) and 0xFF).toByte())
            list.add(((v ushr 16) and 0xFF).toByte())
            list.add(((v ushr 8) and 0xFF).toByte())
            list.add((v and 0xFF).toByte())
        }
        fun putTyped(list: MutableList<Byte>, type: Type, value: Any?) {
            when (type) {
                Type.U8, Type.S8 -> list.add((asLong(value) and 0xFF).toByte())
                Type.U16, Type.S16 -> {
                    val v = asLong(value)
                    list.add(((v ushr 8) and 0xFF).toByte()); list.add((v and 0xFF).toByte())
                }
                Type.U32, Type.S32 -> putU32BE(list, asLong(value))
                Type.FLOAT -> putU32BE(
                    list,
                    java.lang.Float.floatToIntBits((value as Number).toFloat()).toLong() and 0xFFFFFFFFL,
                )
                Type.U64, Type.S64 -> {
                    val v = asLong(value)
                    for (shift in 56 downTo 0 step 8) list.add(((v ushr shift) and 0xFF).toByte())
                }
                Type.DOUBLE -> {
                    val v = java.lang.Double.doubleToLongBits((value as Number).toDouble())
                    for (shift in 56 downTo 0 step 8) list.add(((v ushr shift) and 0xFF).toByte())
                }
                Type.STRING -> putU32BE(list, (stringValueOffs[value as? String ?: ""]
                    ?: error("String belum di-intern: $value")).toLong())
                Type.VLDATA -> error("Penulis @UTF tidak mendukung VLDATA")
            }
        }
        for ((idx, col) in columns.withIndex()) {
            schema.add((col.storage.code or col.type.code).toByte())
            putU32BE(schema, colNameOffs[idx].toLong())
            if (col.storage == Storage.CONSTANT) {
                putTyped(schema, col.type, col.constValue)
            }
        }
        // Row data.
        val rowData = ArrayList<Byte>()
        for (row in rows) {
            for (col in columns) {
                if (col.storage != Storage.PERROW) continue
                putTyped(rowData, col.type, row[col.name])
            }
        }
        val stringsBytes = strings.toByteArray()
        val rowsOff = 0x20 + schema.size
        val stringsOff = rowsOff + rowData.size
        val dataOff = stringsOff + stringsBytes.size
        val tableSize = dataOff // data section kosong

        val out = ArrayList<Byte>(tableSize)
        out.addAll("@UTF".toByteArray(Charsets.US_ASCII).toList())
        putU32BE(out, (tableSize - 8).toLong())
        out.add(0); out.add(1) // version = 1
        out.add(((rowsOff - 8) ushr 8).toByte()); out.add(((rowsOff - 8) and 0xFF).toByte())
        putU32BE(out, (stringsOff - 8).toLong())
        putU32BE(out, (dataOff - 8).toLong())
        putU32BE(out, nameOff.toLong())
        out.add((columns.size ushr 8).toByte()); out.add((columns.size and 0xFF).toByte())
        out.add((rowLength ushr 8).toByte()); out.add((rowLength and 0xFF).toByte())
        putU32BE(out, rows.size.toLong())
        require(out.size == 0x20) { "Header @UTF harus 32 byte" }
        out.addAll(schema)
        out.addAll(rowData)
        out.addAll(stringsBytes.toList())
        require(out.size == tableSize) { "Ukuran tabel @UTF tidak konsisten" }
        return out.toByteArray()
    }

    private fun asLong(value: Any?): Long = when (value) {
        is Number -> value.toLong()
        is Boolean -> if (value) 1L else 0L
        null -> 0L
        else -> error("Nilai kolom @UTF bukan angka: $value")
    }

    // ------------------------------------------------------------------
    // Util byte (big-endian, kecuali disebut lain)
    // ------------------------------------------------------------------

    fun readU16BE(b: ByteArray, pos: Int): Int =
        ((b[pos].toInt() and 0xFF) shl 8) or (b[pos + 1].toInt() and 0xFF)

    fun readU32BE(b: ByteArray, pos: Int): Long =
        ((b[pos].toLong() and 0xFF) shl 24) or ((b[pos + 1].toLong() and 0xFF) shl 16) or
            ((b[pos + 2].toLong() and 0xFF) shl 8) or (b[pos + 3].toLong() and 0xFF)

    fun readU64BE(b: ByteArray, pos: Int): Long {
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (b[pos + i].toLong() and 0xFF)
        return v
    }

    fun readI32LE(b: ByteArray, pos: Int): Int =
        (b[pos].toInt() and 0xFF) or ((b[pos + 1].toInt() and 0xFF) shl 8) or
            ((b[pos + 2].toInt() and 0xFF) shl 16) or (b[pos + 3].toInt() shl 24)

    fun readI64LE(b: ByteArray, pos: Int): Long {
        var v = 0L
        for (i in 7 downTo 0) v = (v shl 8) or (b[pos + i].toLong() and 0xFF)
        return v
    }
}
