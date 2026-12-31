package vn.p606.media.metadata;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Log;
import android.util.LruCache;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Clean movie poster & Vietnamese title fetcher.
 * STRICT poster sources: TMDB (when key set) and IMDb official vertical movie posters ONLY
 * (never uses arbitrary Wikipedia images or IMDb placeholder logos).
 */
public class MetadataFetcher {
    private static final String TAG = "P606Meta";
    private static final String USER_AGENT = "P606Media/1.4 (Android)";
    private static final Pattern YEAR_PATTERN = Pattern.compile("\\b(19[5-9]\\d|20[0-3]\\d)\\b");

    private final File posterDir;
    private final File metaCacheFile;
    private final Map<String, String> viTitleCache = new ConcurrentHashMap<>();
    private final LruCache<String, Bitmap> memCache;

    public MetadataFetcher(Context ctx) {
        this.posterDir = new File(ctx.getFilesDir(), "posters_v4");
        if (!posterDir.exists()) posterDir.mkdirs();
        this.metaCacheFile = new File(ctx.getFilesDir(), "p606_meta_cache_v4.json");
        int maxKb = (int) (Runtime.getRuntime().maxMemory() / 1024);
        int cacheKb = Math.max(4096, maxKb / 8);
        this.memCache = new LruCache<String, Bitmap>(cacheKb) {
            @Override
            protected int sizeOf(String key, Bitmap value) {
                return value.getByteCount() / 1024;
            }
        };
        loadMetaCache();
    }

    public String getCachedViTitle(String rawTitle) {
        return viTitleCache.get(buildCacheKey(rawTitle));
    }

    public Bitmap getCachedPoster(String key) {
        Bitmap mem = memCache.get(key);
        if (mem != null && !mem.isRecycled()) return mem;
        File f = posterFile(key);
        if (f.isFile() && f.length() > 1024) {
            Bitmap bmp = decodeSampled(f, 360, 540);
            if (bmp != null) {
                memCache.put(key, bmp);
                return bmp;
            }
        }
        return null;
    }

    public void savePosterBytes(String key, byte[] bytes) {
        if (bytes == null || bytes.length < 1024) return;
        File f = posterFile(key);
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(bytes);
        } catch (Exception ignored) {}
    }

    public Bitmap saveBitmapToCache(String key, Bitmap bmp) {
        if (bmp == null) return null;
        try {
            int maxW = 400;
            Bitmap scaled = bmp;
            if (bmp.getWidth() > maxW) {
                int newH = Math.max(1, (bmp.getHeight() * maxW) / bmp.getWidth());
                scaled = Bitmap.createScaledBitmap(bmp, maxW, newH, true);
            }
            File f = posterFile(key);
            try (FileOutputStream fos = new FileOutputStream(f)) {
                scaled.compress(Bitmap.CompressFormat.JPEG, 82, fos);
            }
            memCache.put(key, scaled);
            return scaled;
        } catch (Exception e) {
            return bmp;
        }
    }

    public static class FetchResult {
        public String viTitle;
        public Bitmap poster;
    }

    public FetchResult fetchOnline(String cacheKey, String rawTitle, String tmdbApiKey, boolean isSeries) {
        FetchResult res = new FetchResult();
        String query = cleanSearchTitle(rawTitle);
        if (query.length() < 2) return res;
        String year = extractYear(rawTitle);
        String normKey = buildCacheKey(rawTitle);

        res.viTitle = viTitleCache.get(normKey);
        res.poster = getCachedPoster(cacheKey);
        if (res.poster != null && res.viTitle != null) return res;

        try {
            // 1. Primary source: TMDB API v3 (vi-VN) — full coverage for Vietnamese, HK, Asian & Hollywood movies/TV
            if (tmdbApiKey != null && !tmdbApiKey.isEmpty()) {
                fetchFromTmdb(cacheKey, normKey, query, year, tmdbApiKey, isSeries, res);
            }

            // 2. Fallback: Direct IMDb official vertical poster
            if (res.poster == null) {
                fetchFromImdb(cacheKey, normKey, query, year, res);
            }
        } catch (Exception e) {
            Log.d(TAG, "Metadata error for " + query + ": " + e.getMessage());
        }
        return res;
    }

    private void fetchFromTmdb(String cacheKey, String normKey, String query, String year,
                               String apiKey, boolean isSeries, FetchResult out) {
        try {
            JSONObject best = queryTmdbBest(apiKey, query, year, isSeries);
            // Retry with shorter leading phrase if full Vietnamese subtitle didn't match (e.g. "Lộc Đỉnh Ký I Vi Tiểu Bảo")
            if (best == null) {
                String[] words = query.split("\\s+");
                if (words.length >= 4) {
                    String shorter = words[0] + " " + words[1] + " " + words[2];
                    best = queryTmdbBest(apiKey, shorter, year, isSeries);
                }
            }
            if (best == null && year != null) {
                best = queryTmdbBest(apiKey, query, null, isSeries);
            }
            if (best == null) return;

            String title = best.optString("title", best.optString("name", ""));
            if (!title.isEmpty()) {
                out.viTitle = title;
                viTitleCache.put(normKey, title);
                saveMetaCache();
            }
            String posterPath = best.optString("poster_path", "");
            if (out.poster == null && !posterPath.isEmpty() && !"null".equals(posterPath)) {
                byte[] img = httpGetBytes("https://image.tmdb.org/t/p/w342" + posterPath);
                if (img != null && img.length > 2048) {
                    savePosterBytes(cacheKey, img);
                    out.poster = getCachedPoster(cacheKey);
                }
            }
        } catch (Exception ignored) {}
    }

    private JSONObject queryTmdbBest(String apiKey, String query, String year, boolean isSeries) throws Exception {
        String endpoint = isSeries ? "search/tv" : "search/movie";
        String url = "https://api.themoviedb.org/3/" + endpoint + "?api_key=" + URLEncoder.encode(apiKey, "UTF-8")
                + "&language=vi-VN&query=" + URLEncoder.encode(query, "UTF-8");
        if (year != null) {
            url += (isSeries ? "&first_air_date_year=" : "&year=") + year;
        }
        String json = httpGetString(url);
        JSONArray results = (json != null) ? new JSONObject(json).optJSONArray("results") : null;

        // If dedicated movie/tv endpoint with strict year returned empty, try search/multi
        if (results == null || results.length() == 0) {
            String multiUrl = "https://api.themoviedb.org/3/search/multi?api_key=" + URLEncoder.encode(apiKey, "UTF-8")
                    + "&language=vi-VN&query=" + URLEncoder.encode(query, "UTF-8");
            String mJson = httpGetString(multiUrl);
            results = (mJson != null) ? new JSONObject(mJson).optJSONArray("results") : null;
        }
        if (results == null || results.length() == 0) return null;

        int targetYear = -1;
        if (year != null) {
            try { targetYear = Integer.parseInt(year); } catch (Exception ignored) {}
        }

        JSONObject best = null;
        int bestScore = Integer.MIN_VALUE;
        for (int i = 0; i < Math.min(results.length(), 10); i++) {
            JSONObject c = results.getJSONObject(i);
            String mediaType = c.optString("media_type", isSeries ? "tv" : "movie");
            if ("person".equals(mediaType)) continue;
            String poster = c.optString("poster_path", "");
            int score = 20 - i * 2;
            if (!poster.isEmpty() && !"null".equals(poster)) score += 40;
            if (isSeries && "tv".equals(mediaType)) score += 25;
            if (!isSeries && "movie".equals(mediaType)) score += 15;

            if (targetYear > 0) {
                String d = c.optString("release_date", c.optString("first_air_date", ""));
                if (d.length() >= 4) {
                    try {
                        int y = Integer.parseInt(d.substring(0, 4));
                        int diff = Math.abs(y - targetYear);
                        if (diff == 0) score += 120;
                        else if (diff == 1) score += 50;
                        else score -= 60;
                    } catch (Exception ignored) {}
                }
            }
            if (score > bestScore) {
                bestScore = score;
                best = c;
            }
        }
        return best;
    }

    private void fetchFromImdb(String cacheKey, String normKey, String query, String year, FetchResult out) {
        try {
            String baseSlug = query.toLowerCase(Locale.US).replaceAll("[^a-z0-9 ]", "").trim();
            if (baseSlug.length() < 2) return;

            JSONArray arr = null;
            if (year != null) {
                arr = queryImdbSuggestion(baseSlug + " " + year);
            }
            if (arr == null || arr.length() == 0) {
                arr = queryImdbSuggestion(baseSlug);
            }
            if (arr == null || arr.length() == 0) return;

            int targetYear = -1;
            if (year != null) {
                try { targetYear = Integer.parseInt(year); } catch (Exception ignored) {}
            }

            JSONObject best = null;
            int bestScore = Integer.MIN_VALUE;
            for (int i = 0; i < Math.min(arr.length(), 8); i++) {
                JSONObject item = arr.getJSONObject(i);
                String id = item.optString("id", "");
                if (!id.startsWith("tt")) continue;
                String imgUrl = extractOfficialImdbPoster(item);
                int score = 10 - i;
                int y = item.optInt("y", -1);
                if (targetYear > 0 && y > 0) {
                    int diff = Math.abs(y - targetYear);
                    if (diff == 0) score += 120;
                    else if (diff == 1) score += 40;
                    else score -= 80;
                }
                if (imgUrl != null) score += 30;
                if (score > bestScore) {
                    bestScore = score;
                    best = item;
                }
            }
            if (best == null) return;

            // If a specific year was in the filename and the best IMDb candidate is way off (>3 yrs), skip wrong match
            if (targetYear > 0) {
                int bestY = best.optInt("y", -1);
                if (bestY > 0 && Math.abs(bestY - targetYear) > 3) return;
            }

            String imdbId = best.optString("id", "");
            if (out.poster == null) {
                String imgUrl = extractOfficialImdbPoster(best);
                if (imgUrl != null) {
                    byte[] bytes = httpGetBytes(imgUrl);
                    if (bytes != null && bytes.length > 2048) {
                        savePosterBytes(cacheKey, bytes);
                        out.poster = getCachedPoster(cacheKey);
                    }
                }
            }

            if (out.viTitle == null && imdbId.startsWith("tt")) {
                String vi = fetchWikidataViTitle(imdbId);
                if (vi != null && !vi.isEmpty()) {
                    out.viTitle = vi;
                    viTitleCache.put(normKey, vi);
                    saveMetaCache();
                }
            }
        } catch (Exception ignored) {}
    }

    /**
     * Resolves a Vietnamese movie title to its official IMDb ID (P345) via Wikidata search,
     * verifies release year if known, and downloads the official poster strictly from IMDb.
     */
    private void resolveImdbIdViaWikidataAndFetchImdbPoster(String cacheKey, String viQuery, String year, FetchResult out) {
        try {
            String url = "https://www.wikidata.org/w/api.php?action=wbsearchentities&format=json&language=vi&limit=5&search="
                    + URLEncoder.encode(viQuery, "UTF-8");
            String json = httpGetString(url);
            if (json == null) return;
            JSONArray search = new JSONObject(json).optJSONArray("search");
            if (search == null) return;

            int targetYear = -1;
            if (year != null) {
                try { targetYear = Integer.parseInt(year); } catch (Exception ignored) {}
            }

            for (int i = 0; i < search.length(); i++) {
                String qid = search.getJSONObject(i).optString("id", "");
                if (qid.isEmpty()) continue;
                String imdbId = fetchImdbIdFromWikidataEntity(qid);
                if (imdbId == null || !imdbId.startsWith("tt")) continue;

                JSONArray arr = queryImdbSuggestionById(imdbId);
                if (arr == null || arr.length() == 0) continue;
                JSONObject item = arr.getJSONObject(0);
                int y = item.optInt("y", -1);
                if (targetYear > 0 && y > 0 && Math.abs(y - targetYear) > 2) {
                    continue; // Wrong remake/sequel year
                }
                String imgUrl = extractOfficialImdbPoster(item);
                if (imgUrl != null) {
                    byte[] bytes = httpGetBytes(imgUrl);
                    if (bytes != null && bytes.length > 2048) {
                        savePosterBytes(cacheKey, bytes);
                        out.poster = getCachedPoster(cacheKey);
                        if (out.poster != null) return;
                    }
                }
            }
        } catch (Exception ignored) {}
    }

    private String fetchImdbIdFromWikidataEntity(String qid) {
        try {
            String safeQ = qid.replaceAll("[^Q0-9]", "");
            if (safeQ.isEmpty()) return null;
            String url = "https://www.wikidata.org/w/api.php?action=wbgetclaims&format=json&property=P345&entity=" + safeQ;
            String json = httpGetString(url);
            if (json == null) return null;
            JSONObject claims = new JSONObject(json).optJSONObject("claims");
            if (claims == null) return null;
            JSONArray p345 = claims.optJSONArray("P345");
            if (p345 != null && p345.length() > 0) {
                return p345.getJSONObject(0).getJSONObject("mainsnak")
                        .getJSONObject("datavalue").optString("value", null);
            }
        } catch (Exception ignored) {}
        return null;
    }

    private JSONArray queryImdbSuggestion(String q) throws Exception {
        String slug = q.trim().replaceAll("\\s+", "_");
        if (slug.isEmpty()) return null;
        String first = slug.substring(0, 1);
        String url = "https://v3.sg.media-imdb.com/suggestion/" + first + "/" + URLEncoder.encode(slug, "UTF-8") + ".json";
        String json = httpGetString(url);
        if (json == null) return null;
        return new JSONObject(json).optJSONArray("d");
    }

    private JSONArray queryImdbSuggestionById(String imdbId) throws Exception {
        String url = "https://v3.sg.media-imdb.com/suggestion/t/" + URLEncoder.encode(imdbId, "UTF-8") + ".json";
        String json = httpGetString(url);
        if (json == null) return null;
        return new JSONObject(json).optJSONArray("d");
    }

    /**
     * Strictly accepts only genuine vertical IMDb movie posters (m.media-amazon.com/images/M/...)
     * and rejects square/landscape/generic IMDb placeholder logos.
     */
    private static String extractOfficialImdbPoster(JSONObject item) {
        JSONObject imgObj = item.optJSONObject("i");
        if (imgObj == null) return null;
        String imgUrl = imgObj.optString("imageUrl", "");
        if (imgUrl.isEmpty()) return null;
        String lo = imgUrl.toLowerCase(Locale.US);
        if (!lo.contains("media-amazon.com/images/m/")) return null;
        if (lo.contains("nopicture") || lo.contains("imdb_fb_logo") || lo.contains("default")
                || lo.contains("placeholder") || lo.contains("no_image")) {
            return null;
        }
        int w = imgObj.optInt("width", 0);
        int h = imgObj.optInt("height", 0);
        // Reject square or landscape non-poster graphics (IMDb fallback logo is square/wide)
        if (w > 0 && h > 0 && h <= w) {
            return null;
        }
        return imgUrl.replace("._V1_.", "._V1_UX360_.");
    }

    private String fetchWikidataViTitle(String imdbId) {
        try {
            String safeId = imdbId.replaceAll("[^a-zA-Z0-9]", "");
            String sparql = "SELECT ?label WHERE { ?item wdt:P345 \"" + safeId
                    + "\" . ?item rdfs:label ?label . FILTER(LANG(?label) = \"vi\") } LIMIT 1";
            String url = "https://query.wikidata.org/sparql?format=json&query=" + URLEncoder.encode(sparql, "UTF-8");
            String json = httpGetString(url);
            if (json == null) return null;
            JSONArray bindings = new JSONObject(json).getJSONObject("results").getJSONArray("bindings");
            if (bindings.length() > 0) {
                return bindings.getJSONObject(0).getJSONObject("label").optString("value", null);
            }
        } catch (Exception ignored) {}
        return null;
    }

    public static String buildCacheKey(String raw) {
        String q = cleanSearchTitle(raw).toLowerCase(Locale.US);
        String y = extractYear(raw);
        return y != null ? (q + "|" + y) : q;
    }

    public static String cleanSearchTitle(String raw) {
        if (raw == null) return "";
        String s = raw.replaceAll("\\.[a-zA-Z0-9]{2,4}$", "");
        s = s.replace('.', ' ').replace('_', ' ');
        s = s.replaceAll("(?i)\\b(S\\d{1,2}E\\d{1,3}|E\\d{1,3}|Ep\\s*\\d+|Tap\\s*\\d+|Tập\\s*\\d+)\\b.*", "");
        s = s.replaceAll("(?i)\\b(2160p|1080p|720p|480p|4k|uhd|hdr|hdr10|dv|dolby|atmos|dts|truehd|ddp5|aac|bluray|blu ray|webrip|web dl|webdl|hdtv|remux|x264|x265|hevc|h264|h265|10bit|vietsub|thuyetminh|longtieng|full|hd|proper|repack)\\b.*", "");
        s = s.replaceAll("\\s*\\(?\\b(19[5-9]\\d|20[0-3]\\d)\\b\\)?.*", "");
        s = s.replaceAll("\\[.*?\\]", "").replaceAll("\\(.*?\\)", "");
        s = s.replaceAll("[-–—]+\\s*$", "");
        return s.replaceAll("\\s+", " ").trim();
    }

    public static String extractYear(String raw) {
        if (raw == null) return null;
        Matcher m = YEAR_PATTERN.matcher(raw);
        return m.find() ? m.group(1) : null;
    }

    private static boolean containsNonAscii(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) > 127) return true;
        }
        return false;
    }

    private File posterFile(String key) {
        return new File(posterDir, md5(key) + ".jpg");
    }

    private static String md5(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format(Locale.US, "%02x", b & 0xff));
            return sb.toString();
        } catch (Exception e) {
            return String.valueOf(s.hashCode());
        }
    }

    private static Bitmap decodeSampled(File f, int reqW, int reqH) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(f.getAbsolutePath(), o);
            int sample = 1;
            while ((o.outWidth / sample) > reqW * 2 && (o.outHeight / sample) > reqH * 2) {
                sample *= 2;
            }
            BitmapFactory.Options o2 = new BitmapFactory.Options();
            o2.inSampleSize = sample;
            return BitmapFactory.decodeFile(f.getAbsolutePath(), o2);
        } catch (Exception e) {
            return null;
        }
    }

    private void loadMetaCache() {
        if (!metaCacheFile.isFile()) return;
        try (InputStream in = new FileInputStream(metaCacheFile)) {
            byte[] buf = new byte[(int) Math.min(metaCacheFile.length(), 1024 * 1024)];
            int n = in.read(buf);
            if (n > 2) {
                JSONObject obj = new JSONObject(new String(buf, 0, n, StandardCharsets.UTF_8));
                JSONArray names = obj.names();
                if (names != null) {
                    for (int i = 0; i < names.length(); i++) {
                        String k = names.getString(i);
                        viTitleCache.put(k, obj.optString(k, ""));
                    }
                }
            }
        } catch (Exception ignored) {}
    }

    private synchronized void saveMetaCache() {
        try {
            JSONObject obj = new JSONObject();
            for (Map.Entry<String, String> e : viTitleCache.entrySet()) {
                obj.put(e.getKey(), e.getValue());
            }
            try (FileOutputStream fos = new FileOutputStream(metaCacheFile)) {
                fos.write(obj.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {}
    }

    private static String httpGetString(String urlStr) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(urlStr).openConnection();
        c.setConnectTimeout(6000);
        c.setReadTimeout(8000);
        c.setRequestProperty("User-Agent", USER_AGENT);
        c.setRequestProperty("Accept", "application/json");
        try {
            if (c.getResponseCode() != 200) return null;
            BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
            return sb.toString();
        } finally {
            c.disconnect();
        }
    }

    private static byte[] httpGetBytes(String urlStr) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(urlStr).openConnection();
        c.setConnectTimeout(6000);
        c.setReadTimeout(10000);
        c.setRequestProperty("User-Agent", USER_AGENT);
        try {
            if (c.getResponseCode() != 200) return null;
            InputStream in = c.getInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        } finally {
            c.disconnect();
        }
    }
}
