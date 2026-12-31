package vn.p606.media.disc;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Optical disc filesystem parser supporting ISO9660/Joliet, UDF 1.02+, DVD-Video IFO/VOB,
 * VCD (.DAT), and Data Media discs via UsbScsiBridge.readBlocks2048().
 */
public class DiscFsReader {
    private static final Pattern VTS_VOB_PATTERN = Pattern.compile("(?i)(VTS_\\d{2})_([1-9])\\.VOB$");
    private static final Pattern VTS_IFO_PATTERN = Pattern.compile("(?i)(VTS_\\d{2})_0\\.IFO$");
    private static final Pattern VTS_MENU_PATTERN = Pattern.compile("(?i)(VTS_\\d{2}_0|VIDEO_TS)\\.VOB$");

    public static class DiscFile {
        public final String path;
        public final String name;
        public final int startLba;
        public final long size;

        public DiscFile(String path, String name, int startLba, long size) {
            this.path = path;
            this.name = name;
            this.startLba = startLba;
            this.size = size;
        }
    }

    public static class IsoScanResult {
        public String volumeLabel = "";
        public final List<DiscFile> files = new ArrayList<>();
    }

    public static class VideoTitle {
        public String title;
        public String ext;
        public final List<DiscFile> segments = new ArrayList<>();
        public long startByte;
        public long totalSize;
        public long durationMs;

        public String formatDuration() {
            if (durationMs <= 0) return "";
            long sec = durationMs / 1000L;
            long h = sec / 3600;
            long m = (sec % 3600) / 60;
            long s = sec % 60;
            if (h > 0) return String.format(Locale.US, "%d:%02d:%02d", h, m, s);
            return String.format(Locale.US, "%02d:%02d", m, s);
        }
    }

    public static IsoScanResult scanDisc(UsbScsiBridge bridge) throws IOException {
        IsoScanResult iso = scanIso9660WithLabel(bridge);
        if (!iso.files.isEmpty()) return iso;
        IsoScanResult udf = scanUdf(bridge);
        if (!udf.files.isEmpty()) return udf;
        return iso;
    }

    public static IsoScanResult scanIso9660WithLabel(UsbScsiBridge bridge) throws IOException {
        IsoScanResult res = new IsoScanResult();
        byte[] sec = new byte[2048];
        int pvdRootLba = -1, pvdRootSize = 0;
        String pvdLabel = "";
        int jolietRootLba = -1, jolietRootSize = 0;
        String jolietLabel = "";

        for (int lba = 16; lba <= 23; lba++) {
            if (!bridge.readBlocks2048(lba, 1, sec)) break;
            if (sec[1] != 'C' || sec[2] != 'D' || sec[3] != '0' || sec[4] != '0' || sec[5] != '1') break;
            int type = sec[0] & 0xFF;
            if (type == 255) break;
            if (type == 1) {
                pvdLabel = new String(sec, 40, 32, StandardCharsets.ISO_8859_1).trim();
                pvdRootLba = le32(sec, 158);
                pvdRootSize = le32(sec, 166);
            } else if (type == 2) {
                if (sec[88] == 0x25 && sec[89] == 0x2F && (sec[90] == 0x40 || sec[90] == 0x43 || sec[90] == 0x45)) {
                    jolietLabel = new String(sec, 40, 32, StandardCharsets.UTF_16BE).trim();
                    jolietRootLba = le32(sec, 158);
                    jolietRootSize = le32(sec, 166);
                }
            }
        }

        boolean useJoliet = jolietRootLba > 0 && jolietRootSize > 0;
        int rootLba = useJoliet ? jolietRootLba : pvdRootLba;
        int rootSize = useJoliet ? jolietRootSize : pvdRootSize;
        res.volumeLabel = (useJoliet && !jolietLabel.isEmpty()) ? jolietLabel : pvdLabel;

        if (rootLba > 0 && rootSize > 0) {
            readIsoDir(bridge, rootLba, rootSize, "", useJoliet, 0, res.files);
        }
        return res;
    }

    private static void readIsoDir(UsbScsiBridge bridge, int dirLba, int dirSize, String prefix,
                                   boolean joliet, int depth, List<DiscFile> out) throws IOException {
        if (depth > 3 || dirSize <= 0 || dirSize > 4 * 1024 * 1024) return;
        int sectors = (dirSize + 2047) / 2048;
        byte[] data = new byte[sectors * 2048];
        int read = 0;
        while (read < sectors) {
            int batch = Math.min(16, sectors - read);
            byte[] tmp = new byte[batch * 2048];
            if (!bridge.readBlocks2048(dirLba + read, batch, tmp)) break;
            System.arraycopy(tmp, 0, data, read * 2048, tmp.length);
            read += batch;
        }

        int pos = 0;
        while (pos < dirSize) {
            int len = data[pos] & 0xFF;
            if (len == 0) {
                pos = ((pos / 2048) + 1) * 2048;
                continue;
            }
            if (pos + len > data.length) break;
            int flags = data[pos + 25] & 0xFF;
            int nameLen = data[pos + 32] & 0xFF;
            if (nameLen > 0 && pos + 33 + nameLen <= data.length) {
                boolean isSpecial = (nameLen == 1 && (data[pos + 33] == 0 || data[pos + 33] == 1));
                if (!isSpecial) {
                    String name = joliet
                            ? new String(data, pos + 33, nameLen, StandardCharsets.UTF_16BE)
                            : new String(data, pos + 33, nameLen, StandardCharsets.ISO_8859_1);
                    int semi = name.indexOf(';');
                    if (semi >= 0) name = name.substring(0, semi);
                    while (name.endsWith(".")) name = name.substring(0, name.length() - 1);
                    name = name.trim();
                    if (!name.isEmpty()) {
                        int extentLba = le32(data, pos + 2);
                        long extentSize = le32Unsigned(data, pos + 10);
                        String fullPath = prefix.isEmpty() ? name : (prefix + "/" + name);
                        if ((flags & 0x02) != 0) {
                            readIsoDir(bridge, extentLba, (int) extentSize, fullPath, joliet, depth + 1, out);
                        } else {
                            out.add(new DiscFile(fullPath, name, extentLba, extentSize));
                        }
                    }
                }
            }
            pos += len;
        }
    }

    public static IsoScanResult scanUdf(UsbScsiBridge bridge) throws IOException {
        IsoScanResult res = new IsoScanResult();
        byte[] avdp = new byte[2048];
        if (!bridge.readBlocks2048(256, 1, avdp)) return res;
        if (le16(avdp, 0) != 2) return res;

        int mvdsLen = le32(avdp, 16);
        int mvdsLoc = le32(avdp, 20);
        int mvdsSectors = Math.min(32, Math.max(1, (mvdsLen + 2047) / 2048));

        int partStart = -1;
        int fsdLoc = -1;
        byte[] sec = new byte[2048];
        for (int i = 0; i < mvdsSectors; i++) {
            if (!bridge.readBlocks2048(mvdsLoc + i, 1, sec)) break;
            int tag = le16(sec, 0);
            if (tag == 5) {
                partStart = le32(sec, 188);
            } else if (tag == 6) {
                String lbl = decodeUdfDString(sec, 84, 128);
                if (!lbl.isEmpty()) res.volumeLabel = lbl;
                fsdLoc = le32(sec, 252);
            } else if (tag == 8) {
                break;
            }
        }
        if (partStart < 0 || fsdLoc < 0) return res;

        byte[] fsd = new byte[2048];
        if (!bridge.readBlocks2048(partStart + fsdLoc, 1, fsd)) return res;
        if (le16(fsd, 0) != 256) return res;
        int rootIcbBlock = le32(fsd, 404);
        readUdfDir(bridge, partStart, rootIcbBlock, "", 0, res.files);
        return res;
    }

    private static void readUdfDir(UsbScsiBridge bridge, int partStart, int icbBlock,
                                   String prefix, int depth, List<DiscFile> out) throws IOException {
        if (depth > 3) return;
        byte[] fe = new byte[2048];
        if (!bridge.readBlocks2048(partStart + icbBlock, 1, fe)) return;
        int tag = le16(fe, 0);
        if (tag != 261 && tag != 266) return;

        int icbFlags = le16(fe, 18 + 18); // ICB Tag at offset 16, flags at +18 -> offset 34
        int allocType = icbFlags & 7;
        int eaLen = le32(fe, tag == 266 ? 208 : 168);
        int adLen = le32(fe, tag == 266 ? 212 : 172);
        int adOff = (tag == 266 ? 216 : 176) + eaLen;
        long infoLen = le64(fe, 56);
        if (infoLen <= 0 || infoLen > 4 * 1024 * 1024) return;

        byte[] dirData;
        if (allocType == 3) {
            int len = (int) Math.min(infoLen, Math.max(0, fe.length - adOff));
            dirData = new byte[len];
            System.arraycopy(fe, adOff, dirData, 0, len);
        } else if (allocType == 0 && adLen >= 8 && adOff + 8 <= fe.length) {
            int extentLen = le32(fe, adOff) & 0x3FFFFFFF;
            int extentPos = le32(fe, adOff + 4);
            dirData = readUdfExtent(bridge, partStart + extentPos, Math.min((int) infoLen, extentLen));
        } else if (allocType == 1 && adLen >= 16 && adOff + 16 <= fe.length) {
            int extentLen = le32(fe, adOff) & 0x3FFFFFFF;
            int extentPos = le32(fe, adOff + 4);
            dirData = readUdfExtent(bridge, partStart + extentPos, Math.min((int) infoLen, extentLen));
        } else {
            return;
        }
        if (dirData == null) return;

        int pos = 0;
        while (pos + 38 <= dirData.length) {
            if (le16(dirData, pos) != 257) break;
            int chars = dirData[pos + 18] & 0xFF;
            int fidLen = dirData[pos + 19] & 0xFF;
            int childIcbBlock = le32(dirData, pos + 24);
            int impUseLen = le16(dirData, pos + 36);
            int nameOff = pos + 38 + impUseLen;
            int recLen = ((38 + impUseLen + fidLen) + 3) & ~3;
            if (recLen <= 0 || pos + recLen > dirData.length) break;

            boolean isDeleted = (chars & 0x04) != 0;
            boolean isParent = (chars & 0x08) != 0;
            boolean isDir = (chars & 0x02) != 0;

            if (!isDeleted && !isParent && fidLen > 0 && nameOff + fidLen <= dirData.length) {
                String name = decodeUdfName(dirData, nameOff, fidLen);
                if (!name.isEmpty()) {
                    String fullPath = prefix.isEmpty() ? name : (prefix + "/" + name);
                    if (isDir) {
                        readUdfDir(bridge, partStart, childIcbBlock, fullPath, depth + 1, out);
                    } else {
                        DiscFile f = readUdfFileEntry(bridge, partStart, childIcbBlock, fullPath, name);
                        if (f != null) out.add(f);
                    }
                }
            }
            pos += recLen;
        }
    }

    private static DiscFile readUdfFileEntry(UsbScsiBridge bridge, int partStart, int icbBlock,
                                             String fullPath, String name) throws IOException {
        byte[] fe = new byte[2048];
        if (!bridge.readBlocks2048(partStart + icbBlock, 1, fe)) return null;
        int tag = le16(fe, 0);
        if (tag != 261 && tag != 266) return null;
        int allocType = le16(fe, 34) & 7;
        long size = le64(fe, 56);
        int eaLen = le32(fe, tag == 266 ? 208 : 168);
        int adOff = (tag == 266 ? 216 : 176) + eaLen;
        if ((allocType == 0 || allocType == 1) && adOff + 8 <= fe.length) {
            int extentPos = le32(fe, adOff + 4);
            return new DiscFile(fullPath, name, partStart + extentPos, size);
        }
        return null;
    }

    private static byte[] readUdfExtent(UsbScsiBridge bridge, int startLba, int length) throws IOException {
        if (length <= 0) return null;
        int sectors = (length + 2047) / 2048;
        byte[] out = new byte[sectors * 2048];
        int done = 0;
        while (done < sectors) {
            int batch = Math.min(16, sectors - done);
            byte[] tmp = new byte[batch * 2048];
            if (!bridge.readBlocks2048(startLba + done, batch, tmp)) break;
            System.arraycopy(tmp, 0, out, done * 2048, tmp.length);
            done += batch;
        }
        byte[] trimmed = new byte[length];
        System.arraycopy(out, 0, trimmed, 0, Math.min(length, out.length));
        return trimmed;
    }

    public static boolean isDvdVideo(List<DiscFile> files) {
        for (DiscFile f : files) {
            String u = f.path.toUpperCase(Locale.US);
            if (u.contains("VIDEO_TS") || u.endsWith(".VOB") || u.endsWith(".IFO")) return true;
        }
        return false;
    }

    public static DiscFile findMenuVob(List<DiscFile> files) {
        DiscFile vts01 = null;
        DiscFile best = null;
        for (DiscFile f : files) {
            if (VTS_MENU_PATTERN.matcher(f.name).find() && f.size > 20480) {
                if (f.name.equalsIgnoreCase("VTS_01_0.VOB")) vts01 = f;
                if (best == null || f.size > best.size) best = f;
            }
        }
        return vts01 != null ? vts01 : best;
    }

    public static List<VideoTitle> buildPlayableTitles(UsbScsiBridge bridge, List<DiscFile> files) {
        List<VideoTitle> result = new ArrayList<>();
        Map<String, List<DiscFile>> vtsVobs = new LinkedHashMap<>();
        Map<String, DiscFile> vtsIfos = new LinkedHashMap<>();

        for (DiscFile f : files) {
            Matcher mv = VTS_VOB_PATTERN.matcher(f.name);
            if (mv.find() && f.size > 102400) {
                String prefix = mv.group(1).toUpperCase(Locale.US);
                vtsVobs.computeIfAbsent(prefix, k -> new ArrayList<>()).add(f);
                continue;
            }
            Matcher mi = VTS_IFO_PATTERN.matcher(f.name);
            if (mi.find() && f.size > 2048 && f.size <= 512 * 1024) {
                vtsIfos.put(mi.group(1).toUpperCase(Locale.US), f);
            }
        }

        if (!vtsVobs.isEmpty()) {
            int titleNo = 1;
            for (Map.Entry<String, List<DiscFile>> entry : vtsVobs.entrySet()) {
                String prefix = entry.getKey();
                List<DiscFile> vobs = entry.getValue();
                Collections.sort(vobs, Comparator.comparing(a -> a.name.toUpperCase(Locale.US)));
                long sumBytes = 0;
                for (DiscFile v : vobs) sumBytes += v.size;

                DiscFile ifo = vtsIfos.get(prefix);
                List<VideoTitle> ifoParts = (ifo != null) ? parseVtsIfoParts(bridge, ifo, vobs, sumBytes, titleNo) : null;
                if (ifoParts != null && !ifoParts.isEmpty()) {
                    result.addAll(ifoParts);
                    titleNo += ifoParts.size();
                } else {
                    VideoTitle vt = new VideoTitle();
                    vt.title = "DVD Title " + titleNo++;
                    vt.ext = "vob";
                    vt.segments.addAll(vobs);
                    vt.startByte = 0;
                    vt.totalSize = sumBytes;
                    result.add(vt);
                }
            }
        } else {
            for (DiscFile f : files) {
                String lo = f.name.toLowerCase(Locale.US);
                if (f.size <= 50000) continue;
                if (lo.endsWith(".dat") || lo.endsWith(".mp4") || lo.endsWith(".mkv") || lo.endsWith(".avi")
                        || lo.endsWith(".mpg") || lo.endsWith(".mpeg") || lo.endsWith(".mp3")
                        || lo.endsWith(".flac") || lo.endsWith(".wav")) {
                    VideoTitle vt = new VideoTitle();
                    vt.title = f.name;
                    int dot = lo.lastIndexOf('.');
                    vt.ext = dot >= 0 ? lo.substring(dot + 1) : "mpg";
                    vt.segments.add(f);
                    vt.startByte = 0;
                    vt.totalSize = f.size;
                    result.add(vt);
                }
            }
            Collections.sort(result, Comparator.comparing(a -> a.title.toLowerCase(Locale.US)));
        }

        probeDurations(bridge, result);
        return result;
    }

    private static List<VideoTitle> parseVtsIfoParts(UsbScsiBridge bridge, DiscFile ifoFile,
                                                     List<DiscFile> vobs, long sumBytes, int startNum) {
        List<VideoTitle> parts = new ArrayList<>();
        try {
            int sectors = (int) ((ifoFile.size + 2047) / 2048);
            byte[] ifo = new byte[sectors * 2048];
            int done = 0;
            while (done < sectors) {
                int batch = Math.min(16, sectors - done);
                byte[] tmp = new byte[batch * 2048];
                if (!bridge.readBlocks2048(ifoFile.startLba + done, batch, tmp)) return null;
                System.arraycopy(tmp, 0, ifo, done * 2048, tmp.length);
                done += batch;
            }
            if (ifo.length < 256 || ifo[0] != 'D' || ifo[1] != 'V' || ifo[2] != 'D') return null;
            int pgciSector = be32(ifo, 0xCC);
            int pgciOff = pgciSector * 2048;
            if (pgciSector <= 0 || pgciOff + 8 > ifo.length) return null;

            int nrPgcs = Math.min(99, be16(ifo, pgciOff));
            int num = startNum;
            for (int i = 0; i < nrPgcs; i++) {
                int srpOff = pgciOff + 8 + i * 8;
                if (srpOff + 8 > ifo.length) break;
                int pgcRel = be32(ifo, srpOff + 4);
                int pgcOff = pgciOff + pgcRel;
                if (pgcOff + 0xEC > ifo.length) continue;

                int nrCells = ifo[pgcOff + 3] & 0xFF;
                long durMs = parseDvdBcdTimeMs(ifo, pgcOff + 4);
                int cellTableRel = be16(ifo, pgcOff + 0xE8);
                int cellOff = pgcOff + cellTableRel;
                if (nrCells <= 0 || cellTableRel <= 0 || cellOff + nrCells * 24 > ifo.length) continue;

                long firstSec = be32Unsigned(ifo, cellOff + 8);
                long lastSec = be32Unsigned(ifo, cellOff + (nrCells - 1) * 24 + 20);
                long startByte = firstSec * 2048L;
                long lenBytes = (lastSec >= firstSec) ? ((lastSec - firstSec + 1L) * 2048L) : 0;
                if (startByte >= sumBytes) continue;
                if (startByte + lenBytes > sumBytes) lenBytes = sumBytes - startByte;

                if (durMs >= 5000 && lenBytes > 500_000) {
                    VideoTitle vt = new VideoTitle();
                    vt.title = "Phần " + (num++) + " (" + ifoFile.name.substring(0, 6) + ")";
                    vt.ext = "vob";
                    vt.segments.addAll(vobs);
                    vt.startByte = startByte;
                    vt.totalSize = lenBytes;
                    vt.durationMs = durMs;
                    parts.add(vt);
                }
            }
            if (parts.size() > 1) {
                List<VideoTitle> mainOnly = new ArrayList<>();
                for (VideoTitle vt : parts) {
                    if (vt.durationMs >= 90_000 && vt.totalSize >= 40_000_000L) mainOnly.add(vt);
                }
                if (!mainOnly.isEmpty()) return mainOnly;
            }
        } catch (Exception ignored) {
            return null;
        }
        return parts;
    }

    private static void probeDurations(UsbScsiBridge bridge, List<VideoTitle> titles) {
        byte[] head = new byte[16 * 2048];
        byte[] tail = new byte[16 * 2048];
        for (VideoTitle vt : titles) {
            if (vt.durationMs > 0 || vt.segments.isEmpty()) continue;
            try {
                DiscFile firstSeg = vt.segments.get(0);
                DiscFile lastSeg = vt.segments.get(vt.segments.size() - 1);
                long firstScr = -1, lastScr = -1;
                if (bridge.readBlocks2048(firstSeg.startLba, 16, head)) {
                    firstScr = findMpegScr(head, true);
                }
                int lastSectors = (int) Math.max(1, lastSeg.size / 2048L);
                int tailStart = Math.max(0, lastSectors - 16);
                if (bridge.readBlocks2048(lastSeg.startLba + tailStart, Math.min(16, lastSectors), tail)) {
                    lastScr = findMpegScr(tail, false);
                }
                if (firstScr >= 0 && lastScr > firstScr) {
                    vt.durationMs = ((lastScr - firstScr) * 1000L) / 90000L;
                } else {
                    vt.durationMs = (vt.totalSize * 8L) / 5000L;
                }
            } catch (Exception ignored) {
                vt.durationMs = (vt.totalSize * 8L) / 5000L;
            }
        }
    }

    private static long findMpegScr(byte[] buf, boolean first) {
        long found = -1;
        for (int i = 0; i + 10 < buf.length; i++) {
            if (buf[i] == 0x00 && buf[i + 1] == 0x00 && buf[i + 2] == 0x01 && buf[i + 3] == (byte) 0xBA) {
                long scr = parseScr90k(buf, i + 4);
                if (scr >= 0) {
                    if (first) return scr;
                    found = scr;
                }
            }
        }
        return found;
    }

    private static long parseScr90k(byte[] b, int off) {
        int b0 = b[off] & 0xFF;
        if ((b0 & 0xC0) == 0x40) {
            // MPEG-2 SCR
            long s32_30 = (b0 >> 3) & 0x07L;
            long s29_15 = ((b0 & 0x03L) << 13) | ((b[off + 1] & 0xFFL) << 5) | ((b[off + 2] & 0xF8L) >> 3);
            long s14_0 = ((b[off + 2] & 0x03L) << 13) | ((b[off + 3] & 0xFFL) << 5) | ((b[off + 4] & 0xF8L) >> 3);
            return (s32_30 << 30) | (s29_15 << 15) | s14_0;
        } else if ((b0 & 0xF0) == 0x20) {
            // MPEG-1 SCR
            long s32_30 = (b0 >> 1) & 0x07L;
            long s29_15 = ((b[off + 1] & 0xFFL) << 7) | ((b[off + 2] & 0xFEL) >> 1);
            long s14_0 = ((b[off + 3] & 0xFFL) << 7) | ((b[off + 4] & 0xFEL) >> 1);
            return (s32_30 << 30) | (s29_15 << 15) | s14_0;
        }
        return -1;
    }

    private static long parseDvdBcdTimeMs(byte[] buf, int off) {
        int h = bcd(buf[off]);
        int m = bcd(buf[off + 1]);
        int s = bcd(buf[off + 2]);
        return ((h * 3600L) + (m * 60L) + s) * 1000L;
    }

    private static int bcd(byte b) {
        return (((b >> 4) & 0x0F) * 10) + (b & 0x0F);
    }

    private static String decodeUdfDString(byte[] buf, int off, int fieldLen) {
        if (off + fieldLen > buf.length) return "";
        int len = buf[off + fieldLen - 1] & 0xFF;
        if (len <= 1 || len > fieldLen - 1) return "";
        return decodeUdfName(buf, off, len);
    }

    private static String decodeUdfName(byte[] buf, int off, int len) {
        if (len <= 1) return "";
        int compId = buf[off] & 0xFF;
        if (compId == 8) {
            return new String(buf, off + 1, len - 1, StandardCharsets.ISO_8859_1).trim();
        } else if (compId == 16) {
            return new String(buf, off + 1, len - 1, StandardCharsets.UTF_16BE).trim();
        }
        return "";
    }

    private static int le16(byte[] b, int o) {
        return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8);
    }

    private static int le32(byte[] b, int o) {
        return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8)
                | ((b[o + 2] & 0xFF) << 16) | ((b[o + 3] & 0xFF) << 24);
    }

    private static long le32Unsigned(byte[] b, int o) {
        return le32(b, o) & 0xFFFFFFFFL;
    }

    private static long le64(byte[] b, int o) {
        return (le32Unsigned(b, o)) | (le32Unsigned(b, o + 4) << 32);
    }

    private static int be16(byte[] b, int o) {
        return ((b[o] & 0xFF) << 8) | (b[o + 1] & 0xFF);
    }

    private static int be32(byte[] b, int o) {
        return ((b[o] & 0xFF) << 24) | ((b[o + 1] & 0xFF) << 16)
                | ((b[o + 2] & 0xFF) << 8) | (b[o + 3] & 0xFF);
    }

    private static long be32Unsigned(byte[] b, int o) {
        return be32(b, o) & 0xFFFFFFFFL;
    }
}
