package com.yacpktool.android.cpk

/**
 * Masking tabel @UTF (CriPakTools: CPK.DecryptUTF / UtfTable decrypt).
 *
 * Sebagian paket tabel CPK disimpan "ter-mask" — byte-nya di-XOR dengan
 * keystream sederhana. XOR bersifat simetris: fungsi yang sama dipakai
 * untuk mask dan unmask.
 *
 * Algoritma (sumber: CriPakTools LibCPK/CPK.cs, DecryptUTF):
 * ```
 * m = 0x655f
 * t = 0x4115
 * untuk tiap byte d:  d ^= (m & 0xff);  m *= t   (32-bit, wrap)
 * ```
 * Tabel yang sudah polos (diawali "@UTF") tidak dimask; tabel yang
 * tidak diawali "@UTF" di-unmask dulu, lalu harus diawali "@UTF".
 */
object UtfMask {
    private const val M_START = 0x655f
    private const val T_STEP = 0x4115

    /** Terapkan mask/unmask ke [input] (fungsi simetris). */
    fun apply(input: ByteArray): ByteArray {
        val out = ByteArray(input.size)
        var m = M_START
        for (i in input.indices) {
            out[i] = (input[i].toInt() xor (m and 0xFF)).toByte()
            m *= T_STEP // Perkalian Int Kotlin wrap 32-bit, sama seperti C# unchecked
        }
        return out
    }

    /** True bila [input] diawali magic "@UTF". */
    fun isUtf(input: ByteArray): Boolean =
        input.size >= 4 && input[0] == '@'.code.toByte() && input[1] == 'U'.code.toByte() &&
            input[2] == 'T'.code.toByte() && input[3] == 'F'.code.toByte()
}
