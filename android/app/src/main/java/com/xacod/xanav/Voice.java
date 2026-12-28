package com.xacod.xanav;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;

import java.util.ArrayDeque;

/**
 * Spoken directions in Gilaki: short recorded clips (assets/voice/<id>.mp3) played one after another,
 * e.g. "d300,right" = "سیصد متر دِه" + "بوشو راست".
 * Like Google Maps / Waze, music is not stopped: the app asks for "may duck" audio focus, so the music player
 * turns itself down while the voice speaks and back up to where it was right after.
 */
class Voice {
    private final Context ctx;
    private final AudioManager am;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ArrayDeque<String> queue = new ArrayDeque<>();
    private final AudioAttributes attrs = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build();
    private Object focus;                               // AudioFocusRequest on Android 8+, else the listener
    private final AudioManager.OnAudioFocusChangeListener noop = f -> { };
    private MediaPlayer player;
    private boolean musicWasOn, busy;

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
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            AudioFocusRequest r = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(attrs).setOnAudioFocusChangeListener(noop, ui).build();
            am.requestAudioFocus(r); focus = r;
        } else { am.requestAudioFocus(noop, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK); focus = noop; }
        ui.postDelayed(this::next, 250);               // give the music a moment to turn down first
    }

    private void next() {
        String id = queue.poll();
        if (id == null) { finish(); return; }
        try {
            AssetFileDescriptor fd = ctx.getAssets().openFd("voice/" + id + ".mp3");
            player = new MediaPlayer();
            player.setAudioAttributes(attrs);
            player.setDataSource(fd.getFileDescriptor(), fd.getStartOffset(), fd.getLength());
            fd.close();
            player.setOnCompletionListener(p -> { p.release(); player = null; ui.postDelayed(this::next, 60); });
            player.setOnErrorListener((p, w, e) -> { p.release(); player = null; ui.post(this::next); return true; });
            player.prepare();
            player.start();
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
            if (focus instanceof AudioManager.OnAudioFocusChangeListener) am.abandonAudioFocus(noop);   // music goes back to its own volume
            else if (focus != null && android.os.Build.VERSION.SDK_INT >= 26) am.abandonAudioFocusRequest((AudioFocusRequest) focus);
            focus = null;
            if (musicWasOn) ui.postDelayed(() -> {             // some car music apps stop instead of turning down: note it
                if (!am.isMusicActive()) MainActivity.logStatic("voice: music did not come back after speaking");
            }, 1500);
        }, 300);
    }

    void stop() { ui.post(() -> { queue.clear(); if (player != null) { player.release(); player = null; } finish(); }); }
}
