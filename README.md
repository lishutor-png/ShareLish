# ShareLish

**Connect. Select. Share.**

Aplikasi berbagi file lokal antarperangkat Android melalui jaringan Wi-Fi tanpa ketergantungan internet. Saat ini berada pada **Tahap 6A + 6B: Final UI/UX Refinement & GitHub APK Build**.

## Fitur Saat Ini (Tahap 1–6B)
- Arsitektur **MVVM + Clean Separation** (`core`, `data`, `domain`, `feature`) dengan manual Dependency Injection (`AppContainer`).
- **Jetpack Compose + Material 3** dengan tipografi **Plus Jakarta Sans** dan dukungan penuh **Light Mode / Dark Mode**.
- **Pengaturan Perangkat (DataStore Preferences)**: nama perangkat default model Android, validasi input, reset, tema, folder penyimpanan (`Downloads/ShareLish` atau `Documents/ShareLish`), serta ID perangkat acak non-PII.
- **Pendaftaran Layanan NSD + Penemuan Perangkat (Tahap 2A + 2B)**: `_sharelish._tcp.` berbasis mDNS/DNS-SD dengan validasi protokol dan filter diri sendiri.
- **Enkripsi Mutual TLS 1.3/1.2 & Autentikasi Peer Aman (Tahap 3C)**:
  - Sertifikat perangkat **X.509 v3 EC P-256 (`SHA256withECDSA`)** dengan private key di **Android Keystore** (tidak pernah diekspor atau dikirim lewat jaringan).
  - `PinningPeerTrustManager` (`X509ExtendedTrustManager`) tanpa *trust-all* dan tanpa fallback plaintext.
  - Verifikasi koneksi pertama berbasis **kode SAS 6 digit** sebelum trust disimpan di `TrustedPeerStore` (`DataStore`), peringatan perubahan fingerprint, `SessionReplayGuard`, dan **HMAC-SHA256** terikat transcript TLS.
- **Transfer File Nyata & Streaming Engine (Tahap 3B)**:
  - Pemilihan satu/banyak file via **Android Storage Access Framework** (`*/*`, tanpa whitelist ekstensi dan tanpa izin penyimpanan luas).
  - Manifest tervalidasi (maks 500 file, 10 GiB/file, 50 GiB total), streaming buffer terbatas (64 KiB default), **SHA-256 streaming** kedua sisi, staging atomik (`IS_PENDING` / `.sharelish_tmp_*.part`), progres nyata (MB/s & ETA).
  - Tidak pernah membuka atau mengeksekusi file yang baru diterima secara otomatis.
- **Background Transfer & Foreground Service (Tahap 3D)**:
  - `ShareLishTransferService` (`android:foregroundServiceType="dataSync"`, `exported="false"`) menjaga transfer mutual-TLS aktif tetap berjalan saat aplikasi berada di background, layar terkunci, atau pengguna berpindah aplikasi/halaman.
  - **Satu pemilik sesi aktif:** service mengamati singleton `TransferRepository` dan tidak pernah membuat koneksi TCP/TLS ganda.
  - Service **hanya dimulai saat transfer benar-benar aktif**, berhenti otomatis setelah selesai/batal/gagal/timeout, dan **tidak** menahan WakeLock permanen.
  - **Notifikasi informatif & efisien** (di-*throttle* `>= 350ms` atau perubahan `>= 2%`, langsung dikirim pada status akhir): nama perangkat lawan, arah kirim/terima, file aktif, persentase, jumlah file selesai, dan tombol **Batal Transfer** (menutup socket TLS/TCP dan membersihkan staging). Status *berhasil* hanya muncul setelah SHA-256 cocok.
  - **Kompatibilitas Android 8–16 (API 26–36):** izin `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC` (API 34+), `POST_NOTIFICATIONS` opsional (API 33+ — penolakan izin tidak menggagalkan transfer), serta penanganan `onTimeout(startId, fgsType)` wajib pada Android 15+ (API 35+).
  - **Pemulihan jujur pasca *process death*:** jurnal minimal (`DataStoreTransferRecoveryStore`, tanpa secret/IP) menandai transfer yang terputus akibat proses mati sebagai **Gagal (terputus)** di riwayat dan membersihkan hanya file sementara `.sharelish_tmp_*.part` — **tidak pernah** menghapus file terverifikasi maupun menjanjikan auto-resume tanpa koneksi hidup.
  - **Integrasi UI Beranda & Riwayat:** banner transfer aktif di Beranda (**Buka Detail** / **Batalkan**), ringkasan transfer terakhir nyata, dan daftar riwayat dengan status **Selesai**, **Gagal**, atau **Dibatalkan**.
- **Optimasi Performa & Benchmarking (Tahap 4A)**:
  - **Framing zero-copy reusable (`FrameWriteBuffer` & `FrameReadBuffer`)** untuk `FILE_CHUNK` tanpa mengubah format wire ShareLish v1 — menghilangkan alokasi/salinan ganda per chunk.
  - **Socket tuning aman** (`tcpNoDelay = true`, `sendBufferSize` / `receiveBufferSize` 256 KiB via `runCatching`), **hex lookup cepat** pada `FileIntegrityVerifier`, serta eliminasi alokasi `TransferFileProgress.copy()` / `toList()` pada setiap chunk saat di-*throttle*.
  - **Pengukuran terpisah & jujur (`TransferPerformanceMetrics` & `TransferPerformanceRecorder`):** memisahkan `manifestAndApprovalMillis`, `payloadTransferMillis`, `sha256VerificationMillis`, dan `totalSessionMillis`; throughput MiB/s **tidak** pernah memasukkan waktu tunggu persetujuan.
  - **Jaminan progres akurat:** `overallPercent` dibatasi maksimal `99%` hingga seluruh file selesai diverifikasi **SHA-256** (`VERIFIED_COMPLETED`/`SKIPPED`).
  - **Abstraksi penjadwalan (`TransferSchedulingStrategy`):** menjalankan `SequentialTransferStrategy` dan menyiapkan kontrak untuk evaluasi transfer paralel tahap berikutnya tanpa membuka koneksi TLS paralel sekarang.
  - **Buffer default dipilih berdasarkan pengukuran nyata:** **`64 KiB`** (`TransferConfig.DEFAULT_CHUNK_SIZE_BYTES`, batas aman `4 KiB–256 KiB`).

- **Resumable Transfer & Interrupted Session Recovery (Tahap 4B)**:
  - **Jurnal pemulihan persisten (`TransferRecoveryStore`, `ActiveTransferJournal`, `ResumeJournalCodec`):** menyimpan metadata transfer dan hash SHA-256 per-chunk secara tervalidasi (`magic "SLRJ"`, batas ukuran ketat, bebas *secret*/token/private key/IP/port).
  - **Resume berbasis chunk tanpa kirim ulang penuh (`TransferResumeEngine`):** penerima memverifikasi ulang setiap chunk pada file `.part` di disk dengan SHA-256; hanya chunk yang hilang atau rusak yang dikirim ulang.
  - **Protokol opsional & kompatibel v1:** menegosiasikan kapabilitas `sharelish_resume_v1` dan menambah frame opsional `RESUME_MANIFEST(24)`, `RESUME_STATUS_RESPONSE(25)`, `RESUME_AUTH_PROOF(26)`, `RESUME_READY(27)` tanpa mengubah format wire ShareLish v1 (`1..23`).
  - **Keamanan sesi resume:** wajib membuka **sesi mutual TLS 1.3/1.2 baru**, menolak perubahan sertifikat peer, memvalidasi **HMAC-SHA256 terikat TLS** dengan `resumeNonce` baru & `agreedChunkStateDigest`, serta mencegah replay lewat `ResumeReplayGuard`.
  - **Verifikasi penuh sebelum commit:** `fd.sync()` + pemeriksaan **SHA-256 seluruh file** wajib lulus sebelum commit atomik (atau publikasi `MediaStore IS_PENDING = 0`). Progres terverifikasi tetap dibatasi `<= 99%` hingga selesai.
  - **UI Beranda & Riwayat (`ResumableTransferCard`):** menampilkan transfer terputus dengan persentase terverifikasi, petunjuk koneksi ulang ke Wi-Fi lokal yang sama, tombol **Lanjutkan**, dan **Hapus Transfer** dengan dialog konfirmasi.

- **Reliability, Storage Hardening & Crash Consistency (Tahap 4C)**:
  - **Jurnal pemulihan v2 ber-checksum (`ResumeJournalCodec`, `AtomicFileJournalStore`):** magic `SLRJ` + `formatVersion = 2` + trailer **SHA-256** 32 byte (diverifikasi konstan dengan `MessageDigest.isEqual`), penulisan atomik (`.tmp` → `flush()` → `fd.sync()` → cadangan `.bak` → rename atomik), pemulihan cadangan saat korup, dan migrasi aman dari format v1 (status aktif dinormalisasi ke `WAITING_RECONNECT`).
  - **Validasi identitas file sumber ketat (`SourceIdentityValidator`):** memeriksa ukuran, pencabutan izin SAF (`PERMISSION_REVOKED`), manipulasi isi berukuran sama lewat hash chunk terwakili (`readChunkAt`), re-hash SHA-256 penuh saat waktu modifikasi berubah, serta menolak file tanpa sidik jari (`UNVERIFIABLE`).
  - **Konsistensi crash & commit atomik (`FileStreamWriter`, `TransferResumeEngine`):** memanggil `handle.flushAndSync()` secara ketat sebelum memperbarui jurnal, propagasi error `fd.sync()` nyata pada penyimpanan lokal, cadangan `.bak` sebelum menimpa pada `OVERWRITE_EXPLICIT` (file lama tidak pernah dihapus sebelum file baru selesai disinkronkan dan dipindahkan), serta preservasi `.part` saat gagal `commit`/MediaStore.
  - **Penanganan kapasitas & kebijakan konflik file:** `InsufficientStorageException`, `AtomicCommitFailedException`, `MediaStorePublishException`, pemeriksaan ruang kosong sebelum publikasi MediaStore (`IS_PENDING = 1 -> 0`, hapus **hanya** baris pending saat gagal), kebijakan `AUTO_RENAME` default, `SKIP`, dan `OVERWRITE_EXPLICIT`.
  - **Pembersihan selektif aman (`DefaultTransferRepository`):** penjaga `activeResumeIds` mencegah pembersihan staging yatim maupun `deleteResumableTransfer` berpacu dengan transfer/resume aktif.

- **Device Trust Management & Trusted Peer Security (Tahap 4D)**:
  - **Registry perangkat tepercaya v2 (`TrustedPeerStore`, `DataStoreTrustedPeerStore`):** menyimpan `peerDeviceId`, nama perangkat, label lokal opsional (`localLabel`), fingerprint sertifikat SHA-256, tanggal pertama dipercaya, waktu terakhir terhubung, status kepercayaan (`TRUSTED` / `NEEDS_REVERIFICATION`), dan `pendingFingerprintSha256` dengan migrasi aman dari format v1 (tanpa private key, token sesi, password, IP, atau port).
  - **Halaman Perangkat Tepercaya (`TrustedDevicesScreen`, `TrustedDevicesViewModel`):** dapat diakses dari menu **Pengaturan** maupun **Perangkat** — menampilkan daftar terurut (`NEEDS_REVERIFICATION` di atas), dialog detail identitas lengkap, ubah label lokal (tidak mengubah identitas kriptografis), cabut kepercayaan per perangkat, serta hapus semua perangkat tepercaya dengan dialog konfirmasi.
  - **Penanganan perubahan sertifikat:** perubahan fingerprint langsung menandai perangkat `NEEDS_REVERIFICATION`, menampilkan perbandingan fingerprint lama & baru di layar verifikasi, dan mewajibkan verifikasi **kode SAS 6 digit** baru (tidak pernah dipercaya otomatis).
  - **Pencabutan kepercayaan bebas *race condition*:** menggunakan `TrustSnapshotVersion` (`globalClearEpoch` + versi per-peer) dan koordinasi `DefaultTrustedPeersRepository` + `ConnectionSessionManager` untuk memutus sesi aktif/membatalkan transfer terkait sambil mempertahankan file hasil transfer tervalidasi serta riwayat yang tidak terkait.
  - **Perlindungan identitas duplikat:** kepercayaan selalu dikunci pada `peerDeviceId` kriptografis, bukan nama tampilan.

- **Physical Device Validation & Release Readiness (Tahap 5A)**:
  - **Hardening kompatibilitas:** eksklusi file DataStore sensitif di `backup_rules.xml` & `data_extraction_rules.xml`, deteksi interface hotspot portabel lokal via `NetworkInterface` publik (`AndroidNetworkMonitor`), pelepasan foreground segera pada `onTimeout` Android 15+ (`ShareLishTransferService`), serta ikon notifikasi monokrom (`ic_stat_sharelish`).
  - **Mode Diagnostik Aman (khusus debug build):** `ShareLishDiagnostics` dengan sanitasi otomatis (tanpa IP, port, token, password, private key, atau isi file) dan tombol **Ekspor Laporan** di **Pengaturan**; sepenuhnya *no-op* dan tersembunyi di release build.
  - **Dokumen validasi perangkat fisik:** [`docs/PHYSICAL_DEVICE_TEST_PLAN.md`](docs/PHYSICAL_DEVICE_TEST_PLAN.md) dan [`docs/PHYSICAL_DEVICE_TEST_RESULTS.md`](docs/PHYSICAL_DEVICE_TEST_RESULTS.md) (seluruh uji fisik berstatus **`NOT TESTED`** sampai dijalankan di 2 HP nyata).
  - **GitHub Actions CI (`.github/workflows/android-ci.yml`):** menyiapkan JDK 17 + Android SDK, menjalankan unit/Robolectric tests & debug build, serta menyimpan laporan test dan debug APK sebagai artefak.

- **Folder Transfer, Transfer Queue & Multi-file Management (Tahap 5B)**:
  - **Pemilihan & pemindaian folder SAF (`FolderScanner`, `AndroidSafFolderScanner`, `FolderSelectionCard`):** memakai `ACTION_OPEN_DOCUMENT_TREE` dengan persistable URI read permission (tanpa broad storage permission), mendukung subfolder bersarang, folder kosong, dan nama Unicode; melewati symlink & dokumen virtual; menangani izin dicabut, item tidak terbaca, serta deteksi perubahan file sumber; menampilkan ringkasan folder sebelum pengiriman.
  - **Manifest & validasi ketat (`FolderTransferModels`, `FolderPathValidator`, `FolderManifestCodec`):** format biner `SLFM` yang menghapus `sourceRef` di jaringan; menolak path traversal (`..`), absolute path, karakter terlarang, duplikat, tabrakan normalisasi huruf besar/kecil, dan konflik file-vs-direktori; membatasi jumlah entri (`2.000`), file kecil (`1.500`), kedalaman (`12`), panjang path (`512`), dan ukuran (`10 GiB/file`, `50 GiB total`). Penerima **selalu** memvalidasi manifest secara independen meski dikirim melalui mutual TLS.
  - **Rekonstruksi direktori aman (`FolderReconstructor`, `FolderTransferEngine`):** menjaga containment canonical di dalam folder tujuan, mempertahankan folder kosong, streaming SHA-256 + `fd.sync()` + commit atomik per file, mendukung `DuplicateFilePolicy` (`AUTO_RENAME`, `SKIP`, `OVERWRITE_EXPLICIT` dengan rollback `.bak`), dan memastikan kegagalan satu file tidak menghapus atau merusak file lain yang sudah terverifikasi.
  - **Protokol opsional & chunked manifest:** menambahkan frame opsional `FOLDER_MANIFEST(28)` dan `FOLDER_RESUME_STATUS(29)` (dipecah per chunk agar `TransferProtocol.MAX_PAYLOAD_BYTES` tetap aman) tanpa mengubah frame v1 (`1..23`) maupun resume (`24..27`).
  - **Antrean transfer persisten (`TransferQueueModels`, `TransferQueueStore`, `TransferQueueManager`):** snapshot biner `SLQT` ber-checksum SHA-256 (dieksklusikan dari backup/device-transfer), state machine ketat, eksekusi satu pekerjaan aktif pada satu waktu (`SingleActiveJobPolicy`, tanpa socket TLS paralel), pemulihan startup jujur (pekerjaan terputus tidak pernah ditandai `COMPLETED`), serta penghentian otomatis saat kepercayaan peer dicabut.
  - **UI Antrean Transfer (`TransferQueueScreen`, `TransferQueueViewModel`):** dapat diakses dari **Beranda**, **Riwayat**, dan layar **Transfer** dengan filter status, progres terverifikasi (`<= 99%` sampai `COMPLETED`), serta aksi nyata **Jeda**, **Lanjutkan**, **Coba Lagi**, **Batalkan**, **Hapus** (dengan konfirmasi), dan **Hapus Selesai**.

- **Final UI/UX & GitHub APK Build (Tahap 6A + 6B)**:
  - **Keterbacaan & konsistensi visual:** menaikkan skala tipografi **Plus Jakarta Sans** (`bodyLarge 16sp`, `headlineMedium 24sp`, `titleLarge 20sp`, `bodySmall 13sp`, `labelSmall 12sp`), memperjelas kontras teks sekunder pada Light Mode dan Dark Mode (`#0095D9`, putih, `#EAF6FC`, `#183344`), menggunakan ikon `AutoMirrored`, dan menambahkan perlindungan *overflow* pada tombol layar kecil/font besar.
  - **Salinan UI ramah pengguna:** menghapus label tahap pengembangan lama (`Tahap 1/2A/3A/3B/3C/4B`) dari teks layar utama, memperbarui daftar kesiapan di layar **Perangkat**, dan memperbarui deskripsi `metadata.json`.
  - **GitHub Actions siap bangun Debug APK (`.github/workflows/android-ci.yml`):** berjalan otomatis saat `push`/`pull_request` ke `main`/`master` dan manual via `workflow_dispatch`; menyiapkan JDK 17 + Android SDK, memulihkan `debug.keystore` dari `debug.keystore.base64` tanpa rahasia repo, menjalankan `:app:testDebugUnitTest`, membangun `:app:assembleDebug`, memverifikasi APK & SHA-256, lalu mengunggah `sharelish-debug-apk` dan `test-reports-debug`.

## Keamanan & Batasan Jujur
- **Alamat IP, port mentah, private key, dan token sesi tidak pernah ditampilkan di UI/notifikasi maupun disimpan ke `TrustedPeerStore`, jurnal pemulihan, antrean transfer, atau metrik performa.**
- Resume **tidak** menggunakan kembali token sesi lama dan **memerlukan** kedua perangkat kembali berada di jaringan Wi-Fi lokal yang sama dengan sesi mutual TLS baru.
- Provider SAF pihak ketiga memiliki variasi performa dan perilaku metadata (`COLUMN_SIZE`, `FLAG_VIRTUAL_DOCUMENT`, pencabutan izin persistable).
- Belum mencakup transfer paralel multi-socket TLS, kompresi otomatis, maupun transfer melalui internet/cloud.
- **Loopback != Wi-Fi fisik:** pengujian loopback `127.0.0.1` (`TLSv1.3` / `Conscrypt`) tidak menggantikan uji 2 perangkat Android fisik di Wi-Fi nyata.

## Status Verifikasi
- **Build Debug Lokal (`./gradlew :app:assembleDebug`):** Lulus (`app/build/outputs/apk/debug/app-debug.apk`, 22 MB, `applicationId: com.aistudio.sharelish.xkqrvm`, `versionName: 1.0.0`, `minSdk: 26`, SHA-256 `961affbf7677d4d4723c4ab0f7fda91e78e73ac13c5a1c9e97fe0ef06da606ec`).
- **Unit Test, Robolectric & Real Loopback TCP/TLS (`127.0.0.1`):** **224 / 224 lulus** (0 gagal, 0 error, 0 dilewati) di **34 kelas pengujian** via `./gradlew :app:testDebugUnitTest`.
- **Workflow CI (`.github/workflows/android-ci.yml`):** Siap dijalankan di GitHub Actions tanpa rahasia repo (`debug.keystore.base64` cocok identik dengan `debug.keystore`); eksekusi remote di GitHub Actions belum dijalankan dari container lokal ini.
- **Pengujian 2 Perangkat Android Nyata:** **`NOT TESTED`** — belum tersedia emulator/ADB/perangkat fisik di lingkungan build cloud. Gunakan checklist di [`docs/PHYSICAL_DEVICE_TEST_PLAN.md`](docs/PHYSICAL_DEVICE_TEST_PLAN.md) dan catat hasil aktual di [`docs/PHYSICAL_DEVICE_TEST_RESULTS.md`](docs/PHYSICAL_DEVICE_TEST_RESULTS.md).

## Mengunduh Debug APK dari GitHub Actions
1. Buka tab **Actions** di repository GitHub ShareLish.
2. Pilih workflow **Android CI** lalu jalankan **Run workflow** (atau tunggu proses otomatis setelah `push` ke `main`/`master`).
3. Setelah selesai hijau, buka bagian **Artifacts** dan unduh **`sharelish-debug-apk`**.
4. Ekstrak file zip dan pasang `app-debug.apk` di kedua perangkat Android (minimal Android 8.0 / API 26).

## Menjalankan Proyek & Pengujian Lokal
```bash
./gradlew :app:testDebugUnitTest
./gradlew :app:assembleDebug
```
