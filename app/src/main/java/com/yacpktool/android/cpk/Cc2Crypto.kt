package com.yacpktool.android.cpk

import java.io.InputStream

/**
 * Enkripsi payload CPK CyberConnect2 (CC2) — Naruto Storm 1/2/3HD/4.
 *
 * Game mengenkripsi payload tiap entri CPK dengan XOR stream per word
 * 4 byte, state awal tetap, keystream identik untuk setiap entri mulai
 * dari byte 0 payload. Enkripsi = dekripsi (simetris). Ini lapisan CC2,
 * bukan CRIWARE — karena itu UserString TOC kosong dan tidak ada
 * penanda resmi CRI.
 *
 * Terbukti 2026-12-12 pada data1.cpk "NARUTO STORM 4 LITE":
 * 1rocbod1.xfbin.raw.bin terdekripsi menjadi header CRILAYLA valid
 * (uncompressed 2.569.186) lalu NUCC xfbin bertekstur c/1roc/tex/1rocbody;
 * 2asmprm_bts.bin.xfbin terdekripsi menjadi NUCC. Algoritma dibaca dari
 * fungsi dekripsi guest di libstorm4.so (immediate state di
 * 0x47fac50-0x47fac70, loop XOR 0x47fac50-0x47fad00).
 *
 * Keystream 32 byte pertama (unit test):
 * cc 9d 78 0c 37 18 d9 90 cf 24 b0 cd fd 75 eb 58
 * d1 15 b5 90 50 bf f5 c8 dd 6c 2f 84 38 a5 68 87
 */
object Cc2Crypto {

    /** Magic plaintext 4 byte pertama yang dikenal untuk deteksi. */
    private val KNOWN_MAGICS = listOf(
        "CRIL".toByteArray(Charsets.US_ASCII), // CRILAYLA
        "NUCC".toByteArray(Charsets.US_ASCII), // xfbin
        "<?xm".toByteArray(Charsets.US_ASCII), // XML
        byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte()),
    )

    /**
     * True bila 4 byte pertama [data] adalah magic dikenal dalam
     * keadaan terenkripsi CC2. Bentuk terenkripsinya (BE u32):
     * CRIL=0x8FCF3140, NUCC=0x82C83B4F, <?xm=0xF0A20061, PNG=0x45CD364B.
     * Entri terenkripsi yang magic plaintext-nya bukan empat ini
     * (mis. sebagian audio) tidak terdeteksi — keterbatasan yang
     * diketahui; entri plaintext biasa tidak terpengaruh.
     */
    fun isCc2Encrypted(data: ByteArray): Boolean {
        if (data.size < 4) return false
        val head = cc2Xor(data.copyOfRange(0, 4))
        return KNOWN_MAGICS.any { it.contentEquals(head) }
    }

    /**
     * XOR satu payload entri utuh dengan keystream CC2. Simetris:
     * enkripsi dan dekripsi memakai fungsi yang sama.
     */
    fun cc2Xor(data: ByteArray): ByteArray {
        val out = data.copyOf()
        XorState().applyInPlace(out, 0, out.size)
        return out
    }

    /**
     * State keystream CC2 yang bisa dipakai bertahap (streaming):
     * posisi byte di dalam word 4 byte dipertahankan antar-chunk,
     * jadi chunk boleh berukuran berapa pun.
     */
    class XorState {
        private var a = 0x617E9602
        private var b = 0x43A3D2F9
        private var c = 0x02B3D1CD
        private var d = 0x154F048D.toInt()

        /** Word keystream blok berjalan; -1 = belum dibangkitkan. */
        private var word = 0
        private var wordPos = 4 // 4 = perlu word baru

        private fun nextWord(): Int {
            val t = (d shl 11) xor d
            var x = ((a ushr 11) and 0xFFFFFF00.toInt()) xor t
            x = (a xor (x ushr 8)) xor t
            d = c; c = b; b = a; a = x
            return x
        }

        /** XOR [length] byte [buf] mulai [offset] di tempat. */
        fun applyInPlace(buf: ByteArray, offset: Int, length: Int) {
            var i = offset
            val end = offset + length
            while (i < end) {
                if (wordPos >= 4) {
                    word = nextWord()
                    wordPos = 0
                }
                val chunk = minOf(4 - wordPos, end - i)
                for (j in 0 until chunk) {
                    buf[i + j] = (buf[i + j].toInt() xor (word ushr (8 * (wordPos + j)))).toByte()
                }
                i += chunk
                wordPos += chunk
            }
        }
    }

    /**
     * InputStream pembungkus yang meng-XOR CC2 semua byte yang lewat —
     * dipakai untuk mengenkripsi ulang payload saat replace/pack
     * tanpa memuat file penuh ke memori.
     */
    class XorInputStream(private val inner: InputStream) : InputStream() {
        private val state = XorState()

        override fun read(): Int {
            val b = ByteArray(1)
            return if (read(b, 0, 1) == -1) -1 else b[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = inner.read(b, off, len)
            if (n > 0) state.applyInPlace(b, off, n)
            return n
        }

        override fun close() = inner.close()
    }
}
