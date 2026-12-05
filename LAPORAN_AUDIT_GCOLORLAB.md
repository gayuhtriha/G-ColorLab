# Laporan Audit Lengkap Arsitektur, Fisika Optik, Keamanan & Kepatuhan — G-ColorLab (v2 Universal Production)

**Tanggal Audit**: 5 Desember 2026  
**Nama Aplikasi**: `G-ColorLab`  
**Application ID**: `com.aistudio.gcolorlab.rxmvtq` (Namespace: `com.example`)  
**Platform & Runtime**: Android Native (Kotlin + Jetpack Compose Material 3 + OpenGL ES 3.0 Offscreen + Room v2 + CameraX/Camera2Interop + Firebase AI Logic)  
**Rentang Kompatibilitas Android**: `minSdk = 24` (Android 7.0 Nougat) hingga `targetSdk = 36` (`compileSdk = 36.1`)  
**Status Kompilasi & Pengujian**: **LULUS 100%** (`compile_applet` Debug APK bersih tanpa *warning* & 8/8 Pengujian Unit Deterministik JVM lulus)

---

## 1. Ringkasan Eksekutif

**G-ColorLab** adalah studio sains warna berbasis fisika optik (*Universal Optical Physics Color Science Studio*) dan kamera *rangefinder* terintegrasi yang mempelajari karakteristik pemrosesan sensor kamera smartphone pengguna (*Source Sensor DNA*) secara mandiri dan kumulatif seumur hidup, menetralkan artefak komputasionalnya, lalu memetakannya secara presisi ke tanda tangan optik, emulsi, dan mikro-tekstur kamera **Leica**, **Ricoh GR**, **Fujifilm**, serta **Hasselblad** (*Target Camera DNA*).

Arsitektur tingkat produksi aplikasi berdiri di atas empat pilar utama:
1. **100% Universal Lintas-Vendor (*Zero-OEM Hardcoding*)**: Tidak ada satu baris pun logika `if-else` yang bergantung pada nama merek atau model ponsel tertentu. Seluruh adaptasi kapasitas memori, ukuran ubin GPU, ekstensi presisi *half-float* (`RGBA16F`), kapabilitas HAL kamera, sub-lensa optik vs *digital crop*, *Display P3*, dan *Ultra HDR Gainmap* ditentukan secara dinamis melalui *Runtime Capability Discovery*.
2. **Pemisahan Distilasi Pengetahuan AI dari Mesin Optik Lokal (*Zero-Expiry Offline Autonomy*)**: AI Gemini hanya digunakan untuk menyuling parameter matematis ke database lokal SQLite (**Room v2**) atau menyesuaikan cahaya adegan saat diminta. Seluruh pemrosesan piksel beresolusi penuh dijalankan 100% secara lokal di perangkat (GPU OpenGL ES 3.0 / CPU Multi-Thread), sehingga aplikasi bekerja abadi tanpa kedaluwarsa meski luring (*offline*).
3. **Privasi Sampel Murni (*Zero Photo Retention*)**: Foto sampel kalibrasi dari galeri tidak pernah disalin atau disimpan di dalam database aplikasi; pikselnya hanya dianalisis sesaat di memori kerja (RAM) untuk mengekstrak angka distribusi optik lalu segera dibebaskan (`Bitmap.recycle()`).
4. **Kepatuhan Penuh Google Play & Keamanan Berlapis**: Tanpa izin baca penyimpanan luas (*Zero Storage Permission* via *Android Photo Picker*, `MediaStore`, dan `SAF`), tanpa kunci API tertanam di klien (dilindungi *Firebase App Check*), kueri SQL berparameter penuh, serta sanitasi ketat pada impor brankas portabel `.gclab`.

---

## 2. Inventaris Lengkap Arsitektur & Modul Kode Sumber (31 Berkas Ditinjau)

Aplikasi menerapkan arsitektur **Clean MVVM + Repository + Dual-Backend Compute Engine** yang terorganisasi ke dalam **23 berkas Kotlin utama**, **1 berkas pengujian unit deterministik**, dan **7 berkas konfigurasi/manifes/sumber daya**:

| Lapisan | Berkas Sumber | Tanggung Jawab Utama & Mekanisme Teknis |
|---|---|---|
| **Inisialisasi, P3 & Navigasi Adaptif** | `app/src/main/java/com/example/MainActivity.kt` | Menginisialisasi `configureAppCheck` sebelum `setContent`, mengaktifkan `COLOR_MODE_WIDE_COLOR_GAMUT` secara dinamis pada layar *Display P3* (`API 26+`), `enableEdgeToEdge()`, `BackHandler`, dan tata letak adaptif (`NavigationBar` untuk ponsel & `NavigationRail` untuk tablet `>= 680.dp`). |
| **Attestasi Keamanan AI** | `app/src/main/java/com/example/firebase/AppCheckHelper.kt` | Mengelola attestasi aplikasi ke backend Firebase AI Logic (`DebugAppCheckProviderFactory` dengan penyimpanan `.commit()` sinkron pada mode debug; `RecaptchaAppCheckProviderFactory` pada mode rilis). |
| **Penemu Kapabilitas Perangkat** | `app/src/main/java/com/example/engine/DeviceCapabilityResolver.kt` | Memeriksa RAM bebas (`ActivityManager.MemoryInfo`), batas tekstur GPU (`GL_MAX_TEXTURE_SIZE`), dukungan OpenGL ES 3.0 & `RGBA16F` melalui *offscreen Pbuffer probe*, dukungan *Wide Color Gamut P3*, dan menetapkan `ComputeTier` serta faktor skala spasial `diagScale`. |
| **Ekstraktor Ultra HDR Gainmap** | `app/src/main/java/com/example/engine/UltraHdrGainmapHelper.kt` | Mengisolasi pembacaan dan pelestarian `Bitmap.hasGainmap()` (`@RequiresApi(34)`) untuk ekstraksi energi cahaya spekular sejati pada Android 14+, dipasangkan dengan *SDR Local-Contrast Specular Gate* universal untuk `API 24–33`. |
| **Mesin GPU Tiled OpenGL ES 3.0** | `app/src/main/java/com/example/engine/GpuTiledOpticalRenderer.kt` | Mengeksekusi ke-6 tahap fisika optik pada konteks *Offscreen EGL14 Pbuffer* menggunakan pipeline *4-Pass Fragment Shader* berbasis ubin bertumpuk (*overlap-tiled*) dengan presisi `GL_RGBA16F` / `GL_RGBA8` dan pembersihan sumber daya deterministik di blok `finally`. |
| **Mesin Fisika Optik 6-Lapis & CPU Tiled** | `app/src/main/java/com/example/engine/SixStageOpticalEngine.kt` | Menyusun parameter optik ter-resolusi (`ResolvedOpticalParams`), mengarahkan eksekusi ke GPU Tiled dengan *fallback* otomatis ke eksekutor CPU Multi-Thread berbasis ubin yang identik secara matematis, serta merender *Exhibition Optical Frame* opsional. |
| **Analis Oklab 12-Pita & Kalibrasi Mandiri ISP** | `app/src/main/java/com/example/engine/OklabAndStatsAnalyzer.kt` | Konversi `sRGB <-> Linear RGB <-> Oklab`, partisi kesatuan cosinus 12-pita (`30°`), *3D Oklab Skin Ellipsoid Gate*, *Halo-Selective De-Sharpening*, serta ekstraksi metrik fisik ISP (`haloOvershootIndex`, `microVarianceDeficit`, `skinBiasDeltaL`, `skinBiasDeltaChroma`). |
| **Model Domain Optik** | `app/src/main/java/com/example/model/OpticalModels.kt` | Struktur domain murni: 4 kategori `SubLensCategory` (termasuk `INSENSOR_CROP_2X` vs `OPTICAL_TELEPHOTO`), `BandHslShift` 12-pita dengan interpolasi cosinus melingkar otomatis dari profil 6-pita lama, `ExifInspectionResult`, dan `ImageOpticalStats`. |
| **Database Room v2 & Migrasi** | `app/src/main/java/com/example/data/Entities.kt`<br>`GColorLabDao.kt`<br>`GColorLabDatabase.kt` | Menyimpan 4 tabel SQLite lokal dengan skema versi 2 dan migrasi non-destruktif `MIGRATION_1_2` yang menjaga seluruh histori kalibrasi, resep kustom, dan preferensi rasa pengguna tetap utuh. |
| **Katalog DNA Kamera Terkurasi** | `app/src/main/java/com/example/data/CuratedCameraProfiles.kt` | Menyediakan 12 profil referensi 12-pita untuk **Leica** (M11 Classic, Summilux Warmth, Monochrom XI), **Ricoh GR** (Positive Film, Negative Film, Hi-Contrast B&W), **Fujifilm** (Classic Neg, Classic Chrome, Nostalgic Neg, Acros), dan **Hasselblad** (HNCS Natural 16-Bit, XPan Cine). |
| **Router Lensa EXIF, P3 & Brankas `.gclab`** | `app/src/main/java/com/example/data/ExifAndVaultManager.kt` | Klasifikasi matematis sub-lensa lintas-vendor, dekode orientasi + pelestarian *Gainmap* & *Display P3*, penyimpanan **JPEG 100%** ke `MediaStore` dengan penyalinan kembali tag EXIF fotografi lengkap, serta serialisasi brankas `.gclab`. |
| **Repositori Pembelajaran & De-Biasing** | `app/src/main/java/com/example/data/GColorLabRepository.kt` | Penggabungan kumulatif *Source Sensor DNA* 12-pita, pembelajaran referensi kamera *Scene-Normalized* ($\lambda \in [0.30, 0.45]$), adaptasi *Personal Signature Taste* (EMA $\alpha = 0.22$), dan pemulihan aman `.gclab` v1/v2. |
| **Layanan AI Multimodal & Generatif** | `app/src/main/java/com/example/ai/OpticalAiService.kt` | Integrasi `Firebase.ai` ber-skema JSON terstruktur untuk distilasi ISP mandiri, referensi kamera bebas bias cahaya, dan penyesuaian adegan (`gemini-4-hydrogen` + *failover* `gemini-3.5-flash-lite`), serta sintesis opsional `gemini-nano-banana-2.1`. |
| **Manajemen State & Ekspor Resolusi Penuh** | `app/src/main/java/com/example/viewmodel/GColorLabViewModel.kt` | Mengelola `StateFlow` aplikasi, penemuan kapabilitas perangkat saat inisialisasi, kalibrasi kelompok sampel multi-kamera, jepretan langsung 1-pipeline, dan ekspor Master beresolusi penuh sesuai `ComputeTier` (`3264px` / `4800px` / `8192px`). |
| **Antarmuka Pengguna & Kamera Aman** | `ui/theme/{Color,Type,Theme}.kt`<br>`ui/screens/{StudioHub,DnaLab,LockedIspCamera,DarkroomEditor}Screen.kt` | Desain *Rangefinder Matte Obsidian*, introspeksi dinamis `CameraCharacteristics` sebelum menyuntikkan opsi `Camera2Interop` agar aman di perangkat `LEGACY`/`LIMITED`, *Before/After Split Loupe*, histogram RGB langsung, dan kelengkapan `Modifier.testTag(...)`. |

---

## 3. Audit Kompatibilitas Universal Perangkat Keras (`API 24–36`)

### 3.1 Sistem 3-Tier Komputasi & Ekspor Resolusi Penuh (`DeviceCapabilityResolver.kt`)
Aplikasi menggantikan batas statis lama (`2560px`) dengan penentuan tier otomatis saat *runtime* berdasarkan RAM bebas nyata, batas tekstur GPU, dan dukungan buffer *half-float*:

| Tier Komputasi | Syarat Kapabilitas Runtime | Ukuran Ubin & Overlap | Presisi Buffer | Batas Sisi Ekspor Master |
|---|---|---|---|---|
| **`HIGH_FLAGSHIP`** | RAM bebas `>= 2500 MB`, GLES 3.0 + `FP16`, `GL_MAX_TEXTURE_SIZE >= 8192` | `2048 × 2048 px` (overlap `64 px`) | `RGBA16F` (16-bit float) | **`8192 px`** (~50 MP asli) |
| **`BALANCED_MID`** | RAM bebas `>= 1200 MB`, GLES 3.0 + `FP16`, `GL_MAX_TEXTURE_SIZE >= 4096` | `1024 × 1024 px` (overlap `48 px`) | `RGBA16F` (16-bit float) | **`4800 px`** (~16 MP) |
| **`COMPACT_LEGACY`** | RAM bebas `< 1200 MB` atau perangkat tanpa `FP16` (`API 24+`) | `1024 × 1024 px` (overlap `32 px`) | `RGBA8` + *Triangular Dither* | **`3264 px`** (~8 MP aman OOM) |

### 3.2 Pemrosesan Ubin Bertumpuk Tanpa Garis Sambungan & *Resolution-Invariant Scaling*
- **Bebas Garis Sambungan (*Zero Tile Seam*)**: Baik jalur GPU (`GpuTiledOpticalRenderer`) maupun jalur *fallback* CPU Multi-Thread (`SixStageOpticalEngine.processBitmapCpuTiled`) memproses setiap ubin beserta margin *overlap* (`32–64 px` atau radius konvolusi terbesar + `4 px`), lalu memotong hanya bagian inti ubin (`coreX0..coreW`, `coreY0..coreH`). Hal ini menjamin *pyramid blur* MTF dan pendaran *halation* menyambung 100% mulus tanpa artefak batas ubin dan tanpa lonjakan memori (*OutOfMemoryError*).
- **Konsistensi Pratinjau vs Master (*Resolution-Invariant Spatial Scaling*)**: Seluruh radius spasial (`rFine`, `rMed`, `rHalation`, `rNeighbor4`, pelunakan sudut MTF, dan frekuensi spasial butiran X-Trans/CMOS) dikalikan secara proporsional dengan `diagScale = hypot(width, height) / 4000f`, sehingga karakter *3D Optical Pop* dan ukuran butiran film pada pratinjau layar identik dengan foto Master 50MP.

---

## 4. Audit Mesin Fisika Optik 6-Lapis & Sains Warna v2

1. **Tahap 1 — Dekompresi Linear & Router 4 Sub-Lensa Lintas-Vendor**:
   - Mengonversi piksel ke ruang cahaya linear dan menetralkan bias *White Balance* sensor, pencahayaan, serta sub-lensa.
   - `ExifAndVaultManager.classifySubLens()` membedakan secara matematis antara **`INSENSOR_CROP_2X`** (zoom potongan tengah sensor utama pada rentang ekuivalen `42–65mm` yang memiliki rasio fokus fisik/bukaan identik dengan sensor 1x) dan **`OPTICAL_TELEPHOTO`** (modul lensa telefoto optik sejati), di samping **`ULTRA_WIDE`** dan **`MAIN_WIDE`**.
2. **Tahap 2 — *Halo-Selective De-Sharpening* & *3D Optical Pop***:
   - Menggunakan metrik `haloOvershootIndex` untuk meredam secara selektif lonjakan *overshoot/undershoot ringing halo* 1–2px yang melampaui selubung ekstremum lokal radius 4px, sembari menjaga detail mikro-tekstur asli beramplitudo rendah (bulu mata, pori kulit, serat kain) tetap tajam tanpa efek buram plastik. Pada lensa `ULTRA_WIDE` beresolusi `<= 10.2 MP`, redaman frekuensi tinggi diturunkan otomatis (`0.45x`) agar ketajaman sudut lebar tetap terjaga.
3. **Tahap 3 — Vinyet Lensa $\cos^4(\theta)$ Adaptif Crop & *Dual-Path Specular Halation***:
   - Saat memproses foto `INSENSOR_CROP_2X`, skala radial vinyet pra-kurva disesuaikan otomatis (`radialCropScale = 0.5f`) karena pinggiran optik lensa fisik sudah terpotong di tengah sensor.
   - Pada Android 14+ (`API 34+`) dengan foto Ultra HDR, pendaran *Red-Layer Emulsion Halation* dipicu oleh puncak energi `Gainmap` (`hdrLum > 1.05`). Pada foto SDR standar atau `API 24–33`, digunakan *SDR Local-Contrast Specular Gate* (`linearLum > 0.85` **dan** `linearLum - localMedBlurLum > 0.10`) sehingga baju pengantin putih atau awan terang tidak bocor memerah, dan pendaran hanya muncul di sekitar sumber cahaya spekular sejati.
4. **Tahap 4 — Transfer Oklab & *12-Band Cosine Spectral Cross-Talk***:
   - Meningkatkan resolusi spektral dari 6 pita menjadi **12 pita cosinus berjarak `30°`** (`0°, 30°, 60°, ..., 330°`) di ruang Oklch yang membentuk *Mathematical Partition of Unity* eksak (`jumlah bobot == 1.0000` di setiap sudut rona). Pemisahan ini mengisolasi **Merah Vermilion Leica (`~28°`, pita `30°`)** dan **Kuning Amber (`~75°`, pita `90°`)** secara bersih tanpa menggeser **Koridor Kulit Manusia (`~48°–58°`, pita `60°`)**.
5. **Tahap 5 — *3D Oklab Skin Ellipsoid Gate*, Netralisasi Beauty-ISP & *Soft-Knee Film Shoulder***:
   - Menggantikan gerbang rona 1D lama dengan **Elipsoid 3D Oklab** (`L ∈ [0.26..0.88]`, `C ∈ [0.022..0.145]`, `Δh <= 22°` di sekitar `52°` dengan *smoothstep*), mengunci kulit terang, sawo matang, maupun gelap secara presisi sembari menolak tembok bata merah, kayu gelap, dan oranye neon (`bobot = 0.0`). Juga menetralkan bias pemutihan/saturasi kulit buatan ISP (`skinBiasDeltaL` & `skinBiasDeltaChroma`) sebelum kurva *Soft-Knee Highlight Shoulder*.
6. **Tahap 6 — Rekonstruksi Mikro-Tekstur Anti-Plastik, *Display P3* & Pelestarian EXIF**:
   - Mengompensasi penghalusan *denoising* seperti cat air menggunakan `microVarianceDeficit` saat mensintesis butiran organik (`FUJI_XTRANS_6X6`, `LEICA_FINE_CMOS`, `RICOH_SLIDE_GRIT`, `HASSELBLAD_PURE_16BIT`), mempertahankan ruang warna `ColorSpace.Named.DISPLAY_P3` pada perangkat yang mendukung (`API 26+`), serta menyalin kembali metadata fotografi asli (`DateTimeOriginal`, `Make`, `Model`, `FNumber`, `ExposureTime`, `ISOSpeedRatings`, `FocalLength`, `FocalLengthIn35mmFilm`) ke berkas JPEG 100%.

---

## 5. Audit Kamera Terkunci, Pembelajaran Seumur Hidup & Ketahanan AI

- **Keamanan Perangkat `LEGACY / LIMITED` (`LockedIspCameraScreen.kt`)**: Fungsi `introspectSafeIspLockConfig()` memeriksa `CameraCharacteristics` (`INFO_SUPPORTED_HARDWARE_LEVEL`, `EDGE_AVAILABLE_EDGE_MODES`, `NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES`, `COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES`) sebelum menyuntikkan parameter `Camera2Interop`, mencegah kegagalan inisialisasi sesi kamera pada ponsel kelas menengah-bawah.
- **Pembelajaran Referensi Bebas Bias Cahaya (*Scene-Normalized Target Learning*)**: `GColorLabRepository.regularizeTargetDistribution()` menerapkan regularisasi Oklab ($\lambda \in [0.30, 0.45]$) terhadap jangkar pencahayaan siang hari dan meredam bias iluminasi global agar sampel referensi malam/lampu kuning tidak merusak *White Balance* foto siang hari.
- **Migrasi Room v2 & Kompatibilitas `.gclab` v1**: `MIGRATION_1_2` menambahkan 5 kolom metrik optik baru secara non-destruktif; berkas cadangan `.gclab` versi lama (`gcolorlab_vault_v1` 6-pita) tetap dapat dipulihkan 100% dan ditingkatkan otomatis ke 12-pita melalui interpolasi cosinus melingkar.
- **Ketahanan Model AI (`OpticalAiService.kt`)**: Menggunakan `gemini-4-hydrogen` (`ThinkingLevel.LOW`, batas waktu 25 detik) dengan *failover* otomatis ke `gemini-3.5-flash-lite` (`ThinkingLevel.MINIMAL`, batas waktu 35 detik) untuk gangguan transien (`429/503/504`/timeout), serta `gemini-nano-banana-2.1` (batas waktu 60 detik) untuk sintesis film opsional dengan pelaporan status yang jujur dan transparan.

---

## 6. Audit Kepatuhan Kebijakan Google Play & Aksesibilitas

| Aspek Kebijakan & Kualitas | Implementasi Terverifikasi | Status |
|---|---|---|
| **Zero-Storage-Permission Media Flow** | Tidak mendeklarasikan `READ_EXTERNAL_STORAGE`, `WRITE_EXTERNAL_STORAGE`, `READ_MEDIA_IMAGES`, maupun `ACCESS_MEDIA_LOCATION`. Menggunakan *Android Photo Picker* (`PickVisualMedia`), `MediaStore` (`Pictures/G-ColorLab`), dan `SAF` (`CreateDocument` / `OpenDocument`). | **Patuh Penuh** |
| **Izin Perangkat Keras Minimum** | Hanya mendeklarasikan `INTERNET`, `ACCESS_NETWORK_STATE`, dan `CAMERA` (`android:required="false"` pada fitur perangkat keras kamera agar tetap kompatibel di tablet/perangkat tanpa kamera belakang). | **Patuh Penuh** |
| **Integritas Sistem & Metadata** | Bebas dari pemuatan kode dinamis (*Dynamic Code Loading*), nama aplikasi `G-ColorLab` konsisten di `metadata.json`, `settings.gradle.kts`, dan `strings.xml` (`<= 30` karakter, bebas promosi berlebihan), serta memiliki *Adaptive Launcher Icon* khusus. | **Patuh Penuh** |
| **Aksesibilitas, Edge-to-Edge & TestTag** | Mendukung `enableEdgeToEdge()`, `WindowInsets.safeDrawing`, ukuran sentuh minimum `48.dp`, `contentDescription` aksesibel, dan seluruh `Modifier.testTag(...)` tetap utuh. | **Patuh Penuh** |
| **Optimasi Dependensi APK** | Seluruh pustaka template yang tidak digunakan tetap dikomentari di `app/build.gradle.kts` untuk menjaga ukuran APK tetap ramping. | **Patuh Penuh** |

---

# Security Summary

**Reviewed Files**: 31  
**Issues Resolved**: 1

### Issues Resolved
| Area | File | Line | What Was Happening | Impact | Status | How It Was Fixed |
|---|---|---|---|---|---|---|
| Sanitasi JSON Bersarang pada Impor Brankas `.gclab` | `app/src/main/java/com/example/data/GColorLabRepository.kt` & `app/src/main/java/com/example/engine/SixStageOpticalEngine.kt` | 544, 192 | Saat memulihkan berkas `.gclab` eksternal, string JSON bersarang `lensOffsetsJson` dan `lightingBucketsJson` hanya dipotong panjang karakternya tanpa memagari nilai desimal internal (`wbTemp`, `wbTint`, `chromaScale`, `wbAdjust`, `shadowComp`), sehingga angka ekstrem atau `Infinity`/`NaN` dapat merusak perhitungan gain warna di mesin optik. | Medium | Fixed | Menambahkan fungsi `sanitizeLensOffsetsJson` dan `sanitizeLightingBucketsJson` pada proses impor `.gclab` untuk memvalidasi kunci kategori resmi dan memagari setiap angka dengan `clampVaultFloat`, ditambah pemagaran lapis kedua di `SixStageOpticalEngine.resolveOpticalParams`. |

### Safeguards Verified
| Area | File | How It's Protected |
|---|---|---|
| Otentikasi AI Tanpa Kunci Klien | `app/src/main/java/com/example/firebase/AppCheckHelper.kt` & `.env.example` | Tidak ada kunci API atau kredensial rahasia di dalam kode sumber maupun `.env.example`; seluruh permintaan ke layanan AI diverifikasi melalui Firebase App Check (`DebugAppCheckProviderFactory` dengan `.commit()` sinkron untuk debug dan `RecaptchaAppCheckProviderFactory` untuk rilis). |
| Kueri Database Berparameter & Migrasi Aman | `app/src/main/java/com/example/data/GColorLabDao.kt` & `GColorLabDatabase.kt` | Seluruh operasi baca/tulis database menggunakan kueri Room berparameter terikat (`:signatureKey`, `:id`, `:activeId`) yang dikompilasi oleh KSP, serta pernyataan DDL statis tanpa input pengguna pada `MIGRATION_1_2`. |
| Batas Ukuran, Jumlah Item & Proteksi Profil Pabrik `.gclab` | `app/src/main/java/com/example/viewmodel/GColorLabViewModel.kt` & `GColorLabRepository.kt` | Pembacaan *stream* berkas `.gclab` dibatasi keras maksimum `2 MB` (`8192` byte per blok), jumlah item dibatasi `MAX_VAULT_ARRAY_ITEMS = 200`, seluruh nilai desimal utama divalidasi dengan `clampVaultFloat`, dan ID profil bawaan pabrik dikunci agar atribut `isBuiltIn` tidak dapat ditimpa. |
| Konfinemen Jalur Berkas Ekspor & Pembersihan Memori GPU | `app/src/main/java/com/example/data/ExifAndVaultManager.kt` & `GpuTiledOpticalRenderer.kt` | Nama berkas ekspor dibersihkan secara alfanumerik dan diverifikasi berada di dalam `context.cacheDir.canonicalFile` dengan pemeriksaan batas pemisah direktori sebelum disalin ke `MediaStore` dan dihapus; tekstur, FBO, shader, dan permukaan `EGL14` selalu dihancurkan di blok `finally`. |
| Skema Terstruktur & Pagar Respon AI | `app/src/main/java/com/example/ai/OpticalAiService.kt` | Resolusi gambar diperkecil (`640px–1024px`) sebelum dikirim ke model, respons JSON dikunci dengan `Schema.obj(...)`, dan setiap nilai keluaran model dipagari ulang ke rentang fisika yang aman sebelum digunakan. |

## PoC Verification

### Sanitasi Nilai Numerik Bersarang pada Impor Brankas `.gclab`

#### Summary
| Field | Value |
|---|---|
| Issue Type | Untrusted Nested JSON Numeric Deserialization |
| Impact | Medium |
| Affected File | `app/src/main/java/com/example/data/GColorLabRepository.kt:544` & `app/src/main/java/com/example/engine/SixStageOpticalEngine.kt:192` |
| Test Scenario | Mengimpor berkas `.gclab` dengan payload `sources[0].lensOffsetsJson = "{\"MAIN_WIDE\":{\"wbTemp\":1e309,\"chromaScale\":-999.0},\"INJECTED_KEY\":{\"wbTemp\":999}}"` |

#### How It Was Fixed
Menambahkan sanitasi struktural `sanitizeLensOffsetsJson` dan `sanitizeLightingBucketsJson` saat impor `.gclab` yang hanya membangun ulang kunci enum sub-lensa dan pencahayaan yang sah serta memagari setiap angka melalui `clampVaultFloat` (menolak `NaN`/`Infinity` ke nilai *fallback* aman), diperkuat dengan validasi `clampVaultFloat` saat pembacaan di `SixStageOpticalEngine.resolveOpticalParams`.

#### Step-by-Step Trace
| Step | What Happens in the Code | Outcome |
|---|---|---|
| 1 | Berkas `.gclab` eksternal dibaca di `GColorLabViewModel.importGclabVaultFromUri` (lolos batas ukuran `<= 2 MB`) lalu diteruskan ke `GColorLabRepository.restoreVaultJson` | JSON masuk ke pemrosesan entitas sumber |
| 2 | String `lensOffsetsJson` diproses oleh `sanitizeLensOffsetsJson` di `GColorLabRepository.kt:544,724` | Kunci asing `INJECTED_KEY` dibuang; `1e309` (`Infinity`) dikembalikan ke nilai aman `0.0f`; `-999.0` dipagari menjadi `0.75f` |
| 3 | Saat perenderan foto, `SixStageOpticalEngine.kt:192-203` membaca nilai dengan pagar lapis kedua `clampVaultFloat` | Gain saluran RGB tetap berada di rentang sehat `[0.65f..1.45f]` tanpa nilai `NaN` |
| 4 | Hasil akhir penyimpanan database & eksekusi shader GPU/CPU | **Handled Safely** |

#### Conclusion
**Fix Verified** - Seluruh parameter numerik bersarang di dalam berkas cadangan `.gclab` kini disanitasi pada waktu impor sekaligus dipagari ulang pada waktu perenderan sehingga tidak dapat menyebabkan nilai `NaN` atau kerusakan warna pada mesin optik.

---

## 7. Hasil Verifikasi Kompilasi & 8 Pengujian Unit Deterministik (`ExampleUnitTest.kt`)

1. **`compile_applet` (Kompilasi Penuh Android APK)**: **BERHASIL** tanpa kesalahan dan tanpa peringatan kompilator (*zero warnings*), termasuk pemrosesan simbol KSP Room v2 (`GColorLabDatabase_Impl` & `GColorLabDao_Impl`) serta penautan shader OpenGL ES 3.0 dan API Android 14+ `Gainmap`.
2. **`gradle :app:testDebugUnitTest --tests "com.example.ExampleUnitTest"` (8/8 LULUS)**:
   - `oklab perceptual conversion roundtrip is accurate`: Memverifikasi akurasi transformasi bolak-balik `Linear RGB <-> Oklab` (`error < 0.002`).
   - `spectral 12-band weights sum to unity across hue circle`: Memverifikasi jumlah ke-12 bobot pita cosinus selalu `1.0000` di seluruh lingkaran `0°–360°`, serta memisahkan merah vermilion (`28°`) dari kulit manusia (`54°`) dan kuning amber (`90°`).
   - `oklab 3d skin ellipsoid locks human skin tones while rejecting brick wood and neon orange`: Memverifikasi elipsoid 3D Oklab mengunci warna kulit terang, sawo matang, dan gelap sekaligus menolak bata merah, kayu gelap, oranye neon, dan kemeja putih (`0.0`).
   - `halo selective desharpening attenuates ringing overshoot while preserving micro texture`: Memverifikasi peredaman `> 80%` lonjakan *ringing halo* tepi kontras tinggi tanpa mengaburkan mikro-tekstur asli beramplitudo rendah, sekaligus memverifikasi *SDR Local-Contrast Halation Gate*.
   - `resolution invariant scaling keeps spatial radii proportional across preview and full export`: Memverifikasi rasio radius spasial tetap proporsional (`5.0x` eksak antara pratinjau `1200×800` dan ekspor Master 24MP `6000×4000`).
   - `exif lens router distinguishes optical telephoto from in-sensor 2x crop across brands`: Memverifikasi pemisahan matematis antara `ULTRA_WIDE`, `MAIN_WIDE`, `INSENSOR_CROP_2X` (`radialVignetteCropScale = 0.5f`), dan `OPTICAL_TELEPHOTO`.
   - `device capability resolver assigns expected compute tiers across low mid and flagship specs`: Memverifikasi penetapan otomatis tier `HIGH_FLAGSHIP` (`8192px`), `BALANCED_MID` (`4800px`), dan `COMPACT_LEGACY` (`3264px`).
   - `vault v1 backward compatibility and clamping remain intact`: Memverifikasi peningkatan otomatis profil 6-pita `gcolorlab_vault_v1` ke 12-pita, pemetaan kunci `TELEPHOTO` lama, penolakan `NaN`/`Infinity`, serta regularisasi referensi kamera bebas bias cahaya ($\lambda = 0.38$).
