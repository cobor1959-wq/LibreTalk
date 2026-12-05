/*
    LibreTalk — Call Detection NotificationListenerService (Phone & WhatsApp)
    Copyright (C) 2026 LibreTalk contributors

    Licensed under the Apache License, Version 2.0 (the "License");
    you may not use this file except in compliance with the License.
    You may obtain a copy of the License at

        http://www.apache.org/licenses/LICENSE-2.0
*/

package nie.translator.rtranslator.call_translator;

import android.app.Notification;
import android.content.Intent;
import android.os.Build;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Log;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * Watches for active Phone and WhatsApp/VoIP calls and pops up the minimized
 * LibreTalk floating Call Translator pill so the user can activate live two-way
 * call translation with a single tap.
 */
public class CallDetectionNotificationService extends NotificationListenerService {
    private static final String TAG = "LibreTalkCallDetect";

    private static final Set<String> CALL_PACKAGES = new HashSet<>(Arrays.asList(
            "com.whatsapp",
            "com.whatsapp.w4b",
            "com.google.android.dialer",
            "com.android.dialer",
            "com.android.incallui",
            "com.oplus.dialer",
            "com.oneplus.dialer",
            "org.telegram.messenger",
            "org.thoughtcrime.securesms"
    ));

    private boolean overlayShownForCall = false;

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null) return;
        if (isCallNotification(sbn) && Settings.canDrawOverlays(this)) {
            if (!overlayShownForCall) {
                overlayShownForCall = true;
                Log.i(TAG, "Active call detected from " + sbn.getPackageName() + " — showing LibreTalk Call pill");
                Intent intent = new Intent(this, CallTranslatorOverlayService.class);
                intent.setAction(CallTranslatorOverlayService.ACTION_SHOW_PILL);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(intent);
                } else {
                    startService(intent);
                }
            }
        }
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        if (sbn == null || !overlayShownForCall) return;
        if (isCallNotification(sbn)) {
            // Check if any other call notification is still active
            boolean stillInCall = false;
            try {
                for (StatusBarNotification active : getActiveNotifications()) {
                    if (isCallNotification(active)) {
                        stillInCall = true;
                        break;
                    }
                }
            } catch (Exception ignored) {
            }
            if (!stillInCall) {
                overlayShownForCall = false;
                Intent intent = new Intent(this, CallTranslatorOverlayService.class);
                intent.setAction(CallTranslatorOverlayService.ACTION_DISMISS_AUTO);
                startService(intent);
            }
        }
    }

    private boolean isCallNotification(StatusBarNotification sbn) {
        Notification n = sbn.getNotification();
        if (n == null) return false;
        if (Notification.CATEGORY_CALL.equals(n.category)) {
            return true;
        }
        return sbn.isOngoing() && CALL_PACKAGES.contains(sbn.getPackageName());
    }
}
