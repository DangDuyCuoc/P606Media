package vn.p606.media.disc;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Smart playback resume persistence per optical disc (CD or DVD).
 */
public class DiscResumeStore {
    private static final String PREF_NAME = "p606_disc_resume_store";

    public static class State {
        public int partIndex;
        public long positionMs;
        public int audioTrackId;
        public int spuTrackId;
        public long timestamp;
    }

    public static void save(Context ctx, String discId, int partIndex, long positionMs, int audioId, int spuId) {
        if (discId == null || discId.isEmpty() || positionMs < 5000) return;
        SharedPreferences sp = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        sp.edit()
                .putInt(discId + "_part", partIndex)
                .putLong(discId + "_pos", positionMs)
                .putInt(discId + "_aud", audioId)
                .putInt(discId + "_spu", spuId)
                .putLong(discId + "_ts", System.currentTimeMillis())
                .apply();
    }

    public static State load(Context ctx, String discId) {
        if (discId == null || discId.isEmpty()) return null;
        SharedPreferences sp = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        long pos = sp.getLong(discId + "_pos", -1);
        if (pos < 5000) return null;
        State s = new State();
        s.partIndex = sp.getInt(discId + "_part", 0);
        s.positionMs = pos;
        s.audioTrackId = sp.getInt(discId + "_aud", -1);
        s.spuTrackId = sp.getInt(discId + "_spu", -1);
        s.timestamp = sp.getLong(discId + "_ts", 0);
        return s;
    }

    public static void clear(Context ctx, String discId) {
        if (discId == null || discId.isEmpty()) return;
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
                .remove(discId + "_part")
                .remove(discId + "_pos")
                .remove(discId + "_aud")
                .remove(discId + "_spu")
                .remove(discId + "_ts")
                .apply();
    }
}
