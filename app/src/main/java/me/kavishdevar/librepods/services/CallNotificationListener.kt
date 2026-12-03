/*
    LibrePods - AirPods liberated from Apple’s ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.
*/

package me.kavishdevar.librepods.services

import android.app.ActivityOptions
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/**
 * Watches for incoming-call notifications from VoIP apps (WhatsApp, Telegram, Signal, ...),
 * which never show up as a ringing call in TelephonyManager, so that a stem press can answer them.
 */
class CallNotificationListener : NotificationListenerService() {

    companion object {
        private const val TAG = "CallNotificationListener"

        @Volatile var answerIntent: PendingIntent? = null
            private set
        @Volatile var declineIntent: PendingIntent? = null
            private set
        @Volatile var hangUpIntent: PendingIntent? = null
            private set
        @Volatile private var activeKey: String? = null
        @Volatile private var ongoingKey: String? = null

        /** Called with true when an incoming VoIP call starts ringing, false when it stops. */
        @Volatile var onIncomingCallChanged: ((Boolean) -> Unit)? = null

        /** Called with true when an ongoing VoIP call starts, false when it ends. */
        @Volatile var onOngoingCallChanged: ((Boolean) -> Unit)? = null

        val hasIncomingCall: Boolean get() = answerIntent != null
        val hasOngoingCall: Boolean get() = hangUpIntent != null

        private val ANSWER_WORDS = listOf(
            "answer", "accept", "pick up", "responder", "contestar", "aceptar", "atender",
            "répondre", "accepter", "annehmen", "rispondi", "accetta", "接听", "応答"
        )

        private val DECLINE_WORDS = listOf(
            "decline", "reject", "dismiss", "ignore", "rechazar", "refuser", "ablehnen",
            "rifiuta", "recusar", "拒绝", "拒否"
        )

        private val HANGUP_WORDS = listOf(
            "hang up", "hangup", "end call", "end", "disconnect", "leave",
            "colgar", "finalizar", "terminar", "raccrocher", "auflegen", "beenden",
            "riaggancia", "termina", "desligar", "encerrar", "挂断", "切断", "終了"
        )

        private fun buildBalOptions(): Bundle? {
            return when {
                Build.VERSION.SDK_INT >= 36 -> ActivityOptions.makeBasic()
                    .setPendingIntentBackgroundActivityStartMode(
                        ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_ALWAYS
                    )
                    .toBundle()
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> {
                    @Suppress("DEPRECATION")
                    ActivityOptions.makeBasic()
                        .setPendingIntentBackgroundActivityStartMode(
                            ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                        )
                        .toBundle()
                }
                else -> null
            }
        }

        private fun sendPendingIntent(context: Context?, intent: PendingIntent, key: String?): Boolean {
            return try {
                val options = buildBalOptions()
                if (options != null) {
                    intent.send(context, 0, null, null, null, null, options)
                } else {
                    intent.send()
                }
                Log.d(TAG, "Sent answer intent for $key (isActivity=${intent.isActivity})")
                true
            } catch (e: Exception) {
                Log.e(TAG, "Failed to send answer intent", e)
                false
            }
        }

        private fun sendCallIntent(context: Context?, intent: PendingIntent, key: String?, label: String): Boolean {
            // On Android 14+ (especially Android 15/16), sending an Activity PendingIntent
            // (like WhatsApp's VoipActivityV2) from a background service is silently blocked
            // by BAL unless the sender opts in via ActivityOptions AND has a visible window.
            // Briefly attach a 1x1 transparent overlay window when overlay permission is granted
            // so WindowManager marks this UID as having a visible non-app window.
            val appContext = context?.applicationContext
            if (
                appContext != null &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                intent.isActivity &&
                Settings.canDrawOverlays(appContext)
            ) {
                val mainHandler = Handler(Looper.getMainLooper())
                mainHandler.post {
                    val wm = appContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                    if (wm == null) {
                        sendPendingIntent(appContext, intent, "$label ($key)")
                        return@post
                    }
                    val anchor = View(appContext).apply {
                        alpha = 0.01f
                    }
                    val params = WindowManager.LayoutParams(
                        1,
                        1,
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                        PixelFormat.TRANSLUCENT
                    ).apply {
                        gravity = Gravity.TOP or Gravity.START
                    }
                    var added = false
                    try {
                        wm.addView(anchor, params)
                        added = true
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to add temporary overlay window for BAL", e)
                    }

                    if (added) {
                        mainHandler.postDelayed({
                            sendPendingIntent(appContext, intent, "$label ($key)")
                            mainHandler.postDelayed({
                                try {
                                    wm.removeViewImmediate(anchor)
                                } catch (_: Exception) {
                                }
                            }, 400L)
                        }, 80L)
                    } else {
                        sendPendingIntent(appContext, intent, "$label ($key)")
                    }
                }
                return true
            }

            return sendPendingIntent(appContext, intent, "$label ($key)")
        }

        fun answer(context: Context? = null): Boolean {
            val intent = answerIntent ?: return false
            return sendCallIntent(context, intent, activeKey, "answer")
        }

        fun decline(context: Context? = null): Boolean {
            val intent = declineIntent ?: return false
            return sendCallIntent(context, intent, activeKey, "decline")
        }

        fun hangUp(context: Context? = null): Boolean {
            val intent = hangUpIntent ?: return false
            return sendCallIntent(context, intent, ongoingKey, "hangUp")
        }
    }

    private fun findActionByWords(n: Notification, words: List<String>): PendingIntent? {
        if (n.category != Notification.CATEGORY_CALL) return null
        return n.actions?.firstOrNull { action ->
            val title = action.title?.toString()?.lowercase() ?: return@firstOrNull false
            words.any { title.contains(it) }
        }?.actionIntent
    }

    private fun findAnswerIntent(n: Notification): PendingIntent? {
        // Prefer a non-Activity (Broadcast/Service) answer action if present, as it avoids BAL.
        val actionAnswer = findActionByWords(n, ANSWER_WORDS)
        if (actionAnswer != null && !actionAnswer.isActivity) return actionAnswer

        val extras = n.extras
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Notification.CallStyle.forIncomingCall stores the answer intent here
            @Suppress("DEPRECATION")
            val callStyleAnswer = extras.getParcelable<PendingIntent>(Notification.EXTRA_ANSWER_INTENT)
            if (callStyleAnswer != null) return callStyleAnswer
        }
        return actionAnswer
    }

    private fun findDeclineIntent(n: Notification): PendingIntent? {
        val actionDecline = findActionByWords(n, DECLINE_WORDS)
        if (actionDecline != null && !actionDecline.isActivity) return actionDecline

        val extras = n.extras
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            @Suppress("DEPRECATION")
            val callStyleDecline = extras.getParcelable<PendingIntent>(Notification.EXTRA_DECLINE_INTENT)
            if (callStyleDecline != null) return callStyleDecline
        }
        return actionDecline
    }

    private fun findHangUpIntent(n: Notification): PendingIntent? {
        val actionHangUp = findActionByWords(n, HANGUP_WORDS)
        if (actionHangUp != null && !actionHangUp.isActivity) return actionHangUp

        val extras = n.extras
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Notification.CallStyle.forOngoingCall stores the hang-up intent here
            @Suppress("DEPRECATION")
            val callStyleHangUp = extras.getParcelable<PendingIntent>(Notification.EXTRA_HANG_UP_INTENT)
            if (callStyleHangUp != null) return callStyleHangUp
        }
        return actionHangUp
    }

    override fun onListenerConnected() {
        try {
            activeNotifications?.forEach { sbn ->
                onNotificationPosted(sbn)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to scan active notifications on connect", e)
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val n = sbn.notification
        val incomingAnswer = findAnswerIntent(n)
        if (incomingAnswer != null) {
            val wasRinging = hasIncomingCall
            answerIntent = incomingAnswer
            declineIntent = findDeclineIntent(n)
            activeKey = sbn.key
            Log.d(TAG, "Incoming call notification from ${sbn.packageName} (hasDecline=${declineIntent != null})")
            if (!wasRinging) onIncomingCallChanged?.invoke(true)
            return
        }

        // Same key no longer has an answer button -> incoming call ended or became ongoing
        if (sbn.key == activeKey) {
            clearIncoming()
        }

        val ongoingHangUp = findHangUpIntent(n)
        if (ongoingHangUp != null) {
            val wasOngoing = hasOngoingCall
            hangUpIntent = ongoingHangUp
            ongoingKey = sbn.key
            Log.d(TAG, "Ongoing call notification from ${sbn.packageName}")
            if (!wasOngoing) onOngoingCallChanged?.invoke(true)
        } else if (sbn.key == ongoingKey) {
            clearOngoing()
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (sbn.key == activeKey) clearIncoming()
        if (sbn.key == ongoingKey) clearOngoing()
    }

    override fun onListenerDisconnected() {
        clearIncoming()
        clearOngoing()
    }

    private fun clearIncoming() {
        val wasRinging = hasIncomingCall
        answerIntent = null
        declineIntent = null
        activeKey = null
        if (wasRinging) {
            Log.d(TAG, "Incoming call notification gone")
            onIncomingCallChanged?.invoke(false)
        }
    }

    private fun clearOngoing() {
        val wasOngoing = hasOngoingCall
        hangUpIntent = null
        ongoingKey = null
        if (wasOngoing) {
            Log.d(TAG, "Ongoing call notification gone")
            onOngoingCallChanged?.invoke(false)
        }
    }
}
