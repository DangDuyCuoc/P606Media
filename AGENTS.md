# AGENTS.md — Hướng dẫn Kỹ thuật & Bàn giao cho AI Agent (`P6-06 Media`)

Tài liệu này giúp AI Agent (dù đang làm việc trên **Laptop** hay trên **Android `com.agy`**) nắm ngay toàn bộ kiến trúc, quy ước thiết kế, cách build và các lưu ý quan trọng của dự án **P6-06 Media** mà không cần dò đoán lại từ đầu.

---

## 1. Thông tin định danh dự án
- **Tên ứng dụng:** `P6-06 Media`
- **Package ID:** `vn.p606.media` *(sạch hoàn toàn, không liên quan đến `vn.ubc.*`, `com.gathin.*`, hay `org.courville.nova`)*
- **Repo GitHub:** `https://github.com/DangDuyCuoc/P606Media` (nhánh `main`)
- **Phiên bản hiện tại:** `v1.4` (`versionCode = 5`, `minSdkVersion = 21`, `targetSdkVersion = 33`)
- **Ngôn ngữ & Stack:** 100% Pure Java (JDK 11 bytecode), không dùng Kotlin, không dùng JNI custom, không dùng Gradle daemon (build siêu nhanh bằng `aapt2` + `javac` + `d8` + `apksigner` qua `build-apk.sh`).
- **Thư viện bên thứ 3 (tải tự động từ Maven Central & Google Maven qua `scripts/fetch_deps.py`):**
  - `org.videolan.android:libvlc-all:3.6.0` (chứa `libvlc.so`, `libvlcjni.so`, `libc++_shared.so` cho cả `arm64-v8a` & `armeabi-v7a`, kèm `assets/hrtfs/` và `assets/lua/`)
  - `com.hierynomus:smbj:0.13.0` + `asn-one:0.6.0` + `mbassador:1.3.0` + `bcprov-jdk18on:1.77` + `slf4j-api` + `slf4j-nop`
  - `androidx.documentfile:documentfile:1.0.1` + `androidx.core:core:1.9.0` + `androidx.annotation:annotation:1.7.1`

---

## 2. Kiến trúc Module (`app/src/main/java/vn/p606/media/`)

| Module / File | Vai trò & Quy ước quan trọng |
| :--- | :--- |
| `MainActivity.java` | Màn hình chính Đen tuyền – Vàng kim (`#0A0D12` / `#FFD54F`). Header 1 dòng gồm nút `☰` (xổ `PopupMenu` chọn `Kho Phim (SMB)` / `USB / Bộ nhớ máy` / `Đĩa CD/DVD (USB)` / `Cài đặt Server SMB`), tiêu đề `P6-06 MEDIA`, nhãn nhóm **tĩnh** ở bên phải (KHÔNG bấm chọn), nút `↻`. Tự gom **Phim Bộ** thành 1 thẻ có badge vàng (`N tập`) + hộp thoại chọn tập. Tự tách **Video Clip** (`.noscrape`, Dolby Atmos, DTS, THX, Demo, Trailer, clip < 180MB) và tự trích khung hình giây thứ 4 (`extractSmbClipThumbnail`) nếu server chưa có `.jpg`. |
| `model/MediaItem.java` | Model thống nhất cho SMB / USB / Local; chứa `List<MediaItem> episodes` cho Phim Bộ và cờ `isClip`. |
| `smb/SmbSettings.java` | Lưu cấu hình SMB (`SharedPreferences("p606_media_smb_prefs")`). Preset mặc định: LAN `192.168.1.11`, Tailscale `100.91.45.7`, share `storage`, basePath `data\media`. |
| `smb/SmbHttpProxy.java` | Server HTTP nội bộ `127.0.0.1:<port>` có **random session token** (`?t=...`), hỗ trợ `GET`/`HEAD`, `Range: bytes=...` (`206 Partial Content`), và bộ đệm đọc trước `8 × 1 MB` (`ArrayBlockingQueue`). |
| `metadata/MetadataFetcher.java` | Ưu tiên **TMDB API v3 (`vi-VN`)** (`search/movie` & `search/tv` + chấm điểm khớp năm phát hành + retry rút ngắn cụm từ tiếng Việt), fallback sang poster dọc chính thức từ IMDb (`m.media-amazon.com/images/M/...`, lọc chặt `height > width`). **Tuyệt đối không dùng ảnh Wikipedia.** Cache tại `files/posters_v4/` và `p606_meta_cache_v4.json`. |
| `player/MediaPlayerActivity.java` | Trình phát LibVLC 3.6.0 hợp nhất 3 chế độ: `MODE_FILE` (SMB/USB/Local), `MODE_DISC_DVDNAV` (DVD Menu tương tác `dvdnav` + tự fallback sang `MODE_DISC_TITLE` khi gặp lỗi), `MODE_DISC_TITLE` (DVD/VCD trực tiếp). Thanh điều khiển dưới **1 hàng duy nhất siêu gọn** (`-15`, `⏸`, `+15`, `🔊`, `CC`, `3D`/`ST`). Nút `3D` (HRTF) lưu bền vững trong `SharedPreferences("p606_media_player_prefs", "hrtf_enabled")`. |
| `disc/UsbScsiBridge.java` | Giao tiếp USB Mass Storage BOT (`0x50`) + SCSI/MMC thuần Java: `INQUIRY (0x12)`, `REQUEST SENSE (0x03)`, `TEST UNIT READY (0x00)`, `READ TOC (0x43)`, `READ CD 2352B (0xBE)`, `READ CAPACITY (0x25)`, `READ(10) 2048B (0x28)`, `EJECT/LOAD (0x1E, 0x1B)`, `GET EVENT/STATUS NOTIFICATION (0x4A)`. |
| `disc/DiscFsReader.java` | Đọc ISO9660/Joliet, UDF 1.02+, phân tích `VTS_XX_0.IFO` (PGC/Chapter/BCD duration), VCD `.DAT`, Data Media, tìm `menu.vob`, và ước lượng thời lượng qua MPEG SCR. |
| `disc/LocalDiscHttpServer.java` | HTTP `127.0.0.1` phục vụ `/disc.iso` (LRU 64×32KB = 2MB cho `dvdnav`), `/title/<idx>.<ext>` (có `snapToVobuSystemHeader` để tua DVD mượt), và `/menu.vob`. |
| `disc/AudioCdPlayer.java` | Phát Audio CD PCM 44.1 kHz 16-bit Stereo trực tiếp qua `AudioTrack` (Repeat All / Repeat One / Shuffle, tua giây). |
| `disc/CdRipper.java` & `FlacStreamEncoder.java` | Trích xuất Audio CD sang **FLAC Lossless** (Mid-Side, Fixed LPC 0..4, Rice2, CRC-8/16, MD5 STREAMINFO patching) hoặc **WAV 16-bit**, lưu `/Music` hoặc USB/SD qua SAF (`DocumentFile`). |
| `disc/DiscResumeStore.java` & `DiscPanelController.java` | Lưu vị trí xem đĩa thông minh (đếm ngược 5 giây), giao diện điều khiển ổ đĩa, mở/đóng khay, và theo dõi nút mở khay vật lý (`TrayMonitor`). |

---

## 3. Quy tắc BẮT BUỘC khi sửa & build

1. **Không hardcode API key / token / keystore trong source Git:**
   - `default_tmdb_key` được `build-apk.sh` bơm vào thư mục tạm `$BUILD_DIR/res_gen/values/tmdb_key.xml` lúc build (đọc từ biến môi trường `P606_TMDB_KEY`, cache cục bộ `~/.p606media-deps/tmdb_key.txt`, hoặc nguồn cộng đồng Nova).
   - Keystore ký release (`P6-06-Media.jks`) **không commit lên Git**; bản sao lưu nằm tại `/storage/emulated/0/Backup/Keystore/P6-06-Media.jks` trên máy chủ sở hữu.
2. **Bắt buộc giữ `--extra-packages org.videolan:org.videolan.libvlc` trong `aapt2 link`:**
   - `libvlc-all-3.6.0.aar` truy cập `org.videolan.R$layout.vlc_video_layout`. Nếu thiếu `org.videolan` trong `--extra-packages`, `MediaPlayerActivity` sẽ crash `NoClassDefFoundError: org.videolan.R$layout`.
3. **Quy ước UI của chủ dự án (Chú Cuội):**
   - Header 1 dòng sạch, **không thêm dòng phụ đề** dưới `P6-06 MEDIA`.
   - Menu 3 gạch (`☰`) bên trái không chứa mục trùng lặp (không thêm nút Quét lại vì đã có `↻` bên phải). Nhãn nhóm bên phải chỉ hiển thị tĩnh, không bấm.
   - Thanh điều khiển Player luôn giữ **1 hàng gọn** để không che màn hình ngang và không tràn màn hình đứng.
   - Không thêm nút Fullscreen dư thừa (app đã chạy toàn màn hình mặc định).
   - Khung poster luôn cố định `setLines(2)` / `setMinLines(2)` để mọi thẻ bằng nhau tuyệt đối.

---

## 4. Hướng dẫn Build trên Laptop & trên Android (`com.agy`)

`build-apk.sh` đã hỗ trợ tự động tính đường dẫn theo vị trí thư mục repo (`SCRIPT_DIR`), chạy được cả trên **Laptop Linux/macOS** lẫn trên **Android (`com.agy`)**:

### Trên Laptop (Linux / macOS / WSL2)
```bash
git clone https://github.com/DangDuyCuoc/P606Media.git
cd P606Media

# Đảm bảo aapt2, d8, apksigner có trong PATH (từ Android SDK build-tools)
export ANDROID_JAR="$ANDROID_HOME/platforms/android-33/android.jar"
# Tùy chọn: trỏ tới keystore release để ký đè được bản đang cài trên máy
# export P606_KEYSTORE="/path/to/P6-06-Media.jks"
# export P606_KEYSTORE_PASS="p606media"

bash build-apk.sh
```

### Trên Android (`com.agy`)
```bash
# Clone vào bộ nhớ nội bộ của com.agy (không để trong Documents cho gọn)
git clone https://github.com/DangDuyCuoc/P606Media.git "$HOME/P606Media"
bash "$HOME/P606Media/build-apk.sh"
```
APK thành phẩm sẽ xuất ra `releases/P6-06-Media-v*.apk` (và tự copy sang `/storage/emulated/0/Download/` nếu đang chạy trên Android).

---

## 5. Checklist trước khi phát hành phiên bản mới
1. Tăng `android:versionCode` và `android:versionName` trong `app/AndroidManifest.xml`.
2. Cập nhật `APK_NAME` trong `build-apk.sh` (hoặc để script tự đọc từ `AndroidManifest.xml`).
3. Chạy `bash build-apk.sh` đảm bảo `apksigner verify` pass và `javac` 0 lỗi.
4. Cập nhật `README.md` và `AGENTS.md` nếu thay đổi tính năng hoặc kiến trúc.
5. Commit & push sạch lên `https://github.com/DangDuyCuoc/P606Media` (kiểm tra `git status` không lẫn `.apk`, `.jks`, hay token).
