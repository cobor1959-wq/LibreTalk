/*
    LibreTalk — Non-Root Floating Call Translator Service
    Copyright (C) 2026 LibreTalk contributors

    Licensed under the Apache License, Version 2.0 (the "License");
    you may not use this file except in compliance with the License.
    You may obtain a copy of the License at

        http://www.apache.org/licenses/LICENSE-2.0
*/

package nie.translator.rtranslator.call_translator;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.PixelFormat;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Log;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import java.util.Locale;

import nie.translator.rtranslator.Global;
import nie.translator.rtranslator.LoadingActivity;
import nie.translator.rtranslator.R;
import nie.translator.rtranslator.tools.CustomLocale;
import nie.translator.rtranslator.tools.ErrorCodes;
import nie.translator.rtranslator.tools.Tools;
import nie.translator.rtranslator.voice_translation.neural_networks.NeuralNetworkApiResult;
import nie.translator.rtranslator.voice_translation.neural_networks.translation.Translator;
import nie.translator.rtranslator.voice_translation.neural_networks.voice.Recognizer;
import nie.translator.rtranslator.voice_translation.neural_networks.voice.RecognizerMultiListener;
import nie.translator.rtranslator.voice_translation.neural_networks.voice.Recorder;

/**
 * Floating Call Translator overlay for Phone & WhatsApp calls (zero root required).
 * Uses LibreTalk's on-device Whisper dual-language recognizer + fastText/Lingua LID
 * + offline NLLB/Bergamot translator + local TTS.
 */
public class CallTranslatorOverlayService extends Service {
    private static final String TAG = "CallTranslatorOverlay";
    private static final String CHANNEL_ID = "libretalk_call_translator";
    private static final int NOTIFICATION_ID = 4201;
    private static final String PREFS_NAME = "libretalk_call_prefs";
    private static final String KEY_MY_LANG = "call_my_lang";
    private static final String KEY_CALLER_LANG = "call_caller_lang";

    public static final String ACTION_SHOW_EXPANDED = "com.libretalk.app.CALL_OVERLAY_EXPANDED";
    public static final String ACTION_SHOW_PILL = "com.libretalk.app.CALL_OVERLAY_PILL";
    public static final String ACTION_DISMISS_AUTO = "com.libretalk.app.CALL_OVERLAY_DISMISS_AUTO";
    public static final String ACTION_STOP = "com.libretalk.app.CALL_OVERLAY_STOP";

    private static final String[] QUICK_LANG_CODES = new String[]{
            "en", "es", "fa", "fr", "de", "it", "pt", "ar", "zh", "ja", "ko", "ru", "tr", "hi", "nl", "uk"
    };

    private WindowManager windowManager;
    private View overlayView;
    private WindowManager.LayoutParams layoutParams;

    private View pillView;
    private View cardView;
    private TextView btnMyLang;
    private TextView btnCallerLang;
    private TextView txtCallStatus;
    private TextView txtDirectionBadge;
    private TextView txtOriginalCaption;
    private TextView txtTranslatedCaption;
    private TextView btnToggleListen;
    private TextView btnToggleSpeak;
    private TextView btnSpeakerphone;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private Global global;
    private Recognizer speechRecognizer;
    private Translator translator;
    private Recorder recorder;
    private TextToSpeech tts;
    private boolean ttsReady = false;

    private CustomLocale myLanguage;
    private CustomLocale callerLanguage;
    private boolean isListening = false;
    private boolean speakEnabled = true;
    private boolean launchedManually = false;

    private RecognizerMultiListener multiListener;
    private Recorder.SimpleCallback voiceCallback;

    @Override
    public void onCreate() {
        super.onCreate();
        global = (Global) getApplication();
        windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);

        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        myLanguage = CustomLocale.getInstance(prefs.getString(KEY_MY_LANG, "en"));
        callerLanguage = CustomLocale.getInstance(prefs.getString(KEY_CALLER_LANG, "es"));

        initTts();
        initCallbacks();
        startAsForeground();
        attachOverlayWindow();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_SHOW_EXPANDED;
        if (ACTION_STOP.equals(action)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_DISMISS_AUTO.equals(action)) {
            if (!launchedManually && !isListening) {
                stopSelf();
            }
            return START_NOT_STICKY;
        }
        if (ACTION_SHOW_PILL.equals(action)) {
            if (!launchedManually) {
                setCollapsed(true);
            }
        } else {
            launchedManually = true;
            setCollapsed(false);
        }
        return START_STICKY;
    }

    private void startAsForeground() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    "Call Translator",
                    NotificationManager.IMPORTANCE_LOW
            );
            channel.setDescription("Floating live translator during phone and WhatsApp calls");
            nm.createNotificationChannel(channel);
        }

        Intent stopIntent = new Intent(this, CallTranslatorOverlayService.class);
        stopIntent.setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(
                this, 0, stopIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT
        );

        Intent openIntent = new Intent(this, LoadingActivity.class);
        PendingIntent openPi = PendingIntent.getActivity(
                this, 1, openIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT
        );

        Notification notification = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_call_translate)
                .setContentTitle("LibreTalk Call Translator")
                .setContentText("Floating call overlay active")
                .setContentIntent(openPi)
                .addAction(0, "Close", stopPi)
                .setOngoing(true)
                .build();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private void initTts() {
        tts = new TextToSpeech(this, status -> {
            ttsReady = (status == TextToSpeech.SUCCESS);
            if (ttsReady && tts != null) {
                tts.setAudioAttributes(
                        new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build()
                );
                tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override
                    public void onStart(String utteranceId) {
                        // Pause mic while speaking so TTS doesn't echo back into Whisper
                        stopRecorderInternal();
                    }

                    @Override
                    public void onDone(String utteranceId) {
                        mainHandler.postDelayed(() -> {
                            if (isListening) {
                                startRecorderInternal();
                                updateStatus("Listening (Auto " + myLanguage.getCode().toUpperCase() + " ⇄ " + callerLanguage.getCode().toUpperCase() + ")");
                            }
                        }, 350);
                    }

                    @Override
                    public void onError(String utteranceId) {
                        mainHandler.post(() -> {
                            if (isListening) startRecorderInternal();
                        });
                    }
                });
            }
        });
    }

    private void initCallbacks() {
        voiceCallback = new Recorder.SimpleCallback() {
            @Override
            public void onVoiceStart() {
                super.onVoiceStart();
                updateStatus("Hearing speech...");
            }

            @Override
            public void onVoice(@NonNull float[] data, int size) {
                super.onVoice(data, size);
                if (!isListening || speechRecognizer == null) return;
                updateStatus("Detecting language & transcribing...");
                speechRecognizer.recognize(data, 1, myLanguage.getCode(), callerLanguage.getCode());
            }

            @Override
            public void onVoiceEnd() {
                super.onVoiceEnd();
            }
        };

        multiListener = new RecognizerMultiListener() {
            @Override
            public void onSpeechRecognizedResult(
                    String text1, String languageCode1, double confidenceScore1,
                    String text2, String languageCode2, double confidenceScore2
            ) {
                if (!isListening) return;
                NeuralNetworkApiResult r1 = new NeuralNetworkApiResult(text1, confidenceScore1, true);
                NeuralNetworkApiResult r2 = new NeuralNetworkApiResult(text2, confidenceScore2, true);
                decideDirectionAndTranslate(r1, r2);
            }

            @Override
            public void onError(int[] reasons, long value) {
                if (isListening) {
                    updateStatus("Listening (Auto " + myLanguage.getCode().toUpperCase() + " ⇄ " + callerLanguage.getCode().toUpperCase() + ")");
                    startRecorderInternal();
                }
            }
        };
    }

    private void attachOverlayWindow() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Please grant 'Display over other apps' permission for Call Translator", Toast.LENGTH_LONG).show();
            stopSelf();
            return;
        }

        overlayView = LayoutInflater.from(this).inflate(R.layout.overlay_call_translator, null);
        pillView = overlayView.findViewById(R.id.callOverlayPill);
        cardView = overlayView.findViewById(R.id.callOverlayCard);
        btnMyLang = overlayView.findViewById(R.id.btnMyLang);
        btnCallerLang = overlayView.findViewById(R.id.btnCallerLang);
        txtCallStatus = overlayView.findViewById(R.id.txtCallStatus);
        txtDirectionBadge = overlayView.findViewById(R.id.txtDirectionBadge);
        txtOriginalCaption = overlayView.findViewById(R.id.txtOriginalCaption);
        txtTranslatedCaption = overlayView.findViewById(R.id.txtTranslatedCaption);
        btnToggleListen = overlayView.findViewById(R.id.btnToggleListen);
        btnToggleSpeak = overlayView.findViewById(R.id.btnToggleSpeak);
        btnSpeakerphone = overlayView.findViewById(R.id.btnSpeakerphone);

        int windowType = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;

        layoutParams = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                windowType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
        );
        layoutParams.gravity = Gravity.TOP | Gravity.START;
        layoutParams.x = 24;
        layoutParams.y = 180;

        setupDrag(overlayView.findViewById(R.id.overlayDragHandle), false);
        setupDrag(pillView, true);

        overlayView.findViewById(R.id.btnMinimizeOverlay).setOnClickListener(v -> setCollapsed(true));
        overlayView.findViewById(R.id.btnCloseOverlay).setOnClickListener(v -> stopSelf());

        btnMyLang.setOnClickListener(v -> cycleLanguage(true));
        btnCallerLang.setOnClickListener(v -> cycleLanguage(false));
        overlayView.findViewById(R.id.btnSwapLangs).setOnClickListener(v -> {
            CustomLocale tmp = myLanguage;
            myLanguage = callerLanguage;
            callerLanguage = tmp;
            saveLanguagePrefs();
            refreshLanguageLabels();
        });

        btnToggleListen.setOnClickListener(v -> {
            if (isListening) {
                stopCallTranslation();
            } else {
                startCallTranslation();
            }
        });

        btnToggleSpeak.setOnClickListener(v -> {
            speakEnabled = !speakEnabled;
            btnToggleSpeak.setText(speakEnabled ? "Speak: ON" : "Speak: OFF");
            btnToggleSpeak.setTextColor(speakEnabled ? 0xFF4DD0E1 : 0xFF9AA5BA);
            if (!speakEnabled && tts != null) {
                tts.stop();
            }
        });

        btnSpeakerphone.setOnClickListener(v -> toggleSpeakerphone());

        refreshLanguageLabels();
        windowManager.addView(overlayView, layoutParams);
    }

    private void setupDrag(View handle, boolean tapExpandsPill) {
        handle.setOnTouchListener(new View.OnTouchListener() {
            private int initialX, initialY;
            private float touchX, touchY;
            private boolean moved;

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                switch (event.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        initialX = layoutParams.x;
                        initialY = layoutParams.y;
                        touchX = event.getRawX();
                        touchY = event.getRawY();
                        moved = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        int dx = (int) (event.getRawX() - touchX);
                        int dy = (int) (event.getRawY() - touchY);
                        if (Math.abs(dx) > 8 || Math.abs(dy) > 8) moved = true;
                        layoutParams.x = initialX + dx;
                        layoutParams.y = initialY + dy;
                        if (overlayView != null && overlayView.isAttachedToWindow()) {
                            windowManager.updateViewLayout(overlayView, layoutParams);
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (!moved && tapExpandsPill) {
                            setCollapsed(false);
                        }
                        return true;
                }
                return false;
            }
        });
    }

    private void setCollapsed(boolean collapsed) {
        mainHandler.post(() -> {
            if (pillView == null || cardView == null) return;
            pillView.setVisibility(collapsed ? View.VISIBLE : View.GONE);
            cardView.setVisibility(collapsed ? View.GONE : View.VISIBLE);
        });
    }

    private void cycleLanguage(boolean isMyLang) {
        String current = isMyLang ? myLanguage.getCode() : callerLanguage.getCode();
        int idx = 0;
        for (int i = 0; i < QUICK_LANG_CODES.length; i++) {
            if (QUICK_LANG_CODES[i].equalsIgnoreCase(current)) {
                idx = (i + 1) % QUICK_LANG_CODES.length;
                break;
            }
        }
        CustomLocale next = CustomLocale.getInstance(QUICK_LANG_CODES[idx]);
        if (isMyLang) {
            if (next.equalsLanguage(callerLanguage)) {
                next = CustomLocale.getInstance(QUICK_LANG_CODES[(idx + 1) % QUICK_LANG_CODES.length]);
            }
            myLanguage = next;
        } else {
            if (next.equalsLanguage(myLanguage)) {
                next = CustomLocale.getInstance(QUICK_LANG_CODES[(idx + 1) % QUICK_LANG_CODES.length]);
            }
            callerLanguage = next;
        }
        saveLanguagePrefs();
        refreshLanguageLabels();
    }

    private void saveLanguagePrefs() {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                .putString(KEY_MY_LANG, myLanguage.getCode())
                .putString(KEY_CALLER_LANG, callerLanguage.getCode())
                .apply();
    }

    private void refreshLanguageLabels() {
        mainHandler.post(() -> {
            if (btnMyLang != null) {
                btnMyLang.setText("You: " + myLanguage.getDisplayLanguage());
            }
            if (btnCallerLang != null) {
                btnCallerLang.setText("Caller: " + callerLanguage.getDisplayLanguage());
            }
        });
    }

    private void toggleSpeakerphone() {
        try {
            AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                boolean next = !am.isSpeakerphoneOn();
                am.setSpeakerphoneOn(next);
                btnSpeakerphone.setText(next ? "Speaker: ON" : "Speaker");
                btnSpeakerphone.setTextColor(next ? 0xFF00BFA5 : 0xFFFFFFFF);
            }
        } catch (Exception e) {
            Log.w(TAG, "Speakerphone toggle restricted: " + e.getMessage());
            Toast.makeText(this, "Tap Speaker on your call screen", Toast.LENGTH_SHORT).show();
        }
    }

    private void startCallTranslation() {
        if (!Tools.hasPermissions(this, Global.REQUIRED_PERMISSIONS_VOICE)) {
            Toast.makeText(this, "Microphone permission required in LibreTalk", Toast.LENGTH_LONG).show();
            return;
        }

        translator = global.getTranslator();
        speechRecognizer = global.getSpeechRecognizer();
        if (translator == null || speechRecognizer == null) {
            updateStatus("Open LibreTalk once to load offline AI models");
            Toast.makeText(this, "Please open LibreTalk first so Whisper & Translator models load", Toast.LENGTH_LONG).show();
            return;
        }

        isListening = true;
        btnToggleListen.setText("Pause");
        btnToggleListen.setBackgroundColor(0xFFE53935);
        speechRecognizer.addMultiCallback(multiListener);
        updateStatus("Listening (Auto " + myLanguage.getCode().toUpperCase() + " ⇄ " + callerLanguage.getCode().toUpperCase() + ")");
        startRecorderInternal();
    }

    private void stopCallTranslation() {
        isListening = false;
        stopRecorderInternal();
        if (speechRecognizer != null) {
            speechRecognizer.removeMultiCallback(multiListener);
        }
        if (tts != null) {
            tts.stop();
        }
        mainHandler.post(() -> {
            if (btnToggleListen != null) {
                btnToggleListen.setText("Start");
                btnToggleListen.setBackgroundColor(0xFF2962FF);
            }
            updateStatus("Paused — tap Start to resume");
        });
    }

    private void startRecorderInternal() {
        if (!isListening) return;
        stopRecorderInternal();
        try {
            recorder = new Recorder(global, false, voiceCallback, null, global.getVad());
            recorder.start();
        } catch (Exception e) {
            Log.e(TAG, "Failed to start call Recorder", e);
            updateStatus("Mic busy: " + e.getMessage());
        }
    }

    private void stopRecorderInternal() {
        if (recorder != null) {
            try {
                recorder.stop();
            } catch (Exception ignored) {
            }
            recorder = null;
        }
    }

    private void decideDirectionAndTranslate(NeuralNetworkApiResult myRes, NeuralNetworkApiResult callerRes) {
        if (translator == null) return;
        String t1 = cleanMeta(myRes.getText());
        String t2 = cleanMeta(callerRes.getText());
        if (t1.isEmpty() && t2.isEmpty()) {
            updateStatus("Listening (Auto " + myLanguage.getCode().toUpperCase() + " ⇄ " + callerLanguage.getCode().toUpperCase() + ")");
            return;
        }
        if (t1.isEmpty()) {
            runTranslate(t2, callerLanguage, myLanguage, false);
            return;
        }
        if (t2.isEmpty()) {
            runTranslate(t1, myLanguage, callerLanguage, true);
            return;
        }

        translator.detectLanguage(
                myRes, callerRes, false,
                new CustomLocale[]{myLanguage, callerLanguage},
                new Translator.DetectMultiLanguageListener() {
                    @Override
                    public void onDetectedText(NeuralNetworkApiResult r1, NeuralNetworkApiResult r2, int message) {
                        if (message == ErrorCodes.BOTH_RESULTS_SUCCESS) {
                            boolean r1MatchesMy = r1.getLanguage() != null && r1.getLanguage().equalsLanguage(myLanguage);
                            boolean r2MatchesCaller = r2.getLanguage() != null && r2.getLanguage().equalsLanguage(callerLanguage);
                            if (r1MatchesMy && !r2MatchesCaller) {
                                runTranslate(t1, myLanguage, callerLanguage, true);
                            } else if (r2MatchesCaller && !r1MatchesMy) {
                                runTranslate(t2, callerLanguage, myLanguage, false);
                            } else if (r1.getConfidenceScore() >= r2.getConfidenceScore()) {
                                runTranslate(t1, myLanguage, callerLanguage, true);
                            } else {
                                runTranslate(t2, callerLanguage, myLanguage, false);
                            }
                        } else if (message == ErrorCodes.SECOND_RESULT_FAIL) {
                            runTranslate(t1, myLanguage, callerLanguage, true);
                        } else {
                            runTranslate(t2, callerLanguage, myLanguage, false);
                        }
                    }

                    @Override
                    public void onFailure(int[] reasons, long value) {
                        if (myRes.getConfidenceScore() >= callerRes.getConfidenceScore()) {
                            runTranslate(t1, myLanguage, callerLanguage, true);
                        } else {
                            runTranslate(t2, callerLanguage, myLanguage, false);
                        }
                    }
                }
        );
    }

    private void runTranslate(String spoken, CustomLocale src, CustomLocale tgt, boolean isYouSpeaking) {
        updateStatus("Translating (" + src.getCode().toUpperCase() + " → " + tgt.getCode().toUpperCase() + ")...");
        translator.translate(
                spoken, src, tgt, 1, false,
                Global.RTranslatorMode.WALKIE_TALKIE_MODE,
                new Translator.TranslateListener() {
                    @Override
                    public void onTranslatedText(
                            String textToTranslate, String translatedText, String[] synonyms,
                            long resultID, boolean isFinal, ResultType resultType,
                            CustomLocale inputLanguage, CustomLocale outputLanguage
                    ) {
                        if (!isFinal) return;
                        String badge = (isYouSpeaking ? "YOU: " : "CALLER: ")
                                + inputLanguage.getCode().toUpperCase() + " → "
                                + outputLanguage.getCode().toUpperCase();
                        mainHandler.post(() -> {
                            if (txtDirectionBadge != null) txtDirectionBadge.setText(badge);
                            if (txtOriginalCaption != null) txtOriginalCaption.setText(textToTranslate);
                            if (txtTranslatedCaption != null) txtTranslatedCaption.setText(translatedText);
                            updateStatus("Listening (Auto " + myLanguage.getCode().toUpperCase() + " ⇄ " + callerLanguage.getCode().toUpperCase() + ")");
                            if (speakEnabled && ttsReady && tts != null && translatedText != null && !translatedText.trim().isEmpty()) {
                                tts.setLanguage(new Locale(outputLanguage.getCode()));
                                tts.speak(translatedText, TextToSpeech.QUEUE_FLUSH, null, "call_tts_" + System.currentTimeMillis());
                            }
                        });
                    }

                    @Override
                    public void onFailure(int[] reasons, long value) {
                        updateStatus("Translation unavailable — check downloaded models");
                    }
                }
        );
    }

    private String cleanMeta(String raw) {
        if (raw == null) return "";
        String t = raw.trim();
        if (t.isEmpty()) return "";
        if ((t.startsWith("[") && t.endsWith("]")) || (t.startsWith("(") && t.endsWith(")"))) {
            return "";
        }
        return t;
    }

    private void updateStatus(String status) {
        mainHandler.post(() -> {
            if (txtCallStatus != null) txtCallStatus.setText(status);
        });
    }

    @Override
    public void onDestroy() {
        stopCallTranslation();
        if (tts != null) {
            try {
                tts.stop();
                tts.shutdown();
            } catch (Exception ignored) {
            }
            tts = null;
        }
        if (overlayView != null && overlayView.isAttachedToWindow()) {
            try {
                windowManager.removeView(overlayView);
            } catch (Exception ignored) {
            }
        }
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
