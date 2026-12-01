package com.xacod.xanav;

import android.service.notification.NotificationListenerService;

/** Only exists so Android lets XANav read which song is playing (MediaSessionManager needs it). */
public class MediaListener extends NotificationListenerService { }
