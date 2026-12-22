# ShareLish — Hasil Pengujian & Kesiapan Rilis (Tahap 5A)

Dokumen ini memisahkan secara jujur antara verifikasi otomatis yang **sudah dijalankan** dan pengujian dua perangkat fisik yang **belum dapat dijalankan** dari lingkungan build cloud.

> **Aturan pelaporan:** Pengujian fisik hanya boleh diubah menjadi **`PASS`** setelah benar-benar dijalankan pada dua perangkat Android nyata sesuai [`PHYSICAL_DEVICE_TEST_PLAN.md`](PHYSICAL_DEVICE_TEST_PLAN.md).

---

## 1. Automated Tests (Unit & Robolectric)

- **Status:** **205 / 205 lulus** (`0` gagal, `0` error, `0` dilewati) di **32 kelas pengujian** via `./gradlew :app:testDebugUnitTest`.
- **Rincian:**
  - **195 test Tahap 1–4D** seluruhnya lulus tanpa regresi.
  - **10 test baru Tahap 5A (`Stage5AReadinessAndDiagnosticsTest`):** sanitasi laporan diagnostik (IPv4/IPv6/port/token/key/password/PEM/hex), batas kapasitas ring buffer & format ekspor UTC, mode release *no-op*, pencocokan interface hotspot lokal (menolak seluler/VPN/loopback), aturan eksklusi Auto Backup (`backup_rules.xml` & `data_extraction_rules.xml`), penanganan `onTimeout` Foreground Service Android 15+, ikon notifikasi monokrom (`ic_stat_sharelish`), kepatuhan izin manifest, penolakan callback NSD basi pasca reconnect, serta singleton `ShareLishDiagnostics`.
- **Catatan jujur:** Pengujian Robolectric & JVM **bukan** pengganti pengujian perangkat fisik.

## 2. Build Verification

- **Debug Build (`compile_applet`):** Lulus tanpa error (`Build succeeded - the applet is compiled`).
- **Target konfigurasi:** `minSdk = 26`, `targetSdk = 36`, `compileSdk = 37`, `applicationId = com.aistudio.sharelish.xkqrvm`, `versionName = 1.0.0`.
- **Workflow CI (`.github/workflows/android-ci.yml`):** Diperbarui dengan `android-actions/setup-android@v3`, `workflow_dispatch`, unggah artefak laporan pengujian (`test-reports-debug`, retensi 14 hari), dan unggah debug APK (`sharelish-debug-apk`, retensi 14 hari). Belum dijalankan remote di GitHub Actions dari lingkungan cloud ini.
- **Status release signing:** Signing release menggunakan environment variable (`KEYSTORE_PATH`, `STORE_PASSWORD`, `KEY_PASSWORD`) sesuai konfigurasi proyek; release APK belum ditandatangani dengan keystore produksi di lingkungan cloud ini.

## 3. Loopback TCP/TLS (`127.0.0.1`)

- **Status:** Lulus sebagai bagian dari **205 / 205** pengujian di `./gradlew :app:testDebugUnitTest`.
- **Protokol teruji:** Mutual TLS (`TLSv1.3` / `TLSv1.2`), validasi X.509 EC P-256, SAS 6 digit (`XXX XXX`), `SessionReplayGuard`, HMAC-SHA256 terikat transcript TLS, pencabutan trust & race condition epoch guard, transfer chunked & resume dengan sesi mutual TLS baru.
- **Catatan jujur:** Loopback `127.0.0.1` tidak menguji multicast mDNS Wi-Fi nyata, isolasi router/hotspot, Doze/battery optimization vendor, maupun latensi FUSE/MediaStore pada flash storage fisik.

## 4. Pengujian Dua Perangkat Fisik (Checklist Pengguna)

> **Lingkungan Cloud Build:** Tidak tersedia 2 perangkat Android fisik, emulator, maupun ADB. Seluruh baris di bawah ini berstatus **`NOT TESTED`**.

### Informasi Sesi Pengujian (isi saat pengujian nyata)
- **Tanggal:** `-`
- **Perangkat A (Model / OS / API):** `-`
- **Perangkat B (Model / OS / API):** `-`
- **Versi APK:** `1.0.0 (debug)`
- **Topologi Jaringan:** Router Wi-Fi / Hotspot

### A. Network Discovery
| ID | Kasus Uji | Status | Hasil Aktual | Catatan |
|---|---|---|---|---|
| A1 | Router Wi-Fi sama | `NOT TESTED` | - | - |
| A2 | Hotspot A → Client B | `NOT TESTED` | - | - |
| A3 | Toggle Wi-Fi | `NOT TESTED` | - | - |
| A4 | Background/Foreground | `NOT TESTED` | - | - |
| A5 | Nama perangkat sama | `NOT TESTED` | - | - |
| A6 | Identitas beda, nama sama | `NOT TESTED` | - | - |

### B. Connection & Security
| ID | Kasus Uji | Status | Hasil Aktual | Catatan |
|---|---|---|---|---|
| B1 | Koneksi pertama & SAS 6 digit | `NOT TESTED` | - | - |
| B2 | Koneksi ulang terpercaya | `NOT TESTED` | - | - |
| B3 | Sertifikat berubah & verifikasi ulang | `NOT TESTED` | - | - |
| B4 | SAS ditolak | `NOT TESTED` | - | - |
| B5 | Revoke saat idle | `NOT TESTED` | - | - |
| B6 | Revoke saat sesi aktif | `NOT TESTED` | - | - |
| B7 | Revoke saat SAS berlangsung | `NOT TESTED` | - | - |
| B8 | Pastikan tidak ada plaintext fallback | `NOT TESTED` | - | - |

### C. File Transfer
| ID | Kasus Uji | Status | Hasil Aktual | Catatan |
|---|---|---|---|---|
| C1 | File kecil, sedang, besar | `NOT TESTED` | - | - |
| C2 | Multi-file satu sesi | `NOT TESTED` | - | - |
| C3 | Unicode & nama panjang | `NOT TESTED` | - | - |
| C4 | Nama file sama | `NOT TESTED` | - | - |
| C5 | Transfer dua arah | `NOT TESTED` | - | - |
| C6 | Verifikasi SHA-256 hasil akhir | `NOT TESTED` | - | - |
| C7 | Progres `<= 99%` sebelum verifikasi selesai | `NOT TESTED` | - | - |

### D. Background & Lifecycle
| ID | Kasus Uji | Status | Hasil Aktual | Catatan |
|---|---|---|---|---|
| D1 | Pindah aplikasi saat transfer | `NOT TESTED` | - | - |
| D2 | Layar terkunci saat transfer | `NOT TESTED` | - | - |
| D3 | Buka kembali aplikasi saat transfer | `NOT TESTED` | - | - |
| D4 | Tutup Activity (Swipe Recents) | `NOT TESTED` | - | - |
| D5 | Notifikasi & tombol Batal | `NOT TESTED` | - | - |
| D6 | Batas waktu Foreground Service Android 15+ | `NOT TESTED` | - | - |

### E. Resume & Recovery
| ID | Kasus Uji | Status | Hasil Aktual | Catatan |
|---|---|---|---|---|
| E1 | Putus Wi-Fi ketika transfer berlangsung | `NOT TESTED` | - | - |
| E2 | Sambung kembali & resume mutual TLS baru | `NOT TESTED` | - | - |
| E3 | Hanya chunk belum valid dikirim ulang | `NOT TESTED` | - | - |
| E4 | Sumber file berubah | `NOT TESTED` | - | - |
| E5 | Izin SAF dicabut | `NOT TESTED` | - | - |
| E6 | `.part` & jurnal tidak menyebabkan file rusak dianggap selesai | `NOT TESTED` | - | - |

### F. Storage & Reliability
| ID | Kasus Uji | Status | Hasil Aktual | Catatan |
|---|---|---|---|---|
| F1 | Penyimpanan hampir penuh / penuh | `NOT TESTED` | - | - |
| F2 | Konflik `AUTO_RENAME` | `NOT TESTED` | - | - |
| F3 | Konflik `SKIP` | `NOT TESTED` | - | - |
| F4 | Konflik `OVERWRITE_EXPLICIT` | `NOT TESTED` | - | - |
| F5 | Kegagalan tulis & pindah file | `NOT TESTED` | - | - |
| F6 | Pemulihan jurnal rusak | `NOT TESTED` | - | - |
| F7 | Preservasi file hasil transfer sebelumnya | `NOT TESTED` | - | - |

## 5. Pengujian yang Belum Dapat Dilakukan dari Lingkungan Cloud

1. **Multicast mDNS (`NsdManager`) lintas vendor & router/hotspot nyata** (termasuk AP isolation, 2.4/5 GHz roaming, dan *battery saver*).
2. **Perilaku *Doze mode*, pembatasan background OEM (MIUI/HyperOS, ColorOS, One UI), dan `onTimeout` Foreground Service nyata pada Android 15/16.**
3. **Interoperabilitas Android Keystore hardware-backed (`StrongBox` / TEE) lintas perangkat & rotasi sertifikat pasca *factory reset*/restore.**
4. **Kinerja FUSE/MediaStore (`IS_PENDING`), `fsync`, dan skenario penyimpanan benar-benar penuh pada flash storage perangkat fisik.**
5. **Eksekusi remote GitHub Actions CI** (workflow telah disiapkan dan diverifikasi sintaksnya, namun tidak dipicu dari container ini).
