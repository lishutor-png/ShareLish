# ShareLish — Documentation (Stage 1, 2A, 2B, 3A, 3B, 3C, 3D, 4A, 4B & 4C)

**Tagline:** *Connect. Select. Share.*  
**Platform:** Android Native (Kotlin, Jetpack Compose, Material 3)  
**Target SDK:** 36 | **Minimum SDK:** 26

---

## 1. Ringkasan Tahapan
- **Tahap 1:** Fondasi arsitektur MVVM, DI manual (`AppContainer`), `DataStore Preferences`, `NetworkRepository`, Light/Dark theme (`Plus Jakarta Sans`), ikon adaptif, navigasi adaptif.
- **Tahap 2A:** Pendaftaran layanan NSD (`_sharelish._tcp.`) nyata pada halaman **Terima File**.
- **Tahap 2B:** Penemuan perangkat NSD (`_sharelish._tcp.`) nyata pada halaman **Kirim File**.
- **Tahap 3A:** Fondasi koneksi TCP nyata (`TcpServerManager`, `TcpClientManager`, `TransferProtocol`, `SessionAuthenticator`, `ConnectionSessionManager`, `ConnectionRepository`) dengan persetujuan pengguna.
- **Tahap 3B:** Mesin transfer multi-file nyata berbasis streaming buffer terbatas (`FileTransferEngine`), pemilih file **Storage Access Framework (SAF)** tanpa batas ekstensi, manifest tervalidasi, verifikasi **SHA-256 streaming**, staging atomik (`MediaStore IS_PENDING` / `.sharelish_tmp_*.part`), serta UI progres nyata (MB/s & ETA).
- **Tahap 3C:** Enkripsi **mutual TLS 1.3 / 1.2** untuk seluruh lalu lintas transfer, identitas perangkat **X.509 v3 EC P-256** berbasis **Android Keystore**, validasi sertifikat ketat (`X509ExtendedTrustManager` tanpa *trust-all* dan tanpa fallback plaintext), `TrustedPeerStore`, verifikasi kode SAS 6 digit, `SessionReplayGuard`, dan **HMAC-SHA256** terikat transcript TLS.
- **Tahap 3D:** Transfer latar belakang menggunakan **Foreground Service (`dataSync`)** (`ShareLishTransferService`), notifikasi progres & pembatalan yang di-*throttle*, dukungan Android 8–16 (termasuk `POST_NOTIFICATIONS` opsional dan callback `onTimeout` API 35+), jurnal pemulihan *process death* jujur (`DataStoreTransferRecoveryStore`), pembersihan file staging yatim, banner transfer aktif di Beranda, dan daftar riwayat nyata.
- **Tahap 4A:** Audit & optimasi performa mesin streaming (`FrameWriteBuffer`, `FrameReadBuffer`, `tcpNoDelay = true`, socket buffer 256 KiB, fast hex lookup, pengurangan alokasi progres per chunk), metrik terpisah (`TransferPerformanceMetrics` & `TransferPerformanceRecorder`), abstraksi `TransferSchedulingStrategy` (`SequentialTransferStrategy`), guard `overallPercent <= 99` sebelum verifikasi SHA-256, serta benchmark nyata loopback `TLSv1.3` (`16/32/64/128 KiB`, `1 MiB`, `10 MiB`, `100 MiB`, `25×64 KiB`).
- **Tahap 4B:** Resumable transfer berbasis chunk & pemulihan sesi terputus (`TransferResumeEngine`, `ResumeJournalCodec`, `ResumeReplayGuard`, `SessionSecurityBinding`), negosiasi kapabilitas `sharelish_resume_v1`, frame opsional `24..27` di atas wire v1, otorisasi **HMAC-SHA256 terikat sesi mutual TLS baru**, verifikasi chunk di disk, `fd.sync()` + verifikasi SHA-256 akhir sebelum commit atomik, serta UI **Lanjutkan** / **Hapus Transfer** (dengan dialog konfirmasi) di Beranda & Riwayat.
- **Tahap 4C:** Penguatan keandalan, penyimpanan, dan konsistensi crash (`AtomicFileJournalStore`, jurnal v2 ber-checksum SHA-256 + migrasi v1, `SourceIdentityValidator`, `fd.sync()` sebelum pembaruan jurnal, rollback `.bak` untuk `OVERWRITE_EXPLICIT`, penanganan gagal `MediaStore` & kapasitas penyimpanan, kebijakan konflik file, serta penjaga `activeResumeIds` untuk pembersihan selektif).

---

## 2. Keputusan Arsitektur Foreground Service: `dataSync` vs UIDT
- **Mengapa `ForegroundService` (`android:foregroundServiceType="dataSync"`)?**
  - ShareLish mempertahankan socket TCP/mutual-TLS lokal **aktif dan interaktif** secara langsung antarperangkat di jaringan Wi-Fi yang sama setelah penemuan NSD dan verifikasi kode SAS 6 digit.
  - **User-Initiated Data Transfer (UIDT) Job** (`JobScheduler`) dirancang untuk transfer jaringan yang dapat dijadwalkan ulang (*deferrable*) ke/dari server remote, sehingga tidak cocok untuk memiliki socket `SSLSocket`/`SSLServerSocket` peer-to-peer aktif secara real-time.
- **Kepatuhan Android 14 / 15 / 16:**
  - Manifest mendeklarasikan `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC` (API 34+), dan `POST_NOTIFICATIONS` (API 33+).
  - `ShareLishTransferService` ditandai `android:exported="false"` dan `android:foregroundServiceType="dataSync"`.
  - Android 15+ (API 35+) membatasi durasi layanan `dataSync` (kuota 6 jam per 24 jam). Callback `onTimeout(startId, fgsType)` diimplementasikan untuk membatalkan transfer secara aman, menutup socket TLS/TCP, membersihkan staging, menampilkan ringkasan batas waktu, dan memanggil `stopSelf()` sebelum OS melemparkan exception.
  - **Tidak menggunakan WakeLock permanen.**

---

## 3. Komponen Tahap 3D
```text
app/src/main/java/com/example/
├── core/transfer/
│   ├── ShareLishTransferService.kt      # Single-owner Foreground Service (dataSync), observer TransferRepository & NetworkRepository, onTimeout API 35+, batal via notifikasi
│   ├── TransferServiceController.kt     # Abstraksi start/stop service + penanganan ForegroundServiceStartNotAllowedException (Android 12+)
│   ├── TransferNotificationModels.kt    # TransferNotificationPolicy, TransferNotificationThrottle, TransferNotificationState, TransferNotificationBuilder
│   └── TransferRecoveryStore.kt         # ActiveTransferJournal (DataStore tanpa secret/IP), TransferResumeDescriptor (persiapan resume tahap berikut)
├── core/storage/FileStreamWriter.kt     # Ditambah cleanupOrphanedStagingFiles() (hanya menghapus .sharelish_tmp_*.part, tidak menyentuh file terverifikasi)
├── data/repository/DefaultTransferRepository.kt # Sinkronisasi applyTransferState -> service & journal, cancelActiveTransfer (tutup socket TLS/TCP), handleNetworkLostDuringTransfer, recoverInterruptedTransferIfNeeded
├── ShareLishApplication.kt              # Pemulihan startup & pembersihan staging yatim
├── MainActivity.kt                      # launchMode=singleTop, routing tap notifikasi ke TransferScreen, tidak memutus transfer aktif saat Activity ditutup
└── feature/
    ├── home/{HomeViewModel,HomeScreen}.kt     # Banner transfer aktif (Buka Detail / Batalkan) + ringkasan transfer terakhir nyata
    ├── history/HistoryScreen.kt               # Daftar riwayat nyata (Selesai / Gagal / Dibatalkan)
    └── transfer/TransferScreen.kt             # Permintaan izin POST_NOTIFICATIONS opsional saat mulai/setujui transfer (tetap jalan jika ditolak)
```

---

## 4. Alur Lifecycle & Notifikasi
1. **Mulai Transfer:** pengguna menekan *Kirim File* atau *Setujui & Terima* → `TransferScreen` meminta izin opsional `POST_NOTIFICATIONS` pada Android 13+ (tidak memblokir transfer jika ditolak) → `DefaultTransferRepository` memasuki state aktif → `TransferServiceController.startForActiveTransfer()` mempromosikan `ShareLishTransferService` ke foreground (`dataSync`).
2. **Saat di Background / Layar Terkunci / Navigasi / Activity Ditutup:**
   - `MainActivity.onDestroy()` memeriksa `transferState.value.isActive`. Jika aktif, **tidak** membatalkan transfer atau menutup socket TLS/TCP.
   - `ShareLishTransferService` tetap mengamati singleton `TransferRepository` (tanpa membuka socket kedua).
   - Notifikasi diperbarui via `TransferNotificationThrottle` (`>= 350ms` atau selisih `>= 2%`, langsung dikirim pada pergantian file/fase atau status terminal).
   - Tapping notifikasi membuka kembali `MainActivity` (`singleTop`) langsung ke `TransferScreen`, dengan seluruh progres tetap sinkron.
3. **Pembatalan (UI atau Tombol `Batal Transfer` di Notifikasi):**
   - Menutup sesi TLS/TCP melalui `connectionRepository.cancelOrDisconnect()`, membatalkan engine streaming, menghapus file staging sementara, mencatat status `CANCELLED` di riwayat, menghapus jurnal aktif, dan menghentikan service.
4. **Selesai / Gagal / Putus Wi-Fi / Timeout Sistem:**
   - Status **Selesai & terverifikasi** hanya ditampilkan setelah **SHA-256 cocok** di kedua sisi.
   - Notifikasi ringkasan dikirim pada channel terpisah (`sharelish_transfer_summary`), notifikasi progres dihapus via `STOP_FOREGROUND_REMOVE`, jurnal dihapus, dan `stopSelf()` dipanggil.
5. **Notification Channel:**
   - `sharelish_transfer_ongoing` (`IMPORTANCE_LOW`, senyap, tanpa getar/badge) untuk progres aktif.
   - `sharelish_transfer_summary` (`IMPORTANCE_DEFAULT`) untuk ringkasan selesai, dibatalkan, atau gagal.
   - Jika pengguna menonaktifkan notifikasi/channel, `notifySafely` melewatinya tanpa menggagalkan transfer.

---

## 5. Perbedaan Background Transfer vs Pemulihan Setelah *Process Death*
- **Background Transfer (proses hidup):** `ShareLishTransferService` menjaga proses tetap aktif sebagai foreground service sehingga sesi mutual-TLS tetap hidup dan file selesai utuh meski layar mati atau aplikasi di-minimize.
- **Process Death / Restart (proses mati):** koneksi TLS/TCP hilang. Saat aplikasi dibuka ulang, `ShareLishApplication.onCreate()` menjalankan `recoverInterruptedTransferIfNeeded()`:
  - Membaca sisa `ActiveTransferJournal` (jika ada) dan mencatat riwayat jujur berstatus **Gagal (terputus)**.
  - Menghapus **hanya** file staging `.sharelish_tmp_*.part` yatim; **file hasil transfer yang sudah selesai & terverifikasi tidak pernah dihapus**.
  - Membersihkan jurnal dan **tidak** melakukan auto-resume palsu atau restart otomatis. Struktur `TransferResumeDescriptor` disiapkan untuk implementasi resume tahap selanjutnya.

---

## 6. Pertahanan Keamanan Tahap 3C (Tetap Utuh)
- Seluruh lalu lintas tetap melalui **mutual TLS 1.3/1.2** (`X509ExtendedTrustManager`, tanpa fallback plaintext).
- Private key tetap di `AndroidKeyStore`; tidak pernah diekspor atau ditulis ke log/notifikasi/DataStore.
- Verifikasi kode SAS 6 digit, `TrustedPeerStore`, `SessionReplayGuard`, dan **HMAC-SHA256** terikat transcript TLS tetap wajib di jalur tunggal yang sama — Foreground Service tidak membuat jalur alternatif.

---

## 7. Hasil Verifikasi (Tahap 3D)
- **Build Debug (`compile_applet`):** Lulus tanpa error.
- **Unit Test, Robolectric & Real Loopback TCP/TLS (`127.0.0.1`):** **127 / 127 lulus** (0 gagal, 0 error, 0 dilewati) melalui `./gradlew :app:testDebugUnitTest`:
  - **107 test Tahap 1–3C** seluruhnya lulus tanpa penurunan keamanan.
  - **20 test baru Tahap 3D:**
    - `BackgroundTransferPolicyAndRecoveryTest` (11): aturan `dataSync` & `POST_NOTIFICATIONS` API 26–36, akurasi status notifikasi tanpa klaim sukses sebelum SHA-256 & tanpa data sensitif, throttling notifikasi, pembersihan staging yatim tanpa menghapus file terverifikasi, pemulihan *process death* jujur (`FAILED`), model `TransferResumeDescriptor`, pembatalan + pemutusan sesi + penghentian service, putus jaringan saat idle & saat aktif, dan `TransferSessionState.isActive`.
    - `ForegroundTransferServiceRobolectricTest` (9): pembuatan channel notifikasi, isi notifikasi progres & aksi `Batal Transfer`, auto-stop saat service idle, penanganan intent `ACTION_CANCEL_TRANSFER`, callback `onTimeout` Android 15+, notifikasi ringkasan terverifikasi, sinkronisasi `HomeViewModel`, verifikasi deklarasi manifest (`dataSync`, `exported="false"`, `FOREGROUND_SERVICE_DATA_SYNC`, `POST_NOTIFICATIONS`), dan penutupan `MainActivity` saat transfer aktif tanpa membatalkan transfer.
- **Konfigurasi Test JVM (`app/build.gradle.kts`):** menambahkan `jvmArgs("--add-opens", "java.base/java.net=ALL-UNNAMED")` khusus pada task unit test JVM agar provider **`Conscrypt`** dapat menjalankan seluruh test mutual-TLS loopback secara deterministik di JDK 17/21 pada urutan eksekusi mana pun (termasuk GitHub Actions). Tidak memengaruhi APK produksi.
- **Pengujian 2 Perangkat Android Fisik:** Belum dijalankan di lingkungan build cloud (tidak tersedia emulator/ADB/perangkat fisik).

### Checklist Uji Fisik 2 Perangkat Android (Tahap 3D)
1. Kirim file besar (mis. 200 MB–1 GB) antar 2 perangkat Android fisik melalui mutual TLS setelah verifikasi kode 6 digit.
2. Tekan tombol **Home**, berpindah ke aplikasi lain, lalu **kunci layar** selama 1–2 menit; verifikasi notifikasi progres tetap bergerak dan transfer selesai dengan SHA-256 cocok.
3. Ketuk notifikasi transfer saat berjalan: pastikan aplikasi kembali ke `TransferScreen` dengan progres sinkron.
4. Uji keluar dari `TransferScreen` ke **Beranda**: pastikan banner transfer aktif tampil, lalu uji tombol **Buka Detail** dan **Batalkan**.
5. Uji tombol **Batal Transfer** langsung dari notifikasi: pastikan koneksi TLS tertutup dan file sementara `.part` terhapus.
6. Uji matikan Wi-Fi di tengah transfer: pastikan status berubah menjadi **Gagal** (bukan berhasil) dan file sementara dibersihkan.
7. Uji tolak izin `POST_NOTIFICATIONS` di Android 13+: pastikan transfer tetap berjalan tanpa crash.
8. Uji *Force Stop* saat transfer berjalan lalu buka aplikasi kembali: pastikan riwayat mencatat status **Gagal (terputus)**, file sementara bersih, dan file lama terverifikasi tetap utuh.

---

## 8. Tahap 4A — Optimasi Performa & Benchmarking

### Temuan Audit Sebelum Optimasi
1. **Triple allocation & double copy per `FILE_CHUNK` pada sender:** `encodeFileChunk` + `TransferProtocol.writeFrame` membuat dua `ByteArrayOutputStream`/`DataOutputStream` serta melakukan 5 write terpisah ke `SSLSocket.getOutputStream()` disertai `flush()` di setiap chunk.
2. **Triple allocation & double copy per `FILE_CHUNK` pada receiver:** `TransferProtocol.readFrame` + `decodeFileChunk` mengalokasikan 3 `ByteArray` baru per chunk dan melakukan 4 syscall pembacaan header terpisah.
3. **Alokasi objek progres per chunk:** `fileProgressList[index].copy()` dipanggil di setiap chunk meski emisi UI di-*throttle*.
4. **`tcpNoDelay` belum aktif:** Nagle menunda frame kontrol kecil (`FILE_START`, `FILE_END`, `FILE_VERIFIED`) antar-file pada transfer multi-file (terlihat jelas pada `25×64 KiB`: `2217.4 ms`).
5. **Pencampuran waktu tunggu approval ke kecepatan transfer:** `startNanos` dimulai sebelum `TRANSFER_MANIFEST` dan persetujuan penerima selesai.
6. **`finalizeHex` menggunakan `String.format` per byte** pada SHA-256.

### Optimasi yang Diterapkan (Format Wire v1 & Keamanan Tetap 100% Sama)
- **`TransferProtocol.kt`:** menambahkan `FrameWriteBuffer` (1 buffer kontigu, 1 `output.write(...)` per chunk tanpa `flush()` per chunk) dan `FrameReadBuffer` (1 pembacaan header 11 byte + pembacaan payload zero-copy langsung ke `stagedHandle.writeChunk(buf, off, len)` dan `digest.update(buf, off, len)`). Layout byte ShareLish v1 **tidak berubah**.
- **`FileTransferEngine.kt`:**
  - Menggunakan `FrameWriteBuffer`/`FrameReadBuffer`, perbandingan `fileId` langsung di byte span tanpa alokasi `String`/`ByteArray` per chunk.
  - Menyimpan counter byte lokal `Long` dan hanya menyalin `TransferFileProgress`/`toList()` saat emisi progres atau pergantian fase.
  - Memisahkan `manifestAndApprovalMillis`, `payloadTransferMillis`, `sha256VerificationMillis`, dan `totalSessionMillis`; kecepatan & ETA **tidak** pernah memasukkan waktu tunggu persetujuan.
  - Mengurutkan file melalui `TransferSchedulingStrategy` (`SequentialTransferStrategy`, belum membuka koneksi TLS paralel).
  - Mencatat metrik non-sensitif ke `TransferPerformanceRecorder` (di-*wire* di `AppContainer` dan `DefaultTransferRepository`).
- **`TcpClientManager.kt` & `TcpServerManager.kt`:** menyetel `tcpNoDelay = true`, `sendBufferSize = 256 KiB`, dan `receiveBufferSize = 256 KiB` secara aman (`runCatching`).
- **`FileIntegrityVerifier.kt`:** mengganti `String.format` per byte dengan tabel lookup `HEX_CHARS`.
- **`TransferProgress.kt`:** membatasi `overallPercent` maksimal `99` selama masih ada file yang belum berstatus `VERIFIED_COMPLETED` atau `SKIPPED`.

### Hasil Benchmark Nyata Loopback `127.0.0.1` (`TLSv1.3`, `Conscrypt`)
> **PENTING:** Pengukuran dilakukan pada loopback `127.0.0.1` di host build cloud (CPU/TLS/framing/buffer/SHA-256/disk container), **bukan** kecepatan radio Wi-Fi nyata antar 2 perangkat Android fisik. `fos.fd.sync()` tetap dipertahankan demi ketahanan data.

| Skenario | Buffer | BEFORE (end-to-end) | AFTER (end-to-end) | AFTER (payload-only) | Peningkatan (e2e) |
|---|---:|---:|---:|---:|---:|
| 10 MiB | 16 KiB | 923.1 ms (10.83 MiB/s)\* | 335.8 ms (29.78 MiB/s) | 262 ms (38.17 MiB/s) | 2.7× |
| 10 MiB | 32 KiB | 318.3 ms (31.42 MiB/s) | 118.4 ms (84.47 MiB/s) | 50 ms (200.00 MiB/s) | 2.7× |
| 10 MiB | **64 KiB** | 289.1 ms (34.59 MiB/s) | **115.0 ms (86.98 MiB/s)** | **46 ms (217.39 MiB/s)** | **2.5×** |
| 10 MiB | 128 KiB | 277.2 ms (36.07 MiB/s) | 124.2 ms (80.51 MiB/s) | 47 ms (212.77 MiB/s) | 2.2× |
| 1 MiB | 64 KiB | 191.2 ms (5.23 MiB/s) | 77.9 ms (12.85 MiB/s) | 5 ms (200.00 MiB/s) | 2.5× |
| 100 MiB | 64 KiB | 778.3 ms (128.49 MiB/s) | 607.8 ms (164.52 MiB/s) | 540 ms (185.19 MiB/s) | 1.3× |
| 100 MiB | 128 KiB | — (tidak diukur di baseline) | 500.4 ms (199.85 MiB/s) | 434 ms (230.41 MiB/s) | — |
| 25 × 64 KiB (1.56 MiB) | 64 KiB | 2217.4 ms (0.70 MiB/s) | 121.9 ms (12.82 MiB/s) | 10 ms (156.25 MiB/s) | **18.2×** |

\* Baseline `10 MiB / 16 KiB` (`923.1 ms`) adalah iterasi pertama sehingga mencakup pemanasan JIT/Conscrypt; pada Run 2 `AFTER`, warmup `1 MiB` dijalankan sebelum perbandingan buffer.  
\* Catatan jitter container: pada Run 1 `AFTER`, terjadi satu lonjakan sesaat OS/disk di `10 MiB / 64 KiB` (`1522.9 ms`), sedangkan `100 MiB / 128 KiB` pada run yang sama mencapai `418.6 ms` (`238.92 MiB/s` end-to-end, `283.29 MiB/s` payload). Run 2 bersih (`--rerun-tasks`) dilaporkan di tabel utama di atas.

### Keputusan Ukuran Buffer Default
- **Dipilih: `64 KiB` (`TransferConfig.DEFAULT_CHUNK_SIZE_BYTES = 64 * 1024`)**, rentang aman `4 KiB–256 KiB`.
- **Alasan:** tercepat dan paling konsisten pada `10 MiB` (`115.0 ms`, `217.39 MiB/s` payload), hanya memakai setengah memori kerja dibanding `128 KiB` pada perangkat Android RAM rendah, dan selaras dengan kelipatan record TLS 1.3 (`4 × 16 KiB`). `128 KiB` unggul pada transfer besar `100 MiB` dan tetap dapat diuji/diaktifkan lewat `TransferConfig(chunkSizeBytes = 128 * 1024)` saat benchmark 2 perangkat Wi-Fi fisik dijalankan.

### Integritas & Keamanan Tetap Terjaga
- Mutual TLS 1.3/1.2, `PinningPeerTrustManager`, `TrustedPeerStore`, kode SAS 6 digit, `SessionReplayGuard`, HMAC-SHA256 terikat transcript TLS, verifikasi SHA-256 streaming kedua sisi, staging atomik (`IS_PENDING` / `.part`), serta pembersihan file sementara saat gagal/batal tetap utuh.
- Metrik performa (`TransferPerformanceMetrics`) **tidak** memuat IP, port, token sesi, private key, atau path penuh penyimpanan.

### Hasil Verifikasi Akhir (Tahap 4A)
- **Build Debug (`compile_applet`):** Lulus tanpa error.
- **Unit Test, Robolectric & Real Loopback TCP/TLS:** **138 / 138 lulus** (0 gagal, 0 error, 0 dilewati) melalui `./gradlew :app:testDebugUnitTest`:
  - 127 test Tahap 1–3D seluruhnya tetap lulus.
  - 10 test baru `TransferOptimizationAndMetricsTest` (paritas wire byte-for-byte `FrameWriteBuffer`/`FrameReadBuffer`, campuran frame, batas ukuran ID/payload, pemisahan waktu tunggu approval dari throughput, `overallPercent <= 99` sebelum verifikasi SHA-256, `SequentialTransferStrategy`, lookup hex SHA-256, clamp buffer `4–256 KiB`, `TransferPerformanceRecorder`).
  - 1 benchmark integrasi `TransferPerformanceBenchmarkTest` (`16/32/64/128 KiB`, `1 MiB`, `10 MiB`, `100 MiB`, `25×64 KiB` dengan verifikasi SHA-256 & `overallPercent < 100` sebelum selesai).

### Checklist Benchmark 2 Perangkat Android Fisik (Tahap 4A)
1. Uji transfer **1 MiB, 10 MiB, 100 MiB, dan 500 MiB** antar 2 perangkat Android fisik di Wi-Fi 5/6 dengan buffer **64 KiB vs 128 KiB**.
2. Uji transfer multi-file campuran (mis. `25×64 KiB` + beberapa file besar) dan catat `payloadTransferMillis`, `sha256VerificationMillis`, `manifestAndApprovalMillis`, dan `averageThroughputMiBPerSec`.
3. Pantau penggunaan memori (Android Studio Profiler) serta kestabilan suhu/baterai saat transfer berlangsung di background (`ShareLishTransferService`) dan layar terkunci.
4. Uji pembatalan & pemutusan Wi-Fi mendadak untuk memastikan file sementara terhapus dan status **Gagal/Dibatalkan** akurat.

---

## 9. Tahap 4B — Resumable Transfer & Interrupted Session Recovery

### Arsitektur & Komponen Baru/Diperbarui
- **`TransferResumeModels.kt`:** `TransferResumeStatus`, `ResumeErrorCode`, `ResumableFileMetadata`, `ResumeCapabilities` (`sharelish_resume_v1`), `StagingVerificationResult`, dan `ResumeJournalCodec` (format biner *length-prefixed* + Base64 dengan header magic `SLRJ`, validasi batas ketat & SHA-256 hex, mengembalikan `null` saat data korup).
- **`TransferRecoveryStore.kt`:** memperluas `ActiveTransferJournal` secara *backwards-compatible* (menyimpan metadata per-file & hash chunk terverifikasi; **tanpa** private key, token sesi, password, atau IP/port). Jurnal lama Tahap 3D (`files = emptyList()`) tetap pulih jujur sebagai `FAILED`.
- **`FileStreamReader.kt` & `FileStreamWriter.kt`:** menambahkan inspeksi sumber (`exists`, `sizeBytes`, `lastModifiedMillis`), `readChunkAt(...)`, `ResumableStagedFileWriteHandle` (`RandomAccessFile("rw")`, `writeChunkAt`, `computeFinalSha256`, `pauseAndPreserve`), `verifyAndInspectStagingChunks(...)`, dan publikasi `MediaStore IS_PENDING = 1 -> 0` setelah SHA-256 akhir cocok (API 29+).
- **`SessionAuthenticator.kt` & `ConnectionState.kt`:** menambahkan `computeResumeAuthorizationProof` / `verifyResumeAuthorizationProof` (`SLSH-RESUME-AUTH-V1`) dan `SessionSecurityBinding` sementara di memori (dihapus di `finally` saat socket ditutup, tidak pernah disimpan ke disk atau UI).
- **`TransferResumeEngine.kt`:** menangani `ResumeReplayGuard`, `ResumeProtocolCodec`, `sendResumable`, dan `receiveResumable`.
- **`ResumableTransferCard.kt`, `HomeScreen.kt`, `HistoryScreen.kt`, `HomeViewModel.kt`, `HistoryViewModel.kt`:** menampilkan kartu transfer terputus dengan progres terverifikasi (`<= 99%`), petunjuk koneksi ulang ke Wi-Fi lokal yang sama, tombol **Lanjutkan**, dan **Hapus Transfer** dengan `AlertDialog` konfirmasi.

### Perubahan Protokol (Kompatibel Penuh v1)
- Wire framing **ShareLish v1** dan seluruh kode pesan `1..23` **tidak berubah**.
- Ditambahkan 4 kode pesan opsional khusus resume yang **hanya** dikirim setelah kedua peer menegosiasikan `ResumeCapabilities`:
  - `RESUME_MANIFEST (24)`
  - `RESUME_STATUS_RESPONSE (25)`
  - `RESUME_AUTH_PROOF (26)`
  - `RESUME_READY (27)`

### Alur Keamanan & Kebijakan Staging
1. **Sesi mutual TLS baru wajib** untuk setiap percobaan resume; perubahan fingerprint sertifikat peer langsung ditolak (`PEER_CERTIFICATE_CHANGED`).
2. **Validasi independen di penerima:** penerima membaca ulang dan menghitung SHA-256 setiap chunk file `.part` di disk; tidak pernah mempercayai offset dari pengirim begitu saja.
3. **Otorisasi & anti-replay:** pengirim mengirim bukti **HMAC-SHA256** yang terikat pada `sessionToken` baru, `sessionId`, `transferId`, `fileIdsDigest`, versi metadata, ukuran chunk, fingerprint kedua sertifikat, versi TLS, `resumeNonce` sekali pakai, dan `agreedChunkStateDigest`. `ResumeReplayGuard` menolak nonce berulang (`REPLAY_DETECTED`).
4. **Hanya kirim chunk yang hilang/rusak:** chunk yang sudah terverifikasi tidak pernah dikirim ulang.
5. **Validasi akhir wajib:** setelah semua chunk tiba, penerima memanggil `fd.sync()`, menghitung **SHA-256 seluruh file** di disk, lalu melakukan commit atomik (atau `IS_PENDING = 0`). Jika tidak cocok, commit dibatalkan dan staging dihapus.
6. **Preservasi `.part`:** file staging yang valid dipertahankan saat koneksi putus, proses mati, atau pembatalan sementara, dan hanya dihapus setelah commit sukses, verifikasi akhir gagal, atau konfirmasi **Hapus Transfer** dari pengguna.

### Hasil Verifikasi Akhir (Tahap 4B)
- **Build Debug (`compile_applet`):** Lulus tanpa error.
- **Unit Test, Robolectric & Real Loopback TCP/TLS (`127.0.0.1`):** **158 / 158 lulus** (0 gagal, 0 error, 0 dilewati) melalui `./gradlew :app:testDebugUnitTest`:
  - 138 test Tahap 1–4A seluruhnya tetap lulus.
  - 20 test baru `ResumableTransferTest`: resume sederhana, putus TCP, putus TLS dengan sesi mutual-TLS `TLSv1.3` baru, *process death*, restart aplikasi (`ResumeJournalCodec`), multi-file resume, chunk terverifikasi tidak dikirim ulang, chunk korup dideteksi & dikirim ulang, ukuran sumber berubah, file sumber hilang, staging melebihi ukuran, jurnal korup, auth proof tidak valid, peer tidak mendukung resume, replay nonce ditolak, perubahan sertifikat peer, batal saat resume + hapus eksplisit, kegagalan SHA-256 akhir mencegah commit, commit atomik + `fd.sync()`, serta kompatibilitas penuh transfer normal v1.

### Checklist Uji Fisik 2 Perangkat Android (Tahap 4B)
1. Mulai transfer file besar (mis. 500 MB) antar 2 perangkat Android fisik melalui mutual TLS.
2. Matikan Wi-Fi / putus koneksi di tengah transfer; pastikan transfer muncul di **Beranda** dan **Riwayat** dengan status **Menunggu koneksi ulang** dan persentase terverifikasi `<= 99%`.
3. Lakukan *Force Stop* salah satu aplikasi, buka kembali, dan pastikan kartu transfer terputus & file `.part` tetap tersedia.
4. Hubungkan kembali kedua perangkat ke Wi-Fi lokal yang sama, buka sesi aman baru, lalu tekan **Lanjutkan**; pastikan hanya sisa file/chunk yang dikirim dan **SHA-256 akhir cocok**.
5. Uji hapus/ubah file sumber sebelum melanjutkan: pastikan aplikasi menolak dengan status **Resume tidak valid**.
6. Uji tombol **Hapus Transfer** dan konfirmasi dialog: pastikan catatan resume dan file `.part` terhapus tanpa menyentuh file yang sudah selesai.

---

## 10. Tahap 4C — Reliability, Storage Hardening & Crash Consistency

### 1. Format Jurnal v2 & Penulisan Atomik
- **`TransferResumeModels.kt` (`ResumeJournalCodec`):**
  - Tetap mempertahankan `RESUME_METADATA_VERSION = 1` pada protokol wire agar kompatibel dengan Tahap 4B.
  - Format penyimpanan lokal dinaikkan ke **`JOURNAL_FORMAT_VERSION_V2 = 2`**: magic `SLRJ` (`0x534C524A`) + `formatVersion = 2` + payload biner + trailer **SHA-256 32 byte** yang diverifikasi konstan via `MessageDigest.isEqual`.
  - Menyediakan `JournalDecodeResult` (`Success`, `Empty`, `Corrupted`) serta migrasi aman payload v1 lama setelah validasi batas ketat; status aktif pada jurnal yang dipulihkan selalu dinormalisasi menjadi `WAITING_RECONNECT`.
  - Bebas private key, token sesi TLS, password, alamat IP, maupun port mentah.
- **`AtomicFileJournalStore.kt`:**
  - Implementasi `TransferRecoveryStore` berbasis file dengan `ReentrantLock`, menulis ke `.tmp` → `flush()` → `fd.sync()` → cadangan `.bak` → rename atomik.
  - Jika berkas utama korup atau hilang, fallback membaca `.bak` tervalidasi dan memulihkannya secara defensif.
  - Menyediakan `cleanupLeftoverTempFiles()` dan pembatasan canonical path agar tidak pernah keluar dari direktori jurnal.
- **`TransferRecoveryStore.kt` (`DataStoreTransferRecoveryStore`):**
  - Menggunakan `ResumeJournalCodec.decodeFromBase64WithDiagnostics(...)`, menandai payload resume korup sebagai `INVALID` (tidak pernah dipercaya untuk resume otomatis), serta menyimpan ulang jurnal v1 hasil migrasi dalam format v2.

### 2. Validasi Identitas File Sumber
- **`SourceIdentityValidator.kt` & `FileStreamReader.kt`:**
  - Status terstruktur: `VALID`, `UNAVAILABLE`, `PERMISSION_REVOKED`, `SIZE_CHANGED`, `CONTENT_CHANGED`, `UNVERIFIABLE`.
  - Mendeteksi pencabutan izin persistable SAF secara eksplisit (`SourcePermissionRevokedException` alih-alih menelan `SecurityException`).
  - Memverifikasi hingga 16 chunk representatif lewat `readChunkAt` ketika timestamp tidak berubah (menangkap perubahan isi berukuran sama tanpa biaya re-hash penuh untuk file besar).
  - Melakukan re-hash SHA-256 penuh bila waktu modifikasi berubah atau belum ada hash chunk; menolak `UNVERIFIABLE` bila timestamp berubah tanpa sidik jari konten.
  - `TransferResumeEngine.sendResumable(...)` menyebarkan `effectiveJournal.files` yang sudah tervalidasi ke `RESUME_MANIFEST` (sehingga `sourceFingerprintSha256` yang baru dihitung ikut terkirim).

### 3. Konsistensi Crash, Penyimpanan & Kebijakan Konflik File
- **Urutan tahan-crash (`TransferResumeEngine.kt`):** memanggil `handle.flushAndSync()` **secara ketat sebelum** `recoveryStore.saveResumableJournal(currentJournal)` setelah setiap `writeChunkAt`.
- **Commit atomik & propagasi error (`FileStreamWriter.kt`):**
  - Menghapus `runCatching` tersembunyi pada `fos.fd.sync()` dan `raf.fd.sync()` di `LocalDirectoryStorageTarget`.
  - `OVERWRITE_EXPLICIT` memindahkan file lama ke `.sharelish_bak_<transferId>_<name>.bak` (canonical-checked), memindahkan file terverifikasi ke nama tujuan, memulihkan `.bak` jika rename gagal, dan menghapus `.bak` **hanya setelah** commit berhasil.
  - `AndroidShareLishStorageTarget` (API 29+) memeriksa kapasitas kosong sebelum menyalin `.part` ke `MediaStore`; bila publikasi `IS_PENDING = 0` gagal, **hanya** baris pending yang dihapus, staging `.part` dipertahankan, dan file akhir lama tidak pernah disentuh (baris lama untuk `OVERWRITE_EXPLICIT` baru dihapus setelah `update(IS_PENDING = 0) > 0`).
  - Exception terstruktur: `InsufficientStorageException`, `AtomicCommitFailedException`, dan `MediaStorePublishException` dipetakan ke `ResumeErrorCode` terkait.
- **Kebijakan konflik file:** `AUTO_RENAME` (default), `SKIP`, dan `OVERWRITE_EXPLICIT` hanya atas persetujuan eksplisit; mempertahankan Unicode dan memblokir *path traversal*.

### 4. Kebijakan Pembersihan Selektif
- **`DefaultTransferRepository.kt`:** himpunan `activeResumeIds` mencegah `cleanupOrphanedStagingFiles(...)` dan `deleteResumableTransfer(...)` menghapus berkas `.part` atau jurnal yang sedang dipakai oleh proses transfer/resume aktif.
- File lama Tahap 3D dengan `files = emptyList()` tetap pulih secara jujur sebagai `TransferState.FAILED`.

### 5. Hasil Verifikasi Akhir (Tahap 4C)
- **Build Debug (`compile_applet`):** Lulus tanpa error.
- **Unit Test, Robolectric & Real Loopback TCP/TLS (`127.0.0.1`):** **180 / 180 lulus** (0 gagal, 0 error, 0 dilewati) di 30 kelas pengujian melalui `./gradlew :app:testDebugUnitTest`:
  - **158 test Tahap 1–4B** seluruhnya lulus (termasuk `ResumableTransferTest` test 18 yang disesuaikan agar memvalidasi penolakan `FINAL_SHA256_MISMATCH` sisi penerima tanpa memicu penolakan awal sisi pengirim oleh `SourceIdentityValidator`).
  - **20 test baru `ReliabilityHardeningTest`** (format jurnal v2 + checksum SHA-256, deteksi korup & fallback `.bak`, migrasi v1, bebas data sensitif, validasi identitas sumber ukuran/isi/timestamp/`UNVERIFIABLE`, konsistensi crash `flushAndSync()` sebelum jurnal, rollback `.bak` pada `OVERWRITE_EXPLICIT`, preservasi `.part` saat gagal commit, konflik `AUTO_RENAME`/`SKIP`/`OVERWRITE_EXPLICIT`, Unicode & traversal, pembersihan selektif `activeResumeIds`, serta resume loopback mutual TLS `TLSv1.3`).
  - **2 test baru `StorageMediaStoreHardeningRobolectricTest`** (`@Config(sdk = [36])`, aplikasi terisolasi): pencabutan izin SAF → `PERMISSION_REVOKED`, serta kegagalan publikasi `MediaStore IS_PENDING = 0` → hanya baris pending yang dihapus dan staging `.part` tetap dipertahankan.
- **Workflow CI (`.github/workflows/android-ci.yml`):** Valid (JDK 17, `./gradlew :app:testDebugUnitTest --stacktrace`, `./gradlew :app:assembleDebug --stacktrace`); belum dijalankan remote di GitHub Actions dari lingkungan build ini.

---

## 11. Tahap 4D — Device Trust Management & Trusted Peer Security

### 1. Registry Perangkat Tepercaya v2
- **`TrustedPeerStore.kt` (`DataStoreTrustedPeerStore`, `InMemoryTrustedPeerStore`):**
  - Format penyimpanan berversi `v2|<fp>|<trustedAt>|<lastConnected>|<status>|<pendingFp>|<peerName>|<localLabel>` dengan migrasi aman dari format v1 lama.
  - Menyimpan `peerDeviceId`, nama perangkat, label tampilan lokal opsional (`localLabel`), fingerprint sertifikat SHA-256, tanggal pertama dipercaya (`trustedAtMillis`), waktu terakhir terhubung (`lastConnectedAtMillis`), status kepercayaan (`StoredPeerTrustStatus.TRUSTED` / `NEEDS_REVERIFICATION`), dan `pendingFingerprintSha256`.
  - **Tidak pernah** menyimpan private key, token sesi TLS, password, alamat IP, maupun port mentah.
  - Pengurutan default (`TrustedPeerRecord.sortRecords`): perangkat `NEEDS_REVERIFICATION` tampil paling atas, diikuti `lastConnectedAtMillis` terbaru.
  - Status `NEEDS_REVERIFICATION` selalu mengembalikan `PeerTrustStatus.FINGERPRINT_CHANGED` dari `checkTrust(...)` sehingga pin lama tidak pernah dipakai ulang secara diam-diam.

### 2. UI Manajemen Perangkat Tepercaya
- **`TrustedPeersRepository.kt`, `DefaultTrustedPeersRepository.kt`:** lapisan domain/data dengan `Mutex` untuk menyinkronkan pencabutan trust, penghapusan massal, pembaruan label lokal, dan pemutusan sesi aktif.
- **`TrustedDevicesScreen.kt` & `TrustedDevicesViewModel.kt`:**
  - Terintegrasi ke navigasi `ShareLishRoutes.TRUSTED_DEVICES` (`trusted_devices`) dari **Pengaturan** (`SettingsScreen`) dan **Perangkat** (`DevicesScreen`).
  - Menampilkan ringkasan status keamanan, daftar perangkat dengan lencana status (`Tepercaya` / `Perlu Verifikasi Ulang`), penanda sesi aktif, dialog detail identitas (Device ID lengkap, fingerprint lama & baru jika berubah), ubah label lokal (tidak mengubah identitas kriptografis), cabut perangkat tertentu, dan hapus semua perangkat tepercaya dengan dialog konfirmasi.

### 3. Penanganan Perubahan Sertifikat & Sinkronisasi Atomik
- **`TcpServerManager.kt` & `TcpClientManager.kt`:**
  - Menandai `NEEDS_REVERIFICATION` segera via `markFingerprintChanged(...)` ketika fingerprint berubah.
  - Meneruskan `previousCertFingerprintShort` ke `IncomingConnectionRequest` dan `ConnectionState.AwaitingCodeVerification`, serta menampilkannya di `TransferScreen` dan `ReceiverScreen` bersama fingerprint baru yang diterima.
  - Memastikan **SAS 6 digit** (`XXX XXX`) wajib diverifikasi ulang; penolakan langsung memutus koneksi tanpa mengganti pin lama.
  - **Perbaikan race condition respons awal (`TcpServerManager.kt`):** `beginSession(...)` kini menggunakan `ConnectionState.Connecting` sebagai state awal, sehingga `AwaitingCodeVerification` / `AwaitingApproval` hanya dipublikasikan secara atomik di dalam `registerIncomingApproval(...)` setelah `pendingApprovalDeferred` dan `_incomingRequest` terdaftar.

### 4. Pencabutan Kepercayaan & Pencegahan Race Condition
- **`TrustSnapshotVersion` (`globalClearEpoch` + versi per-peer):** sebelum `AUTH_OK` ditulis, server dan klien memvalidasi ulang snapshot versi via `commitVerifiedPeer(..., expectedVersion)` (atau re-check versi + `updateLastConnected` untuk peer yang sudah tepercaya). Jika `revokePeer(...)` atau `clearAll()` terjadi di tengah verifikasi SAS, commit trust dibatalkan dan koneksi ditolak.
- **Koordinasi sesi aktif (`DefaultTrustedPeersRepository`, `ConnectionSessionManager`, `AppContainer`):** menghapus pin **sebelum** menutup socket aktif (`disconnectIfPeer` / `disconnectAllActiveSessions`) dan membatalkan transfer aktif milik peer terkait jika ada.
- **Integritas data pengguna:** pencabutan atau penghapusan seluruh trust **tidak pernah** menghapus file hasil transfer yang sudah tervalidasi atau riwayat transfer yang tidak terkait.

### 5. Identitas Duplikat & Edge Cases
- Seluruh penyimpanan dan pemeriksaan trust dikunci berdasarkan `peerDeviceId` kriptografis, bukan nama tampilan atau `localLabel`.
- Dua perangkat dengan nama tampilan identik namun `peerDeviceId` berbeda tetap disimpan dan diverifikasi terpisah.
- Mengganti nama peer di sisi lawan mempertahankan `localLabel` yang diatur pengguna secara lokal.
- Sertifikat kedaluwarsa tetap ditolak langsung dalam handshake mutual TLS tanpa fallback plaintext.

### 6. Hasil Verifikasi Akhir (Tahap 4D)
- **Build Debug (`compile_applet`):** Lulus tanpa error.
- **Unit Test, Robolectric & Real Loopback TCP/TLS (`127.0.0.1`):** **195 / 195 lulus** (0 gagal, 0 error, 0 dilewati) di 31 kelas pengujian melalui `./gradlew :app:testDebugUnitTest`:
  - **180 test Tahap 1–4C** seluruhnya lulus tanpa regresi.
  - **15 test baru `TrustedPeerManagementTest`:** registrasi v2 & migrasi v1 bebas *secret*, pengurutan registry, ubah label lokal, cabut trust & putus sesi aktif, koneksi ulang pasca cabut (mode ketat & SAS ulang), perubahan sertifikat → `NEEDS_REVERIFICATION` + perbandingan fingerprint lama/baru + SAS ulang mutual, penolakan SAS mempertahankan status `NEEDS_REVERIFICATION`, `deviceId` sama dengan sertifikat berbeda pasca instal ulang, nama tampilan duplikat terpisah, penolakan sertifikat kedaluwarsa, hapus semua perangkat tepercaya, preservasi file tervalidasi, transfer normal mutual TLS + pembaruan `lastConnectedAtMillis`, resume mutual TLS dengan registry v2, serta pencegahan *race condition* `revokePeer`/`clearAll` saat verifikasi SAS berlangsung.
- **Workflow CI (`.github/workflows/android-ci.yml`):** Valid (JDK 17, `./gradlew :app:testDebugUnitTest --stacktrace`, `./gradlew :app:assembleDebug --stacktrace`); belum dijalankan remote di GitHub Actions dari lingkungan build ini.

---

## 12. Tahap 5A — Physical Device Validation & Release Readiness

### 1. Temuan Audit & Perbaikan Hardening
- **Eksklusi Auto Backup (`backup_rules.xml`, `data_extraction_rules.xml`):** sebelumnya masih berupa template kosong sementara `android:allowBackup="true"`. Kini mengecualikan `datastore/sharelish_trusted_peers.preferences_pb`, `datastore/sharelish_transfer_recovery.preferences_pb`, dan `datastore/sharelish_settings.preferences_pb` baik pada cloud backup maupun device-to-device transfer agar identitas & pin tidak pernah dipulihkan tanpa kunci privat `AndroidKeyStore`.
- **Deteksi Hotspot Portabel (`AndroidNetworkMonitor.kt`):** menambahkan `isHotspotOrLocalLanInterface(...)` berbasis API publik `java.net.NetworkInterface` untuk mengenali interface AP/LAN aktif (`ap*`, `swlan*`, `softap*`, `wlan*`, `p2p*`, `rndis*`, `eth*`, `br*`) dengan alamat IPv4 site-local tanpa hidden API, tanpa izin lokasi, dan tanpa mengekspos alamat IP; secara eksplisit mengabaikan interface seluler (`rmnet*`, `ccmni*`, `pdp*`) dan VPN (`tun*`, `ppp*`).
- **Hardening Timeout Android 15+ (`ShareLishTransferService.kt`):** `onTimeout(startId, fgsType)` kini langsung memanggil `ServiceCompat.stopForeground(..., STOP_FOREGROUND_REMOVE)` dan `markServiceRunning(false)` sebelum menjalankan pembatalan & pemutusan socket yang dibatasi `withTimeoutOrNull(2_000L)`, lalu memanggil `stopSelf(startId)` guna mencegah `ForegroundServiceDidNotStopInTimeException`.
- **Ikon Notifikasi Monokrom (`res/drawable/ic_stat_sharelish.xml`, `TransferNotificationModels.kt`):** mengganti small icon dari `R.mipmap.ic_launcher_round` ke vector drawable monokrom agar tampil rapi di Android 8–16.

### 2. Mode Diagnostik Aman (Debug Only)
- **`ShareLishDiagnostics.kt`:** ring buffer memori terbatas (300 entri) yang **hanya aktif** pada build debug (`BuildConfig.DEBUG == true`) dan sepenuhnya *no-op* pada build release.
- **`ShareLishDiagnosticSanitizer`:** menyamarkan IPv4/IPv6, port eksplisit, token/password/private key/nonce/signature/hmac, blok PEM, string hex panjang, base64 panjang, dan karakter kontrol.
- Terintegrasi ke `NsdDiscoveryManager`, `NsdServiceManager`, `TcpServerManager`, `TcpClientManager`, `DefaultTrustedPeersRepository`, `DefaultTransferRepository`, dan `ShareLishTransferService`.
- Kartu **Diagnostik Pengujian (Debug)** di `SettingsScreen.kt` (disembunyikan pada release build) menyediakan tombol **Ekspor Laporan** via `Intent.ACTION_SEND` (`text/plain`) dan **Bersihkan Log**.

### 3. Rencana & Checklist Pengujian Perangkat Fisik
- **[`PHYSICAL_DEVICE_TEST_PLAN.md`](PHYSICAL_DEVICE_TEST_PLAN.md):** matriks lengkap kategori A–F (Network Discovery, Connection & Security, File Transfer, Background & Lifecycle, Resume & Recovery, Storage & Reliability), persyaratan perangkat/jaringan, dan panduan ekspor laporan diagnostik.
- **[`PHYSICAL_DEVICE_TEST_RESULTS.md`](PHYSICAL_DEVICE_TEST_RESULTS.md):** memisahkan hasil automated tests, build, loopback, pengujian dua perangkat fisik (seluruhnya jujur berstatus **`NOT TESTED`** sampai diuji di HP nyata), dan daftar keterbatasan.

### 4. GitHub Actions CI & Verifikasi Akhir (Tahap 5A)
- **`.github/workflows/android-ci.yml`:** menambahkan `android-actions/setup-android@v3`, trigger `workflow_dispatch`, unggah artefak laporan pengujian (`test-reports-debug`, `if: always()`), dan unggah artefak debug APK (`sharelish-debug-apk`). Belum dijalankan remote pada GitHub Actions dari container ini.
- **Build Debug (`compile_applet`):** Lulus tanpa error.
- **Unit Test, Robolectric & Loopback TCP/TLS:** **205 / 205 lulus** (`0` gagal, `0` error, `0` dilewati) di **32 kelas pengujian** via `./gradlew :app:testDebugUnitTest` (195 test Tahap 1–4D + 10 test baru `Stage5AReadinessAndDiagnosticsTest`).

---

## 13. Tahap 5B — Folder Transfer, Transfer Queue & Multi-file Management

### 1. Pemindaian Folder SAF & Manifest Tervalidasi
- **`FolderTransferModels.kt`:** mendefinisikan `FolderEntryType`, `FolderManifestEntry`, `FolderScanSummary`, `FolderTransferManifest`, `FolderPathValidator`, dan `FolderManifestCodec` (magic `SLFM`, v1, batas payload 1 MiB, menghapus `sourceRef` lokal saat diserialisasi ke jaringan).
- **Aturan validasi `FolderPathValidator`:** menolak path traversal (`..`/`.`), absolute path (`/`, `C:\`), segmen kosong, karakter kontrol/terlarang, nama/path terlalu panjang (`180`/`512`), kedalaman berlebih (`> 12`), entri berlebih (`> 2.000`), terlalu banyak file kecil (`> 1.500`), total ukuran berlebih (`> 50 GiB` atau `> 10 GiB/file`), duplikat path/ID, tabrakan normalisasi huruf besar/kecil, serta konflik file-vs-direktori.
- **`FolderScanner.kt` & `AndroidSafFolderScanner`:** memakai kueri cursor `DocumentsContract` langsung (tanpa broad storage permission), melewati `FLAG_VIRTUAL_DOCUMENT` dan symlink, mendeteksi siklus direktori, mempertahankan folder kosong, mencatat item tidak terbaca tanpa menghentikan seluruh pemindaian, menangani `SecurityException` sebagai `PermissionRevoked`, dan menyediakan `detectSourceChanges(...)` sebelum pengiriman.

### 2. Rekonstruksi Direktori & Engine Folder
- **`FolderReconstructor.kt`:** memvalidasi manifest secara independen di sisi penerima, menjaga containment canonical di dalam `destinationBaseDir`, membuat seluruh folder termasuk folder kosong, melakukan streaming SHA-256 + `fd.sync()` + commit atomik per file dengan dukungan `DuplicateFilePolicy` (`AUTO_RENAME`, `SKIP`, `OVERWRITE_EXPLICIT` dengan `.bak` rollback), mengisolasi kegagalan per file agar file terverifikasi lain tidak terhapus/rusak, serta membersihkan `.part` via `cleanupStagingForTransfer(...)`.
- **`FolderTransferEngine.kt` & `TransferProtocol.kt`:** menambahkan frame opsional `FOLDER_MANIFEST(28)` dan `FOLDER_RESUME_STATUS(29)` (dipecah per chunk agar `TransferProtocol.MAX_PAYLOAD_BYTES = 257 * 1024` tetap tidak diperbesar). Mendukung resume folder dengan melewati `entryId` yang sudah terverifikasi (pengirim memfilter ID hanya terhadap manifest valid) serta menolak perubahan file sumber sebelum pengiriman.

### 3. Antrean Transfer Persisten & State Machine
- **`TransferQueueModels.kt`:** status `QUEUED`, `PREPARING`, `WAITING_FOR_CONNECTION`, `WAITING_FOR_APPROVAL`, `TRANSFERRING`, `PAUSED`, `RESUMABLE`, `VERIFYING`, `COMPLETED`, `FAILED`, `CANCELLED` dengan `TransferQueueStateMachine` ketat. Progres (`progressPercent`) selalu dibatasi `<= 99%` hingga `COMPLETED`. Codec `SLQT` menggunakan trailer SHA-256 32 byte yang diverifikasi konstan via `MessageDigest.isEqual` (tanpa private key, token sesi, password, IP, atau port).
- **`TransferQueueStore.kt` & `backup_rules.xml` / `data_extraction_rules.xml`:** `DataStoreTransferQueueStore` (`sharelish_transfer_queue`) dan `InMemoryTransferQueueStore`, dikecualikan dari cloud backup & device-to-device transfer; snapshot korup dikarantina tanpa menebak status selesai.
- **`TransferQueueManager.kt`:** diserialisasi `Mutex`, memakai kebijakan `SingleActiveJobPolicy` (1 pekerjaan aktif pada satu waktu tanpa koneksi TLS paralel), `recoverInterruptedJobs()` jujur pasca *process death* (memulihkan ke `RESUMABLE` atau `FAILED`, tidak pernah `COMPLETED`), serta `onTrustRevokedForPeer` / `onAllTrustRevoked` terhubung ke `DefaultTrustedPeersRepository` melalui `AppContainer`.

### 4. Integrasi UI/UX
- **`TransferQueueScreen.kt` & `TransferQueueViewModel.kt`** pada rute `ShareLishRoutes.TRANSFER_QUEUE` (`transfer_queue`): filter status (`Semua`, `Aktif`, `Menunggu`, `Dapat Lanjut`, `Selesai`, `Gagal`), aksi nyata (**Jeda**, **Lanjutkan**, **Coba Lagi**, **Batalkan**, **Hapus** dengan dialog konfirmasi, dan **Hapus Selesai**), serta peringatan jujur bila snapshot antrean sebelumnya pulih dari korupsi.
- **`FolderSelectionCard.kt`** terpasang di `TransferScreen.kt` dengan `ActivityResultContracts.OpenDocumentTree()` + `takePersistableUriPermission(READ)`, ringkasan pra-kirim, tombol **Tambahkan ke Antrean**, dan pintasan **Lihat Antrean**.
- Pintasan **Antrean Transfer** aktif ditambahkan ke `HomeScreen.kt` (menampilkan jumlah aktif/menunggu secara real-time) dan `HistoryScreen.kt`.

### 5. Keterbatasan Provider SAF yang Diketahui
- Beberapa provider SAF pihak ketiga tidak selalu mengembalikan `COLUMN_SIZE` akurat atau menandai dokumen awan sebagai `FLAG_VIRTUAL_DOCUMENT` (yang dilewati secara aman).
- Pencabutan izin persistable atau penghapusan folder di luar ShareLish dideteksi dan dilaporkan jujur sebagai `PermissionRevoked` atau perubahan sumber.

### 6. Hasil Verifikasi Akhir (Tahap 5B)
- **Build Debug (`compile_applet`):** Lulus tanpa error.
- **Unit Test, Robolectric & Loopback TCP/TLS:** **224 / 224 lulus** (`0` gagal, `0` error, `0` dilewati) di **34 kelas pengujian** via `./gradlew :app:testDebugUnitTest`:
  - **205 test Tahap 1–5A** seluruhnya lulus tanpa regresi.
  - **10 test baru `FolderTransferAndManifestTest`:** pemindaian bersarang/kosong/Unicode, izin dicabut/unreadable/virtual, deteksi perubahan sumber, penolakan traversal/absolute/duplikat/collision/type-conflict, batas kedalaman/entri/file kecil/hash, codec `SLFM` tanpa `sourceRef`, rekonstruksi/konflik/SHA mismatch/rollback, transfer folder **mutual TLS loopback** + resume melewati file terverifikasi (serta mengabaikan `entryId` palsu), pembersihan staging selektif, dan penolakan mutasi sumber sebelum kirim.
  - **9 test baru `TransferQueueManagerTest`:** scheduler FIFO `SingleActiveJobPolicy`, validasi state machine, batas progres `<= 99%`, aksi jeda/lanjut/batal/coba lagi/hapus/clearCompleted, codec `SLQT` + deteksi korupsi SHA-256, pemulihan pasca *process death*, pencabutan trust per-peer & massal, stress test enqueue konkuren (40 coroutine), dan audit privasi snapshot.

---

## 14. Tahap 6A + 6B — Final UI/UX Refinement & GitHub APK Build

### 1. Penyempurnaan UI/UX & Keterbacaan (6A)
- **Tipografi & kontras (`ui/theme/Type.kt`, `ui/theme/Color.kt`):**
  - `bodyLarge` dinaikkan ke `16.sp` (`lineHeight 23.sp`), `headlineMedium` ke `24.sp` (`30.sp`), `titleLarge` ke `20.sp` (`26.sp`), `bodySmall` ke `13.sp` (`19.sp`), `labelMedium` ke `13.sp`, dan `labelSmall` ke `12.sp`.
  - Kontras teks sekunder diperkuat (`ShareLishInkMuted = 0xFF445F70`, `ShareLishDarkTextMuted = 0xFFB0CAD8`) dengan tetap mempertahankan palet merek (`#0095D9`, putih, `#EAF6FC`, `#183344`), **Plus Jakarta Sans**, **Material 3**, Light Mode, dan Dark Mode.
- **Kejelasan navigasi & salinan layar (`res/values/strings.xml`, `DevicesScreen.kt`, `metadata.json`):**
  - Membersihkan label tahap pengembangan lama (`Tahap 1/2A/3A/3B/3C/4B`) yang masih tampil di badge Beranda, Kirim, Terima, Perangkat, Riwayat kosong, dan Pengaturan.
  - Memperbarui status daftar kesiapan di `DevicesScreen.kt` sehingga fitur transfer folder, antrean, resume, dan latar belakang tampil aktif (`Siap`).
- **Ikon & layar kecil (`HomeScreen.kt`, `SettingsScreen.kt`):**
  - Mengganti ikon `Send` dan `CallReceived` menjadi varian `Icons.AutoMirrored.Rounded.*`.
  - Menambahkan `maxLines = 1` dan `TextOverflow.Ellipsis` pada tombol **Ekspor Laporan** di kartu diagnostik Debug agar aman pada layar kecil dan ukuran font diperbesar.

### 2. Audit Konfigurasi & GitHub Actions APK Build (6B)
- **Toolchain terverifikasi kompatibel:** Gradle `9.3.1`, AGP `9.1.1`, Kotlin `2.4.21`, JDK `17`, `compileSdk = 37`, `targetSdk = 36`, `minSdk = 26`, `applicationId = com.aistudio.sharelish.xkqrvm`, `versionName = 1.0.0`, `versionCode = 1`.
- **Perbaikan kritis CI (`.github/workflows/android-ci.yml`):**
  - Karena `debug.keystore` diabaikan `.gitignore` sementara `app/build.gradle.kts` (`signingConfigs.debugConfig`) mengarah ke `${rootDir}/debug.keystore`, ditambahkan langkah `Restore Debug Keystore for CI Build` yang mendekode `debug.keystore.base64` (telah diverifikasi identik byte-per-byte dengan `debug.keystore`, tanpa rahasia repo).
  - Menambahkan `chmod +x gradlew` dan langkah `Verify Debug APK` (`test -s`, `ls -lh`, `sha256sum`) sebelum unggah artefak `sharelish-debug-apk` dan `test-reports-debug`.
- **Hasil Verifikasi Lokal (Tahap 6A + 6B):**
  - `./gradlew :app:testDebugUnitTest`: **224 / 224 lulus** (`0` gagal, `0` error, `0` dilewati) di **34 kelas pengujian**.
  - `./gradlew :app:assembleDebug`: **BUILD SUCCESSFUL** — `app/build/outputs/apk/debug/app-debug.apk` (22 MB, SHA-256 `961affbf7677d4d4723c4ab0f7fda91e78e73ac13c5a1c9e97fe0ef06da606ec`).
  - Seluruh keamanan (mutual TLS, certificate pinning, SAS 6 digit, HMAC, `TrustedPeerStore`, resume, folder transfer, antrean, dan diagnostik Debug) tetap utuh tanpa perubahan.

---

## 15. Batasan Ruang Lingkup Saat Ini
- Eksekusi remote workflow **GitHub Actions** belum dijalankan langsung dari container lokal ini, namun seluruh langkah Gradle dan pemulihan keystore telah diaudit dan diverifikasi lokal.
- Pengujian 2 perangkat Android fisik belum dijalankan di lingkungan build cloud (tidak tersedia emulator/ADB/perangkat fisik). Seluruh kasus uji fisik di `PHYSICAL_DEVICE_TEST_RESULTS.md` berstatus **`NOT TESTED`**.
- Pengujian loopback `127.0.0.1` dan Robolectric tidak menggantikan pengujian langsung pada perangkat Android fisik di jaringan Wi-Fi nyata (termasuk perilaku `NsdManager` multicast, `FUSE`/`MediaStore`, `fsync`, SAF pihak ketiga, dan *battery optimization* tiap vendor).
- Resume otomatis di latar belakang tanpa kedua perangkat terhubung kembali melalui sesi mutual TLS baru tidak didukung demi keamanan.
- Belum mencakup transfer paralel multi-socket TLS, kompresi file otomatis, maupun transfer melalui internet/cloud.


