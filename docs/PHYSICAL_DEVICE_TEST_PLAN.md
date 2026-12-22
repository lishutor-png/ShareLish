# ShareLish — Rencana Pengujian Perangkat Fisik (Tahap 5A)

**Tujuan:** Memvalidasi **ShareLish** (*Connect. Select. Share.*) pada dua perangkat Android fisik melalui router Wi-Fi lokal dan hotspot portabel sebelum rilis lapangan.  
**Prinsip:** Seluruh pengujian fisik berstatus **`NOT TESTED`** sampai benar-benar dijalankan pada perangkat Android nyata dan dicatat di [`PHYSICAL_DEVICE_TEST_RESULTS.md`](PHYSICAL_DEVICE_TEST_RESULTS.md).

---

## 1. Persyaratan Perangkat & Lingkungan

- **Minimal 2 perangkat Android fisik** (disarankan kombinasi berbeda versi OS & vendor, mis. Android 10–12 + Android 14–16; contoh: Samsung One UI, Pixel, Xiaomi/HyperOS, atau OPPO/ColorOS).
- **Konektivitas:** kedua perangkat memiliki Wi-Fi aktif (mendukung 2.4 GHz / 5 GHz). Tidak diperlukan koneksi internet.
- **Versi aplikasi:** Debug APK (`com.aistudio.sharelish.xkqrvm`, `versionName 1.0.0`) yang sama pada kedua perangkat.
  - Build debug mengaktifkan panel **Diagnostik Pengujian (Debug)** di halaman **Pengaturan** untuk mengekspor laporan teks aman tanpa IP, port, token, atau private key.
- **Ruang penyimpanan uji:**
  - Siapkan file uji: **kecil** (`10 KB` teks/gambar), **sedang** (`10 MB` PDF/foto), **besar** (`200–500 MB` video/arsip), **multi-file** (`25` file campuran), file **nama Unicode** (mis. `laporan_日本語_café_🚀.pdf`), file **nama panjang** (`> 150` karakter), dan **dua file berbeda dengan nama sama**.
  - Siapkan 1 perangkat dengan ruang hampir penuh untuk skenario kapasitas penyimpanan.
- **Checklist Izin & Pengaturan Awal:**
  - Pastikan kedua perangkat berada di jaringan lokal yang sama (router tanpa *AP/Client Isolation*).
  - Izinkan **Notifikasi** pada Android 13+ (dan uji juga skenario izin notifikasi **ditolak**).
  - Jangan aktifkan *VPN* atau *Private DNS* yang dapat mengganggu routing lokal.

---

## 2. Persiapan Jaringan

1. **Mode Router Wi-Fi:** Hubungkan Perangkat A dan Perangkat B ke SSID router Wi-Fi lokal yang sama (tanpa internet tetap diperbolehkan).
2. **Mode Hotspot Portabel:** Matikan Wi-Fi Perangkat A, aktifkan **Hotspot Wi-Fi Portabel** pada Perangkat A, lalu hubungkan Perangkat B ke hotspot tersebut.
3. **Verifikasi Isolasi Klien:** Pastikan kedua perangkat dapat saling menemukan lewat layanan mDNS `_sharelish._tcp.`. Jika router kantor/kampus mengaktifkan *Client Isolation*, pindah ke router rumah atau hotspot HP.

---

## 3. Matriks Pengujian Dua Perangkat

> **Status awal seluruh kasus:** `NOT TESTED`  
> **Kriteria Umum Lulus:** Tidak ada *crash*/ANR, tidak ada *fallback* plaintext, tidak ada file korup/setengah jadi muncul sebagai hasil selesai, tidak ada IP/port/token/private key tampil di UI atau log diagnostik.

### A. Network Discovery

| ID | Kasus Uji | Langkah Pengujian | Hasil yang Diharapkan | Kriteria Gagal |
|---|---|---|---|---|
| A1 | Router Wi-Fi sama | Aktifkan Mode Terima di A, buka Kirim di B pada router sama. | B menemukan A dalam `< 10` detik tanpa menampilkan IP/port. | A tidak ditemukan atau crash NSD. |
| A2 | Hotspot A → Client B | Aktifkan Hotspot di A, sambungkan B ke hotspot A, aktifkan Mode Terima di A, buka Kirim di B. | A tetap siap menerima (tidak dianggap *offline* meski tidak pakai router), B menemukan A. | A terkunci di `NetworkUnavailable` atau gagal bind socket. |
| A3 | Toggle Wi-Fi | Saat B memindai, matikan Wi-Fi B 5 detik lalu nyalakan kembali. | Status berubah jujur ke tidak terhubung lalu memindai ulang otomatis tanpa duplikasi. | Daftar perangkat macet/stale atau muncul error permanen. |
| A4 | Background/Foreground | Tekan Home saat memindai selama 10 detik lalu buka kembali aplikasi. | Discovery pulih bersih dan daftar perangkat tetap akurat. | Duplikat entri atau callback lama merusak state. |
| A5 | Nama perangkat sama | Ubah nama A menjadi `ShareLish Test` dan juga C (bila ada) menjadi sama. | mDNS menangani konflik nama; perangkat tetap teridentifikasi unik. | Daftar menimpa perangkat lain. |
| A6 | Identitas beda, nama sama | Instal di 2 perangkat dengan nama sama persis namun `deviceId` berbeda. | Keduanya tampil sebagai entri terpisah dan memiliki catatan trust terpisah. | Trust dari satu perangkat ikut dipercaya oleh perangkat lain. |

### B. Connection & Security

| ID | Kasus Uji | Langkah Pengujian | Hasil yang Diharapkan | Kriteria Gagal |
|---|---|---|---|---|
| B1 | Koneksi pertama & SAS 6 digit | Hubungkan B → A pertama kali. | Kedua layar menampilkan **kode SAS 6 digit (`XXX XXX`) identik** dan fingerprint singkat sebelum transfer apa pun. | Kode berbeda, dilewati, atau koneksi langsung masuk tanpa konfirmasi. |
| B2 | Koneksi ulang terpercaya | Putuskan lalu sambungkan kembali B → A yang sudah disetujui. | Terhubung melalui mutual TLS tanpa meminta SAS ulang; `lastConnectedAtMillis` diperbarui. | Gagal connect atau meminta SAS berulang padahal sertifikat sama. |
| B3 | Sertifikat berubah | Hapus data / instal ulang B (kunci Keystore baru), lalu sambungkan ke A yang masih menyimpan pin lama. | A menandai **`Perlu Verifikasi Ulang`**, menampilkan fingerprint lama vs baru, dan mewajibkan SAS ulang. | Koneksi diterima diam-diam atau pin lama tertimpa tanpa konfirmasi. |
| B4 | SAS ditolak | Pada B1 atau B3, tekan **Tidak Cocok / Tolak** di salah satu sisi. | Koneksi langsung diputus; trust baru tidak disimpan; status `NEEDS_REVERIFICATION` tetap terjaga. | Sesi tetap terbuka atau trust tersimpan. |
| B5 | Revoke saat idle | Buka **Perangkat Tepercaya** di A → cabut B saat tidak ada sesi aktif. | Entri B hilang; koneksi berikutnya memaksa verifikasi ulang. | B masih terhubung tanpa SAS. |
| B6 | Revoke saat sesi aktif | Saat B terhubung (atau sedang transfer) ke A, cabut trust B di A. | Sesi/transfer langsung terputus aman; file yang sudah selesai sebelumnya tetap ada. | Transfer tetap berjalan setelah dicabut atau file lama terhapus. |
| B7 | Revoke saat SAS berjalan | Mulai koneksi baru yang memicu SAS; sebelum menekan Cocok, cabut trust di **Perangkat Tepercaya**. | Pemberian trust gagal/dibatalkan; perangkat tetap tidak dipercaya. | Race condition menyimpan trust kembali setelah dicabut. |
| B8 | Tanpa plaintext fallback | Periksa log diagnostik debug pada setiap koneksi & percobaan gagal. | Seluruh sesi memakai `TLSv1.3` atau `TLSv1.2`; kegagalan handshake menutup socket. | Muncul mode plaintext atau frame aplikasi terkirim tanpa TLS. |

### C. File Transfer

| ID | Kasus Uji | Langkah Pengujian | Hasil yang Diharapkan | Kriteria Gagal |
|---|---|---|---|---|
| C1 | Kecil, sedang, besar | Kirim file `10 KB`, `10 MB`, dan `200–500 MB`. | Seluruh file selesai dengan kecepatan nyata (MiB/s); RAM stabil (streaming buffer). | OOM, UI freeze, atau macet di tengah. |
| C2 | Multi-file satu sesi | Kirim `25` file campuran dalam satu sesi. | Progres per-file & total akurat; seluruh file terverifikasi. | File tertukar/tertinggal atau hitungan salah. |
| C3 | Unicode & nama panjang | Kirim file dengan karakter Unicode/emoji dan nama `> 150` karakter. | Nama disanitasi aman tanpa path traversal dan tersimpan utuh. | Crash, gagal tulis, atau nama kosong. |
| C4 | Nama file sama | Kirim dua kali file dengan nama sama (`AUTO_RENAME`). | File kedua disimpan dengan akhiran unik tanpa menimpa file pertama. | File pertama tertimpa diam-diam. |
| C5 | Transfer dua arah | Kirim A → B, selesai, lalu kirim B → A. | Kedua arah berhasil melalui mutual TLS tanpa socket ganda. | Gagal switch peran server/klien. |
| C6 | Verifikasi SHA-256 akhir | Bandingkan `sha256sum` file sumber & file diterima (mis. via Termux/PC). | Nilai SHA-256 **identik byte-per-byte**. | Perbedaan 1 byte pun dianggap gagal. |
| C7 | Progres sebelum verifikasi | Amati layar & file manager penerima saat progres mencapai akhir. | Persentase tertahan `<= 99%` hingga verifikasi selesai; file belum muncul di folder final sebelum commit. | Status `Selesai` muncul sebelum SHA-256 atau file setengah jadi terlihat. |

### D. Background & Lifecycle

| ID | Kasus Uji | Langkah Pengujian | Hasil yang Diharapkan | Kriteria Gagal |
|---|---|---|---|---|
| D1 | Pindah aplikasi | Kirim file `200+ MB`, tekan Home / buka aplikasi lain hingga selesai. | Transfer berlanjut stabil lewat `ShareLishTransferService`. | Transfer putus saat keluar app. |
| D2 | Layar terkunci | Mulai transfer besar, kunci layar 1–3 menit. | Notifikasi progres tetap jalan dan transfer selesai terverifikasi. | Sistem memutus koneksi/service segera saat terkunci. |
| D3 | Buka kembali aplikasi | Saat D1/D2 berlangsung, ketuk notifikasi atau ikon ShareLish. | UI menampilkan progres terkini secara sinkron tanpa membuat socket kedua. | UI macet di `Idle` atau koneksi duplikat. |
| D4 | Tutup Activity (Swipe Recents) | Geser aplikasi dari daftar *Recents* saat transfer aktif. | Transfer latar belakang tetap selesai; notifikasi ringkasan akhir tampil. | Transfer dibatalkan hanya karena Activity ditutup. |
| D5 | Notifikasi & Batal | Tekan tombol **Batalkan** pada notifikasi saat transfer aktif. | Socket TLS/TCP ditutup, staging sementara dibersihkan, service berhenti otomatis. | Service terus hidup atau tombol tidak merespons. |
| D6 | Timeout Android 15+ (`dataSync`) | Uji pada perangkat Android 15/16 jika tersedia (sesi sangat lama / simulasi batas OS). | `onTimeout` langsung melepas foreground, menutup sesi aman, memberi notifikasi jujur, tanpa `ForegroundServiceDidNotStopInTimeException`. | Aplikasi crash ANR/exception FGS timeout. |

### E. Resume & Recovery

| ID | Kasus Uji | Langkah Pengujian | Hasil yang Diharapkan | Kriteria Gagal |
|---|---|---|---|---|
| E1 | Putus Wi-Fi tengah jalan | Kirim file `200+ MB`, matikan Wi-Fi di tengah proses. | Transfer berhenti jujur sebagai terputus; muncul kartu **Menunggu koneksi ulang** di Beranda/Riwayat (`<= 99%`). | Dianggap selesai atau crash. |
| E2 | Sambung & Resume TLS baru | Nyalakan Wi-Fi kembali, sambungkan kedua perangkat (mutual TLS baru), tekan **Lanjutkan**. | Hanya chunk yang belum valid dikirim ulang; file akhir lulus SHA-256 penuh. | Mengirim ulang dari 0% atau memakai ulang token sesi lama. |
| E3 | Verifikasi penghematan chunk | Bandingkan waktu & byte tersisa pada E2 (serta log diagnostik). | Log mencatat chunk terverifikasi dilewati dan hanya sisa chunk dikirim. | Seluruh file dikirim ulang. |
| E4 | Sumber file berubah | Ubah isi/ukuran file sumber setelah E1 sebelum menekan Lanjutkan. | Pengirim menolak dengan pesan **Resume tidak valid** (`SIZE_CHANGED` / `CONTENT_CHANGED`). | File korup terkirim & dicampur ke `.part`. |
| E5 | Izin SAF dicabut | Cabut akses folder/file SAF atau hapus file sumber sebelum resume. | Ditolak rapi sebagai `PERMISSION_REVOKED` / `UNAVAILABLE` tanpa crash. | Crash `SecurityException`. |
| E6 | Kebersihan `.part` & jurnal | Force-stop aplikasi saat transfer berjalan lalu buka kembali. | Tidak ada file `.part` muncul sebagai hasil selesai; pemulihan aman atau menawarkan hapus/lanjutkan. | File rusak terlihat sebagai selesai di folder tujuan. |

### F. Storage & Reliability

| ID | Kasus Uji | Langkah Pengujian | Hasil yang Diharapkan | Kriteria Gagal |
|---|---|---|---|---|
| F1 | Penyimpanan hampir/penuh | Uji saat ruang tersisa `<` ukuran file uji. | Ditolak/gagal aman dengan pesan kapasitas tidak cukup; tidak merusak file lama. | Crash `IOException` tak tertangani atau file lama hilang. |
| F2 | Konflik `AUTO_RENAME` | Pilih `AUTO_RENAME` pada file duplikat. | File baru diberi akhiran angka unik; file lama utuh. | File lama tertimpa. |
| F3 | Konflik `SKIP` | Pilih `SKIP` pada file duplikat. | File dilewati tanpa mengubah file lama. | File lama terhapus/tertimpa. |
| F4 | Konflik `OVERWRITE_EXPLICIT` | Pilih `OVERWRITE_EXPLICIT` atas persetujuan eksplisit. | File lama baru diganti setelah file baru lulus SHA-256 & `IS_PENDING = 0`/rename atomik. | File lama hilang saat transfer gagal di tengah. |
| F5 | Kegagalan tulis/pindah | Simulasikan folder target read-only / cabut SD atau batalkan izin saat commit. | Staging `.part` dipertahankan untuk inspeksi/retry; file lama utuh. | Laporan sukses palsu. |
| F6 | Jurnal rusak & pemulihan | Hapus sebagian / rusak isi jurnal pada uji debug. | Aplikasi tidak menganggap chunk rusak valid; menandai `INVALID` secara aman. | Resume membabi buta dari data korup. |
| F7 | Preservasi file sebelumnya | Setelah E1/F1/F5 atau revoke trust, periksa file yang sudah selesai sebelumnya. | Seluruh file tervalidasi sebelumnya tetap utuh dan dapat dibuka. | File tervalidasi ikut terhapus. |

---

## 4. Cara Mengumpulkan Laporan Diagnostik (Khusus Debug Build)

1. Buka **Pengaturan** → gulir ke bagian **Diagnostik Pengujian (Debug)**.
2. Pastikan kartu hanya muncul di **debug build** (otomatis hilang pada release build).
3. Setelah menguji satu skenario (atau saat menemukan bug), tekan **Ekspor Laporan**.
4. Bagikan teks ke Notes/Drive/Email lalu tempelkan ringkasan kode status ke [`PHYSICAL_DEVICE_TEST_RESULTS.md`](PHYSICAL_DEVICE_TEST_RESULTS.md).
5. **Verifikasi privasi laporan:** pastikan laporan **tidak** memuat IP, port, token sesi, private key, password, maupun isi file.

---

## 5. Format Pencatatan Hasil Aktual

Gunakan format berikut pada setiap baris di `PHYSICAL_DEVICE_TEST_RESULTS.md`:

- **Status:** `NOT TESTED` | `PASS` | `FAIL` | `BLOCKED`
- **Perangkat A / B:** Model, Vendor/ROM, Versi Android (API).
- **Jaringan:** Router 2.4/5 GHz atau Hotspot (tanpa mencatat SSID pribadi/IP publik).
- **Hasil Aktual:** Angka nyata (durasi, MiB/s, kode status diagnostik, cocok/tidaknya SHA-256).
- **Catatan / Bug:** Langkah reproduksi singkat dan referensi kode log diagnostik.
