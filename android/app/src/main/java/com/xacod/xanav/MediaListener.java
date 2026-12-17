package com.xacod.xanav;

import android.app.Notification;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

/**
 * Lets XANav read which song is playing (MediaSessionManager needs it), and lets the Car info recorder see
 * notifications other apps post (a canbox door warning is often one).
 */
public class MediaListener extends NotificationListenerService {
    static volatile MediaListener live;

    @Override public void onListenerConnected() {
        live = this;
        MainActivity.logStatic("music listener awake");
        try { for (StatusBarNotification n : getActiveNotifications()) MainActivity.mediaNotification(n, false); }   // songs already playing
        catch (Exception ignored) { }
    }
    @Override public void onListenerDisconnected() { if (live == this) live = null; }

    @Override public void onNotificationPosted(StatusBarNotification sbn) { Diag.onNotification("posted", describe(sbn)); MainActivity.mediaNotification(sbn, false); }
    @Override public void onNotificationRemoved(StatusBarNotification sbn) { Diag.onNotification("removed", describe(sbn)); MainActivity.mediaNotification(sbn, true); }

    static String describe(StatusBarNotification sbn) {
        StringBuilder b = new StringBuilder(sbn.getPackageName());
        try {
            Bundle x = sbn.getNotification().extras;
            CharSequence t = x.getCharSequence(Notification.EXTRA_TITLE), s = x.getCharSequence(Notification.EXTRA_TEXT);
            if (t != null) b.append(" · ").append(t);
            if (s != null) b.append(" · ").append(s);
            if (sbn.getNotification().category != null) b.append(" · category ").append(sbn.getNotification().category);
        } catch (Exception ignored) { }
        return b.toString();
    }
}
