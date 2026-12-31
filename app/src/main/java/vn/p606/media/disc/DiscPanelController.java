package vn.p606.media.disc;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.CountDownTimer;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

import vn.p606.media.player.MediaPlayerActivity;

/**
 * Self-contained UI & lifecycle controller for the USB CD/DVD optical drive tab in P6-06 Media.
 * Supports Audio CD (PCM playback + FLAC/WAV ripping), DVD-Video (interactive dvdnav menu + titles),
 * VCD (.DAT), Data Media discs, smart resume, and physical eject tray monitoring.
 */
public class DiscPanelController {
    public static final String ACTION_USB_PERMISSION = "vn.p606.media.USB_PERMISSION";
    public static final int REQ_CODE_SAF_RIP = 2002;
    public static final int REQ_CODE_DISC_PLAYER = 2003;

    private final Activity activity;
    private final UsbManager usbManager;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());

    private LinearLayout rootView;
    private TextView txtDriveStatus;
    private TextView txtDiscTitle;
    private ImageView imgDiscPoster;
    private LinearLayout audioControlBox;
    private TextView txtAudioTrackTitle;
    private TextView txtAudioTime;
    private SeekBar audioSeekBar;
    private Button btnAudioPlay;
    private Button btnAudioMode;
    private Button btnDvdMenu;
    private Button btnRipCd;
    private LinearLayout trackListBox;

    private UsbScsiBridge bridge;
    private LocalDiscHttpServer httpServer;
    private AudioCdPlayer audioPlayer;

    private String currentDiscId = "";
    private boolean isAudioDisc = false;
    private boolean isDvdDisc = false;
    private boolean trayWasOpen = false;
    private volatile boolean scanning = false;
    private volatile boolean monitorActive = false;

    private final List<UsbScsiBridge.TrackInfo> audioTracks = new ArrayList<>();
    private final List<DiscFsReader.VideoTitle> videoTitles = new ArrayList<>();
    private List<UsbScsiBridge.TrackInfo> pendingRipTracks;
    private boolean pendingRipFlac = true;

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String act = intent.getAction();
            if (ACTION_USB_PERMISSION.equals(act)) {
                UsbDevice dev = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                if (granted && dev != null) {
                    openAndScan(dev, false);
                } else {
                    setStatus("Chưa được cấp quyền truy cập ổ đĩa USB");
                }
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(act)) {
                UsbDevice dev = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                if (bridge != null && dev != null && dev.equals(bridge.getDevice())) {
                    closeDrive();
                    setStatus("Đã rút ổ đĩa CD/DVD USB");
                }
            }
        }
    };

    public DiscPanelController(Activity activity) {
        this.activity = activity;
        this.usbManager = (UsbManager) activity.getSystemService(Context.USB_SERVICE);
        buildView();
        registerReceiver();
    }

    public View getView() {
        return rootView;
    }

    public void setActive(boolean active) {
        monitorActive = active;
        if (active) {
            startTrayMonitor();
            if (bridge == null) {
                scanForUsbDrive(false);
            }
        }
    }

    public void onUsbAttached(UsbDevice dev) {
        if (dev != null && UsbScsiBridge.findMassStorageInterface(dev) != null) {
            requestAndOpen(dev);
        }
    }

    public void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_CODE_DISC_PLAYER && resultCode == MediaPlayerActivity.RESULT_TRAY_OPENED) {
            trayWasOpen = true;
            clearDiscUi("Khay đĩa đã mở — hãy đặt đĩa mới và đóng khay");
        } else if (requestCode == REQ_CODE_SAF_RIP && resultCode == Activity.RESULT_OK && data != null) {
            Uri treeUri = data.getData();
            if (treeUri != null && pendingRipTracks != null) {
                try {
                    activity.getContentResolver().takePersistableUriPermission(
                            treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                } catch (Exception ignored) {}
                startRipping(pendingRipTracks, pendingRipFlac, treeUri);
            }
        }
    }

    public void destroy() {
        monitorActive = false;
        try { activity.unregisterReceiver(usbReceiver); } catch (Exception ignored) {}
        closeDrive();
    }

    private void registerReceiver() {
        IntentFilter f = new IntentFilter();
        f.addAction(ACTION_USB_PERMISSION);
        f.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= 33) {
            activity.registerReceiver(usbReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        } else {
            activity.registerReceiver(usbReceiver, f);
        }
    }

    private void buildView() {
        rootView = new LinearLayout(activity);
        rootView.setOrientation(LinearLayout.VERTICAL);
        rootView.setPadding(dp(16), dp(12), dp(16), dp(16));

        // Top drive control card
        LinearLayout topCard = new LinearLayout(activity);
        topCard.setOrientation(LinearLayout.VERTICAL);
        topCard.setPadding(dp(14), dp(12), dp(14), dp(12));
        topCard.setBackground(makeCardBg(0xFF141821, 0x66FFD54F));

        txtDriveStatus = new TextView(activity);
        txtDriveStatus.setText("Cắm ổ đĩa CD/DVD qua cổng USB OTG rồi bấm Quét ổ đĩa");
        txtDriveStatus.setTextColor(0xFFCFD8DC);
        txtDriveStatus.setTextSize(14);
        topCard.addView(txtDriveStatus);

        txtDiscTitle = new TextView(activity);
        txtDiscTitle.setText("Chưa có đĩa");
        txtDiscTitle.setTextColor(0xFFFFD54F);
        txtDiscTitle.setTextSize(18);
        txtDiscTitle.setPadding(0, dp(4), 0, dp(8));
        topCard.addView(txtDiscTitle);

        LinearLayout actionRow = new LinearLayout(activity);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);

        Button btnScan = makeGoldBtn("🔄 Quét ổ đĩa");
        btnScan.setOnClickListener(v -> scanForUsbDrive(true));
        actionRow.addView(btnScan);

        Button btnEject = makeDarkBtn("⏏ Mở khay");
        btnEject.setOnClickListener(v -> ejectTray());
        actionRow.addView(btnEject);

        Button btnLoad = makeDarkBtn("📥 Đóng khay");
        btnLoad.setOnClickListener(v -> loadTray());
        actionRow.addView(btnLoad);

        btnDvdMenu = makeGoldBtn("▶ DVD Menu");
        btnDvdMenu.setVisibility(View.GONE);
        btnDvdMenu.setOnClickListener(v -> launchInteractiveDvd());
        actionRow.addView(btnDvdMenu);

        btnRipCd = makeDarkBtn("💾 Trích xuất CD");
        btnRipCd.setVisibility(View.GONE);
        btnRipCd.setOnClickListener(v -> openCdRipFlow());
        actionRow.addView(btnRipCd);

        topCard.addView(actionRow);
        rootView.addView(topCard);

        // Optional DVD menu poster preview
        imgDiscPoster = new ImageView(activity);
        imgDiscPoster.setVisibility(View.GONE);
        imgDiscPoster.setScaleType(ImageView.ScaleType.CENTER_CROP);
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(dp(240), dp(135));
        pLp.topMargin = dp(10);
        pLp.gravity = Gravity.CENTER_HORIZONTAL;
        rootView.addView(imgDiscPoster, pLp);

        // Audio CD Player box
        audioControlBox = new LinearLayout(activity);
        audioControlBox.setOrientation(LinearLayout.VERTICAL);
        audioControlBox.setPadding(dp(14), dp(12), dp(14), dp(12));
        audioControlBox.setBackground(makeCardBg(0xFF171D2A, 0x88FFD54F));
        audioControlBox.setVisibility(View.GONE);
        LinearLayout.LayoutParams aLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        aLp.topMargin = dp(10);
        rootView.addView(audioControlBox, aLp);

        txtAudioTrackTitle = new TextView(activity);
        txtAudioTrackTitle.setTextColor(0xFFFFD54F);
        txtAudioTrackTitle.setTextSize(16);
        audioControlBox.addView(txtAudioTrackTitle);

        LinearLayout seekRow = new LinearLayout(activity);
        seekRow.setOrientation(LinearLayout.HORIZONTAL);
        seekRow.setGravity(Gravity.CENTER_VERTICAL);
        audioSeekBar = new SeekBar(activity);
        audioSeekBar.setMax(100);
        audioSeekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int p, boolean fromUser) {}
            @Override public void onStartTrackingTouch(SeekBar sb) {}
            @Override public void onStopTrackingTouch(SeekBar sb) {
                if (audioPlayer != null) audioPlayer.seekToSeconds(sb.getProgress());
            }
        });
        seekRow.addView(audioSeekBar, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        txtAudioTime = new TextView(activity);
        txtAudioTime.setText("00:00 / 00:00");
        txtAudioTime.setTextColor(Color.WHITE);
        txtAudioTime.setTextSize(13);
        txtAudioTime.setPadding(dp(8), 0, 0, 0);
        seekRow.addView(txtAudioTime);
        audioControlBox.addView(seekRow);

        LinearLayout aBtns = new LinearLayout(activity);
        aBtns.setOrientation(LinearLayout.HORIZONTAL);
        aBtns.setGravity(Gravity.CENTER);
        aBtns.setPadding(0, dp(8), 0, 0);

        Button btnPrev = makeDarkBtn("⏮ Trước");
        btnPrev.setOnClickListener(v -> { if (audioPlayer != null) audioPlayer.prevTrack(); });
        aBtns.addView(btnPrev);

        Button btnRw = makeDarkBtn("⏪ -10s");
        btnRw.setOnClickListener(v -> { if (audioPlayer != null) audioPlayer.seekRelativeSeconds(-10); });
        aBtns.addView(btnRw);

        btnAudioPlay = makeGoldBtn("⏸ Tạm dừng");
        btnAudioPlay.setOnClickListener(v -> { if (audioPlayer != null) audioPlayer.togglePause(); });
        aBtns.addView(btnAudioPlay);

        Button btnFw = makeDarkBtn("+10s ⏩");
        btnFw.setOnClickListener(v -> { if (audioPlayer != null) audioPlayer.seekRelativeSeconds(10); });
        aBtns.addView(btnFw);

        Button btnNext = makeDarkBtn("Sau ⏭");
        btnNext.setOnClickListener(v -> { if (audioPlayer != null) audioPlayer.nextTrack(); });
        aBtns.addView(btnNext);

        btnAudioMode = makeDarkBtn("🔁 Lặp tất cả");
        btnAudioMode.setOnClickListener(v -> {
            if (audioPlayer == null) return;
            int m = audioPlayer.cyclePlayMode();
            btnAudioMode.setText(m == AudioCdPlayer.MODE_REPEAT_ONE ? "🔂 Lặp 1 bài"
                    : (m == AudioCdPlayer.MODE_SHUFFLE ? "🔀 Ngẫu nhiên" : "🔁 Lặp tất cả"));
        });
        aBtns.addView(btnAudioMode);
        audioControlBox.addView(aBtns);

        // Scrollable track/title list
        ScrollView sv = new ScrollView(activity);
        trackListBox = new LinearLayout(activity);
        trackListBox.setOrientation(LinearLayout.VERTICAL);
        trackListBox.setPadding(0, dp(10), 0, dp(16));
        sv.addView(trackListBox);
        rootView.addView(sv, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
    }

    public void scanForUsbDrive(boolean manual) {
        if (scanning) return;
        UsbDevice dev = UsbScsiBridge.findOpticalDevice(usbManager);
        if (dev == null) {
            if (manual) {
                setStatus("Không tìm thấy ổ đĩa CD/DVD USB nào đang kết nối");
                Toast.makeText(activity, "Hãy cắm ổ đĩa CD/DVD qua cáp OTG", Toast.LENGTH_SHORT).show();
            }
            return;
        }
        requestAndOpen(dev);
    }

    private void requestAndOpen(UsbDevice dev) {
        if (usbManager.hasPermission(dev)) {
            openAndScan(dev, false);
        } else {
            setStatus("Đang xin quyền kết nối USB...");
            int flags = Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0;
            PendingIntent pi = PendingIntent.getBroadcast(activity, 0, new Intent(ACTION_USB_PERMISSION), flags);
            usbManager.requestPermission(dev, pi);
        }
    }

    private void openAndScan(UsbDevice dev, boolean waitForSpinUp) {
        if (scanning) return;
        scanning = true;
        setStatus("Đang kết nối ổ đĩa và đọc mục lục đĩa...");
        new Thread(() -> {
            try {
                stopPlaybackAndServer();
                if (bridge == null || bridge.isClosed() || !dev.equals(bridge.getDevice())) {
                    closeDriveOnly();
                    bridge = UsbScsiBridge.open(usbManager, dev);
                }
                String driveName = bridge.getDriveName();
                setStatus("Ổ đĩa: " + driveName + " — đang kiểm tra đĩa...");

                if (!bridge.waitReady(waitForSpinUp ? 25 : 10, waitForSpinUp)) {
                    clearDiscUi("Ổ đĩa: " + driveName + " — chưa có đĩa trong khay");
                    return;
                }

                // 1. Check Audio CD first
                List<UsbScsiBridge.TrackInfo> toc = bridge.readToc();
                List<UsbScsiBridge.TrackInfo> foundAudio = new ArrayList<>();
                int totalSectors = 0;
                for (UsbScsiBridge.TrackInfo t : toc) {
                    if (t.isAudio && t.sectorCount() > 150) {
                        foundAudio.add(t);
                        totalSectors += t.sectorCount();
                    }
                }
                if (!foundAudio.isEmpty()) {
                    audioTracks.clear();
                    audioTracks.addAll(foundAudio);
                    videoTitles.clear();
                    isAudioDisc = true;
                    isDvdDisc = false;
                    currentDiscId = "CD_" + foundAudio.size() + "_" + totalSectors;

                    audioPlayer = new AudioCdPlayer(bridge, audioTracks);
                    audioPlayer.setListener(new AudioCdPlayer.Listener() {
                        @Override
                        public void onPlaybackState(int idx, int elapsed, int total, boolean playing) {
                            uiHandler.post(() -> updateAudioUi(idx, elapsed, total, playing));
                        }
                        @Override
                        public void onError(String message) {
                            uiHandler.post(() -> setStatus("Lỗi đọc Audio CD: " + message));
                        }
                    });

                    DiscResumeStore.State resume = DiscResumeStore.load(activity, currentDiscId);
                    int startTrack = (resume != null && resume.partIndex < audioTracks.size()) ? resume.partIndex : 0;
                    int startSec = (resume != null) ? (int) (resume.positionMs / 1000L) : 0;

                    uiHandler.post(() -> {
                        txtDriveStatus.setText("Ổ đĩa: " + driveName + " • Audio CD (" + audioTracks.size() + " bài)");
                        txtDiscTitle.setText("💿 Đĩa Nhạc Audio CD — " + audioTracks.size() + " Track");
                        imgDiscPoster.setVisibility(View.GONE);
                        btnDvdMenu.setVisibility(View.GONE);
                        btnRipCd.setVisibility(View.VISIBLE);
                        audioControlBox.setVisibility(View.VISIBLE);
                        renderAudioTrackList();
                    });
                    audioPlayer.playTrack(startTrack, startSec);
                    return;
                }

                // 2. Scan ISO9660 / UDF for DVD-Video, VCD, or Data Media
                DiscFsReader.IsoScanResult scan = DiscFsReader.scanDisc(bridge);
                List<DiscFsReader.VideoTitle> titles = DiscFsReader.buildPlayableTitles(bridge, scan.files);
                DiscFsReader.DiscFile menuVob = DiscFsReader.findMenuVob(scan.files);
                long capacity = bridge.readDiscCapacityBytes();
                boolean dvd = DiscFsReader.isDvdVideo(scan.files);

                audioTracks.clear();
                videoTitles.clear();
                videoTitles.addAll(titles);
                isAudioDisc = false;
                isDvdDisc = dvd;
                String safeLabel = (scan.volumeLabel == null || scan.volumeLabel.isEmpty())
                        ? (dvd ? "DVD_VIDEO" : "MEDIA_DISC") : scan.volumeLabel;
                currentDiscId = "DVD_" + safeLabel.replaceAll("[^a-zA-Z0-9_-]", "_") + "_" + capacity;

                httpServer = new LocalDiscHttpServer(bridge, videoTitles, menuVob, capacity);
                httpServer.start();

                uiHandler.post(() -> {
                    txtDriveStatus.setText("Ổ đĩa: " + driveName + " • " + (dvd ? "DVD-Video" : "VCD / Data Media"));
                    txtDiscTitle.setText("📀 " + safeLabel + " (" + videoTitles.size() + " phần)");
                    audioControlBox.setVisibility(View.GONE);
                    btnRipCd.setVisibility(View.GONE);
                    btnDvdMenu.setVisibility(dvd ? View.VISIBLE : View.GONE);
                    renderVideoTitleList();
                    checkResumeVideoPrompt();
                });

                if (menuVob != null) {
                    loadMenuPosterAsync();
                }
            } catch (Exception e) {
                setStatus("Lỗi đọc đĩa: " + e.getMessage());
            } finally {
                scanning = false;
            }
        }, "P606-DiscScan").start();
    }

    private void loadMenuPosterAsync() {
        if (httpServer == null) return;
        new Thread(() -> {
            MediaMetadataRetriever mmr = new MediaMetadataRetriever();
            try {
                mmr.setDataSource(httpServer.getMenuVobUrl(), new HashMap<>());
                Bitmap bmp = mmr.getFrameAtTime(2_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                if (bmp == null) bmp = mmr.getFrameAtTime(0L);
                if (bmp != null) {
                    Bitmap finalBmp = bmp;
                    uiHandler.post(() -> {
                        imgDiscPoster.setImageBitmap(finalBmp);
                        imgDiscPoster.setVisibility(View.VISIBLE);
                    });
                }
            } catch (Exception ignored) {
            } finally {
                try { mmr.release(); } catch (Exception ignored) {}
            }
        }, "P606-MenuPoster").start();
    }

    private void renderAudioTrackList() {
        trackListBox.removeAllViews();
        for (int i = 0; i < audioTracks.size(); i++) {
            int idx = i;
            UsbScsiBridge.TrackInfo t = audioTracks.get(i);
            Button row = makeListRow(String.format(Locale.US, "🎵  Track %02d   •   %02d:%02d",
                    t.number, t.durationSeconds() / 60, t.durationSeconds() % 60));
            row.setOnClickListener(v -> {
                if (audioPlayer != null) audioPlayer.playTrack(idx, 0);
            });
            trackListBox.addView(row);
        }
    }

    private void renderVideoTitleList() {
        trackListBox.removeAllViews();
        if (videoTitles.isEmpty()) {
            TextView tv = new TextView(activity);
            tv.setText("Không tìm thấy file video/nhạc nào trên đĩa này.");
            tv.setTextColor(0xFF90A4AE);
            tv.setPadding(dp(8), dp(16), dp(8), dp(16));
            trackListBox.addView(tv);
            return;
        }
        for (int i = 0; i < videoTitles.size(); i++) {
            int idx = i;
            DiscFsReader.VideoTitle vt = videoTitles.get(i);
            String dur = vt.formatDuration();
            String label = "🎬  " + vt.title + (dur.isEmpty() ? "" : ("   •   " + dur));
            Button row = makeListRow(label);
            row.setOnClickListener(v -> launchVideoTitle(idx, 0));
            trackListBox.addView(row);
        }
    }

    private void launchInteractiveDvd() {
        if (httpServer == null) return;
        File sr0 = new File("/dev/block/sr0");
        String dvdUri = (sr0.exists() && sr0.canRead()) ? "dvd:///dev/block/sr0" : httpServer.getDiscIsoUrl();
        Intent it = new Intent(activity, MediaPlayerActivity.class);
        it.putExtra(MediaPlayerActivity.EXTRA_MODE, MediaPlayerActivity.MODE_DISC_DVDNAV);
        it.putExtra(MediaPlayerActivity.EXTRA_TITLE, txtDiscTitle.getText().toString());
        it.putExtra(MediaPlayerActivity.EXTRA_URI, dvdUri);
        it.putExtra(MediaPlayerActivity.EXTRA_DISC_ID, currentDiscId);
        if (!videoTitles.isEmpty()) {
            it.putExtra(MediaPlayerActivity.EXTRA_DISC_FALLBACK_URL, httpServer.getTitleUrl(0, 0));
            it.putExtra(MediaPlayerActivity.EXTRA_DISC_DURATION_MS, videoTitles.get(0).durationMs);
        }
        activity.startActivityForResult(it, REQ_CODE_DISC_PLAYER);
    }

    private void launchVideoTitle(int idx, long startMs) {
        if (httpServer == null || idx < 0 || idx >= videoTitles.size()) return;
        DiscFsReader.VideoTitle vt = videoTitles.get(idx);
        long approxOffset = 0;
        if (startMs > 5000 && vt.durationMs > 0 && startMs < vt.durationMs) {
            approxOffset = (vt.totalSize * startMs) / vt.durationMs;
        }
        Intent it = new Intent(activity, MediaPlayerActivity.class);
        it.putExtra(MediaPlayerActivity.EXTRA_MODE, MediaPlayerActivity.MODE_DISC_TITLE);
        it.putExtra(MediaPlayerActivity.EXTRA_TITLE, vt.title);
        it.putExtra(MediaPlayerActivity.EXTRA_URI, httpServer.getTitleUrl(idx, approxOffset));
        it.putExtra(MediaPlayerActivity.EXTRA_DISC_ID, currentDiscId);
        it.putExtra(MediaPlayerActivity.EXTRA_DISC_PART_INDEX, idx);
        it.putExtra(MediaPlayerActivity.EXTRA_DISC_START_MS, approxOffset > 0 ? 0 : startMs);
        it.putExtra(MediaPlayerActivity.EXTRA_DISC_DURATION_MS, vt.durationMs);
        activity.startActivityForResult(it, REQ_CODE_DISC_PLAYER);
    }

    private void checkResumeVideoPrompt() {
        DiscResumeStore.State st = DiscResumeStore.load(activity, currentDiscId);
        if (st == null || st.partIndex < 0 || st.partIndex >= videoTitles.size()) return;
        long sec = st.positionMs / 1000L;
        String msg = "Tiếp tục xem " + videoTitles.get(st.partIndex).title
                + String.format(Locale.US, " từ %02d:%02d?", sec / 60, sec % 60);

        AlertDialog dlg = new AlertDialog.Builder(activity)
                .setTitle("Tiếp tục xem đĩa?")
                .setMessage(msg)
                .setPositiveButton("Tiếp tục (5s)", (d, w) -> launchVideoTitle(st.partIndex, st.positionMs))
                .setNegativeButton("Xem từ đầu", (d, w) -> DiscResumeStore.clear(activity, currentDiscId))
                .create();
        dlg.show();

        new CountDownTimer(5000, 1000) {
            @Override public void onTick(long ms) {
                Button pos = dlg.getButton(AlertDialog.BUTTON_POSITIVE);
                if (pos != null && dlg.isShowing()) pos.setText("Tiếp tục (" + ((ms / 1000) + 1) + "s)");
            }
            @Override public void onFinish() {
                if (dlg.isShowing()) {
                    dlg.dismiss();
                    launchVideoTitle(st.partIndex, st.positionMs);
                }
            }
        }.start();
    }

    private void updateAudioUi(int idx, int elapsed, int total, boolean playing) {
        if (idx < 0 || idx >= audioTracks.size()) return;
        UsbScsiBridge.TrackInfo t = audioTracks.get(idx);
        txtAudioTrackTitle.setText(String.format(Locale.US, "Đang phát: Track %02d / %02d", t.number, audioTracks.size()));
        txtAudioTime.setText(String.format(Locale.US, "%02d:%02d / %02d:%02d",
                elapsed / 60, elapsed % 60, total / 60, total % 60));
        audioSeekBar.setMax(Math.max(1, total));
        audioSeekBar.setProgress(Math.min(elapsed, total));
        btnAudioPlay.setText(playing ? "⏸ Tạm dừng" : "▶ Phát");
        if (elapsed >= 5) {
            DiscResumeStore.save(activity, currentDiscId, idx, elapsed * 1000L, -1, -1);
        }
    }

    private void openCdRipFlow() {
        if (!isAudioDisc || audioTracks.isEmpty() || bridge == null) return;
        String[] labels = new String[audioTracks.size()];
        boolean[] checked = new boolean[audioTracks.size()];
        for (int i = 0; i < audioTracks.size(); i++) {
            UsbScsiBridge.TrackInfo t = audioTracks.get(i);
            labels[i] = String.format(Locale.US, "Track %02d (%02d:%02d)",
                    t.number, t.durationSeconds() / 60, t.durationSeconds() % 60);
            checked[i] = true;
        }
        new AlertDialog.Builder(activity)
                .setTitle("Chọn bài cần trích xuất")
                .setMultiChoiceItems(labels, checked, (d, which, isChecked) -> checked[which] = isChecked)
                .setPositiveButton("Tiếp tục", (d, w) -> {
                    List<UsbScsiBridge.TrackInfo> chosen = new ArrayList<>();
                    for (int i = 0; i < checked.length; i++) if (checked[i]) chosen.add(audioTracks.get(i));
                    if (chosen.isEmpty()) {
                        Toast.makeText(activity, "Chưa chọn bài nào", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    showRipFormatDialog(chosen);
                })
                .setNegativeButton("Hủy", null)
                .show();
    }

    private void showRipFormatDialog(List<UsbScsiBridge.TrackInfo> chosen) {
        String[] opts = new String[]{
                "FLAC Lossless → Bộ nhớ máy (/Music)",
                "WAV 16-bit PCM → Bộ nhớ máy (/Music)",
                "FLAC Lossless → Chọn thư mục USB / Thẻ nhớ",
                "WAV 16-bit PCM → Chọn thư mục USB / Thẻ nhớ"
        };
        new AlertDialog.Builder(activity)
                .setTitle("Định dạng & Nơi lưu")
                .setItems(opts, (d, which) -> {
                    boolean flac = (which == 0 || which == 2);
                    boolean pickSaf = (which == 2 || which == 3);
                    if (pickSaf) {
                        pendingRipTracks = chosen;
                        pendingRipFlac = flac;
                        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                        activity.startActivityForResult(intent, REQ_CODE_SAF_RIP);
                    } else {
                        startRipping(chosen, flac, null);
                    }
                })
                .setNegativeButton("Hủy", null)
                .show();
    }

    private void startRipping(List<UsbScsiBridge.TrackInfo> chosen, boolean asFlac, Uri safUri) {
        if (audioPlayer != null) audioPlayer.stop();
        AtomicBoolean cancel = new AtomicBoolean(false);
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(14), dp(20), dp(14));
        TextView tv = new TextView(activity);
        tv.setText("Đang chuẩn bị trích xuất...");
        ProgressBar pb = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        pb.setMax(100);
        box.addView(tv);
        box.addView(pb);

        AlertDialog dlg = new AlertDialog.Builder(activity)
                .setTitle("Trích xuất Audio CD (" + (asFlac ? "FLAC" : "WAV") + ")")
                .setView(box)
                .setCancelable(false)
                .setNegativeButton("Dừng", (d, w) -> cancel.set(true))
                .create();
        dlg.show();

        CdRipper.ripTracksAsync(activity, bridge, currentDiscId, chosen, asFlac, safUri, cancel, new CdRipper.Callback() {
            @Override
            public void onProgress(int idx, int total, String name, int pct) {
                uiHandler.post(() -> {
                    tv.setText("[" + idx + "/" + total + "] " + name + " (" + pct + "%)");
                    pb.setProgress(pct);
                });
            }
            @Override
            public void onFinished(int completed, String dest) {
                uiHandler.post(() -> {
                    if (dlg.isShowing()) dlg.dismiss();
                    Toast.makeText(activity, "Đã trích xuất " + completed + " bài vào:\n" + dest, Toast.LENGTH_LONG).show();
                });
            }
            @Override
            public void onError(String message) {
                uiHandler.post(() -> {
                    if (dlg.isShowing()) dlg.dismiss();
                    Toast.makeText(activity, "Lỗi trích xuất: " + message, Toast.LENGTH_LONG).show();
                });
            }
        });
    }

    private void ejectTray() {
        if (bridge == null) return;
        new Thread(() -> {
            try {
                stopPlaybackAndServer();
                bridge.eject();
                trayWasOpen = true;
                clearDiscUi("Đã mở khay đĩa");
            } catch (Exception e) {
                setStatus("Không thể mở khay đĩa: " + e.getMessage());
            }
        }, "P606-Eject").start();
    }

    private void loadTray() {
        if (bridge == null) return;
        new Thread(() -> {
            try {
                setStatus("Đang đóng khay đĩa...");
                bridge.loadTray();
                trayWasOpen = false;
                openAndScan(bridge.getDevice(), true);
            } catch (Exception e) {
                setStatus("Không thể đóng khay đĩa: " + e.getMessage());
            }
        }, "P606-LoadTray").start();
    }

    private void startTrayMonitor() {
        Thread t = new Thread(() -> {
            while (monitorActive) {
                try { Thread.sleep(600); } catch (InterruptedException e) { break; }
                UsbScsiBridge b = bridge;
                if (b == null || b.isClosed() || scanning) continue;
                if (audioPlayer != null && audioPlayer.isPlaying()) {
                    if (b.isDiscEjectedOrMissing()) {
                        stopPlaybackAndServer();
                        trayWasOpen = true;
                        clearDiscUi("Khay đĩa đã mở — đã dừng phát Audio CD");
                    }
                    continue;
                }
                int[] st = b.pollMediaStatus();
                if (st[0] == 1) {
                    if (!trayWasOpen) {
                        trayWasOpen = true;
                        clearDiscUi("Khay đĩa đang mở");
                    }
                } else if (trayWasOpen && (st[1] == 1 || st[2] == 1)) {
                    trayWasOpen = false;
                    openAndScan(b.getDevice(), true);
                }
            }
        }, "P606-TrayMonitor");
        t.setDaemon(true);
        t.start();
    }

    private void clearDiscUi(String statusMsg) {
        uiHandler.post(() -> {
            txtDriveStatus.setText(statusMsg);
            txtDiscTitle.setText("Chưa có đĩa");
            imgDiscPoster.setVisibility(View.GONE);
            audioControlBox.setVisibility(View.GONE);
            btnDvdMenu.setVisibility(View.GONE);
            btnRipCd.setVisibility(View.GONE);
            trackListBox.removeAllViews();
        });
    }

    private void stopPlaybackAndServer() {
        if (audioPlayer != null) { audioPlayer.stop(); audioPlayer = null; }
        if (httpServer != null) { httpServer.stop(); httpServer = null; }
    }

    private void closeDriveOnly() {
        if (bridge != null) { bridge.close(); bridge = null; }
    }

    private void closeDrive() {
        stopPlaybackAndServer();
        closeDriveOnly();
    }

    private void setStatus(String s) {
        uiHandler.post(() -> txtDriveStatus.setText(s));
    }

    private GradientDrawable makeCardBg(int fill, int stroke) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fill);
        gd.setCornerRadius(dp(12));
        gd.setStroke(dp(1), stroke);
        return gd;
    }

    private Button makeGoldBtn(String text) {
        Button b = new Button(activity);
        b.setText(text);
        b.setTextColor(0xFF10131A);
        b.setTextSize(13);
        b.setAllCaps(false);
        b.setPadding(dp(12), dp(6), dp(12), dp(6));
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(0xFFFFD54F);
        gd.setCornerRadius(dp(8));
        b.setBackground(gd);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, dp(8), 0);
        b.setLayoutParams(lp);
        return b;
    }

    private Button makeDarkBtn(String text) {
        Button b = new Button(activity);
        b.setText(text);
        b.setTextColor(Color.WHITE);
        b.setTextSize(13);
        b.setAllCaps(false);
        b.setPadding(dp(12), dp(6), dp(12), dp(6));
        b.setBackground(makeCardBg(0xFF202736, 0x55FFFFFF));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, dp(8), 0);
        b.setLayoutParams(lp);
        return b;
    }

    private Button makeListRow(String text) {
        Button b = new Button(activity);
        b.setText(text);
        b.setTextColor(Color.WHITE);
        b.setTextSize(14);
        b.setAllCaps(false);
        b.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        b.setPadding(dp(14), dp(12), dp(14), dp(12));
        b.setBackground(makeCardBg(0xFF151B26, 0x33FFD54F));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(6);
        b.setLayoutParams(lp);
        return b;
    }

    private int dp(int v) {
        return Math.round(v * activity.getResources().getDisplayMetrics().density);
    }
}
