package com.yacpktool.android.cpk

import java.nio.ByteBuffer
import java.nio.ByteOrder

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

    /**
     * Batas ukuran input [compress] (16 MB). Enkoder memakai beberapa
     * array int sebesar input + segment tree DP, jadi input raksasa
     * bisa menghabiskan memori HP; entri yang di-patch in-place
     * praktisnya jauh di bawah batas ini.
     */
    const val MAX_COMPRESS_SIZE = 16 * 1024 * 1024

    /** Kedalaman rantai kandidat hash-chain enkoder (sama dengan acuan C). */
    private const val CHAIN_CAP = 4096
    private const val HASH_BITS = 18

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

    // ------------------------------------------------------------------
    // Kompresi (enkoder) — port setia crilayla_encode.c
    // (~/workspace/yacpktool-analysis/crilayla-encoder/).
    //
    // Parse dilakukan pada R = reverse(file[256:]): literal flag 0 +
    // 8 bit, backref flag 1 + 13 bit (dist-3) + VLE(len), dist
    // 3..8194, len >= 3, overlap boleh. Pencarian match hash-chain
    // dalam (cap 4096 kandidat, quick-reject byte di posisi best),
    // lalu optimal parsing DP dengan model biaya bit persis (literal
    // 9 bit; backref 14 bit + VLE 2/3/5/8/8...). Karena biaya backref
    // hanya bergantung pada panjang (bukan dist), DP cukup memakai
    // panjang match maksimum tiap posisi; range-minimum dp per segmen
    // biaya VLE lewat segment tree membuat DP eksak dan cepat.
    // Bitstream dipak MSB-first lalu urutan byte payload dibalik;
    // blob = header 16 + payload + 256 byte pertama file (raw head).
    //
    // Acuan C terverifikasi 2026-12-12 pada 1rocbod1.xfbin hasil edit
    // (2.569.442 byte): blob 625.726 byte (batas entri asli 633.116),
    // dekompresi round-trip byte-per-byte identik. Port ini mengikuti
    // algoritma yang sama persis (termasuk tie-breaking DP: dp
    // terkecil, lalu indeks terkecil) sehingga hasilnya identik.
    // ------------------------------------------------------------------

    /**
     * Kompres [data] menjadi blob CRILAYLA lengkap (header + payload
     * + raw head) yang bisa dibaca [decompress].
     * @throws IllegalArgumentException bila ukuran di luar batas.
     */
    fun compress(data: ByteArray): ByteArray {
        require(data.size >= RAW_HEAD_SIZE) {
            "CRILAYLA compress: file ${data.size} byte lebih kecil dari raw head $RAW_HEAD_SIZE byte"
        }
        require(data.size <= MAX_COMPRESS_SIZE) {
            "CRILAYLA compress: file ${data.size} byte melebihi batas $MAX_COMPRESS_SIZE byte"
        }
        val n = data.size - RAW_HEAD_SIZE
        // R = body terbalik, +16 byte padding nol untuk baca 8 byte.
        val r = ByteArray(n + 16)
        for (i in 0 until n) {
            r[i] = data[RAW_HEAD_SIZE + (n - 1 - i)]
        }
        val lmax = IntArray(n)
        val bdist = ShortArray(n)
        // prev dipakai ulang sebagai choice setelah pencarian match
        // (hemat satu array int sebesar input).
        val prev = IntArray(n)
        findMatches(r, n, lmax, bdist, prev)
        val choice = prev
        val totalBits = optimalParse(n, lmax, choice)

        val payloadSize = (totalBits + 7) / 8
        val bits = ByteArray(payloadSize)
        var bitLen = 0
        fun putBits(v: Int, count: Int) {
            for (k in count - 1 downTo 0) {
                if (((v ushr k) and 1) != 0) {
                    val byteIdx = bitLen ushr 3
                    bits[byteIdx] =
                        (bits[byteIdx].toInt() or (1 shl (7 - (bitLen and 7)))).toByte()
                }
                bitLen++
            }
        }
        fun putVle(len: Int) {
            var rest = len - 3
            for (levelBits in VLE_LENGTHS) {
                val mx = (1 shl levelBits) - 1
                val v = if (rest < mx) rest else mx
                putBits(v, levelBits)
                rest -= v
                if (v < mx) return
            }
            while (rest >= 255) {
                putBits(255, 8)
                rest -= 255
            }
            putBits(rest, 8)
        }
        var i = 0
        while (i < n) {
            val len = choice[i]
            if (len >= 3) {
                putBits(1, 1)
                putBits(bdist[i].toInt() - 3, 13)
                putVle(len)
                i += len
            } else {
                putBits(0, 1)
                putBits(r[i].toInt() and 0xFF, 8)
                i++
            }
        }
        check(bitLen == totalBits) {
            "CRILAYLA compress: bit tertulis $bitLen != rencana DP $totalBits"
        }

        val blob = ByteArray(0x10 + payloadSize + RAW_HEAD_SIZE)
        MAGIC.copyInto(blob, 0)
        writeI32LE(blob, 8, n)
        writeI32LE(blob, 12, payloadSize)
        // Payload ditulis terbalik (dekoder membaca dari akhir).
        for (b in 0 until payloadSize) {
            blob[0x10 + b] = bits[payloadSize - 1 - b]
        }
        data.copyInto(blob, 0x10 + payloadSize, 0, RAW_HEAD_SIZE)
        return blob
    }

    private fun writeI32LE(buf: ByteArray, pos: Int, v: Int) {
        buf[pos] = v.toByte()
        buf[pos + 1] = (v ushr 8).toByte()
        buf[pos + 2] = (v ushr 16).toByte()
        buf[pos + 3] = (v ushr 24).toByte()
    }

    private fun hash3(r: ByteArray, i: Int): Int {
        val v = (r[i].toInt() and 0xFF) or
            ((r[i + 1].toInt() and 0xFF) shl 8) or
            ((r[i + 2].toInt() and 0xFF) shl 16)
        // (v * 2654435761u) >> (32 - HASH_BITS) dengan overflow u32.
        return (((v.toLong() * 2654435761L) and 0xFFFFFFFFL) ushr (32 - HASH_BITS)).toInt()
    }

    /** Panjang match r[j..] vs r[i..], dibatasi [maxlen] (r berpadding 16). */
    private fun matchLen(buf: ByteBuffer, r: ByteArray, j: Int, i: Int, maxlen: Int): Int {
        var t = 0
        while (t + 8 <= maxlen) {
            val x = buf.getLong(j + t) xor buf.getLong(i + t)
            if (x != 0L) return t + (java.lang.Long.numberOfTrailingZeros(x) ushr 3)
            t += 8
        }
        while (t < maxlen && r[j + t] == r[i + t]) t++
        return t
    }

    /**
     * Isi [lmax]/[bdist]: panjang match maksimum + dist-nya di tiap
     * posisi R. [prev] adalah rantai hash (posisi sebelumnya dengan
     * hash sama); isinya tidak dipakai lagi setelah fungsi ini.
     */
    private fun findMatches(
        r: ByteArray,
        n: Int,
        lmax: IntArray,
        bdist: ShortArray,
        prev: IntArray,
    ) {
        val head = IntArray(1 shl HASH_BITS) { -1 }
        val buf = ByteBuffer.wrap(r).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until n) {
            lmax[i] = 0
            bdist[i] = 0
            if (i + 3 <= n) {
                val h = hash3(r, i)
                var best = 0
                var bestd = 0
                var cand = 0
                var cap = CHAIN_CAP
                val maxlen = n - i
                var j = head[h]
                while (j >= 0) {
                    val dist = i - j
                    if (dist > 8194) break
                    if (dist >= 3) {
                        cand++
                        if (cand > cap) break
                        // Quick reject: byte di posisi best harus cocok
                        // untuk bisa mengalahkan best.
                        if (!(best >= 3 && best < maxlen && r[j + best] != r[i + best])) {
                            val len = matchLen(buf, r, j, i, maxlen)
                            if (len > best) {
                                best = len
                                bestd = dist
                                if (best >= maxlen) break
                                if (best >= 256) cap = cand + 64 // cukup dalam
                            }
                        }
                    }
                    j = prev[j]
                }
                if (best >= 3) {
                    lmax[i] = best
                    bdist[i] = bestd.toShort()
                }
                prev[i] = head[h]
                head[h] = i
            }
        }
    }

    /**
     * Optimal parsing DP mundur: dp[i] = biaya bit minimum untuk
     * R[i..]. [choice] diisi panjang token terpilih di tiap posisi
     * (0 = literal). Mengembalikan total bit dp[0].
     */
    private fun optimalParse(n: Int, lmax: IntArray, choice: IntArray): Int {
        val dp = IntArray(n + 1)
        var segN = 1
        while (segN < n + 1) segN = segN shl 1
        // Segment tree iteratif berisi indeks argmin dp (tie-break
        // indeks terkecil, sama seperti kemasan dp<<32|indeks di C).
        val seg = IntArray(2 * segN) { -1 }
        fun better(a: Int, b: Int): Int = when {
            a < 0 -> b
            b < 0 -> a
            dp[a] != dp[b] -> if (dp[a] < dp[b]) a else b
            else -> if (a < b) a else b
        }
        fun segSet(idx: Int) {
            var p = idx + segN
            seg[p] = idx
            p = p ushr 1
            while (p > 0) {
                seg[p] = better(seg[p shl 1], seg[(p shl 1) or 1])
                p = p ushr 1
            }
        }
        fun segMin(lIn: Int, rIn: Int): Int {
            var l = lIn + segN
            var r = rIn + segN
            var res = -1
            while (l <= r) {
                if ((l and 1) != 0) res = better(res, seg[l++])
                if ((r and 1) == 0) res = better(res, seg[r--])
                l = l ushr 1
                r = r ushr 1
            }
            return res
        }
        // Segmen panjang dengan biaya backref konstan:
        // len 3-5:16, 6-12:19, 13-43:24, 44-298:32, lalu +8 tiap 255.
        val segLo = intArrayOf(3, 6, 13, 44)
        val segHi = intArrayOf(5, 12, 43, 298)
        val segCost = intArrayOf(16, 19, 24, 32)
        dp[n] = 0
        segSet(n)
        for (i in n - 1 downTo 0) {
            var best = 9 + dp[i + 1]
            var bl = 0
            var len = lmax[i]
            if (len >= 3) {
                if (len > n - i) len = n - i
                for (s in 0 until 4) {
                    val lo = segLo[s]
                    if (lo > len) break
                    val hi = if (segHi[s] < len) segHi[s] else len
                    val m = segMin(i + lo, i + hi)
                    val cand = segCost[s] + dp[m]
                    if (cand < best) {
                        best = cand
                        bl = m - i
                    }
                }
                var lo = 299
                var cost = 40
                while (lo <= len) {
                    val hi = if (lo + 254 < len) lo + 254 else len
                    val m = segMin(i + lo, i + hi)
                    val cand = cost + dp[m]
                    if (cand < best) {
                        best = cand
                        bl = m - i
                    }
                    lo += 255
                    cost += 8
                }
            }
            dp[i] = best
            choice[i] = bl
            segSet(i)
        }
        return dp[0]
    }
}
