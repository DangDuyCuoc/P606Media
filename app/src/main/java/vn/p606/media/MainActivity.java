package vn.p606.media;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.media.ThumbnailUtils;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.hierynomus.msfscc.FileAttributes;
import com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import vn.p606.media.disc.DiscPanelController;
import vn.p606.media.metadata.MetadataFetcher;
import vn.p606.media.model.MediaItem;
import vn.p606.media.player.MediaPlayerActivity;
import vn.p606.media.smb.SmbHttpProxy;
import vn.p606.media.smb.SmbSettings;

/**
 * Main entry point for P6-06 Media (vn.p606.media).
 * Clean Pro Black & Gold UI with hamburger source drawer, smart TV Series grouping,
 * automatic Video Clip separation (.noscrape / Dolby Atmos / Demo), and integrated USB CD/DVD drive.
 */
public class MainActivity extends Activity {
    private static final int TAB_SMB = 0;
    private static final int TAB_LOCAL = 1;
    private static final int TAB_DISC = 2;
    private static final int REQ_STORAGE_PERM = 1001;

    private static final Set<String> VIDEO_EXTS = new HashSet<>(Arrays.asList(
            ".mp4", ".mkv", ".avi", ".mov", ".m4v", ".ts", ".m2ts", ".mts",
            ".webm", ".wmv", ".flv", ".mpg", ".mpeg", ".vob"
    ));
    private static final Set<String> SUB_EXTS = new HashSet<>(Arrays.asList(
            ".srt", ".ass", ".ssa", ".vtt"
    ));
    private static final Set<String> IMG_EXTS = new HashSet<>(Arrays.asList(
            ".jpg", ".jpeg", ".png", ".webp"
    ));
    private static final Pattern EP_NUM_PATTERN = Pattern.compile(
            "(?i)(?:S\\d{1,2}E|E|Ep\\.?\\s*|Tap\\s*|Tập\\s*|Part\\s*)(\\d{1,3})|^(\\d{1,3})[.\\s_-]"
    );

    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService scanExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService metaExecutor = Executors.newFixedThreadPool(3);

    private boolean isTv;
    private int currentTab = TAB_SMB;
    private String selectedCategory = "Phim";

    private SmbSettings smbSettings;
    private MetadataFetcher metaFetcher;
    private DiscPanelController discController;

    private final List<MediaItem> smbItems = new ArrayList<>();
    private final List<MediaItem> localItems = new ArrayList<>();

    private Button btnMenu;
    private TextView txtSourceChip;
    private TextView txtStatus;
    private HorizontalScrollView catScroll;
    private LinearLayout catBar;
    private ScrollView mediaScroll;
    private LinearLayout mediaGrid;
    private FrameLayout contentFrame;
    private View mediaContainer;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        PackageManager pm = getPackageManager();
        isTv = pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
                || pm.hasSystemFeature(PackageManager.FEATURE_TELEVISION);

        smbSettings = SmbSettings.load(this);
        SmbHttpProxy.getInstance().configure(smbSettings);
        metaFetcher = new MetadataFetcher(this);
        discController = new DiscPanelController(this);

        buildUi();
        requestStoragePermissionsIfNeeded();

        if (handleUsbIntent(getIntent())) {
            switchTab(TAB_DISC);
        } else {
            switchTab(TAB_SMB);
            refreshSmbAsync();
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (handleUsbIntent(intent)) {
            switchTab(TAB_DISC);
        }
    }

    private boolean handleUsbIntent(Intent intent) {
        if (intent != null && UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(intent.getAction())) {
            UsbDevice dev = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            if (dev != null) {
                discController.onUsbAttached(dev);
                return true;
            }
        }
        return false;
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (discController != null) {
            discController.onActivityResult(requestCode, resultCode, data);
        }
    }

    @Override
    protected void onDestroy() {
        if (discController != null) discController.destroy();
        scanExecutor.shutdownNow();
        metaExecutor.shutdownNow();
        super.onDestroy();
    }

    private void requestStoragePermissionsIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.READ_MEDIA_VIDEO) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{
                        Manifest.permission.READ_MEDIA_VIDEO,
                        Manifest.permission.READ_MEDIA_AUDIO
                }, REQ_STORAGE_PERM);
            }
        } else if (Build.VERSION.SDK_INT >= 23) {
            if (checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{
                        Manifest.permission.READ_EXTERNAL_STORAGE,
                        Manifest.permission.WRITE_EXTERNAL_STORAGE
                }, REQ_STORAGE_PERM);
            }
        }
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF0A0D12);

        // Clean single-line Pro Header: [☰]  P6-06 MEDIA        [SMB ▾] [↻]
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(12), dp(10), dp(12), dp(10));
        header.setBackgroundColor(0xFF10141D);

        btnMenu = makeIconBtn("☰");
        btnMenu.setOnClickListener(this::showHamburgerMenu);
        header.addView(btnMenu);

        TextView brand = new TextView(this);
        brand.setText("P6-06 MEDIA");
        brand.setTextColor(0xFFFFD54F);
        brand.setTypeface(Typeface.DEFAULT_BOLD);
        brand.setTextSize(isTv ? 21 : 18);
        brand.setLetterSpacing(0.06f);
        brand.setPadding(dp(12), 0, dp(8), 0);
        header.addView(brand, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        txtSourceChip = new TextView(this);
        txtSourceChip.setText("Kho Phim");
        txtSourceChip.setTextColor(0xFFB0BEC5);
        txtSourceChip.setTextSize(12.5f);
        txtSourceChip.setTypeface(Typeface.DEFAULT_BOLD);
        txtSourceChip.setGravity(Gravity.CENTER);
        txtSourceChip.setPadding(dp(10), 0, dp(10), 0);
        LinearLayout.LayoutParams chipLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(34));
        chipLp.rightMargin = dp(4);
        header.addView(txtSourceChip, chipLp);

        Button btnRefresh = makeIconBtn("↻");
        btnRefresh.setOnClickListener(v -> {
            if (currentTab == TAB_SMB) refreshSmbAsync();
            else if (currentTab == TAB_LOCAL) refreshLocalAsync();
            else discController.scanForUsbDrive(true);
        });
        header.addView(btnRefresh);

        root.addView(header);

        // Subtle gold divider line
        View divider = new View(this);
        divider.setBackgroundColor(0x33FFD54F);
        root.addView(divider, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)));

        // Content Frame
        contentFrame = new FrameLayout(this);
        root.addView(contentFrame, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // Media Browser Container (SMB + Local)
        LinearLayout mediaBox = new LinearLayout(this);
        mediaBox.setOrientation(LinearLayout.VERTICAL);
        mediaContainer = mediaBox;

        // Category tab bar + compact status on same horizontal strip
        LinearLayout subStrip = new LinearLayout(this);
        subStrip.setOrientation(LinearLayout.HORIZONTAL);
        subStrip.setGravity(Gravity.CENTER_VERTICAL);
        subStrip.setPadding(dp(12), dp(8), dp(12), dp(6));

        catScroll = new HorizontalScrollView(this);
        catScroll.setHorizontalScrollBarEnabled(false);
        catBar = new LinearLayout(this);
        catBar.setOrientation(LinearLayout.HORIZONTAL);
        catScroll.addView(catBar);
        subStrip.addView(catScroll, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        txtStatus = new TextView(this);
        txtStatus.setTextColor(0xFF78909C);
        txtStatus.setTextSize(11);
        txtStatus.setPadding(dp(8), 0, 0, 0);
        subStrip.addView(txtStatus);
        mediaBox.addView(subStrip);

        mediaScroll = new ScrollView(this);
        mediaGrid = new LinearLayout(this);
        mediaGrid.setOrientation(LinearLayout.VERTICAL);
        mediaGrid.setPadding(dp(8), dp(2), dp(8), dp(20));
        mediaScroll.addView(mediaGrid);
        mediaBox.addView(mediaScroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        contentFrame.addView(mediaContainer, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        View discView = discController.getView();
        discView.setVisibility(View.GONE);
        contentFrame.addView(discView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        setContentView(root);
    }

    private void showHamburgerMenu(View anchor) {
        PopupMenu popup = new PopupMenu(this, anchor);
        popup.getMenu().add(0, 1, 0, (currentTab == TAB_SMB ? "✓ " : "   ") + "Kho Phim (SMB)");
        popup.getMenu().add(0, 2, 1, (currentTab == TAB_LOCAL ? "✓ " : "   ") + "USB / Bộ nhớ máy");
        popup.getMenu().add(0, 3, 2, (currentTab == TAB_DISC ? "✓ " : "   ") + "Đĩa CD/DVD (USB)");
        popup.getMenu().add(1, 5, 3, "⚙  Cài đặt Server SMB");

        popup.setOnMenuItemClickListener(item -> {
            switch (item.getItemId()) {
                case 1:
                    switchTab(TAB_SMB);
                    if (smbItems.isEmpty()) refreshSmbAsync();
                    return true;
                case 2:
                    switchTab(TAB_LOCAL);
                    if (localItems.isEmpty()) refreshLocalAsync();
                    return true;
                case 3:
                    switchTab(TAB_DISC);
                    return true;
                case 5:
                    showSettingsDialog();
                    return true;
                default:
                    return false;
            }
        });
        popup.show();
    }

    private void switchTab(int tab) {
        currentTab = tab;
        selectedCategory = (tab == TAB_SMB) ? "Phim" : "Tất cả";

        if (tab == TAB_SMB) txtSourceChip.setText("Kho Phim");
        else if (tab == TAB_LOCAL) txtSourceChip.setText("USB / Máy");
        else txtSourceChip.setText("Đĩa CD/DVD");

        boolean isDisc = (tab == TAB_DISC);
        mediaContainer.setVisibility(isDisc ? View.GONE : View.VISIBLE);
        discController.getView().setVisibility(isDisc ? View.VISIBLE : View.GONE);
        discController.setActive(isDisc);

        if (!isDisc) {
            updateStatusText();
            renderCategoryTabsAndGrid();
        }
    }

    private void updateStatusText() {
        if (currentTab == TAB_SMB) {
            txtStatus.setText(smbSettings.host);
        } else if (currentTab == TAB_LOCAL) {
            txtStatus.setText(localItems.size() + " mục");
        }
    }

    private void refreshSmbAsync() {
        txtStatus.setText("Đang quét...");
        scanExecutor.execute(() -> {
            List<MediaItem> found = new ArrayList<>();
            try {
                SmbHttpProxy proxy = SmbHttpProxy.getInstance();
                proxy.configure(smbSettings);
                String base = smbSettings.basePath == null ? "" : smbSettings.basePath.replace('/', '\\').trim();
                while (base.startsWith("\\")) base = base.substring(1);
                while (base.endsWith("\\")) base = base.substring(0, base.length() - 1);

                List<FileIdBothDirectoryInformation> topEntries = proxy.listDirectory(smbSettings, base);
                for (FileIdBothDirectoryInformation info : topEntries) {
                    String name = info.getFileName();
                    if (name == null || ".".equals(name) || "..".equals(name) || name.startsWith(".")) continue;
                    boolean isDir = (info.getFileAttributes() & FileAttributes.FILE_ATTRIBUTE_DIRECTORY.getValue()) != 0;
                    String fullPath = base.isEmpty() ? name : (base + "\\" + name);
                    if (isDir) {
                        boolean parentIsClip = isClipFolderName(name);
                        scanSmbFolder(proxy, fullPath, name, parentIsClip, 0, found);
                    } else if (isVideoFile(name) && info.getEndOfFile() > 2_000_000L) {
                        boolean clip = isClipFileName(name, info.getEndOfFile());
                        MediaItem mi = new MediaItem(cleanDisplayName(name), clip ? "Video Clip" : "Phim",
                                fullPath, info.getEndOfFile(), MediaItem.SOURCE_SMB);
                        mi.isClip = clip;
                        if (!clip) applyCachedViTitle(mi);
                        found.add(mi);
                    }
                }
                Collections.sort(found, Comparator.comparing(a -> a.getShownTitle().toLowerCase(Locale.US)));
                uiHandler.post(() -> {
                    smbItems.clear();
                    smbItems.addAll(found);
                    if (currentTab == TAB_SMB) {
                        updateStatusText();
                        renderCategoryTabsAndGrid();
                    }
                });
            } catch (Exception e) {
                uiHandler.post(() -> {
                    if (currentTab == TAB_SMB) {
                        txtStatus.setText("Lỗi SMB");
                        Toast.makeText(this, "Không kết nối được SMB (" + smbSettings.host + "): " + e.getMessage(), Toast.LENGTH_LONG).show();
                    }
                });
            }
        });
    }

    private void scanSmbFolder(SmbHttpProxy proxy, String dirPath, String folderName,
                               boolean inheritedClip, int depth, List<MediaItem> out) {
        if (depth > 3 || out.size() > 800) return;
        try {
            List<FileIdBothDirectoryInformation> entries = proxy.listDirectory(smbSettings, dirPath);
            boolean hasNoScrape = false;
            Map<String, String> subs = new HashMap<>();
            Map<String, String> exactThumbs = new HashMap<>();
            String folderPoster = null;
            List<FileIdBothDirectoryInformation> videos = new ArrayList<>();
            List<FileIdBothDirectoryInformation> subDirs = new ArrayList<>();

            for (FileIdBothDirectoryInformation info : entries) {
                String name = info.getFileName();
                if (name == null || ".".equals(name) || "..".equals(name)) continue;
                if (".noscrape".equalsIgnoreCase(name)) {
                    hasNoScrape = true;
                    continue;
                }
                if (name.startsWith(".")) continue;
                boolean isDir = (info.getFileAttributes() & FileAttributes.FILE_ATTRIBUTE_DIRECTORY.getValue()) != 0;
                String childPath = dirPath + "\\" + name;
                if (isDir) {
                    subDirs.add(info);
                } else {
                    String lo = name.toLowerCase(Locale.US);
                    if (isVideoFile(lo) && info.getEndOfFile() > 2_000_000L) {
                        videos.add(info);
                    } else if (isSubFile(lo)) {
                        subs.put(stripExt(lo), childPath);
                    } else if (isImgFile(lo)) {
                        exactThumbs.put(stripExt(lo), childPath);
                        if (lo.startsWith("poster") || lo.startsWith("folder") || lo.startsWith("cover") || folderPoster == null) {
                            folderPoster = childPath;
                        }
                    }
                }
            }

            boolean isClipDir = inheritedClip || hasNoScrape || isClipFolderName(folderName);

            // Detect TV Series folder: depth >= 1 (e.g. movies/Tay Du Ky 1986/) with >= 2 episode videos
            boolean looksLikeSeries = !isClipDir && depth >= 1 && videos.size() >= 2 && isSeriesVideoList(videos);

            if (looksLikeSeries) {
                MediaItem seriesCard = new MediaItem(cleanDisplayName(folderName), "Phim",
                        dirPath, 0, MediaItem.SOURCE_SMB);
                seriesCard.posterPath = folderPoster;
                applyCachedViTitle(seriesCard);

                for (FileIdBothDirectoryInformation v : videos) {
                    String vName = v.getFileName();
                    String childPath = dirPath + "\\" + vName;
                    String baseLo = stripExt(vName.toLowerCase(Locale.US));
                    MediaItem ep = new MediaItem(stripExt(vName), "Phim", childPath, v.getEndOfFile(), MediaItem.SOURCE_SMB);
                    ep.subtitlePath = subs.get(baseLo);
                    seriesCard.episodes.add(ep);
                }
                Collections.sort(seriesCard.episodes, (a, b) -> {
                    int na = extractEpisodeNumber(a.title);
                    int nb = extractEpisodeNumber(b.title);
                    if (na != nb) return Integer.compare(na, nb);
                    return a.title.compareToIgnoreCase(b.title);
                });
                out.add(seriesCard);
            } else {
                for (FileIdBothDirectoryInformation v : videos) {
                    String vName = v.getFileName();
                    String childPath = dirPath + "\\" + vName;
                    String baseLo = stripExt(vName.toLowerCase(Locale.US));
                    boolean clip = isClipDir || isClipFileName(vName, v.getEndOfFile());

                    String rawForMeta = (videos.size() == 1 && depth >= 1 && !clip) ? folderName : stripExt(vName);
                    MediaItem item = new MediaItem(cleanDisplayName(rawForMeta),
                            clip ? "Video Clip" : "Phim", childPath, v.getEndOfFile(), MediaItem.SOURCE_SMB);
                    item.isClip = clip;
                    item.subtitlePath = subs.get(baseLo);
                    if (item.subtitlePath == null && videos.size() == 1 && !subs.isEmpty()) {
                        item.subtitlePath = subs.values().iterator().next();
                    }
                    // Prefer exact matching thumbnail (especially for Video Clip), fallback to folder poster
                    item.posterPath = exactThumbs.get(baseLo);
                    if (item.posterPath == null && (videos.size() == 1 || !clip)) {
                        item.posterPath = folderPoster;
                    }
                    if (!clip) applyCachedViTitle(item);
                    out.add(item);
                }
            }

            for (FileIdBothDirectoryInformation sd : subDirs) {
                String sdName = sd.getFileName();
                scanSmbFolder(proxy, dirPath + "\\" + sdName, sdName, isClipDir, depth + 1, out);
            }
        } catch (Exception ignored) {}
    }

    private static boolean isSeriesVideoList(List<FileIdBothDirectoryInformation> videos) {
        int epMatches = 0;
        int clipMatches = 0;
        for (FileIdBothDirectoryInformation v : videos) {
            String n = v.getFileName();
            if (isClipFileName(n, v.getEndOfFile())) clipMatches++;
            if (extractEpisodeNumber(n) > 0) epMatches++;
        }
        if (clipMatches > videos.size() / 2) return false;
        return epMatches >= 2 || (videos.size() >= 3 && clipMatches == 0);
    }

    private static int extractEpisodeNumber(String name) {
        if (name == null) return -1;
        Matcher m = EP_NUM_PATTERN.matcher(name);
        if (m.find()) {
            String g = m.group(1) != null ? m.group(1) : m.group(2);
            if (g != null) {
                try { return Integer.parseInt(g); } catch (Exception ignored) {}
            }
        }
        return -1;
    }

    private static boolean isClipFolderName(String name) {
        if (name == null) return false;
        String lo = name.toLowerCase(Locale.US);
        return lo.contains("clip") || lo.contains("atmos") || lo.contains("dolby")
                || lo.contains("demo") || lo.contains("music") || lo.contains("nhac")
                || lo.contains("bolero") || lo.contains("short") || lo.contains("trailer")
                || lo.contains("test") || lo.contains("thx");
    }

    private static boolean isClipFileName(String name, long sizeBytes) {
        if (name == null) return false;
        String lo = name.toLowerCase(Locale.US);
        if (lo.contains("dolby atmos") || lo.contains("dolby_atmos") || lo.contains("thx ")
                || lo.contains("dts:x") || lo.contains("dts-x") || lo.contains("ambilight")
                || lo.contains("demo") || lo.contains("trailer") || lo.contains("test clip")) {
            return true;
        }
        return sizeBytes > 0 && sizeBytes < 180_000_000L && extractEpisodeNumber(name) < 0;
    }

    private void refreshLocalAsync() {
        txtStatus.setText("Đang quét...");
        scanExecutor.execute(() -> {
            List<MediaItem> found = new ArrayList<>();
            Set<String> seen = new HashSet<>();

            for (File root : findUsbRoots()) {
                scanLocalDir(root, "USB", 0, found, seen);
            }

            try (Cursor c = getContentResolver().query(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    new String[]{MediaStore.Video.Media.DATA, MediaStore.Video.Media.DISPLAY_NAME, MediaStore.Video.Media.SIZE},
                    MediaStore.Video.Media.SIZE + " >= 200000",
                    null,
                    MediaStore.Video.Media.DATE_MODIFIED + " DESC"
            )) {
                if (c != null) {
                    int count = 0;
                    while (c.moveToNext() && count < 200) {
                        String p = c.getString(0);
                        String n = c.getString(1);
                        long sz = c.getLong(2);
                        if (p != null && seen.add(p) && new File(p).isFile()) {
                            found.add(new MediaItem(stripExt(n != null ? n : new File(p).getName()),
                                    "Bộ nhớ máy", p, sz, MediaItem.SOURCE_LOCAL));
                            count++;
                        }
                    }
                }
            } catch (Exception ignored) {}

            File ext = Environment.getExternalStorageDirectory();
            if (ext != null && ext.isDirectory()) {
                for (String sub : new String[]{"Movies", "Download", "Video", "DCIM"}) {
                    File d = new File(ext, sub);
                    if (d.isDirectory()) scanLocalDir(d, "Bộ nhớ máy", 0, found, seen);
                }
            }

            uiHandler.post(() -> {
                localItems.clear();
                localItems.addAll(found);
                if (currentTab == TAB_LOCAL) {
                    updateStatusText();
                    renderCategoryTabsAndGrid();
                }
            });
        });
    }

    private List<File> findUsbRoots() {
        List<File> roots = new ArrayList<>();
        for (String base : new String[]{"/storage", "/mnt/media_rw"}) {
            File dir = new File(base);
            File[] kids = dir.listFiles();
            if (kids == null) continue;
            for (File k : kids) {
                String n = k.getName().toLowerCase(Locale.US);
                if ("emulated".equals(n) || "self".equals(n) || "sdcard".equals(n) || "sdcard0".equals(n)) continue;
                if (k.isDirectory() && k.canRead()) roots.add(k);
            }
        }
        return roots;
    }

    private void scanLocalDir(File dir, String cat, int depth, List<MediaItem> out, Set<String> seen) {
        if (depth > 3 || out.size() > 500 || dir == null || !dir.isDirectory()) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.getName().startsWith(".")) continue;
            if (f.isDirectory()) {
                scanLocalDir(f, cat, depth + 1, out, seen);
            } else if (f.isFile() && isVideoFile(f.getName()) && f.length() > 500_000L) {
                String abs = f.getAbsolutePath();
                if (seen.add(abs)) {
                    MediaItem item = new MediaItem(stripExt(f.getName()), cat, abs, f.length(),
                            "USB".equals(cat) ? MediaItem.SOURCE_USB : MediaItem.SOURCE_LOCAL);
                    File srt = new File(dir, stripExt(f.getName()) + ".srt");
                    if (srt.isFile()) item.subtitlePath = srt.getAbsolutePath();
                    out.add(item);
                }
            }
        }
    }

    private void renderCategoryTabsAndGrid() {
        List<MediaItem> source = (currentTab == TAB_SMB) ? smbItems : localItems;
        Map<String, Integer> cats = new LinkedHashMap<>();

        if (currentTab == TAB_SMB) {
            int movieCnt = 0, clipCnt = 0;
            for (MediaItem mi : source) {
                if ("Video Clip".equals(mi.category)) clipCnt++;
                else movieCnt++;
            }
            cats.put("Phim", movieCnt);
            cats.put("Video Clip", clipCnt);
        } else {
            cats.put("Tất cả", source.size());
            for (MediaItem mi : source) {
                String c = mi.category != null ? mi.category : "Khác";
                cats.put(c, cats.getOrDefault(c, 0) + 1);
            }
        }
        if (!cats.containsKey(selectedCategory)) {
            selectedCategory = cats.keySet().iterator().next();
        }

        catBar.removeAllViews();
        for (Map.Entry<String, Integer> e : cats.entrySet()) {
            String catName = e.getKey();
            Button pill = makeCategoryPill(catName + " (" + e.getValue() + ")", catName.equals(selectedCategory));
            pill.setOnClickListener(v -> {
                selectedCategory = catName;
                renderCategoryTabsAndGrid();
            });
            catBar.addView(pill);
        }

        List<MediaItem> filtered = new ArrayList<>();
        for (MediaItem mi : source) {
            if ("Tất cả".equals(selectedCategory) || selectedCategory.equals(mi.category)) {
                filtered.add(mi);
            }
        }

        mediaGrid.removeAllViews();
        if (filtered.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText(currentTab == TAB_SMB
                    ? "Không có nội dung trong mục " + selectedCategory + "."
                    : "Chưa tìm thấy video nào trên USB hoặc bộ nhớ máy.");
            empty.setTextColor(0xFF78909C);
            empty.setPadding(dp(12), dp(28), dp(12), dp(28));
            mediaGrid.addView(empty);
            return;
        }

        int screenDp = getResources().getConfiguration().screenWidthDp;
        int cols = (isTv || screenDp >= 600) ? 5 : 3;

        for (int i = 0; i < filtered.size(); i += cols) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setPadding(0, 0, 0, dp(8));
            for (int c = 0; c < cols; c++) {
                int idx = i + c;
                if (idx < filtered.size()) {
                    row.addView(buildPosterCard(filtered.get(idx)));
                } else {
                    View spacer = new View(this);
                    LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f);
                    slp.setMargins(dp(4), 0, dp(4), 0);
                    row.addView(spacer, slp);
                }
            }
            mediaGrid.addView(row);
        }
    }

    private View buildPosterCard(MediaItem item) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setFocusable(true);
        card.setClickable(true);
        card.setPadding(dp(5), dp(5), dp(5), dp(7));
        card.setBackground(makeFocusableCardBg());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f);
        lp.setMargins(dp(4), 0, dp(4), 0);
        card.setLayoutParams(lp);

        // Poster frame with optional badge (e.g., "25 tập" or "CLIP")
        FrameLayout posterBox = new FrameLayout(this);
        int posterH = isTv ? dp(195) : dp(156);
        posterBox.setBackgroundColor(0xFF161C28);

        // Subtle centered play emblem shown when poster/thumb is not yet loaded
        TextView placeholder = new TextView(this);
        placeholder.setText(item.isClip ? "▶" : "🎬");
        placeholder.setTextColor(0x33FFD54F);
        placeholder.setTextSize(28);
        placeholder.setGravity(Gravity.CENTER);
        posterBox.addView(placeholder, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        ImageView img = new ImageView(this);
        img.setScaleType(ImageView.ScaleType.CENTER_CROP);
        posterBox.addView(img, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        if (item.isSeries() || item.isClip) {
            TextView badge = new TextView(this);
            badge.setText(item.isSeries() ? (item.episodes.size() + " tập") : "CLIP");
            badge.setTextColor(item.isSeries() ? 0xFF0E121A : 0xFFFFD54F);
            badge.setTypeface(Typeface.DEFAULT_BOLD);
            badge.setTextSize(10);
            badge.setPadding(dp(6), dp(2), dp(6), dp(2));
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(item.isSeries() ? 0xFFFFD54F : 0xCC111622);
            bg.setCornerRadius(dp(6));
            if (!item.isSeries()) bg.setStroke(dp(1), 0x88FFD54F);
            badge.setBackground(bg);
            FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP | Gravity.END);
            blp.setMargins(dp(5), dp(5), dp(5), dp(5));
            posterBox.addView(badge, blp);
        }

        card.addView(posterBox, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, posterH));

        TextView title = new TextView(this);
        title.setText(item.getShownTitle());
        title.setTextColor(Color.WHITE);
        title.setTextSize(isTv ? 13.5f : 12f);
        title.setLines(2);
        title.setMinLines(2);
        title.setMaxLines(2);
        title.setGravity(Gravity.TOP | Gravity.START);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setPadding(dp(2), dp(6), dp(2), 0);
        card.addView(title);

        TextView meta = new TextView(this);
        String sz = item.formatSize();
        meta.setText(item.isSeries() ? ("Phim Bộ • " + sz) : (sz.isEmpty() ? item.category : sz));
        meta.setTextColor(0xFF78909C);
        meta.setTextSize(10);
        meta.setSingleLine(true);
        meta.setEllipsize(TextUtils.TruncateAt.END);
        meta.setPadding(dp(2), dp(2), dp(2), 0);
        card.addView(meta);

        card.setOnClickListener(v -> {
            if (item.isSeries()) showEpisodePickerDialog(item);
            else openMediaPlayer(item);
        });
        loadPosterAsync(item, img, title);
        return card;
    }

    private void showEpisodePickerDialog(MediaItem series) {
        String[] labels = new String[series.episodes.size()];
        for (int i = 0; i < series.episodes.size(); i++) {
            MediaItem ep = series.episodes.get(i);
            int num = extractEpisodeNumber(ep.title);
            String prefix = (num > 0) ? ("Tập " + num) : ("Phần " + (i + 1));
            labels[i] = prefix + "  •  " + ep.formatSize();
        }
        new AlertDialog.Builder(this)
                .setTitle(series.getShownTitle() + " (" + series.episodes.size() + " tập)")
                .setItems(labels, (d, which) -> openMediaPlayer(series.episodes.get(which)))
                .setNegativeButton("Đóng", null)
                .show();
    }

    private void loadPosterAsync(MediaItem item, ImageView img, TextView titleView) {
        Bitmap cached = metaFetcher.getCachedPoster(item.id);
        if (cached != null) {
            img.setImageBitmap(cached);
            return;
        }
        img.setTag(item.id);
        metaExecutor.execute(() -> {
            Bitmap bmp = null;
            String viTitle = null;
            if (item.isSmb()) {
                if (item.posterPath != null) {
                    try {
                        byte[] bytes = SmbHttpProxy.getInstance().readSmallFile(smbSettings, item.posterPath, 2 * 1024 * 1024);
                        metaFetcher.savePosterBytes(item.id, bytes);
                        bmp = metaFetcher.getCachedPoster(item.id);
                    } catch (Exception ignored) {}
                }
                // Only scrape online metadata for Movies & TV Series (never for Video Clips)
                if (bmp == null && !item.isClip) {
                    String apiKey = (smbSettings.tmdbApiKey != null && !smbSettings.tmdbApiKey.isEmpty())
                            ? smbSettings.tmdbApiKey
                            : getDefaultTmdbKey();
                    MetadataFetcher.FetchResult fr = metaFetcher.fetchOnline(item.id, item.title, apiKey, item.isSeries());
                    bmp = fr.poster;
                    viTitle = fr.viTitle;
                }
                // For SMB Video Clips without a server-side thumbnail, extract a frame at ~4 seconds
                if (bmp == null && item.isClip) {
                    bmp = extractSmbClipThumbnail(item);
                }
            } else {
                bmp = ThumbnailUtils.createVideoThumbnail(item.path, MediaStore.Video.Thumbnails.MINI_KIND);
            }

            Bitmap finalBmp = bmp;
            String finalVi = viTitle;
            uiHandler.post(() -> {
                if (item.id.equals(img.getTag())) {
                    if (finalBmp != null) img.setImageBitmap(finalBmp);
                    if (finalVi != null && !finalVi.isEmpty()) {
                        item.displayTitle = finalVi;
                        titleView.setText(finalVi);
                    }
                }
            });
        });
    }

    private Bitmap extractSmbClipThumbnail(MediaItem item) {
        android.media.MediaMetadataRetriever mmr = new android.media.MediaMetadataRetriever();
        try {
            String url = SmbHttpProxy.getInstance().buildStreamUrl(item.path, item.sizeBytes);
            mmr.setDataSource(url, new HashMap<>());
            Bitmap frame = mmr.getFrameAtTime(4_000_000L, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            if (frame == null) {
                frame = mmr.getFrameAtTime(2_000_000L, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            }
            if (frame == null) {
                frame = mmr.getFrameAtTime(0L);
            }
            if (frame != null) {
                return metaFetcher.saveBitmapToCache(item.id, frame);
            }
        } catch (Exception ignored) {
        } finally {
            try { mmr.release(); } catch (Exception ignored) {}
        }
        return null;
    }

    private String getDefaultTmdbKey() {
        int id = getResources().getIdentifier("default_tmdb_key", "string", getPackageName());
        if (id != 0) {
            String k = getString(id);
            if (k != null && !k.isEmpty()) return k.trim();
        }
        return "";
    }

    private void openMediaPlayer(MediaItem item) {
        Intent it = new Intent(this, MediaPlayerActivity.class);
        it.putExtra(MediaPlayerActivity.EXTRA_MODE, MediaPlayerActivity.MODE_FILE);
        it.putExtra(MediaPlayerActivity.EXTRA_TITLE, item.getShownTitle());
        it.putExtra(MediaPlayerActivity.EXTRA_RESUME_KEY, item.id);
        if (item.isSmb()) {
            it.putExtra(MediaPlayerActivity.EXTRA_SMB_PATH, item.path);
            it.putExtra(MediaPlayerActivity.EXTRA_SMB_SIZE, item.sizeBytes);
            it.putExtra(MediaPlayerActivity.EXTRA_SUB_PATH, item.subtitlePath);
            it.putExtra(MediaPlayerActivity.EXTRA_SUB_IS_SMB, true);
        } else {
            it.putExtra(MediaPlayerActivity.EXTRA_URI, Uri.fromFile(new File(item.path)).toString());
            it.putExtra(MediaPlayerActivity.EXTRA_SUB_PATH, item.subtitlePath);
            it.putExtra(MediaPlayerActivity.EXTRA_SUB_IS_SMB, false);
        }
        startActivity(it);
    }

    private void showSettingsDialog() {
        ScrollView sv = new ScrollView(this);
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(18), dp(12), dp(18), dp(12));
        sv.addView(form);

        LinearLayout presetRow = new LinearLayout(this);
        presetRow.setOrientation(LinearLayout.HORIZONTAL);
        Button btnLan = makeCategoryPill("LAN (" + SmbSettings.PRESET_LAN_HOST + ")", false);
        Button btnTs = makeCategoryPill("Tailscale (" + SmbSettings.PRESET_TAILSCALE_HOST + ")", false);
        presetRow.addView(btnLan);
        presetRow.addView(btnTs);
        form.addView(presetRow);

        EditText edHost = addField(form, "Địa chỉ Server SMB (IP)", smbSettings.host, false);
        EditText edShare = addField(form, "Tên Share", smbSettings.share, false);
        EditText edPath = addField(form, "Thư mục gốc", smbSettings.basePath, false);
        EditText edUser = addField(form, "Tài khoản (để trống = Guest)", smbSettings.username, false);
        EditText edPass = addField(form, "Mật khẩu", smbSettings.password, true);
        EditText edTmdb = addField(form, "TMDB API Key (tùy chọn)", smbSettings.tmdbApiKey, false);

        btnLan.setOnClickListener(v -> edHost.setText(SmbSettings.PRESET_LAN_HOST));
        btnTs.setOnClickListener(v -> edHost.setText(SmbSettings.PRESET_TAILSCALE_HOST));

        new AlertDialog.Builder(this)
                .setTitle("Cài đặt Server SMB")
                .setView(sv)
                .setPositiveButton("Lưu & Quét lại", (d, w) -> {
                    smbSettings.host = edHost.getText().toString().trim();
                    smbSettings.share = edShare.getText().toString().trim();
                    smbSettings.basePath = edPath.getText().toString().trim();
                    smbSettings.username = edUser.getText().toString().trim();
                    smbSettings.password = edPass.getText().toString();
                    smbSettings.tmdbApiKey = edTmdb.getText().toString().trim();
                    smbSettings.save(this);
                    SmbHttpProxy.getInstance().configure(smbSettings);
                    Toast.makeText(this, "Đã lưu cài đặt SMB", Toast.LENGTH_SHORT).show();
                    if (currentTab == TAB_SMB) refreshSmbAsync();
                })
                .setNegativeButton("Đóng", null)
                .show();
    }

    private EditText addField(LinearLayout parent, String label, String value, boolean password) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(12);
        tv.setPadding(0, dp(8), 0, dp(2));
        parent.addView(tv);
        EditText ed = new EditText(this);
        ed.setText(value != null ? value : "");
        ed.setSingleLine(true);
        if (password) ed.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        parent.addView(ed);
        return ed;
    }

    private void applyCachedViTitle(MediaItem mi) {
        String vi = metaFetcher.getCachedViTitle(mi.title);
        if (vi != null && !vi.isEmpty()) mi.displayTitle = vi;
    }

    private static String cleanDisplayName(String raw) {
        String base = stripExt(raw);
        String year = MetadataFetcher.extractYear(base);
        String clean = MetadataFetcher.cleanSearchTitle(base);
        if (clean.length() >= 2) {
            return (year != null && !clean.contains(year)) ? (clean + " (" + year + ")") : clean;
        }
        return base;
    }

    private static boolean isVideoFile(String name) {
        String lo = name.toLowerCase(Locale.US);
        int dot = lo.lastIndexOf('.');
        return dot >= 0 && VIDEO_EXTS.contains(lo.substring(dot));
    }

    private static boolean isSubFile(String lo) {
        int dot = lo.lastIndexOf('.');
        return dot >= 0 && SUB_EXTS.contains(lo.substring(dot));
    }

    private static boolean isImgFile(String lo) {
        int dot = lo.lastIndexOf('.');
        return dot >= 0 && IMG_EXTS.contains(lo.substring(dot));
    }

    private static String stripExt(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private Button makeIconBtn(String symbol) {
        Button b = new Button(this);
        b.setText(symbol);
        b.setTextColor(0xFFFFD54F);
        b.setTextSize(17);
        b.setAllCaps(false);
        b.setSingleLine(true);
        b.setGravity(Gravity.CENTER);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(0, 0, 0, 0);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF1A202E);
        bg.setCornerRadius(dp(9));
        bg.setStroke(dp(1), 0x55FFD54F);
        b.setBackground(bg);
        b.setLayoutParams(new LinearLayout.LayoutParams(dp(36), dp(36)));
        return b;
    }

    private Button makeCategoryPill(String text, boolean active) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(12);
        b.setAllCaps(false);
        b.setSingleLine(true);
        b.setGravity(Gravity.CENTER);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(dp(14), 0, dp(14), 0);
        GradientDrawable gd = new GradientDrawable();
        gd.setCornerRadius(dp(16));
        if (active) {
            gd.setColor(0xFFFFD54F);
            b.setTextColor(0xFF0E121A);
            b.setTypeface(Typeface.DEFAULT_BOLD);
        } else {
            gd.setColor(0xFF181E2B);
            b.setTextColor(0xFFCFD8DC);
            b.setTypeface(Typeface.DEFAULT);
        }
        b.setBackground(gd);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(32));
        lp.rightMargin = dp(8);
        b.setLayoutParams(lp);
        return b;
    }

    private StateListDrawable makeFocusableCardBg() {
        GradientDrawable normal = new GradientDrawable();
        normal.setColor(0xFF121722);
        normal.setCornerRadius(dp(10));
        normal.setStroke(dp(1), 0x1FFFFFFF);

        GradientDrawable focused = new GradientDrawable();
        focused.setColor(0xFF1C2436);
        focused.setCornerRadius(dp(10));
        focused.setStroke(dp(2), 0xFFFFD54F);

        StateListDrawable sld = new StateListDrawable();
        sld.addState(new int[]{android.R.attr.state_focused}, focused);
        sld.addState(new int[]{android.R.attr.state_pressed}, focused);
        sld.addState(new int[]{}, normal);
        return sld;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
