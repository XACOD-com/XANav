package com.xacod.xanav;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;

import java.util.ArrayDeque;

/**
 * Spoken directions in Gilaki: short recorded clips (assets/voice/<id>.mp3) played one after another,
 * e.g. "d300,right" = "سیصد متر دِه" + "بوشو راست".
 * Music is never stopped. Asking for "may duck" audio focus made the car's own Bluetooth music app pause, so no focus
 * is asked at all: the voice plays on its own channel (the alarm channel, set as loud as the music was), the music
 * channel is turned down while it speaks and put back to exactly where it was right after.
 */
class Voice {
    private final Context ctx;
    private final AudioManager am;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ArrayDeque<String> queue = new ArrayDeque<>();
    private final AudioAttributes own = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)         // its own channel: turning the music down does not turn the voice down
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build();
    // fallback where the alarm channel does not play (a clip that never finishes): the normal channel, mixed over the music
    private final AudioAttributes shared = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build();
    private boolean ownBroken;
    private Runnable watchdog;
    private MediaPlayer player;
    private boolean musicWasOn, busy;
    private int savedMusic = -1, duckedTo = -1, savedAlarm = -1;

    Voice(Context c) { ctx = c; am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE); }

    /** comma separated clip ids; a new sentence replaces one still waiting (the newest direction wins) */
    void say(String ids) {
        ui.post(() -> {
            queue.clear();
            for (String id : ids.split(",")) if (!id.trim().isEmpty()) queue.add(id.trim());
            if (!busy) start();
        });
    }

    private void start() {
        if (queue.isEmpty()) return;
        busy = true;
        musicWasOn = am.isMusicActive();
        if (!ownBroken) try {
            int mMax = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC), m = am.getStreamVolume(AudioManager.STREAM_MUSIC);
            int aMax = am.getStreamMaxVolume(AudioManager.STREAM_ALARM);
            savedAlarm = am.getStreamVolume(AudioManager.STREAM_ALARM);
            int a = m > 0 ? Math.max(1, Math.round((float) m / mMax * aMax)) : Math.max(1, aMax / 2);   // voice as loud as the music was
            am.setStreamVolume(AudioManager.STREAM_ALARM, a, 0);
            if (musicWasOn && m > 1) {                             // music down to about a third while the voice speaks
                savedMusic = m; duckedTo = Math.max(1, Math.round(m * 0.35f));
                am.setStreamVolume(AudioManager.STREAM_MUSIC, duckedTo, 0);
            }
        } catch (Exception e) { MainActivity.logStatic("voice volume: " + e.getMessage()); }
        ui.postDelayed(this::next, 150);
    }

    private void next() {
        String id = queue.poll();
        if (id == null) { finish(); return; }
        try {
            AssetFileDescriptor fd = ctx.getAssets().openFd("voice/" + id + ".mp3");
            final MediaPlayer mp = new MediaPlayer(); player = mp;
            mp.setAudioAttributes(ownBroken ? shared : own);
            mp.setDataSource(fd.getFileDescriptor(), fd.getStartOffset(), fd.getLength());
            fd.close();
            mp.setOnCompletionListener(p -> { if (player != p) return; ui.removeCallbacks(watchdog); p.release(); player = null; ui.postDelayed(this::next, 60); });
            mp.setOnErrorListener((p, w, e) -> {               // the voice's own channel cannot play here: use the normal one and say it again
                if (player != p) return true;
                ui.removeCallbacks(watchdog); p.release(); player = null;
                if (!ownBroken) { ownBroken = true; MainActivity.logStatic("voice: alarm channel error " + w + "/" + e + ", using the normal channel"); restoreVolumes(); queue.addFirst(id); }
                ui.post(this::next); return true;
            });
            mp.prepare();
            mp.start();
            MainActivity.logStatic("voice: " + id + " (" + mp.getDuration() + " ms, " + (ownBroken ? "normal" : "own") + " channel)");
            // a clip that does not finish in time is not playing: switch to the normal channel and say it again there
            final String again = id;
            watchdog = () -> {
                if (player != mp) return;
                mp.release(); player = null;
                if (!ownBroken) { ownBroken = true; MainActivity.logStatic("voice: alarm channel does not play here, using the normal channel"); restoreVolumes(); queue.addFirst(again); }
                next();
            };
            ui.postDelayed(watchdog, Math.max(800, mp.getDuration()) + 1200);
        } catch (Exception e) {
            if (player != null) { player.release(); player = null; }
            MainActivity.logStatic("voice " + id + ": " + e.getMessage());
            ui.post(this::next);
        }
    }

    private void finish() {
        ui.postDelayed(() -> {
            if (player != null || !queue.isEmpty()) { if (player == null) next(); return; }
            busy = false;
            restoreVolumes();
            if (musicWasOn) ui.postDelayed(() -> {             // should never happen now: note it if the music still stopped
                if (!am.isMusicActive()) MainActivity.logStatic("voice: music did not come back after speaking");
            }, 1500);
        }, 300);
    }

    private void restoreVolumes() {
        try {
            // music back to where it was (unless the driver turned the knob meanwhile: then theirs wins)
            if (savedMusic >= 0 && am.getStreamVolume(AudioManager.STREAM_MUSIC) == duckedTo) am.setStreamVolume(AudioManager.STREAM_MUSIC, savedMusic, 0);
            if (savedAlarm >= 0) am.setStreamVolume(AudioManager.STREAM_ALARM, savedAlarm, 0);
        } catch (Exception e) { MainActivity.logStatic("voice volume back: " + e.getMessage()); }
        savedMusic = duckedTo = savedAlarm = -1;
    }

    void stop() { ui.post(() -> { queue.clear(); ui.removeCallbacks(watchdog); if (player != null) { player.release(); player = null; } finish(); }); }
}
