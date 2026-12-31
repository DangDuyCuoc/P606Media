package vn.p606.media.smb;

import android.util.Log;

import com.hierynomus.msdtyp.AccessMask;
import com.hierynomus.msfscc.FileAttributes;
import com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation;
import com.hierynomus.mssmb2.SMB2CreateDisposition;
import com.hierynomus.mssmb2.SMB2CreateOptions;
import com.hierynomus.mssmb2.SMB2ShareAccess;
import com.hierynomus.smbj.SMBClient;
import com.hierynomus.smbj.SmbConfig;
import com.hierynomus.smbj.auth.AuthenticationContext;
import com.hierynomus.smbj.connection.Connection;
import com.hierynomus.smbj.session.Session;
import com.hierynomus.smbj.share.DiskShare;
import com.hierynomus.smbj.share.File;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Local loopback HTTP streaming proxy for SMB2/3 shares.
 * Features:
 * - Random per-session auth token to prevent unauthorized local access
 * - HTTP GET/HEAD + Range (206 Partial Content) for smooth LibVLC seeking
 * - 8 x 1 MB read-ahead prefetch buffer for stutter-free playback
 */
public class SmbHttpProxy {
    private static final String TAG = "P606SmbProxy";
    private static final int READ_CHUNK = 1024 * 1024; // 1 MB
    private static final int PREFETCH_CHUNKS = 8;

    private static final SmbHttpProxy INSTANCE = new SmbHttpProxy();

    private final Object connLock = new Object();
    private final String sessionToken;
    private final ExecutorService clientPool = Executors.newCachedThreadPool();

    private SMBClient client;
    private Connection connection;
    private Session session;
    private DiskShare diskShare;
    private SmbSettings currentSettings;

    private ServerSocket serverSocket;
    private volatile boolean running;
    private int port = -1;

    private SmbHttpProxy() {
        byte[] rnd = new byte[12];
        new SecureRandom().nextBytes(rnd);
        StringBuilder sb = new StringBuilder();
        for (byte b : rnd) sb.append(String.format(Locale.US, "%02x", b & 0xff));
        this.sessionToken = sb.toString();
    }

    public static SmbHttpProxy getInstance() {
        return INSTANCE;
    }

    public synchronized void ensureServerStarted() throws IOException {
        if (running && serverSocket != null && !serverSocket.isClosed() && port > 0) {
            return;
        }
        serverSocket = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
        port = serverSocket.getLocalPort();
        running = true;
        Thread acceptThread = new Thread(this::acceptLoop, "P606-SmbHttp-Accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        Log.i(TAG, "Started SMB proxy on 127.0.0.1:" + port);
    }

    public String buildStreamUrl(String smbPath, long sizeBytes) throws IOException {
        ensureServerStarted();
        String enc = URLEncoder.encode(smbPath, "UTF-8");
        return "http://127.0.0.1:" + port + "/smb?t=" + sessionToken + "&p=" + enc + "&s=" + sizeBytes;
    }

    public void configure(SmbSettings settings) {
        synchronized (connLock) {
            if (currentSettings != null && currentSettings.keySignature().equals(settings.keySignature())) {
                currentSettings = settings;
                return;
            }
            closeConnectionLocked();
            currentSettings = settings;
        }
    }

    public DiskShare getShare(SmbSettings settings) throws IOException {
        synchronized (connLock) {
            if (currentSettings == null || !currentSettings.keySignature().equals(settings.keySignature())) {
                closeConnectionLocked();
                currentSettings = settings;
            }
            if (diskShare != null && diskShare.isConnected() && connection != null && connection.isConnected()) {
                return diskShare;
            }
            closeConnectionLocked();
            SmbConfig config = SmbConfig.builder()
                    .withTimeout(15, TimeUnit.SECONDS)
                    .withSoTimeout(30, TimeUnit.SECONDS)
                    .withReadBufferSize(READ_CHUNK)
                    .withBufferSize(READ_CHUNK)
                    .withSigningRequired(false)
                    .withDfsEnabled(false)
                    .build();
            client = new SMBClient(config);
            connection = client.connect(settings.host);
            AuthenticationContext auth;
            if (settings.username != null && !settings.username.isEmpty()) {
                auth = new AuthenticationContext(settings.username,
                        settings.password != null ? settings.password.toCharArray() : new char[0], "");
            } else {
                try {
                    session = connection.authenticate(AuthenticationContext.guest());
                    diskShare = (DiskShare) session.connectShare(settings.share);
                    return diskShare;
                } catch (Exception guestErr) {
                    Log.w(TAG, "Guest SMB auth failed, retrying anonymous: " + guestErr.getMessage());
                    auth = AuthenticationContext.anonymous();
                }
            }
            session = connection.authenticate(auth);
            diskShare = (DiskShare) session.connectShare(settings.share);
            return diskShare;
        }
    }

    public List<FileIdBothDirectoryInformation> listDirectory(SmbSettings settings, String dirPath) throws IOException {
        synchronized (connLock) {
            DiskShare share = getShare(settings);
            return share.list(dirPath == null ? "" : dirPath);
        }
    }

    public byte[] readSmallFile(SmbSettings settings, String smbPath, int maxBytes) throws IOException {
        synchronized (connLock) {
            DiskShare share = getShare(settings);
            try (File f = openReadOnly(share, smbPath);
                 InputStream in = f.getInputStream()) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int total = 0;
                int n;
                while ((n = in.read(buf)) > 0) {
                    int take = Math.min(n, maxBytes - total);
                    if (take <= 0) break;
                    bos.write(buf, 0, take);
                    total += take;
                }
                return bos.toByteArray();
            }
        }
    }

    private File openReadOnly(DiskShare share, String smbPath) {
        return share.openFile(
                smbPath,
                EnumSet.of(AccessMask.GENERIC_READ),
                EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL),
                EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ),
                SMB2CreateDisposition.FILE_OPEN,
                EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE)
        );
    }

    public void disconnect() {
        synchronized (connLock) {
            closeConnectionLocked();
        }
    }

    private void closeConnectionLocked() {
        try { if (diskShare != null) diskShare.close(); } catch (Exception ignored) {}
        try { if (session != null) session.close(); } catch (Exception ignored) {}
        try { if (connection != null) connection.close(); } catch (Exception ignored) {}
        try { if (client != null) client.close(); } catch (Exception ignored) {}
        diskShare = null;
        session = null;
        connection = null;
        client = null;
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket sock = serverSocket.accept();
                clientPool.execute(() -> handleClient(sock));
            } catch (IOException e) {
                if (running) Log.w(TAG, "Accept error: " + e.getMessage());
            }
        }
    }

    private void handleClient(Socket sock) {
        try {
            sock.setSoTimeout(20000);
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(sock.getInputStream(), StandardCharsets.US_ASCII));
            String reqLine = reader.readLine();
            if (reqLine == null || reqLine.isEmpty()) return;

            String[] parts = reqLine.split(" ");
            if (parts.length < 2) return;
            String method = parts[0];
            String target = parts[1];

            String rangeHeader = null;
            String line;
            while ((line = reader.readLine()) != null && !line.isEmpty()) {
                if (line.toLowerCase(Locale.US).startsWith("range:")) {
                    rangeHeader = line.substring(6).trim();
                }
            }

            OutputStream out = sock.getOutputStream();
            if (!target.startsWith("/smb?")) {
                writeSimpleStatus(out, "404 Not Found");
                return;
            }

            String query = target.substring(5);
            String token = null;
            String smbPath = null;
            long hintedSize = -1;
            for (String kv : query.split("&")) {
                int eq = kv.indexOf('=');
                if (eq <= 0) continue;
                String k = kv.substring(0, eq);
                String v = URLDecoder.decode(kv.substring(eq + 1), "UTF-8");
                if ("t".equals(k)) token = v;
                else if ("p".equals(k)) smbPath = v;
                else if ("s".equals(k)) {
                    try { hintedSize = Long.parseLong(v); } catch (Exception ignored) {}
                }
            }

            if (!sessionToken.equals(token) || smbPath == null || smbPath.isEmpty()) {
                writeSimpleStatus(out, "403 Forbidden");
                return;
            }

            SmbSettings settings;
            synchronized (connLock) {
                settings = currentSettings;
            }
            if (settings == null) {
                writeSimpleStatus(out, "503 Service Unavailable");
                return;
            }

            DiskShare share = getShare(settings);
            try (File smbFile = openReadOnly(share, smbPath)) {
                long fileSize = hintedSize > 0 ? hintedSize : smbFile.getFileInformation().getStandardInformation().getEndOfFile();
                long start = 0;
                long end = fileSize - 1;
                boolean isPartial = false;

                if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                    String spec = rangeHeader.substring(6).trim();
                    int dash = spec.indexOf('-');
                    if (dash >= 0) {
                        String s1 = spec.substring(0, dash).trim();
                        String s2 = spec.substring(dash + 1).trim();
                        if (!s1.isEmpty()) start = Long.parseLong(s1);
                        if (!s2.isEmpty()) end = Long.parseLong(s2);
                        if (end >= fileSize) end = fileSize - 1;
                        isPartial = true;
                    }
                }

                if (start < 0 || start > end || fileSize <= 0) {
                    writeSimpleStatus(out, "416 Range Not Satisfiable");
                    return;
                }

                long contentLength = end - start + 1;
                String mime = guessMime(smbPath);
                StringBuilder hdr = new StringBuilder();
                hdr.append(isPartial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
                hdr.append("Content-Type: ").append(mime).append("\r\n");
                hdr.append("Accept-Ranges: bytes\r\n");
                hdr.append("Content-Length: ").append(contentLength).append("\r\n");
                if (isPartial) {
                    hdr.append("Content-Range: bytes ").append(start).append("-").append(end).append("/").append(fileSize).append("\r\n");
                }
                hdr.append("Connection: close\r\n\r\n");
                out.write(hdr.toString().getBytes(StandardCharsets.US_ASCII));
                out.flush();

                if ("HEAD".equalsIgnoreCase(method)) return;

                streamWithReadAhead(smbFile, start, contentLength, out);
            }
        } catch (Exception e) {
            Log.d(TAG, "Stream closed/error: " + e.getMessage());
        } finally {
            try { sock.close(); } catch (Exception ignored) {}
        }
    }

    private void streamWithReadAhead(File smbFile, long startOffset, long length, OutputStream out) throws IOException {
        ArrayBlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(PREFETCH_CHUNKS);
        byte[] EOF = new byte[0];
        AtomicBoolean cancelled = new AtomicBoolean(false);

        Thread readerThread = new Thread(() -> {
            long pos = startOffset;
            long remaining = length;
            try {
                while (remaining > 0 && !cancelled.get()) {
                    int want = (int) Math.min(READ_CHUNK, remaining);
                    byte[] buf = new byte[want];
                    int read = smbFile.read(buf, pos, 0, want);
                    if (read <= 0) break;
                    if (read < want) {
                        byte[] trimmed = new byte[read];
                        System.arraycopy(buf, 0, trimmed, 0, read);
                        buf = trimmed;
                    }
                    pos += read;
                    remaining -= read;
                    while (!cancelled.get()) {
                        if (queue.offer(buf, 200, TimeUnit.MILLISECONDS)) break;
                    }
                }
            } catch (Exception ignored) {
            } finally {
                try { queue.offer(EOF, 1, TimeUnit.SECONDS); } catch (Exception ignored) {}
            }
        }, "P606-SmbProxy-ReadAhead");
        readerThread.setDaemon(true);
        readerThread.start();

        try {
            while (true) {
                byte[] chunk = queue.poll(25, TimeUnit.SECONDS);
                if (chunk == null || chunk == EOF || chunk.length == 0) break;
                out.write(chunk);
            }
            out.flush();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            cancelled.set(true);
            readerThread.interrupt();
        }
    }

    private void writeSimpleStatus(OutputStream out, String status) throws IOException {
        String resp = "HTTP/1.1 " + status + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
        out.write(resp.getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    private static String guessMime(String path) {
        String lo = path.toLowerCase(Locale.US);
        if (lo.endsWith(".mkv")) return "video/x-matroska";
        if (lo.endsWith(".mp4") || lo.endsWith(".m4v")) return "video/mp4";
        if (lo.endsWith(".avi")) return "video/x-msvideo";
        if (lo.endsWith(".webm")) return "video/webm";
        if (lo.endsWith(".ts") || lo.endsWith(".m2ts") || lo.endsWith(".mts")) return "video/mp2t";
        if (lo.endsWith(".mpg") || lo.endsWith(".mpeg") || lo.endsWith(".vob")) return "video/mpeg";
        if (lo.endsWith(".srt")) return "application/x-subrip";
        if (lo.endsWith(".ass") || lo.endsWith(".ssa")) return "text/x-ssa";
        if (lo.endsWith(".vtt")) return "text/vtt";
        return "application/octet-stream";
    }
}
