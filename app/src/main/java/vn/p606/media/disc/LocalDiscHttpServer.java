package vn.p606.media.disc;

import android.util.Log;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Local loopback HTTP server streaming optical disc content to LibVLC:
 * - /disc.iso            : raw disc image with 2MB LRU chunk cache for interactive libdvdnav menus
 * - /title/<idx>.<ext>   : concatenated DVD/VCD/Media segments with VOBU-aligned seeking (?offset=)
 * - /menu.vob            : disc menu VOB for cover thumbnail extraction
 */
public class LocalDiscHttpServer {
    private static final String TAG = "P606DiscHttp";
    private static final int CHUNK_SECTORS = 16;
    private static final int CHUNK_BYTES = CHUNK_SECTORS * 2048; // 32 KB
    private static final int CACHE_MAX_CHUNKS = 64;              // 2 MB LRU

    private final UsbScsiBridge bridge;
    private final List<DiscFsReader.VideoTitle> titles = new ArrayList<>();
    private final DiscFsReader.DiscFile menuVob;
    private final long fullDiscBytes;

    private final Map<Integer, byte[]> chunkCache = new LinkedHashMap<Integer, byte[]>(CACHE_MAX_CHUNKS + 1, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Integer, byte[]> eldest) {
            return size() > CACHE_MAX_CHUNKS;
        }
    };

    private ServerSocket serverSocket;
    private volatile boolean running;
    private int port = -1;

    public LocalDiscHttpServer(UsbScsiBridge bridge, List<DiscFsReader.VideoTitle> titles,
                               DiscFsReader.DiscFile menuVob, long fullDiscBytes) {
        this.bridge = bridge;
        if (titles != null) this.titles.addAll(titles);
        this.menuVob = menuVob;
        this.fullDiscBytes = fullDiscBytes;
    }

    public synchronized int start() throws IOException {
        if (running && port > 0) return port;
        serverSocket = new ServerSocket(0, 12, InetAddress.getByName("127.0.0.1"));
        port = serverSocket.getLocalPort();
        running = true;
        Thread acceptThread = new Thread(() -> {
            while (running) {
                try {
                    Socket s = serverSocket.accept();
                    Thread ct = new Thread(() -> handleClient(s), "P606-DiscHttp-Client");
                    ct.setDaemon(true);
                    ct.start();
                } catch (IOException e) {
                    if (running) Log.w(TAG, "Accept error: " + e.getMessage());
                }
            }
        }, "P606-DiscHttp-Accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        return port;
    }

    public synchronized void stop() {
        running = false;
        try { if (serverSocket != null) serverSocket.close(); } catch (Exception ignored) {}
        serverSocket = null;
        synchronized (chunkCache) { chunkCache.clear(); }
    }

    public int getPort() {
        return port;
    }

    public String getDiscIsoUrl() {
        return "http://127.0.0.1:" + port + "/disc.iso";
    }

    public String getMenuVobUrl() {
        return "http://127.0.0.1:" + port + "/menu.vob";
    }

    public String getTitleUrl(int index, long offsetBytes) {
        String ext = (index >= 0 && index < titles.size() && titles.get(index).ext != null)
                ? titles.get(index).ext : "mpg";
        String base = "http://127.0.0.1:" + port + "/title/" + index + "." + ext;
        return offsetBytes > 0 ? (base + "?offset=" + offsetBytes) : base;
    }

    private void handleClient(Socket sock) {
        try {
            sock.setSoTimeout(15000);
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(sock.getInputStream(), StandardCharsets.US_ASCII));
            String req = reader.readLine();
            if (req == null || req.isEmpty()) return;
            String[] parts = req.split(" ");
            if (parts.length < 2) return;
            String method = parts[0];
            String uri = parts[1];

            String rangeHdr = null;
            String line;
            while ((line = reader.readLine()) != null && !line.isEmpty()) {
                if (line.toLowerCase(Locale.US).startsWith("range:")) {
                    rangeHdr = line.substring(6).trim();
                }
            }

            OutputStream out = sock.getOutputStream();
            String path = uri;
            long queryOffset = 0;
            int q = uri.indexOf('?');
            if (q >= 0) {
                path = uri.substring(0, q);
                String qs = uri.substring(q + 1);
                for (String kv : qs.split("&")) {
                    if (kv.startsWith("offset=")) {
                        try { queryOffset = Math.max(0, Long.parseLong(kv.substring(7))); } catch (Exception ignored) {}
                    }
                }
            }

            if ("/disc.iso".equals(path)) {
                if (fullDiscBytes <= 0) {
                    writeStatus(out, "404 Not Found");
                    return;
                }
                serveRawRange(out, method, rangeHdr, "application/x-iso9660-image", fullDiscBytes);
            } else if ("/menu.vob".equals(path)) {
                if (menuVob == null) {
                    writeStatus(out, "404 Not Found");
                    return;
                }
                DiscFsReader.VideoTitle fake = new DiscFsReader.VideoTitle();
                fake.segments.add(menuVob);
                fake.startByte = 0;
                fake.totalSize = menuVob.size;
                serveTitleRange(out, method, rangeHdr, fake, 0);
            } else if (path.startsWith("/title/")) {
                String rest = path.substring(7);
                int dot = rest.indexOf('.');
                int idx = Integer.parseInt(dot >= 0 ? rest.substring(0, dot) : rest);
                if (idx < 0 || idx >= titles.size()) {
                    writeStatus(out, "404 Not Found");
                    return;
                }
                serveTitleRange(out, method, rangeHdr, titles.get(idx), queryOffset);
            } else {
                writeStatus(out, "404 Not Found");
            }
        } catch (Exception e) {
            Log.d(TAG, "Client closed: " + e.getMessage());
        } finally {
            try { sock.close(); } catch (Exception ignored) {}
        }
    }

    private void serveRawRange(OutputStream out, String method, String rangeHdr, String mime, long totalLen) throws IOException {
        long[] range = parseRange(rangeHdr, totalLen);
        if (range == null) {
            writeStatus(out, "416 Range Not Satisfiable");
            return;
        }
        long start = range[0], end = range[1];
        boolean partial = range[2] == 1;
        writeHeaders(out, mime, start, end, totalLen, partial);
        if ("HEAD".equalsIgnoreCase(method)) return;

        long pos = start;
        while (pos <= end && running && !bridge.isClosed()) {
            int chunkIdx = (int) (pos / CHUNK_BYTES);
            int offInChunk = (int) (pos % CHUNK_BYTES);
            byte[] chunk = readCachedChunk(chunkIdx);
            if (chunk == null) break;
            int avail = Math.min(chunk.length - offInChunk, (int) Math.min(Integer.MAX_VALUE, end - pos + 1));
            if (avail <= 0) break;
            out.write(chunk, offInChunk, avail);
            pos += avail;
        }
        out.flush();
    }

    private void serveTitleRange(OutputStream out, String method, String rangeHdr,
                                 DiscFsReader.VideoTitle title, long queryOffset) throws IOException {
        long baseOffset = queryOffset;
        if (baseOffset > 0 && "vob".equalsIgnoreCase(title.ext)) {
            baseOffset = snapToVobuSystemHeader(title, baseOffset);
        }
        long effectiveLen = Math.max(0, title.totalSize - baseOffset);
        if (effectiveLen <= 0) {
            writeStatus(out, "416 Range Not Satisfiable");
            return;
        }
        long[] range = parseRange(rangeHdr, effectiveLen);
        if (range == null) {
            writeStatus(out, "416 Range Not Satisfiable");
            return;
        }
        long start = range[0], end = range[1];
        boolean partial = range[2] == 1;
        writeHeaders(out, "video/mpeg", start, end, effectiveLen, partial);
        if ("HEAD".equalsIgnoreCase(method)) return;

        long logicalPos = title.startByte + baseOffset + start;
        long remaining = end - start + 1;
        byte[] buf = new byte[CHUNK_BYTES];

        while (remaining > 0 && running && !bridge.isClosed()) {
            long segStart = 0;
            DiscFsReader.DiscFile targetSeg = null;
            for (DiscFsReader.DiscFile seg : title.segments) {
                if (logicalPos < segStart + seg.size) {
                    targetSeg = seg;
                    break;
                }
                segStart += seg.size;
            }
            if (targetSeg == null) break;

            long offInSeg = logicalPos - segStart;
            long segAvail = targetSeg.size - offInSeg;
            int lba = targetSeg.startLba + (int) (offInSeg / 2048L);
            int byteOffInSec = (int) (offInSeg % 2048L);
            int maxSectors = (int) Math.min(CHUNK_SECTORS, ((segAvail + byteOffInSec) + 2047L) / 2048L);
            if (maxSectors <= 0) break;

            if (!bridge.readBlocks2048(lba, maxSectors, buf)) break;
            int validBytes = (int) Math.min(remaining, Math.min(segAvail, (long) maxSectors * 2048L - byteOffInSec));
            if (validBytes <= 0) break;
            out.write(buf, byteOffInSec, validBytes);
            logicalPos += validBytes;
            remaining -= validBytes;
        }
        out.flush();
    }

    /**
     * Scans up to 768 KB forward from requested offset to land cleanly on an MPEG-2 VOBU
     * Pack Header (00 00 01 BA) + System Header (00 00 01 BB at +14).
     */
    private long snapToVobuSystemHeader(DiscFsReader.VideoTitle title, long approxOffset) {
        long aligned = (approxOffset / 2048L) * 2048L;
        long maxScan = Math.min(title.totalSize - 2048L, aligned + 768 * 1024L);
        byte[] buf = new byte[CHUNK_BYTES];
        long cursor = aligned;
        try {
            while (cursor < maxScan && running && !bridge.isClosed()) {
                long logical = title.startByte + cursor;
                long segStart = 0;
                DiscFsReader.DiscFile seg = null;
                for (DiscFsReader.DiscFile s : title.segments) {
                    if (logical < segStart + s.size) { seg = s; break; }
                    segStart += s.size;
                }
                if (seg == null) break;
                int lba = seg.startLba + (int) ((logical - segStart) / 2048L);
                if (!bridge.readBlocks2048(lba, CHUNK_SECTORS, buf)) break;
                for (int off = 0; off + 20 <= buf.length; off += 2048) {
                    if (buf[off] == 0x00 && buf[off + 1] == 0x00 && buf[off + 2] == 0x01 && buf[off + 3] == (byte) 0xBA
                            && buf[off + 14] == 0x00 && buf[off + 15] == 0x00 && buf[off + 16] == 0x01 && buf[off + 17] == (byte) 0xBB) {
                        return cursor + off;
                    }
                }
                cursor += CHUNK_BYTES;
            }
        } catch (Exception ignored) {}
        return aligned;
    }

    private byte[] readCachedChunk(int chunkIdx) throws IOException {
        synchronized (chunkCache) {
            byte[] hit = chunkCache.get(chunkIdx);
            if (hit != null) return hit;
        }
        int startLba = chunkIdx * CHUNK_SECTORS;
        byte[] data = new byte[CHUNK_BYTES];
        if (!bridge.readBlocks2048(startLba, CHUNK_SECTORS, data)) {
            return null;
        }
        synchronized (chunkCache) {
            chunkCache.put(chunkIdx, data);
        }
        return data;
    }

    private static long[] parseRange(String rangeHdr, long totalLen) {
        long start = 0, end = totalLen - 1;
        boolean partial = false;
        if (rangeHdr != null && rangeHdr.startsWith("bytes=")) {
            String spec = rangeHdr.substring(6).trim();
            int dash = spec.indexOf('-');
            if (dash >= 0) {
                String a = spec.substring(0, dash).trim();
                String b = spec.substring(dash + 1).trim();
                if (!a.isEmpty()) start = Long.parseLong(a);
                if (!b.isEmpty()) end = Long.parseLong(b);
                if (end >= totalLen) end = totalLen - 1;
                partial = true;
            }
        }
        if (start < 0 || start > end) return null;
        return new long[]{start, end, partial ? 1 : 0};
    }

    private static void writeHeaders(OutputStream out, String mime, long start, long end,
                                     long totalLen, boolean partial) throws IOException {
        long contentLen = end - start + 1;
        StringBuilder sb = new StringBuilder();
        sb.append(partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
        sb.append("Content-Type: ").append(mime).append("\r\n");
        sb.append("Accept-Ranges: bytes\r\n");
        sb.append("Content-Length: ").append(contentLen).append("\r\n");
        if (partial) {
            sb.append("Content-Range: bytes ").append(start).append("-").append(end).append("/").append(totalLen).append("\r\n");
        }
        sb.append("Connection: close\r\n\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    private static void writeStatus(OutputStream out, String status) throws IOException {
        String s = "HTTP/1.1 " + status + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
        out.write(s.getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }
}
