# YACpkTool Android — v10

Rebuild [YACpkTool](https://github.com/Brolijah/YACpkTool) (C# .NET Framework 4.6,
CLI Windows, sudah diarsipkan) menjadi aplikasi Android native.

YACpkTool asli hanya pembungkus CLI di atas `CpkMaker.dll` milik CRIWARE
(DLL Windows tertutup) — jadi aplikasi ini **menulis ulang logika CPK di
Kotlin**, bukan convert langsung. Dipakai untuk modding Naruto Storm
(terutama Storm 4): membaca, mengekstrak, menge-pack, dan mengganti isi
arsip CPK CRIWARE.

## Stack

- Kotlin + View XML + Material Components (seperti iseeyourfile dan
  NSC Toolbox Android)
- Package `com.yacpktool.android`, minSdk 30, targetSdk 36, compileSdk 36
- 64-bit saja (arm64-v8a + x86_64)
- Gradle 8.9, AGP 8.7.3, Kotlin 2.0.21
- Semua akses file lewat Storage Access Framework (SAF) — tidak ada
  izin penyimpanan luas

## Fitur v1

1. **Arsip** — buka `.cpk` via SAF, baca header + TOC (+ ETOC/ITOC bila
   ada), tampilkan daftar isi (nama, ukuran asli, ukuran tersimpan,
   status kompresi CRILAYLA). Cari, pilih, ekstrak terpilih / semua ke
   folder, atau tekan lama satu entri untuk mengekstraknya ke satu file.
2. **Pack** — pack folder menjadi `.cpk` baru (codec none, align 2048),
   struktur folder dipertahankan sebagai DirName.
3. **Ganti** — ganti satu file di dalam `.cpk` (seperti `-R` upstream,
   eksperimental): cadangan otomatis file asli, bangun CPK baru di file
   temp, verifikasi dengan membaca ulang TOC, baru tulis ke file asal.
   Entri lain disalin apa adanya (termasuk yang terkompresi CRILAYLA).
   Cadangan bisa dipulihkan dan diekspor.
4. **CRILAYLA** — dekompresi diimplementasikan penuh (port CriPakTools
   `DecompressCRILAYLA`, terverifikasi round-trip 9/9). Entri terkompresi
   diekstrak lewat decoder, bukan ditandai "belum didukung".
5. **Enkripsi CC2 (v9)** — payload CPK Naruto Storm terenkripsi XOR
   CyberConnect2 (keystream identik tiap entri). Ekstrak mendeteksi dan
   mendekripsinya otomatis sebelum CRILAYLA; replace mengenkripsi ulang
   file pengganti bila entri aslinya terenkripsi; pack punya opsi
   "Enkripsi CC2 (Naruto Storm)". Terbukti membuka `1rocbod1.xfbin`
   dari `data1.cpk` Storm 4 Lite.
6. **Pencarian entri (v10)** — tab Ganti punya kotak pencarian di atas
   pemilih entri (substring jalur lengkap, tidak peka huruf besar/kecil,
   jumlah hasil ditampilkan, entri terpilih dipertahankan saat
   menyaring dan ditampilkan eksplisit). Tab Arsip menampilkan jumlah
   hasil/terpilih, dan centang pilihan tidak lagi hilang saat menyaring.

## Struktur kode

```
app/src/main/java/com/yacpktool/android/
  cpk/
    UtfTable.kt   # tabel @UTF: reader + writer (versi 0/1)
    UtfMask.kt    # mask/unmask tabel (XOR keystream 0x655f/0x4115)
    Crilayla.kt   # dekompresi CRILAYLA
    Cc2Crypto.kt  # enkripsi/dekripsi XOR CC2 (Naruto Storm)
    CpkEntry.kt   # model entri + header
    CpkReader.kt  # parse header/TOC/ITOC/ETOC + ekstraksi
    CpkWriter.kt  # pack CPK baru (streaming, codec none)
  ui/
    MainActivity.kt    # 3 tab + buka .cpk + ekspor cadangan
    CpkViewModel.kt    # state + semua operasi IO (Dispatchers.IO)
    ArchiveFragment.kt # daftar isi + ekstrak
    PackFragment.kt    # pack folder -> .cpk
    ReplaceFragment.kt # ganti satu file + pulihkan cadangan
    EntryAdapter.kt    # RecyclerView entri
```

## Build

APK dibangun lewat GitHub Actions (seperti proyek iseeyourfile dan
NSC Toolbox Android) — build lokal di VM tidak bisa (tidak ada
Java/Android SDK). Workflow `android.yml` harus dibuat lewat web
GitHub (token aplikasi tidak bisa menulis `.github/workflows/`).

Lihat `../BUILD-V1-REPORT.md` untuk ringkasan format CPK, sumber,
verifikasi, dan apa yang masih belum terverifikasi.
