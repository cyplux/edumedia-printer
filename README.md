# Edumedia Printer

Aplikasi Android **Print Service** gratis tanpa watermark untuk mencetak langsung dari **Google Chrome** / web POS (`window.print()`) ke:
1. **Mini Printer Termal Bluetooth** (58 mm & 80 mm, ESC/POS — seperti RPP02, Eppos, Panda, MPT-II, dll.)
2. **Printer PC Windows lewat WiFi/LAN** (seperti **Epson L120** untuk faktur **A4** & **A5 landscape**) menggunakan **Edumedia Print Server** tanpa perlu install aplikasi tambahan di PC.

## Unduh (v2.0.0)
- **Android APK**: [Edumedia-Printer-v2.0.0.apk](https://github.com/cyplux/edumedia-printer/raw/main/releases/Edumedia-Printer-v2.0.0.apk)
- **Windows PC Server (64-bit)**: [EdumediaPrintServer-win64.exe](https://github.com/cyplux/edumedia-printer/raw/main/releases/EdumediaPrintServer-win64.exe)

## Cara Pakai Printer Bluetooth (Struk 58 mm / 80 mm)
1. Install **Edumedia-Printer-v2.0.0.apk** di HP Android, buka aplikasi, lalu berikan izin Bluetooth.
2. Pair mini printer di pengaturan Bluetooth HP, lalu centang printer yang diinginkan (misal **RPP02**).
3. Tekan **Aktifkan Print Service** → nyalakan **Edumedia Printer**.
4. Di Chrome, tekan **Cetak**, pilih **RPP02**, dan matikan **Headers and footers**.

## Cara Pakai Printer PC Windows (Epson L120 — Faktur A4 / A5 Landscape)
1. Pastikan **HP Android dan PC Windows terhubung ke WiFi/router yang sama**.
2. Di PC Windows, jalankan **`EdumediaPrintServer-win64.exe`** (jika muncul pop-up Windows Firewall, klik **Allow access** pada Private network).
3. Di HP Android, buka **Edumedia Printer** → bagian **Printer Jaringan PC (Windows)** → tekan **Cari PC di WiFi** (atau ketik IP PC yang tampil di layar server, misal `192.168.1.10`, lalu tekan **Hubungkan**).
4. Centang **EPSON L120 Series** (bisa langsung coba tombol **Tes Cetak**).
5. Di Chrome, buka faktur **A4** atau **A5 landscape**, tekan **Cetak**, pilih **EPSON L120 Series**, atur ukuran kertas (A4 / A5 & orientasi), lalu cetak!
