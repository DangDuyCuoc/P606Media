package vn.p606.media.disc;

import android.content.Context;
import android.net.Uri;
import android.os.Environment;

import androidx.documentfile.provider.DocumentFile;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Rips selected Audio CD tracks to Lossless FLAC or 16-bit WAV into /Music or an external SAF folder.
 */
public class CdRipper {
    private static final int SECTORS_PER_BURST = 24;

    public interface Callback {
        void onProgress(int trackIdx, int totalTracks, String trackName, int percent);
        void onFinished(int completedCount, String destDescription);
        void onError(String message);
    }

    public static void ripTracksAsync(
            Context ctx,
            UsbScsiBridge bridge,
            String discId,
            List<UsbScsiBridge.TrackInfo> selectedTracks,
            boolean asFlac,
            Uri safTreeUri,
            AtomicBoolean cancelFlag,
            Callback cb
    ) {
        Thread t = new Thread(() -> {
            int done = 0;
            String destDesc = "";
            try {
                String folderName = "CD_Rip_" + discId.replaceAll("[^a-zA-Z0-9_-]", "_");
                DocumentFile safDir = null;
                File localDir = null;

                if (safTreeUri != null) {
                    DocumentFile root = DocumentFile.fromTreeUri(ctx, safTreeUri);
                    if (root == null) throw new IOException("Không mở được thư mục đã chọn");
                    safDir = root.findFile(folderName);
                    if (safDir == null) safDir = root.createDirectory(folderName);
                    if (safDir == null) throw new IOException("Không tạo được thư mục đích trên USB/SD");
                    destDesc = "Thư mục đã chọn / " + folderName;
                } else {
                    File music = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC);
                    localDir = new File(music, folderName);
                    if (!localDir.exists() && !localDir.mkdirs()) {
                        localDir = new File(ctx.getExternalFilesDir(Environment.DIRECTORY_MUSIC), folderName);
                        localDir.mkdirs();
                    }
                    destDesc = localDir.getAbsolutePath();
                }

                byte[] buf = new byte[SECTORS_PER_BURST * 2352];
                for (int i = 0; i < selectedTracks.size(); i++) {
                    if (cancelFlag.get()) break;
                    UsbScsiBridge.TrackInfo track = selectedTracks.get(i);
                    String ext = asFlac ? ".flac" : ".wav";
                    String fileName = String.format(Locale.US, "Track_%02d%s", track.number, ext);
                    int totalSectors = track.sectorCount();
                    long totalPcmBytes = (long) totalSectors * 2352L;
                    long totalSamples = totalPcmBytes / 4L;

                    final int trackIdx = i + 1;
                    if (safDir != null) {
                        // Write to temp file first so FLAC STREAMINFO MD5 can be patched cleanly
                        File temp = new File(ctx.getCacheDir(), "rip_tmp_" + track.number + ext);
                        ripSingleToFile(bridge, track, totalSectors, totalPcmBytes, totalSamples, asFlac, temp, buf,
                                cancelFlag, pct -> cb.onProgress(trackIdx, selectedTracks.size(), fileName, pct));
                        if (cancelFlag.get()) { temp.delete(); break; }
                        DocumentFile existing = safDir.findFile(fileName);
                        if (existing != null) existing.delete();
                        DocumentFile outDoc = safDir.createFile(asFlac ? "audio/flac" : "audio/wav", fileName);
                        if (outDoc == null) throw new IOException("Không tạo được file " + fileName);
                        try (OutputStream os = ctx.getContentResolver().openOutputStream(outDoc.getUri());
                             java.io.FileInputStream fis = new java.io.FileInputStream(temp)) {
                            byte[] cp = new byte[65536];
                            int n;
                            while ((n = fis.read(cp)) > 0) os.write(cp, 0, n);
                        }
                        temp.delete();
                    } else {
                        File outFile = new File(localDir, fileName);
                        ripSingleToFile(bridge, track, totalSectors, totalPcmBytes, totalSamples, asFlac, outFile, buf,
                                cancelFlag, pct -> cb.onProgress(trackIdx, selectedTracks.size(), fileName, pct));
                    }
                    if (!cancelFlag.get()) done++;
                }
                cb.onFinished(done, destDesc);
            } catch (Exception e) {
                cb.onError(e.getMessage() != null ? e.getMessage() : e.toString());
            }
        }, "P606-CdRipper");
        t.start();
    }

    private interface PctListener { void onPct(int pct); }

    private static void ripSingleToFile(
            UsbScsiBridge bridge,
            UsbScsiBridge.TrackInfo track,
            int totalSectors,
            long totalPcmBytes,
            long totalSamples,
            boolean asFlac,
            File target,
            byte[] buf,
            AtomicBoolean cancelFlag,
            PctListener pctListener
    ) throws IOException {
        byte[] finalStreamInfo = null;
        try (OutputStream bos = new BufferedOutputStream(new FileOutputStream(target), 65536)) {
            FlacStreamEncoder flac = null;
            if (asFlac) {
                flac = new FlacStreamEncoder(bos, totalSamples);
            } else {
                writeWavHeader(bos, totalPcmBytes);
            }

            int lba = track.startLba;
            int doneSectors = 0;
            int lastPct = -1;
            while (doneSectors < totalSectors && !cancelFlag.get()) {
                int count = Math.min(SECTORS_PER_BURST, totalSectors - doneSectors);
                int bytes;
                try {
                    bytes = bridge.readCdAudio(lba, count, buf);
                } catch (Exception retry) {
                    bytes = bridge.readCdAudio(lba, count, buf);
                }
                if (asFlac) flac.writePcm(buf, 0, bytes);
                else bos.write(buf, 0, bytes);

                lba += count;
                doneSectors += count;
                int pct = totalSectors > 0 ? (int) ((doneSectors * 100L) / totalSectors) : 100;
                if (pct != lastPct) {
                    lastPct = pct;
                    pctListener.onPct(pct);
                }
            }
            if (asFlac) finalStreamInfo = flac.finish();
            else bos.flush();
        }
        if (asFlac && finalStreamInfo != null && !cancelFlag.get()) {
            try (RandomAccessFile raf = new RandomAccessFile(target, "rw")) {
                FlacStreamEncoder.patchStreamInfo(raf, finalStreamInfo);
            }
        }
    }

    private static void writeWavHeader(OutputStream out, long pcmBytes) throws IOException {
        ByteBuffer hdr = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        hdr.put(new byte[]{'R', 'I', 'F', 'F'});
        hdr.putInt((int) (pcmBytes + 36));
        hdr.put(new byte[]{'W', 'A', 'V', 'E', 'f', 'm', 't', ' '});
        hdr.putInt(16);
        hdr.putShort((short) 1);     // PCM
        hdr.putShort((short) 2);     // Stereo
        hdr.putInt(44100);           // Sample rate
        hdr.putInt(44100 * 4);       // Byte rate
        hdr.putShort((short) 4);     // Block align
        hdr.putShort((short) 16);    // Bits per sample
        hdr.put(new byte[]{'d', 'a', 't', 'a'});
        hdr.putInt((int) pcmBytes);
        out.write(hdr.array());
    }
}
