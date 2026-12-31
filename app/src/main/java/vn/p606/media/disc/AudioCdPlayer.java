package vn.p606.media.disc;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Direct 44.1 kHz 16-bit Stereo PCM Audio CD player using USB READ CD (0xBE) + Android AudioTrack.
 */
public class AudioCdPlayer {
    private static final String TAG = "P606AudioCD";
    public static final int MODE_REPEAT_ALL = 0;
    public static final int MODE_REPEAT_ONE = 1;
    public static final int MODE_SHUFFLE = 2;

    private static final int SAMPLE_RATE = 44100;
    private static final int SECTORS_PER_BURST = 20;

    public interface Listener {
        void onPlaybackState(int trackIndex, int elapsedSec, int totalSec, boolean playing);
        void onError(String message);
    }

    private final UsbScsiBridge bridge;
    private final List<UsbScsiBridge.TrackInfo> tracks = new ArrayList<>();
    private final Random random = new Random();
    private Listener listener;

    private Thread workerThread;
    private AudioTrack audioTrack;
    private volatile boolean running;
    private volatile boolean paused;
    private volatile int currentTrackIndex = 0;
    private volatile int currentLba = 0;
    private volatile int seekTargetLba = -1;
    private volatile int playMode = MODE_REPEAT_ALL;

    public AudioCdPlayer(UsbScsiBridge bridge, List<UsbScsiBridge.TrackInfo> audioTracks) {
        this.bridge = bridge;
        if (audioTracks != null) this.tracks.addAll(audioTracks);
    }

    public void setListener(Listener l) {
        this.listener = l;
    }

    public int getPlayMode() {
        return playMode;
    }

    public int cyclePlayMode() {
        playMode = (playMode + 1) % 3;
        return playMode;
    }

    public boolean isPlaying() {
        return running && !paused;
    }

    public int getCurrentTrackIndex() {
        return currentTrackIndex;
    }

    public int getElapsedSeconds() {
        if (tracks.isEmpty() || currentTrackIndex < 0 || currentTrackIndex >= tracks.size()) return 0;
        UsbScsiBridge.TrackInfo t = tracks.get(currentTrackIndex);
        return Math.max(0, (currentLba - t.startLba) / 75);
    }

    public synchronized void playTrack(int index, int startSec) {
        if (tracks.isEmpty()) return;
        stop();
        currentTrackIndex = Math.max(0, Math.min(index, tracks.size() - 1));
        UsbScsiBridge.TrackInfo t = tracks.get(currentTrackIndex);
        currentLba = Math.min(t.endLba, t.startLba + Math.max(0, startSec) * 75);
        seekTargetLba = -1;
        running = true;
        paused = false;

        workerThread = new Thread(this::runLoop, "P606-AudioCD-Reader");
        workerThread.setPriority(Thread.MAX_PRIORITY);
        workerThread.start();
    }

    public void togglePause() {
        if (!running) {
            if (!tracks.isEmpty()) playTrack(currentTrackIndex, 0);
            return;
        }
        paused = !paused;
        try {
            if (audioTrack != null) {
                if (paused) audioTrack.pause();
                else audioTrack.play();
            }
        } catch (Exception ignored) {}
        notifyState();
    }

    public void seekRelativeSeconds(int deltaSec) {
        if (tracks.isEmpty() || !running) return;
        UsbScsiBridge.TrackInfo t = tracks.get(currentTrackIndex);
        int target = currentLba + deltaSec * 75;
        target = Math.max(t.startLba, Math.min(t.endLba - 75, target));
        seekTargetLba = target;
    }

    public void seekToSeconds(int sec) {
        if (tracks.isEmpty() || !running) return;
        UsbScsiBridge.TrackInfo t = tracks.get(currentTrackIndex);
        int target = t.startLba + sec * 75;
        target = Math.max(t.startLba, Math.min(t.endLba - 75, target));
        seekTargetLba = target;
    }

    public void nextTrack() {
        if (tracks.isEmpty()) return;
        int next = (playMode == MODE_SHUFFLE && tracks.size() > 1)
                ? random.nextInt(tracks.size())
                : (currentTrackIndex + 1) % tracks.size();
        playTrack(next, 0);
    }

    public void prevTrack() {
        if (tracks.isEmpty()) return;
        if (getElapsedSeconds() > 3) {
            playTrack(currentTrackIndex, 0);
        } else {
            int prev = (currentTrackIndex - 1 + tracks.size()) % tracks.size();
            playTrack(prev, 0);
        }
    }

    public synchronized void stop() {
        running = false;
        paused = false;
        if (workerThread != null) {
            workerThread.interrupt();
            try { workerThread.join(1200); } catch (InterruptedException ignored) {}
            workerThread = null;
        }
        releaseTrack();
    }

    private void releaseTrack() {
        if (audioTrack != null) {
            try { audioTrack.stop(); } catch (Exception ignored) {}
            try { audioTrack.release(); } catch (Exception ignored) {}
            audioTrack = null;
        }
    }

    private void runLoop() {
        int minBuf = AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        int bufSize = Math.max(65536, minBuf * 4);
        audioTrack = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build())
                .setAudioFormat(new AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build())
                .setBufferSizeInBytes(bufSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();
        audioTrack.play();

        byte[] pcmBuf = new byte[SECTORS_PER_BURST * 2352];
        long lastNotify = 0;

        try {
            while (running && !bridge.isClosed()) {
                if (paused) {
                    try { Thread.sleep(100); } catch (InterruptedException e) { break; }
                    continue;
                }
                if (seekTargetLba >= 0) {
                    currentLba = seekTargetLba;
                    seekTargetLba = -1;
                    try { audioTrack.pause(); audioTrack.flush(); audioTrack.play(); } catch (Exception ignored) {}
                    notifyState();
                }

                UsbScsiBridge.TrackInfo track = tracks.get(currentTrackIndex);
                if (currentLba >= track.endLba) {
                    if (playMode == MODE_REPEAT_ONE) {
                        currentLba = track.startLba;
                    } else if (playMode == MODE_SHUFFLE && tracks.size() > 1) {
                        currentTrackIndex = random.nextInt(tracks.size());
                        currentLba = tracks.get(currentTrackIndex).startLba;
                    } else {
                        currentTrackIndex = (currentTrackIndex + 1) % tracks.size();
                        currentLba = tracks.get(currentTrackIndex).startLba;
                    }
                    notifyState();
                    continue;
                }

                int remain = track.endLba - currentLba;
                int count = Math.min(SECTORS_PER_BURST, remain);
                int bytesRead;
                try {
                    bytesRead = bridge.readCdAudio(currentLba, count, pcmBuf);
                } catch (Exception firstErr) {
                    if (!running) break;
                    bytesRead = bridge.readCdAudio(currentLba, count, pcmBuf);
                }

                if (!running) break;
                if (bytesRead > 0) {
                    audioTrack.write(pcmBuf, 0, bytesRead);
                    currentLba += count;
                }

                long now = System.currentTimeMillis();
                if (now - lastNotify >= 400) {
                    lastNotify = now;
                    notifyState();
                }
            }
        } catch (Exception e) {
            if (running) {
                Log.w(TAG, "Audio CD playback stopped: " + e.getMessage());
                if (listener != null) listener.onError(e.getMessage());
            }
        } finally {
            running = false;
            releaseTrack();
            notifyState();
        }
    }

    private void notifyState() {
        Listener l = listener;
        if (l == null || tracks.isEmpty()) return;
        UsbScsiBridge.TrackInfo t = tracks.get(Math.max(0, Math.min(currentTrackIndex, tracks.size() - 1)));
        int elapsed = Math.max(0, (currentLba - t.startLba) / 75);
        l.onPlaybackState(currentTrackIndex, elapsed, t.durationSeconds(), isPlaying());
    }
}
