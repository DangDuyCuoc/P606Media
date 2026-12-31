package vn.p606.media.disc;

import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.util.Log;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Pure-Java USB Mass Storage Bulk-Only Transport (BOT) & SCSI/MMC bridge for USB CD/DVD drives.
 */
public class UsbScsiBridge {
    private static final String TAG = "P606UsbScsi";
    private static final int CBW_SIG = 0x43425355; // "USBC"
    private static final int CSW_SIG = 0x53425355; // "USBS"
    private static final int MAX_USB_CHUNK = 16384;

    private static volatile UsbScsiBridge activeBridge;

    private final UsbDevice device;
    private final UsbInterface usbInterface;
    private final UsbDeviceConnection conn;
    private final UsbEndpoint epIn;
    private final UsbEndpoint epOut;
    private final byte[] usbRxBuf;

    private int tagCounter = 1;
    private String driveName = "USB Optical Drive";
    private volatile boolean closed = false;

    public static class TrackInfo {
        public final int number;
        public final int startLba;
        public int endLba;
        public final boolean isAudio;

        public TrackInfo(int number, int startLba, int endLba, boolean isAudio) {
            this.number = number;
            this.startLba = startLba;
            this.endLba = endLba;
            this.isAudio = isAudio;
        }

        public int sectorCount() {
            return Math.max(0, endLba - startLba);
        }

        public int durationSeconds() {
            return sectorCount() / 75;
        }
    }

    private UsbScsiBridge(UsbDevice device, UsbInterface usbInterface, UsbDeviceConnection conn,
                          UsbEndpoint epIn, UsbEndpoint epOut) {
        this.device = device;
        this.usbInterface = usbInterface;
        this.conn = conn;
        this.epIn = epIn;
        this.epOut = epOut;
        int pkt = Math.max(512, epIn.getMaxPacketSize());
        this.usbRxBuf = new byte[Math.max(MAX_USB_CHUNK, pkt)];
    }

    public static UsbScsiBridge getActiveBridge() {
        return activeBridge;
    }

    public static UsbInterface findMassStorageInterface(UsbDevice device) {
        if (device == null) return null;
        for (int i = 0; i < device.getInterfaceCount(); i++) {
            UsbInterface intf = device.getInterface(i);
            if (intf.getInterfaceClass() == UsbConstants.USB_CLASS_MASS_STORAGE
                    && intf.getInterfaceProtocol() == 0x50) {
                return intf;
            }
        }
        return null;
    }

    public static UsbDevice findOpticalDevice(UsbManager usbManager) {
        if (usbManager == null) return null;
        for (UsbDevice dev : usbManager.getDeviceList().values()) {
            if (findMassStorageInterface(dev) != null) {
                return dev;
            }
        }
        return null;
    }

    public static UsbScsiBridge open(UsbManager usbManager, UsbDevice device) throws IOException {
        UsbInterface intf = findMassStorageInterface(device);
        if (intf == null) {
            throw new IOException("Thiết bị USB không hỗ trợ giao tiếp ổ đĩa quang (BOT)");
        }
        UsbEndpoint inEp = null;
        UsbEndpoint outEp = null;
        for (int i = 0; i < intf.getEndpointCount(); i++) {
            UsbEndpoint ep = intf.getEndpoint(i);
            if (ep.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (ep.getDirection() == UsbConstants.USB_DIR_IN) inEp = ep;
                else outEp = ep;
            }
        }
        if (inEp == null || outEp == null) {
            throw new IOException("Không tìm thấy Bulk IN/OUT endpoint");
        }
        UsbDeviceConnection conn = usbManager.openDevice(device);
        if (conn == null) {
            throw new IOException("Không thể mở kết nối USB (chưa cấp quyền?)");
        }
        if (!conn.claimInterface(intf, true)) {
            conn.close();
            throw new IOException("Không thể chiếm quyền USB interface");
        }
        UsbScsiBridge bridge = new UsbScsiBridge(device, intf, conn, inEp, outEp);
        try {
            bridge.inquiry();
        } catch (Exception e) {
            Log.w(TAG, "INQUIRY warning: " + e.getMessage());
        }
        activeBridge = bridge;
        return bridge;
    }

    public UsbDevice getDevice() {
        return device;
    }

    public String getDriveName() {
        return driveName;
    }

    public boolean isClosed() {
        return closed;
    }

    public synchronized void close() {
        if (closed) return;
        closed = true;
        if (activeBridge == this) activeBridge = null;
        try { conn.releaseInterface(usbInterface); } catch (Exception ignored) {}
        try { conn.close(); } catch (Exception ignored) {}
    }

    private void clearHalt(UsbEndpoint ep) {
        try {
            conn.controlTransfer(0x02, 0x01, 0, ep.getAddress(), null, 0, 2000);
        } catch (Exception ignored) {}
    }

    private void bulkReset() {
        try {
            conn.controlTransfer(0x21, 0xFF, 0, usbInterface.getId(), null, 0, 2000);
            clearHalt(epIn);
            clearHalt(epOut);
        } catch (Exception ignored) {}
    }

    public synchronized int execute(byte[] cdb, byte[] data, int dataLen, boolean dirIn, int timeoutMs) throws IOException {
        if (closed) throw new IOException("USB bridge đã đóng");
        int tag = tagCounter++;
        ByteBuffer cbw = ByteBuffer.allocate(31).order(ByteOrder.LITTLE_ENDIAN);
        cbw.putInt(CBW_SIG);
        cbw.putInt(tag);
        cbw.putInt(dataLen);
        cbw.put((byte) (dirIn ? 0x80 : 0x00));
        cbw.put((byte) 0); // LUN 0
        cbw.put((byte) cdb.length);
        cbw.put(cdb);

        int sent = conn.bulkTransfer(epOut, cbw.array(), 31, timeoutMs);
        if (sent != 31) {
            bulkReset();
            throw new IOException("Gửi CBW thất bại (sent=" + sent + ")");
        }

        if (data != null && dataLen > 0) {
            int offset = 0;
            while (offset < dataLen) {
                int chunk = Math.min(MAX_USB_CHUNK, dataLen - offset);
                int xfer;
                if (dirIn) {
                    xfer = conn.bulkTransfer(epIn, usbRxBuf, chunk, timeoutMs);
                    if (xfer > 0) {
                        // Early CSW detection when drive aborted data phase early
                        if (offset == 0 && xfer == 13 && dataLen != 13) {
                            ByteBuffer maybeCsw = ByteBuffer.wrap(usbRxBuf, 0, 13).order(ByteOrder.LITTLE_ENDIAN);
                            if (maybeCsw.getInt(0) == CSW_SIG && maybeCsw.getInt(4) == tag) {
                                return usbRxBuf[12] & 0xFF;
                            }
                        }
                        System.arraycopy(usbRxBuf, 0, data, offset, Math.min(xfer, dataLen - offset));
                    }
                } else {
                    byte[] tmp = new byte[chunk];
                    System.arraycopy(data, offset, tmp, 0, chunk);
                    xfer = conn.bulkTransfer(epOut, tmp, chunk, timeoutMs);
                }

                if (xfer < 0) {
                    clearHalt(dirIn ? epIn : epOut);
                    break;
                }
                offset += xfer;
                if (xfer < chunk) break;
            }
        }

        byte[] csw = new byte[13];
        int got = conn.bulkTransfer(epIn, csw, 13, timeoutMs);
        if (got < 0) {
            clearHalt(epIn);
            got = conn.bulkTransfer(epIn, csw, 13, timeoutMs);
        }
        if (got != 13) {
            bulkReset();
            throw new IOException("Đọc CSW thất bại (got=" + got + ")");
        }
        ByteBuffer cswBuf = ByteBuffer.wrap(csw).order(ByteOrder.LITTLE_ENDIAN);
        if (cswBuf.getInt(0) != CSW_SIG || cswBuf.getInt(4) != tag) {
            bulkReset();
            throw new IOException("CSW không khớp chữ ký/tag");
        }
        return csw[12] & 0xFF;
    }

    public String inquiry() throws IOException {
        byte[] cdb = new byte[]{0x12, 0, 0, 0, 0x24, 0};
        byte[] buf = new byte[36];
        int st = execute(cdb, buf, 36, true, 5000);
        if (st == 0) {
            String vendor = new String(buf, 8, 8, StandardCharsets.US_ASCII).trim();
            String product = new String(buf, 16, 16, StandardCharsets.US_ASCII).trim();
            String name = (vendor + " " + product).trim();
            if (!name.isEmpty()) driveName = name;
        }
        return driveName;
    }

    public int[] requestSense() {
        try {
            byte[] cdb = new byte[]{0x03, 0, 0, 0, 0x12, 0};
            byte[] buf = new byte[18];
            execute(cdb, buf, 18, true, 3000);
            return new int[]{buf[2] & 0x0F, buf[12] & 0xFF, buf[13] & 0xFF};
        } catch (Exception e) {
            return new int[]{-1, -1, -1};
        }
    }

    public boolean waitReady(int maxRetries, boolean waitOnNoMedia) {
        byte[] tur = new byte[]{0x00, 0, 0, 0, 0, 0};
        for (int i = 0; i < maxRetries && !closed; i++) {
            try {
                int st = execute(tur, null, 0, true, 5000);
                if (st == 0) return true;
                int[] sense = requestSense();
                if (!waitOnNoMedia && sense[0] == 0x02 && sense[1] == 0x3A) {
                    return false; // Medium not present
                }
            } catch (Exception ignored) {}
            try { Thread.sleep(300); } catch (InterruptedException e) { return false; }
        }
        return false;
    }

    public List<TrackInfo> readToc() throws IOException {
        byte[] cdb = new byte[]{0x43, 0x00, 0, 0, 0, 0, 0x01, 0x03, 0x24, 0};
        byte[] buf = new byte[804];
        int st = execute(cdb, buf, buf.length, true, 8000);
        if (st != 0) {
            requestSense();
            return new ArrayList<>();
        }
        int dataLen = ((buf[0] & 0xFF) << 8) | (buf[1] & 0xFF);
        int totalBytes = Math.min(buf.length, dataLen + 2);
        List<TrackInfo> list = new ArrayList<>();
        int leadOutLba = 0;
        for (int pos = 4; pos + 8 <= totalBytes; pos += 8) {
            int ctrl = buf[pos + 1] & 0x0F;
            int trackNum = buf[pos + 2] & 0xFF;
            int lba = ((buf[pos + 4] & 0xFF) << 24)
                    | ((buf[pos + 5] & 0xFF) << 16)
                    | ((buf[pos + 6] & 0xFF) << 8)
                    | (buf[pos + 7] & 0xFF);
            if (trackNum == 0xAA) {
                leadOutLba = lba;
                break;
            }
            boolean isAudio = (ctrl & 0x04) == 0;
            list.add(new TrackInfo(trackNum, lba, lba, isAudio));
        }
        for (int i = 0; i < list.size(); i++) {
            int end = (i + 1 < list.size()) ? list.get(i + 1).startLba : leadOutLba;
            list.get(i).endLba = Math.max(list.get(i).startLba, end);
        }
        return list;
    }

    public int readCdAudio(int lba, int sectors, byte[] out) throws IOException {
        byte[] cdb = new byte[12];
        cdb[0] = (byte) 0xBE; // READ CD
        cdb[1] = 0x04;        // Expected Sector Type: CD-DA
        cdb[2] = (byte) ((lba >>> 24) & 0xFF);
        cdb[3] = (byte) ((lba >>> 16) & 0xFF);
        cdb[4] = (byte) ((lba >>> 8) & 0xFF);
        cdb[5] = (byte) (lba & 0xFF);
        cdb[6] = (byte) ((sectors >>> 16) & 0xFF);
        cdb[7] = (byte) ((sectors >>> 8) & 0xFF);
        cdb[8] = (byte) (sectors & 0xFF);
        cdb[9] = 0x10;        // User data only (2352 bytes/sector)
        int len = sectors * 2352;
        int st = execute(cdb, out, len, true, 10000);
        if (st != 0) {
            requestSense();
            throw new IOException("READ CD lỗi tại LBA=" + lba + " (CSW=" + st + ")");
        }
        return len;
    }

    public long readDiscCapacityBytes() {
        try {
            byte[] cdb = new byte[]{0x25, 0, 0, 0, 0, 0, 0, 0, 0, 0};
            byte[] buf = new byte[8];
            int st = execute(cdb, buf, 8, true, 5000);
            if (st != 0) {
                requestSense();
                return 0;
            }
            long lastLba = ((buf[0] & 0xFFL) << 24) | ((buf[1] & 0xFFL) << 16)
                    | ((buf[2] & 0xFFL) << 8) | (buf[3] & 0xFFL);
            long blockLen = ((buf[4] & 0xFFL) << 24) | ((buf[5] & 0xFFL) << 16)
                    | ((buf[6] & 0xFFL) << 8) | (buf[7] & 0xFFL);
            if (blockLen <= 0) blockLen = 2048;
            return (lastLba + 1L) * blockLen;
        } catch (Exception e) {
            return 0;
        }
    }

    public boolean readBlocks2048(int lba, int count, byte[] out) throws IOException {
        byte[] cdb = new byte[10];
        cdb[0] = 0x28; // READ(10)
        cdb[2] = (byte) ((lba >>> 24) & 0xFF);
        cdb[3] = (byte) ((lba >>> 16) & 0xFF);
        cdb[4] = (byte) ((lba >>> 8) & 0xFF);
        cdb[5] = (byte) (lba & 0xFF);
        cdb[7] = (byte) ((count >>> 8) & 0xFF);
        cdb[8] = (byte) (count & 0xFF);
        int len = count * 2048;
        int st = execute(cdb, out, len, true, 12000);
        if (st != 0) {
            requestSense();
            return false;
        }
        return true;
    }

    public void eject() throws IOException {
        // PREVENT ALLOW MEDIUM REMOVAL (unlock)
        try { execute(new byte[]{0x1E, 0, 0, 0, 0, 0}, null, 0, true, 4000); } catch (Exception ignored) {}
        // START STOP UNIT: LoEj=1, Start=0 -> Eject
        execute(new byte[]{0x1B, 0, 0, 0, 0x02, 0}, null, 0, true, 8000);
    }

    public void loadTray() throws IOException {
        // START STOP UNIT: LoEj=1, Start=1 -> Close/Load tray
        execute(new byte[]{0x1B, 0, 0, 0, 0x03, 0}, null, 0, true, 8000);
    }

    /**
     * Returns int[]{trayOpen, mediaReady, spinningUp}
     */
    public int[] pollMediaStatus() {
        int trayOpen = 0;
        int mediaReady = 0;
        int spinningUp = 0;
        if (closed) return new int[]{0, 0, 0};
        try {
            byte[] cdb = new byte[]{0x4A, 0x01, 0, 0, 0x10, 0, 0, 0, 0x08, 0};
            byte[] buf = new byte[8];
            int st = execute(cdb, buf, 8, true, 2500);
            if (st == 0) {
                int mediaStatus = buf[5] & 0xFF;
                if ((mediaStatus & 0x01) != 0) trayOpen = 1;
                if ((mediaStatus & 0x02) != 0) mediaReady = 1;
            }
            int tur = execute(new byte[]{0, 0, 0, 0, 0, 0}, null, 0, true, 2500);
            if (tur == 0) {
                mediaReady = 1;
                trayOpen = 0;
            } else {
                int[] s = requestSense();
                if ((s[0] == 0x02 && s[1] == 0x04) || (s[0] == 0x06 && (s[1] == 0x28 || s[1] == 0x29))) {
                    spinningUp = 1;
                } else if (s[0] == 0x02 && s[1] == 0x3A) {
                    mediaReady = 0;
                    if (s[2] == 0x02) trayOpen = 1;
                }
            }
        } catch (Exception ignored) {}
        return new int[]{trayOpen, mediaReady, spinningUp};
    }

    public boolean isDiscEjectedOrMissing() {
        if (closed) return true;
        try {
            byte[] cdb = new byte[]{0x4A, 0x01, 0, 0, 0x10, 0, 0, 0, 0x08, 0};
            byte[] buf = new byte[8];
            int st = execute(cdb, buf, 8, true, 2000);
            if (st == 0) {
                int ms = buf[5] & 0xFF;
                if ((ms & 0x01) != 0) return true; // tray open
                if ((ms & 0x02) == 0) return true; // no media
                return false;
            }
            int tur = execute(new byte[]{0, 0, 0, 0, 0, 0}, null, 0, true, 2000);
            if (tur != 0) {
                int[] s = requestSense();
                if (s[0] == 0x02 && s[1] == 0x3A) return true;
            }
        } catch (Exception e) {
            return true;
        }
        return false;
    }
}
