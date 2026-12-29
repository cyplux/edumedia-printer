# Edumedia Printer

Aplikasi Android **Print Service** gratis tanpa watermark untuk menghubungkan mini printer termal Bluetooth (58 mm & 80 mm, protokol ESC/POS) agar bisa langsung cetak dari **Google Chrome** / web POS (`window.print()`).

## Fitur Utama
- **Terintegrasi langsung di dialog Cetak Chrome / Android** (`android.printservice.PrintService`)
- **100% Gratis & Tanpa Watermark** (tanpa iklan, tanpa izin internet)
- **Ukuran kertas 58 mm & 80 mm** (otomatis mendeteksi dari dialog cetak atau bisa dikunci di pengaturan)
- **Potong ruang kosong otomatis (Auto-trim)** agar kertas termal tidak terbuang
- **Pengaturan kepekatan (threshold)**, mode **Teks Tajam / Dithering**, jumlah **feed lines**, dan **Auto-Cut**
- **Tes Cetak** langsung dari aplikasi untuk memastikan koneksi Bluetooth berjalan lancar
- **Anti buffer-overflow**: data gambar raster (`GS v 0`) dikirim per band 32 baris dengan jeda aman agar kompatibel dengan berbagai mini printer Bluetooth (RPP02N, Eppos, Panda, MPT-II, Blueprint, Xprinter, Zjiang, dll.)

## Cara Menggunakan
1. Install APK **Edumedia Printer** di HP Android.
2. Buka aplikasi dan berikan izin Bluetooth.
3. Pasangkan (*Pair*) mini printer melalui pengaturan Bluetooth HP.
4. Tekan tombol **Aktifkan Print Service** di aplikasi, lalu aktifkan **Edumedia Printer**.
5. Buka web POS di Chrome, tekan **Cetak**, pilih nama printer Bluetooth Anda (ukuran kertas 58 mm otomatis terpilih), dan matikan **Headers and footers** bila muncul.

## Build dari Source
```bash
gradle testDebugUnitTest assembleRelease
```
APK hasil build tersedia di `app/build/outputs/apk/release/app-release.apk`.
