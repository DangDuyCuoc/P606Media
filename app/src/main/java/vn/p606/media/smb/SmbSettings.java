package vn.p606.media.smb;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Persisted SMB server configuration for P6-06 Media.
 */
public class SmbSettings {
    private static final String PREF_NAME = "p606_media_smb_prefs";

    public static final String PRESET_LAN_HOST = "192.168.1.11";
    public static final String PRESET_TAILSCALE_HOST = "100.91.45.7";
    public static final String DEFAULT_SHARE = "storage";
    public static final String DEFAULT_BASE_PATH = "data\\media";

    public String host;
    public String share;
    public String basePath;
    public String username;
    public String password;
    public String tmdbApiKey;

    public static SmbSettings load(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        SmbSettings s = new SmbSettings();
        s.host = sp.getString("host", PRESET_LAN_HOST).trim();
        s.share = sp.getString("share", DEFAULT_SHARE).trim();
        s.basePath = sp.getString("base_path", DEFAULT_BASE_PATH).trim();
        s.username = sp.getString("username", "").trim();
        s.password = sp.getString("password", "");
        s.tmdbApiKey = sp.getString("tmdb_api_key", "").trim();
        if (s.host.isEmpty()) s.host = PRESET_LAN_HOST;
        if (s.share.isEmpty()) s.share = DEFAULT_SHARE;
        return s;
    }

    public void save(Context ctx) {
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
                .putString("host", host == null ? "" : host.trim())
                .putString("share", share == null ? "" : share.trim())
                .putString("base_path", basePath == null ? "" : basePath.trim())
                .putString("username", username == null ? "" : username.trim())
                .putString("password", password == null ? "" : password)
                .putString("tmdb_api_key", tmdbApiKey == null ? "" : tmdbApiKey.trim())
                .apply();
    }

    public String keySignature() {
        return host + "|" + share + "|" + basePath + "|" + username;
    }
}
