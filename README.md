# P6-06 Media (`vn.p606.media`)

<!-- AI-HANDOFF-SYNC:START -->
## 📌 Trạng Thái Phiên Bản & Bàn Giao AI (AI Handoff)

- **Phiên bản hiện tại:** `v1.4` (Cập nhật: `2026-12-31`)
- **Package Name:** `vn.p606.media`
- **Ngôn ngữ & Build:** Java thuần (`app/`), build APK qua [`build-apk.sh`](./build-apk.sh)
- **Lịch sử phiên bản chi tiết:** Xem **[`CHANGELOG.md`](./CHANGELOG.md)** và hướng dẫn AI tại [`AGENTS.md`](./AGENTS.md).
- **Quy tắc bắt buộc khi cập nhật bản mới:** Ghi rõ thay đổi vào `CHANGELOG.md` và cập nhật block này trong `README.md` mỗi khi phát hành bản mới.
<!-- AI-HANDOFF-SYNC:END -->


Ứng dụng Android viết lại sạch hoàn toàn bằng Java thuần, hợp nhất **Rạp Phim (SMB / USB / Bộ nhớ máy)** và **Đầu Đĩa CD/DVD qua USB OTG** trong cùng một ứng dụng gọn nhẹ (~41 MB, hỗ trợ cả `arm64-v8a` & `armeabi-v7a`).

## Tính năng chính (v1.4)

1. **Giao diện Đen tuyền & Vàng kim gọn sạch:**
   - Header 1 dòng gồm nút menu 3 gạch (`☰`), tiêu đề `P6-06 MEDIA`, nhãn nhóm đang xem ở bên phải, và nút làm mới (`↻`).
   - Menu `☰` xổ xuống chuyển nhanh giữa: **Kho Phim (SMB)**, **USB / Bộ nhớ máy**, **Đĩa CD/DVD (USB)** và **Cài đặt Server SMB**.
   - Tự động chia lưới responsive (5 cột trên Android TV / màn rộng, 3 cột trên điện thoại dọc), khung poster đồng đều cố định 2 dòng tiêu đề.

2. **Kho Phim SMB (LAN & Tailscale):**
   - Kết nối SMB2/3 (`smbj`) qua proxy HTTP nội bộ `127.0.0.1` có **token xác thực ngẫu nhiên theo phiên**, hỗ trợ `HTTP Range 206` và bộ đệm đọc trước **8 × 1 MB**.
   - Tích hợp nút chọn nhanh **LAN (`192.168.1.11`)** và **Tailscale (`100.91.45.7`)**.
   - **Tự gom Phim Bộ** thành 1 thẻ duy nhất có badge vàng (`25 tập`), bấm vào mở hộp thoại chọn tập theo đúng thứ tự số.
   - **Tự tách tab `Phim` & `Video Clip`:** Nhận diện `.noscrape`, Dolby Atmos, DTS, THX, Demo, Trailer, clip ngắn sang `Video Clip`; tự trích khung hình ở giây thứ 4 làm thumbnail (lưu cache) nếu server chưa có ảnh `.jpg`.
   - **Poster & tên tiếng Việt chuẩn:** Dùng TMDB `vi-VN` (`search/movie` + `search/tv`, khớp năm phát hành) ưu tiên số 1, fallback sang poster dọc chính thức từ IMDb.

3. **Đầu Đĩa CD/DVD qua USB OTG (`vn.p606.media.disc`):**
   - Giao tiếp USB Mass Storage BOT + SCSI/MMC thuần Java (`INQUIRY`, `TEST UNIT READY`, `REQUEST SENSE`, `READ TOC`, `READ CD 2352B`, `READ(10) 2048B`, `EJECT`/`LOAD TRAY`, theo dõi nút mở khay vật lý).
   - **Audio CD:** Phát trực tiếp PCM 44.1 kHz 16-bit Stereo qua `AudioTrack` + **trích xuất Audio CD sang FLAC Lossless / WAV** lưu về `/Music` hoặc USB/SD (SAF).
   - **DVD-Video / VCD / Data Media:** Đọc ISO9660/Joliet, UDF, phân tích `VTS_XX_0.IFO`, trích ảnh bìa `menu.vob`, phát **DVD Menu tương tác (`libdvdnav`)**, tách kênh **Karaoke Stereo / Trái / Phải**, nhớ vị trí xem đĩa thông minh (đếm ngược 5 giây).

4. **Trình phát LibVLC 3.6.0 hợp nhất (`MediaPlayerActivity`):**
   - Thanh điều khiển 1 hàng siêu gọn (`-15` | `⏸` | `+15` | `🔊` | `CC` | `3D` hoặc `ST/L/R`), vừa khít cả màn đứng lẫn màn ngang.
   - Nút **`3D` (HRTF 7.1 cho tai nghe)** tự động lưu trạng thái bật/tắt xuyên suốt mọi video.

## Cấu trúc thư mục

```text
P606Media/
├── README.md                    # Tài liệu tổng quan
├── AGENTS.md                    # Hướng dẫn kỹ thuật & bàn giao cho AI Agent (Laptop & Android)
├── build-apk.sh                 # Script build & ký APK (aapt2 + javac + d8 + apksigner)
├── scripts/
│   ├── fetch_deps.py            # Tải LibVLC 3.6.0, SMBJ 0.13.0, AndroidX từ Maven Central / Google Maven
│   └── gen_icons.py             # Tạo icon & Android TV banner Đen - Vàng kim (pure Python)
└── app/
    ├── AndroidManifest.xml
    ├── res/
    └── src/main/java/vn/p606/media/
        ├── MainActivity.java
        ├── model/MediaItem.java
        ├── smb/{SmbSettings,SmbHttpProxy}.java
        ├── metadata/MetadataFetcher.java
        ├── player/MediaPlayerActivity.java
        └── disc/{UsbScsiBridge,DiscFsReader,LocalDiscHttpServer,AudioCdPlayer,CdRipper,FlacStreamEncoder,DiscResumeStore,DiscPanelController}.java
```

## Cách build APK

### Yêu cầu công cụ
- JDK 11+ (`javac`, `keytool`)
- Python 3
- Android SDK Build-Tools (`aapt2`, `d8`, `apksigner`) & `android.jar` (API 33+)
- `unzip`, `bash`

### Chạy build (trên Android `com.agy` hoặc Laptop Linux/macOS)
```bash
# Trên Laptop, có thể chỉ định đường dẫn android.jar nếu khác mặc định:
# export ANDROID_JAR="$ANDROID_HOME/platforms/android-33/android.jar"
# export P606_TMDB_KEY="<your_tmdb_v3_key>" # Tùy chọn

bash build-apk.sh
```

APK đầu ra nằm tại `releases/P6-06-Media-v*.apk`.
