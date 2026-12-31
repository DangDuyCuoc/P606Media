package vn.p606.media.player;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import org.videolan.libvlc.LibVLC;
import org.videolan.libvlc.Media;
import org.videolan.libvlc.MediaPlayer;
import org.videolan.libvlc.interfaces.IMedia;
import org.videolan.libvlc.interfaces.IVLCVout;
import org.videolan.libvlc.util.VLCVideoLayout;

import java.util.ArrayList;
import java.util.Locale;

import vn.p606.media.disc.DiscResumeStore;
import vn.p606.media.disc.UsbScsiBridge;
import vn.p606.media.smb.SmbHttpProxy;

/**
 * Unified LibVLC video player for P6-06 Media:
 * - Mode 0 (FILE): SMB / USB / Local media with external subtitles, audio/sub track switching,
 *   double-tap +/-15s seek, HRTF spatial headphone mode, and resume persistence.
 * - Mode 1 (DISC_DVDNAV): Interactive DVD-Video playback over /disc.iso or /dev/block/sr0 with
 *   D-pad/touch/swipe menu navigation, karaoke L/R/Stereo channel toggle, auto-fallback to title stream,
 *   and physical eject tray monitoring.
 * - Mode 2 (DISC_TITLE): Direct DVD/VCD/Data title playback over LocalDiscHttpServer.
 */
public class MediaPlayerActivity extends Activity {
    public static final String EXTRA_MODE = "mode";
    public static final String EXTRA_TITLE = "title";
    public static final String EXTRA_URI = "uri";
    public static final String EXTRA_SMB_PATH = "smb_path";
    public static final String EXTRA_SMB_SIZE = "smb_size";
    public static final String EXTRA_SUB_PATH = "sub_path";
    public static final String EXTRA_SUB_IS_SMB = "sub_is_smb";
    public static final String EXTRA_RESUME_KEY = "resume_key";

    // Optical disc extras
    public static final String EXTRA_DISC_ID = "disc_id";
    public static final String EXTRA_DISC_PART_INDEX = "disc_part_index";
    public static final String EXTRA_DISC_FALLBACK_URL = "disc_fallback_url";
    public static final String EXTRA_DISC_START_MS = "disc_start_ms";
    public static final String EXTRA_DISC_DURATION_MS = "disc_duration_ms";

    public static final int MODE_FILE = 0;
    public static final int MODE_DISC_DVDNAV = 1;
    public static final int MODE_DISC_TITLE = 2;

    public static final int RESULT_TRAY_OPENED = 101;
    private static final String RESUME_PREF = "p606_media_resume";

    private int mode = MODE_FILE;
    private String mediaTitle = "";
    private String mediaUri;
    private String smbPath;
    private long smbSize;
    private String subPath;
    private boolean subIsSmb;
    private String resumeKey;

    private String discId;
    private int discPartIndex;
    private String discFallbackUrl;
    private long discStartMs;
    private long discDurationMs;

    private boolean isTv;
    private boolean hrtfEnabled = false;
    private int stereoMode = 0; // 0=Stereo(1), 1=Left(3), 2=Right(4)
    private boolean hudVisible = true;
    private boolean userSeeking = false;
    private boolean resumeApplied = false;
    private boolean fallbackTriggered = false;
    private volatile boolean ejectWatcherRunning = false;

    private LibVLC libVlc;
    private MediaPlayer mediaPlayer;
    private VLCVideoLayout videoLayout;

    private View hudRoot;
    private TextView txtTitle;
    private TextView txtTime;
    private TextView txtBadge;
    private SeekBar seekBar;
    private Button btnPlayPause;
    private Button btnAudio;
    private Button btnSub;
    private Button btnExtra; // HRTF (file) or Karaoke L/R (disc)
    private View touchDpadOverlay;

    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final Runnable hideHudTask = () -> setHudVisible(false);
    private final Runnable progressTask = new Runnable() {
        @Override
        public void run() {
            updateProgressUi();
            uiHandler.postDelayed(this, 500);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        PackageManager pm = getPackageManager();
        isTv = pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
                || pm.hasSystemFeature(PackageManager.FEATURE_TELEVISION);

        Intent it = getIntent();
        mode = it.getIntExtra(EXTRA_MODE, MODE_FILE);
        mediaTitle = it.getStringExtra(EXTRA_TITLE);
        if (mediaTitle == null) mediaTitle = "P6-06 Media";
        mediaUri = it.getStringExtra(EXTRA_URI);
        smbPath = it.getStringExtra(EXTRA_SMB_PATH);
        smbSize = it.getLongExtra(EXTRA_SMB_SIZE, 0);
        subPath = it.getStringExtra(EXTRA_SUB_PATH);
        subIsSmb = it.getBooleanExtra(EXTRA_SUB_IS_SMB, false);
        resumeKey = it.getStringExtra(EXTRA_RESUME_KEY);

        discId = it.getStringExtra(EXTRA_DISC_ID);
        discPartIndex = it.getIntExtra(EXTRA_DISC_PART_INDEX, 0);
        discFallbackUrl = it.getStringExtra(EXTRA_DISC_FALLBACK_URL);
        discStartMs = it.getLongExtra(EXTRA_DISC_START_MS, 0);
        discDurationMs = it.getLongExtra(EXTRA_DISC_DURATION_MS, 0);

        if (!isTv && mode == MODE_FILE) {
            hrtfEnabled = getSharedPreferences("p606_media_player_prefs", MODE_PRIVATE)
                    .getBoolean("hrtf_enabled", false);
        }

        buildUi();
        startPlayback();
        if (mode != MODE_FILE) {
            startEjectWatcher();
        }
    }

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        videoLayout = new VLCVideoLayout(this);
        root.addView(videoLayout, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // Gesture detector for touch devices (double-tap +/-15s in file mode, swipe for DVD menu)
        GestureDetector gd = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onSingleTapConfirmed(MotionEvent e) {
                if (mode == MODE_DISC_DVDNAV && mediaPlayer != null && !hudVisible) {
                    forwardTouchToVlc(e);
                }
                setHudVisible(!hudVisible);
                return true;
            }

            @Override
            public boolean onDoubleTap(MotionEvent e) {
                if (mode == MODE_DISC_DVDNAV && mediaPlayer != null) {
                    mediaPlayer.navigate(MediaPlayer.Navigate.Activate);
                    return true;
                }
                int w = root.getWidth();
                if (e.getX() < w * 0.4f) seekRelative(-15000);
                else if (e.getX() > w * 0.6f) seekRelative(15000);
                else togglePlayPause();
                return true;
            }

            @Override
            public boolean onFling(MotionEvent e1, MotionEvent e2, float vx, float vy) {
                if (mode != MODE_DISC_DVDNAV || mediaPlayer == null || e1 == null || e2 == null) return false;
                float dx = e2.getX() - e1.getX();
                float dy = e2.getY() - e1.getY();
                if (Math.abs(dx) > Math.abs(dy) && Math.abs(dx) > 80) {
                    mediaPlayer.navigate(dx > 0 ? MediaPlayer.Navigate.Right : MediaPlayer.Navigate.Left);
                    return true;
                } else if (Math.abs(dy) > 80) {
                    mediaPlayer.navigate(dy > 0 ? MediaPlayer.Navigate.Down : MediaPlayer.Navigate.Up);
                    return true;
                }
                return false;
            }
        });
        videoLayout.setOnTouchListener((v, ev) -> {
            gd.onTouchEvent(ev);
            return true;
        });

        // HUD Overlay
        FrameLayout hud = new FrameLayout(this);
        hudRoot = hud;

        // Top bar
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(12), dp(12), dp(12), dp(10));
        topBar.setBackgroundColor(0xB8000000);

        Button btnBack = makeHudBtn("←", false);
        btnBack.setOnClickListener(v -> finish());
        topBar.addView(btnBack);

        txtTitle = new TextView(this);
        txtTitle.setText(mediaTitle);
        txtTitle.setTextColor(0xFFFFD54F);
        txtTitle.setTextSize(15);
        txtTitle.setPadding(dp(10), 0, dp(8), 0);
        txtTitle.setSingleLine(true);
        txtTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        topBar.addView(txtTitle, titleLp);

        txtBadge = new TextView(this);
        txtBadge.setTextColor(0xFF90CAF9);
        txtBadge.setTextSize(11);
        txtBadge.setPadding(dp(6), 0, dp(6), 0);
        topBar.addView(txtBadge);

        if (!isTv) {
            Button btnRot = makeHudBtn("Xoay", false);
            btnRot.setOnClickListener(v -> toggleOrientation());
            topBar.addView(btnRot);
        }

        hud.addView(topBar, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP));

        // Bottom control bar (1 slim sleek row fitting both portrait & landscape without blocking video)
        LinearLayout bottomBar = new LinearLayout(this);
        bottomBar.setOrientation(LinearLayout.VERTICAL);
        bottomBar.setPadding(dp(10), dp(6), dp(10), dp(10));
        bottomBar.setBackgroundColor(0xC8000000);

        LinearLayout seekRow = new LinearLayout(this);
        seekRow.setOrientation(LinearLayout.HORIZONTAL);
        seekRow.setGravity(Gravity.CENTER_VERTICAL);

        seekBar = new SeekBar(this);
        seekBar.setMax(1000);
        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (fromUser && mediaPlayer != null) {
                    long len = getEffectiveDurationMs();
                    if (len > 0) {
                        long pos = (len * progress) / 1000L;
                        txtTime.setText(formatMs(pos) + " / " + formatMs(len));
                    }
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar sb) {
                userSeeking = true;
                resetHudTimer();
            }

            @Override
            public void onStopTrackingTouch(SeekBar sb) {
                userSeeking = false;
                if (mediaPlayer != null) {
                    float f = sb.getProgress() / 1000f;
                    mediaPlayer.setPosition(f);
                }
                resetHudTimer();
            }
        });
        seekRow.addView(seekBar, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        txtTime = new TextView(this);
        txtTime.setText("00:00 / 00:00");
        txtTime.setTextColor(Color.WHITE);
        txtTime.setTextSize(11.5f);
        txtTime.setPadding(dp(6), 0, 0, 0);
        seekRow.addView(txtTime);
        bottomBar.addView(seekRow);

        // Single compact control row
        LinearLayout ctrlRow = new LinearLayout(this);
        ctrlRow.setOrientation(LinearLayout.HORIZONTAL);
        ctrlRow.setGravity(Gravity.CENTER);
        ctrlRow.setPadding(0, dp(4), 0, 0);

        Button btnRw = makeCompactCtrlBtn("-15", false);
        btnRw.setOnClickListener(v -> seekRelative(-15000));
        ctrlRow.addView(btnRw);

        btnPlayPause = makeCompactCtrlBtn("⏸", true);
        btnPlayPause.setOnClickListener(v -> togglePlayPause());
        ctrlRow.addView(btnPlayPause);

        Button btnFw = makeCompactCtrlBtn("+15", false);
        btnFw.setOnClickListener(v -> seekRelative(15000));
        ctrlRow.addView(btnFw);

        btnAudio = makeCompactCtrlBtn("🔊", false);
        btnAudio.setOnClickListener(v -> cycleAudioTrack());
        ctrlRow.addView(btnAudio);

        btnSub = makeCompactCtrlBtn("CC", false);
        btnSub.setOnClickListener(v -> cycleSubTrack());
        ctrlRow.addView(btnSub);

        if (mode == MODE_FILE) {
            btnExtra = makeCompactCtrlBtn(hrtfEnabled ? "3D✓" : "3D", hrtfEnabled);
            if (isTv) btnExtra.setVisibility(View.GONE);
            btnExtra.setOnClickListener(v -> toggleHrtf());
            ctrlRow.addView(btnExtra);
        } else {
            btnExtra = makeCompactCtrlBtn("ST", false);
            btnExtra.setOnClickListener(v -> cycleKaraokeStereo());
            ctrlRow.addView(btnExtra);
        }
        bottomBar.addView(ctrlRow);

        hud.addView(bottomBar, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));

        // On-screen D-pad for touch DVD Menu navigation (hidden on TV)
        if (mode == MODE_DISC_DVDNAV && !isTv) {
            touchDpadOverlay = buildTouchDpadOverlay();
            FrameLayout.LayoutParams dLp = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.END | Gravity.CENTER_VERTICAL);
            dLp.rightMargin = dp(14);
            hud.addView(touchDpadOverlay, dLp);
        }

        root.addView(hud, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        setContentView(root);
        resetHudTimer();
    }

    private View buildTouchDpadOverlay() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setPadding(dp(8), dp(8), dp(8), dp(8));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0x99121620);
        bg.setCornerRadius(dp(14));
        bg.setStroke(dp(1), 0x88FFD54F);
        box.setBackground(bg);

        Button up = makeMiniBtn("▲");
        up.setOnClickListener(v -> navigateDvd(MediaPlayer.Navigate.Up));
        box.addView(up);

        LinearLayout mid = new LinearLayout(this);
        mid.setOrientation(LinearLayout.HORIZONTAL);
        Button left = makeMiniBtn("◀");
        left.setOnClickListener(v -> navigateDvd(MediaPlayer.Navigate.Left));
        Button ok = makeMiniBtn("OK");
        ok.setOnClickListener(v -> navigateDvd(MediaPlayer.Navigate.Activate));
        Button right = makeMiniBtn("▶");
        right.setOnClickListener(v -> navigateDvd(MediaPlayer.Navigate.Right));
        mid.addView(left);
        mid.addView(ok);
        mid.addView(right);
        box.addView(mid);

        Button down = makeMiniBtn("▼");
        down.setOnClickListener(v -> navigateDvd(MediaPlayer.Navigate.Down));
        box.addView(down);

        return box;
    }

    private void navigateDvd(int nav) {
        if (mediaPlayer != null) mediaPlayer.navigate(nav);
        resetHudTimer();
    }

    private void forwardTouchToVlc(MotionEvent e) {
        if (mediaPlayer == null) return;
        try {
            IVLCVout vout = mediaPlayer.getVLCVout();
            vout.sendMouseEvent(MotionEvent.ACTION_DOWN, 0, (int) e.getX(), (int) e.getY());
            vout.sendMouseEvent(MotionEvent.ACTION_UP, 0, (int) e.getX(), (int) e.getY());
        } catch (Exception ignored) {}
    }

    private void startPlayback() {
        releaseVlc();

        ArrayList<String> opts = new ArrayList<>();
        opts.add("--aout=android_audiotrack");
        opts.add("--subsdec-encoding=UTF-8");

        if (mode == MODE_DISC_DVDNAV) {
            opts.add("--codec=avcodec,all");
            opts.add("--avcodec-hw=none");
            opts.add("--deinterlace=-1");
            opts.add("--disc-caching=1000");
            opts.add("--network-caching=1000");
            opts.add("--file-caching=1000");
            opts.add("--dvdnav-menu");
            txtBadge.setText("DVD MENU");
        } else {
            opts.add("--avcodec-hw=any");
            opts.add("--avcodec-fast");
            opts.add("--drop-late-frames");
            opts.add("--skip-frames");
            opts.add("--network-caching=" + (mode == MODE_DISC_TITLE ? 1000 : (isTv ? 5000 : 8000)));
            opts.add("--file-caching=3000");
            if (hrtfEnabled && !isTv) {
                opts.add("--audio-filter=headphone");
                opts.add("--headphone-dim=10");
                txtBadge.setText("HRTF 3D");
            } else {
                txtBadge.setText(mode == MODE_DISC_TITLE ? "ĐĨA QUANG" : (smbPath != null ? "SMB" : "LOCAL"));
            }
        }

        libVlc = new LibVLC(this, opts);
        mediaPlayer = new MediaPlayer(libVlc);
        mediaPlayer.attachViews(videoLayout, null, true, false);
        mediaPlayer.setEventListener(event -> {
            if (event.type == MediaPlayer.Event.Playing) {
                uiHandler.post(() -> {
                    btnPlayPause.setText("⏸");
                    applyPendingResume();
                });
            } else if (event.type == MediaPlayer.Event.Paused) {
                uiHandler.post(() -> btnPlayPause.setText("▶"));
            } else if (event.type == MediaPlayer.Event.EndReached) {
                uiHandler.post(() -> {
                    clearResume();
                    finish();
                });
            } else if (event.type == MediaPlayer.Event.EncounteredError) {
                uiHandler.post(this::handleVlcError);
            }
        });

        new Thread(() -> {
            try {
                String finalUrl = mediaUri;
                String finalSubUrl = null;
                if (mode == MODE_FILE && smbPath != null && !smbPath.isEmpty()) {
                    finalUrl = SmbHttpProxy.getInstance().buildStreamUrl(smbPath, smbSize);
                    if (subPath != null && !subPath.isEmpty()) {
                        finalSubUrl = subIsSmb ? SmbHttpProxy.getInstance().buildStreamUrl(subPath, 0) : Uri.fromFile(new java.io.File(subPath)).toString();
                    }
                } else if (mode == MODE_FILE && subPath != null && !subPath.isEmpty()) {
                    finalSubUrl = Uri.fromFile(new java.io.File(subPath)).toString();
                }

                String urlToPlay = finalUrl;
                String subToAdd = finalSubUrl;
                uiHandler.post(() -> {
                    if (isFinishing() || libVlc == null || mediaPlayer == null) return;
                    Media m = new Media(libVlc, Uri.parse(urlToPlay));
                    if (mode == MODE_DISC_DVDNAV) {
                        m.addOption(":demux=dvdnav");
                        m.addOption(":dvdnav-menu");
                    } else {
                        m.setHWDecoderEnabled(true, false);
                    }
                    int vlcStereo = stereoMode == 1 ? 3 : (stereoMode == 2 ? 4 : 1);
                    m.addOption(":stereo-mode=" + vlcStereo);
                    if (subToAdd != null) {
                        m.addSlave(new IMedia.Slave(IMedia.Slave.Type.Subtitle, 4, subToAdd));
                    }
                    mediaPlayer.setMedia(m);
                    m.release();
                    mediaPlayer.play();
                    uiHandler.removeCallbacks(progressTask);
                    uiHandler.post(progressTask);
                });
            } catch (Exception e) {
                uiHandler.post(() -> {
                    Toast.makeText(this, "Lỗi phát video: " + e.getMessage(), Toast.LENGTH_LONG).show();
                    finish();
                });
            }
        }, "P606-PlayerStart").start();
    }

    private void handleVlcError() {
        if (mode == MODE_DISC_DVDNAV && !fallbackTriggered && discFallbackUrl != null && !discFallbackUrl.isEmpty()) {
            fallbackTriggered = true;
            mode = MODE_DISC_TITLE;
            mediaUri = discFallbackUrl;
            Toast.makeText(this, "Chuyển sang phát trực tiếp phần phim DVD...", Toast.LENGTH_SHORT).show();
            startPlayback();
            return;
        }
        Toast.makeText(this, "Không thể phát nguồn video này", Toast.LENGTH_LONG).show();
    }

    private void applyPendingResume() {
        if (resumeApplied || mediaPlayer == null) return;
        resumeApplied = true;
        long targetMs = 0;
        if (mode == MODE_FILE && resumeKey != null && !resumeKey.isEmpty()) {
            targetMs = getSharedPreferences(RESUME_PREF, MODE_PRIVATE).getLong(resumeKey, 0);
        } else if (mode == MODE_DISC_TITLE && discStartMs > 5000) {
            targetMs = discStartMs;
        }
        if (targetMs > 5000) {
            long dur = getEffectiveDurationMs();
            if (dur <= 0 || targetMs < dur - 10000) {
                mediaPlayer.setTime(targetMs);
                Toast.makeText(this, "Tiếp tục từ " + formatMs(targetMs), Toast.LENGTH_SHORT).show();
            }
        }
    }

    private void saveResumeState() {
        if (mediaPlayer == null) return;
        long pos = mediaPlayer.getTime();
        if (pos < 5000) return;
        if (mode == MODE_FILE && resumeKey != null && !resumeKey.isEmpty()) {
            getSharedPreferences(RESUME_PREF, MODE_PRIVATE).edit().putLong(resumeKey, pos).apply();
        } else if (mode != MODE_FILE && discId != null && !discId.isEmpty()) {
            DiscResumeStore.save(this, discId, discPartIndex, pos,
                    mediaPlayer.getAudioTrack(), mediaPlayer.getSpuTrack());
        }
    }

    private void clearResume() {
        if (mode == MODE_FILE && resumeKey != null) {
            getSharedPreferences(RESUME_PREF, MODE_PRIVATE).edit().remove(resumeKey).apply();
        } else if (mode != MODE_FILE && discId != null) {
            DiscResumeStore.clear(this, discId);
        }
    }

    private void startEjectWatcher() {
        ejectWatcherRunning = true;
        Thread t = new Thread(() -> {
            while (ejectWatcherRunning && !isFinishing()) {
                try { Thread.sleep(500); } catch (InterruptedException e) { break; }
                UsbScsiBridge b = UsbScsiBridge.getActiveBridge();
                if (b == null || b.isDiscEjectedOrMissing()) {
                    uiHandler.post(() -> {
                        if (!isFinishing()) {
                            saveResumeState();
                            Toast.makeText(this, "Đã mở khay đĩa — dừng phát", Toast.LENGTH_SHORT).show();
                            setResult(RESULT_TRAY_OPENED);
                            finish();
                        }
                    });
                    break;
                }
            }
        }, "P606-EjectWatcher");
        t.setDaemon(true);
        t.start();
    }

    private void togglePlayPause() {
        if (mediaPlayer == null) return;
        if (mediaPlayer.isPlaying()) mediaPlayer.pause();
        else mediaPlayer.play();
        resetHudTimer();
    }

    private void seekRelative(long deltaMs) {
        if (mediaPlayer == null) return;
        long now = Math.max(0, mediaPlayer.getTime() + deltaMs);
        mediaPlayer.setTime(now);
        Toast.makeText(this, (deltaMs > 0 ? "+" : "") + (deltaMs / 1000) + "s (" + formatMs(now) + ")", Toast.LENGTH_SHORT).show();
        resetHudTimer();
    }

    private void cycleAudioTrack() {
        if (mediaPlayer == null) return;
        MediaPlayer.TrackDescription[] tracks = mediaPlayer.getAudioTracks();
        if (tracks == null || tracks.length == 0) {
            Toast.makeText(this, "Không có kênh âm thanh khác", Toast.LENGTH_SHORT).show();
            return;
        }
        int cur = mediaPlayer.getAudioTrack();
        int idx = 0;
        for (int i = 0; i < tracks.length; i++) {
            if (tracks[i].id == cur) { idx = i; break; }
        }
        MediaPlayer.TrackDescription next = tracks[(idx + 1) % tracks.length];
        mediaPlayer.setAudioTrack(next.id);
        Toast.makeText(this, "Âm thanh: " + next.name, Toast.LENGTH_SHORT).show();
        resetHudTimer();
    }

    private void cycleSubTrack() {
        if (mediaPlayer == null) return;
        MediaPlayer.TrackDescription[] tracks = mediaPlayer.getSpuTracks();
        if (tracks == null || tracks.length == 0) {
            Toast.makeText(this, "Không có phụ đề", Toast.LENGTH_SHORT).show();
            return;
        }
        int cur = mediaPlayer.getSpuTrack();
        int idx = 0;
        for (int i = 0; i < tracks.length; i++) {
            if (tracks[i].id == cur) { idx = i; break; }
        }
        MediaPlayer.TrackDescription next = tracks[(idx + 1) % tracks.length];
        mediaPlayer.setSpuTrack(next.id);
        Toast.makeText(this, "Phụ đề: " + next.name, Toast.LENGTH_SHORT).show();
        resetHudTimer();
    }

    private void toggleHrtf() {
        saveResumeState();
        hrtfEnabled = !hrtfEnabled;
        getSharedPreferences("p606_media_player_prefs", MODE_PRIVATE)
                .edit().putBoolean("hrtf_enabled", hrtfEnabled).apply();
        btnExtra.setText(hrtfEnabled ? "3D✓" : "3D");
        GradientDrawable bg = new GradientDrawable();
        if (hrtfEnabled) {
            bg.setColor(0xFFFFD54F);
            bg.setCornerRadius(dp(16));
            btnExtra.setTextColor(0xFF0E121A);
            btnExtra.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        } else {
            bg.setColor(0xCC1B2230);
            bg.setCornerRadius(dp(16));
            bg.setStroke(dp(1), 0x44FFD54F);
            btnExtra.setTextColor(Color.WHITE);
            btnExtra.setTypeface(android.graphics.Typeface.DEFAULT);
        }
        btnExtra.setBackground(bg);
        Toast.makeText(this, hrtfEnabled ? "Âm thanh tai nghe HRTF 3D: Bật (giữ mặc định)" : "Âm thanh tai nghe HRTF 3D: Tắt", Toast.LENGTH_SHORT).show();
        resumeApplied = false;
        startPlayback();
    }

    private void cycleKaraokeStereo() {
        saveResumeState();
        stereoMode = (stereoMode + 1) % 3;
        String shortLbl = stereoMode == 0 ? "ST" : (stereoMode == 1 ? "L" : "R");
        String fullLbl = stereoMode == 0 ? "Stereo" : (stereoMode == 1 ? "Kênh Trái" : "Kênh Phải");
        btnExtra.setText(shortLbl);
        Toast.makeText(this, "Kênh âm thanh: " + fullLbl, Toast.LENGTH_SHORT).show();
        if (mediaPlayer != null) discStartMs = Math.max(0, mediaPlayer.getTime());
        resumeApplied = false;
        startPlayback();
    }

    private void toggleOrientation() {
        int cur = getRequestedOrientation();
        if (cur == ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT) {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        } else {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT);
        }
    }

    private long getEffectiveDurationMs() {
        long d = mediaPlayer != null ? mediaPlayer.getLength() : 0;
        return d > 0 ? d : discDurationMs;
    }

    private void updateProgressUi() {
        if (mediaPlayer == null || userSeeking) return;
        long pos = Math.max(0, mediaPlayer.getTime());
        long len = getEffectiveDurationMs();
        txtTime.setText(formatMs(pos) + " / " + formatMs(len));
        if (len > 0) {
            int p = (int) Math.min(1000, (pos * 1000L) / len);
            seekBar.setProgress(p);
        }
    }

    private void setHudVisible(boolean visible) {
        hudVisible = visible;
        if (hudRoot != null) hudRoot.setVisibility(visible ? View.VISIBLE : View.GONE);
        if (visible) resetHudTimer();
    }

    private void resetHudTimer() {
        uiHandler.removeCallbacks(hideHudTask);
        uiHandler.postDelayed(hideHudTask, 5000);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            int code = event.getKeyCode();
            if (mode == MODE_DISC_DVDNAV && !hudVisible && mediaPlayer != null) {
                if (code == KeyEvent.KEYCODE_DPAD_UP) { navigateDvd(MediaPlayer.Navigate.Up); return true; }
                if (code == KeyEvent.KEYCODE_DPAD_DOWN) { navigateDvd(MediaPlayer.Navigate.Down); return true; }
                if (code == KeyEvent.KEYCODE_DPAD_LEFT) { navigateDvd(MediaPlayer.Navigate.Left); return true; }
                if (code == KeyEvent.KEYCODE_DPAD_RIGHT) { navigateDvd(MediaPlayer.Navigate.Right); return true; }
                if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER) {
                    navigateDvd(MediaPlayer.Navigate.Activate); return true;
                }
            }
            if (code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || code == KeyEvent.KEYCODE_SPACE) {
                togglePlayPause();
                return true;
            }
            if (!hudVisible) {
                if (code == KeyEvent.KEYCODE_DPAD_LEFT) { seekRelative(-15000); return true; }
                if (code == KeyEvent.KEYCODE_DPAD_RIGHT) { seekRelative(15000); return true; }
                if (code == KeyEvent.KEYCODE_DPAD_UP) { seekRelative(60000); return true; }
                if (code == KeyEvent.KEYCODE_DPAD_DOWN) { seekRelative(-60000); return true; }
                if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_MENU) {
                    setHudVisible(true);
                    return true;
                }
            } else {
                resetHudTimer();
            }
        }
        return super.dispatchKeyEvent(event);
    }

    private void releaseVlc() {
        uiHandler.removeCallbacks(progressTask);
        if (mediaPlayer != null) {
            try { mediaPlayer.stop(); } catch (Exception ignored) {}
            try { mediaPlayer.detachViews(); } catch (Exception ignored) {}
            try { mediaPlayer.release(); } catch (Exception ignored) {}
            mediaPlayer = null;
        }
        if (libVlc != null) {
            try { libVlc.release(); } catch (Exception ignored) {}
            libVlc = null;
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        saveResumeState();
        if (mediaPlayer != null && mediaPlayer.isPlaying()) mediaPlayer.pause();
    }

    @Override
    protected void onDestroy() {
        ejectWatcherRunning = false;
        saveResumeState();
        uiHandler.removeCallbacksAndMessages(null);
        releaseVlc();
        super.onDestroy();
    }

    private Button makeHudBtn(String text, boolean primary) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(primary ? 0xFF0E121A : Color.WHITE);
        b.setTextSize(12.5f);
        b.setAllCaps(false);
        b.setSingleLine(true);
        b.setGravity(Gravity.CENTER);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(dp(primary ? 18 : 12), 0, dp(primary ? 18 : 12), 0);
        GradientDrawable bg = new GradientDrawable();
        if (primary) {
            bg.setColor(0xFFFFD54F);
            bg.setCornerRadius(dp(17));
            b.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        } else {
            bg.setColor(0xCC1E2533);
            bg.setCornerRadius(dp(16));
            bg.setStroke(dp(1), 0x55FFD54F);
        }
        b.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(32));
        lp.setMargins(dp(4), 0, dp(4), 0);
        b.setLayoutParams(lp);
        return b;
    }

    private Button makeCompactCtrlBtn(String text, boolean primary) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(primary ? 0xFF0E121A : Color.WHITE);
        b.setTextSize(primary ? 15f : 12f);
        b.setAllCaps(false);
        b.setSingleLine(true);
        b.setGravity(Gravity.CENTER);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(0, 0, 0, 0);
        GradientDrawable bg = new GradientDrawable();
        if (primary) {
            bg.setColor(0xFFFFD54F);
            bg.setCornerRadius(dp(18));
            b.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        } else {
            bg.setColor(0xCC1B2230);
            bg.setCornerRadius(dp(16));
            bg.setStroke(dp(1), 0x44FFD54F);
        }
        b.setBackground(bg);
        int width = primary ? dp(52) : dp(42);
        int height = dp(34);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(width, height);
        lp.setMargins(dp(4), 0, dp(4), 0);
        b.setLayoutParams(lp);
        return b;
    }

    private Button makeMiniBtn(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(0xFFFFD54F);
        b.setTextSize(14);
        b.setAllCaps(false);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF222A3A);
        bg.setCornerRadius(dp(8));
        b.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(44), dp(40));
        lp.setMargins(dp(3), dp(3), dp(3), dp(3));
        b.setLayoutParams(lp);
        return b;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private static String formatMs(long ms) {
        if (ms <= 0) return "00:00";
        long sec = ms / 1000L;
        long h = sec / 3600;
        long m = (sec % 3600) / 60;
        long s = sec % 60;
        if (h > 0) return String.format(Locale.US, "%d:%02d:%02d", h, m, s);
        return String.format(Locale.US, "%02d:%02d", m, s);
    }
}
