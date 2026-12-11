package com.yacpktool.android.cpk

/**
 * Dekompresi CRILAYLA — codec kompresi CRIWARE (dipakai untuk entri
 * CPK yang terkompresi; YACpkTool: --codec layla, EnumCompressCodec.CodecLayla).
 *
 * Port setia dari CriPakTools LibCPK/CRILAYLA.cs (DecompressCRILAYLA
 * + get_next_bits), dengan tambahan batas keamanan (cek ukuran dan
 * batas back-reference) agar stream rusak tidak bisa merusak memori.
 * Port ini sudah diverifikasi round-trip 9/9 kasus melawan encoder
 * kebalikannya (lihat BUILD-V1-REPORT.md).
 *
 * Format (sumber: CriPakTools CRILAYLA.cs; vgmstream src/util/cri_layla.c):
 * ```
 * 0x00  char[8]  "CRILAYLA"
 * 0x08  i32 LE   uncompressed_size (TIDAK termasuk 256 byte raw head)
 * 0x0C  i32 LE   uncompressed_header_offset (offset raw head dari 0x10)
 * 0x10  ...      payload terkompresi (header_offset byte)
 * 0x10+off ...   256 byte raw: 256 byte PERTAMA file asli (tidak terkompresi)
 * ```
 * File hasil = 256 byte raw head + byte hasil decode.
 * Total ukuran = uncompressed_size + 0x100.
 *
 * Dekoder bekerja mundur (backwards): byte dibaca dari akhir payload,
 * bit dibaca MSB-first dari tiap byte. Flag 1 bit: 0 = literal 8 bit,
 * 1 = back-reference: offset 13 bit + panjang variable-length
 * (level 2, 3, 5, 8 bit, lalu chunk 8 bit sampai < 255; panjang =
 * 3 + jumlah level). Sumber backref = posisi tulis saat ini + nilai
 * 13-bit + 3; penyalinan byte-per-byte (boleh overlap). Jangkauan
 * backref maksimum 8194 byte.
 */
object Crilayla {

    private val MAGIC = "CRILAYLA".toByteArray(Charsets.US_ASCII)
    private const val RAW_HEAD_SIZE = 0x100
    private val VLE_LENGTHS = intArrayOf(2, 3, 5, 8)

    /** Batas ukuran file hasil dekompresi (512 MB) — pelindung dari stream rusak. */
    const val MAX_DECOMPRESSED_SIZE = 512 * 1024 * 1024

    /** True bila [data] diawali header CRILAYLA. */
    fun isCompressed(data: ByteArray): Boolean =
        data.size >= 0x10 && data.copyOfRange(0, 8).contentEquals(MAGIC)

    /**
     * Dekompresi satu blob CRILAYLA lengkap (header + payload + raw head).
     * @throws IllegalArgumentException bila format tidak valid / terpotong.
     */
    fun decompress(input: ByteArray): ByteArray {
        require(input.size >= 0x10 + RAW_HEAD_SIZE) {
            "Blob CRILAYLA terlalu pendek (${input.size} byte)"
        }
        require(isCompressed(input)) { "Magic CRILAYLA tidak ditemukan" }
        val uncompressedSize = UtfTable.readI32LE(input, 8)
        // Field di 0x0C adalah offset raw head relatif terhadap akhir
        // header 0x10 (= ukuran payload terkompresi), sesuai
        // CriPakTools DecompressCRILAYLA (uncompressed_header_offset).
        val headerOffset = UtfTable.readI32LE(input, 12)
        require(uncompressedSize >= 0) { "CRILAYLA: uncompressed_size negatif ($uncompressedSize)" }
        require(headerOffset >= 0) { "CRILAYLA: header_offset negatif ($headerOffset)" }
        require(uncompressedSize <= MAX_DECOMPRESSED_SIZE) {
            "CRILAYLA: ukuran hasil dekompresi $uncompressedSize melebihi batas $MAX_DECOMPRESSED_SIZE"
        }
        val rawHeadStart = 0x10 + headerOffset
        require(rawHeadStart + RAW_HEAD_SIZE <= input.size) {
            "CRILAYLA: blob ${input.size} byte terlalu pendek untuk header_offset $headerOffset"
        }

        val result = ByteArray(uncompressedSize + RAW_HEAD_SIZE)
        // 256 byte raw head disalin dari posisi header_offset.
        input.copyInto(result, 0, rawHeadStart, rawHeadStart + RAW_HEAD_SIZE)

        var inputOffset = rawHeadStart - 1
        var bitPool = 0
        var bitsLeft = 0

        fun nextBits(count: Int): Int {
            var resultBits = 0
            for (i in 0 until count) {
                if (bitsLeft == 0) {
                    if (inputOffset < 0) error("CRILAYLA: stream terpotong")
                    bitPool = input[inputOffset].toInt() and 0xFF
                    inputOffset--
                    bitsLeft = 8
                }
                resultBits = (resultBits shl 1) or ((bitPool shr (bitsLeft - 1)) and 1)
                bitsLeft--
            }
            return resultBits
        }

        val outputEnd = RAW_HEAD_SIZE + uncompressedSize - 1
        var bytesOutput = 0

        while (bytesOutput < uncompressedSize) {
            if (nextBits(1) > 0) {
                // Back-reference.
                var backrefOffset = outputEnd - bytesOutput + nextBits(13) + 3
                var backrefLength = 3
                var vleLevel = 0
                while (vleLevel < VLE_LENGTHS.size) {
                    val thisLevel = nextBits(VLE_LENGTHS[vleLevel])
                    backrefLength += thisLevel
                    if (thisLevel != (1 shl VLE_LENGTHS[vleLevel]) - 1) break
                    vleLevel++
                }
                if (vleLevel == VLE_LENGTHS.size) {
                    // Umpan VLE berlanjut per 8 bit sampai satu chunk < 255.
                    while (true) {
                        val thisLevel = nextBits(8)
                        backrefLength += thisLevel
                        if (thisLevel != 255) break
                    }
                }
                if (bytesOutput + backrefLength > uncompressedSize) {
                    error("CRILAYLA: back-reference melebihi ukuran file")
                }
                if (backrefOffset >= result.size || backrefOffset - backrefLength + 1 < 0) {
                    error("CRILAYLA: back-reference di luar jangkauan ($backrefOffset)")
                }
                repeat(backrefLength) {
                    result[outputEnd - bytesOutput] = result[backrefOffset]
                    backrefOffset--
                    bytesOutput++
                }
            } else {
                // Literal 8 bit.
                result[outputEnd - bytesOutput] = nextBits(8).toByte()
                bytesOutput++
            }
        }
        return result
    }
}
