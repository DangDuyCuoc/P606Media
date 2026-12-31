package vn.p606.media.model;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Unified media item for SMB server shares, external USB storage, and local device storage.
 * Supports single movies, video clips, and grouped TV series with multiple episodes.
 */
public class MediaItem {
    public static final int SOURCE_SMB = 0;
    public static final int SOURCE_USB = 1;
    public static final int SOURCE_LOCAL = 2;

    public String id;
    public String title;
    public String displayTitle;
    public String category; // "Phim" or "Video Clip" (or "USB" / "Bộ nhớ máy")
    public String path;
    public String subtitlePath;
    public String posterPath;
    public long sizeBytes;
    public int sourceType;
    public boolean isClip;

    // Non-empty when this card represents a grouped TV Series
    public final List<MediaItem> episodes = new ArrayList<>();

    public MediaItem() {}

    public MediaItem(String title, String category, String path, long sizeBytes, int sourceType) {
        this.title = title;
        this.displayTitle = title;
        this.category = category;
        this.path = path;
        this.sizeBytes = sizeBytes;
        this.sourceType = sourceType;
        this.id = sourceType + ":" + path;
    }

    public boolean isSeries() {
        return !episodes.isEmpty();
    }

    public String getShownTitle() {
        return (displayTitle != null && !displayTitle.isEmpty()) ? displayTitle : title;
    }

    public boolean isSmb() {
        return sourceType == SOURCE_SMB;
    }

    public String formatSize() {
        if (isSeries()) {
            return episodes.size() + " tập";
        }
        if (sizeBytes <= 0) return "";
        if (sizeBytes >= 1073741824L) {
            return String.format(Locale.US, "%.2f GB", sizeBytes / 1073741824.0);
        }
        return String.format(Locale.US, "%.0f MB", sizeBytes / 1048576.0);
    }
}
