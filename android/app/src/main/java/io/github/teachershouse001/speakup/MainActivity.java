package io.github.teachershouse001.speakup;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Locale;
import java.util.Set;

/**
 * Speak Up 안드로이드 앱.
 * GitHub Pages의 Speak Up 웹앱을 띄우고, 폰의 목소리(TextToSpeech)·음성 인식·카메라를
 * window.SpeakUpAndroid 로 웹페이지에 연결한다.
 */
public class MainActivity extends Activity {

    private static final String APP_URL = BuildConfig.APP_URL;
    private static final String APP_HOST = "teachershouse001.github.io";
    private static final String GOOGLE_TTS = "com.google.android.tts";

    private static final int REQ_CAMERA = 1;
    private static final int REQ_MIC = 2;
    private static final int REQ_FILE = 3;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private WebView web;
    private TextToSpeech tts;
    private volatile boolean ttsReady = false;
    private volatile String engine = "";
    private SharedPreferences prefs;
    private SpeechRecognizer recognizer;
    private PermissionRequest pendingCamera;
    private ValueCallback<Uri[]> fileCallback;
    private boolean micAfterPermission = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        web = new WebView(this);
        web.setBackgroundColor(Color.WHITE);
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);

        web.addJavascriptInterface(new Bridge(), "SpeakUpAndroid");

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri u = request.getUrl();
                if (APP_HOST.equals(u.getHost())) return false;
                // 다른 사이트 링크(API 키 받는 곳 등)는 폰의 브라우저로 연다
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) { }
                return true;
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                ui.post(() -> {
                    boolean wantsCamera = false;
                    for (String r : request.getResources()) {
                        if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(r)) wantsCamera = true;
                    }
                    if (!wantsCamera) { request.deny(); return; }
                    if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                        request.grant(new String[]{PermissionRequest.RESOURCE_VIDEO_CAPTURE});
                    } else {
                        pendingCamera = request;
                        requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
                    }
                });
            }

            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = callback;
                try {
                    startActivityForResult(params.createIntent(), REQ_FILE);
                } catch (Exception e) {
                    fileCallback = null;
                    return false;
                }
                return true;
            }
        });

        prefs = getSharedPreferences("speakup", MODE_PRIVATE);
        startTts(prefs.getString("engine", ""));
        web.loadUrl(APP_URL);
    }

    /* ---------- 목소리 (TextToSpeech) ---------- */

    private boolean installed(String pkg) {
        try { getPackageManager().getPackageInfo(pkg, 0); return true; } catch (Exception e) { return false; }
    }

    /** want: 고른 음성 엔진 패키지. 비었거나 없으면 Google 음성 엔진, 그것도 없으면 폰 기본 엔진 */
    private void startTts(String want) {
        ttsReady = false;
        if (tts != null) {
            try { tts.stop(); tts.shutdown(); } catch (Exception ignored) { }
            tts = null;
        }
        TextToSpeech.OnInitListener onInit = status -> {
            ttsReady = status == TextToSpeech.SUCCESS;
            if (!ttsReady || tts == null) { toWeb("engine_error", engine); return; }
            tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override public void onStart(String id) { toWeb("start", id); }
                @Override public void onDone(String id) { toWeb("done", id); }
                @Override public void onError(String id) { toWeb("error", id); }
                @Override public void onStop(String id, boolean interrupted) { toWeb("stop", id); }
            });
            toWeb("ready", "");
        };
        String pick = null;
        if (want != null && !want.isEmpty() && installed(want)) pick = want;
        else if (installed(GOOGLE_TTS)) pick = GOOGLE_TTS;
        tts = pick != null ? new TextToSpeech(this, onInit, pick) : new TextToSpeech(this, onInit);
        engine = pick != null ? pick : tts.getDefaultEngine();
    }

    private void toWeb(String type, String id) {
        ui.post(() -> {
            if (web == null) return;
            web.evaluateJavascript("window.__suNative&&window.__suNative(" + JSONObject.quote(type) + "," + JSONObject.quote(id) + ")", null);
        });
    }

    /* ---------- 음성 인식 ---------- */

    private void srToWeb(String type, String text) {
        ui.post(() -> {
            if (web == null) return;
            web.evaluateJavascript("window.__suSR&&window.__suSR(" + JSONObject.quote(type) + "," + JSONObject.quote(text) + ")", null);
        });
    }

    private void startListening() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            srToWeb("state", "idle:unsupported");
            return;
        }
        if (recognizer == null) {
            recognizer = SpeechRecognizer.createSpeechRecognizer(this);
            recognizer.setRecognitionListener(new RecognitionListener() {
                @Override public void onReadyForSpeech(Bundle params) { srToWeb("state", "listening"); }
                @Override public void onBeginningOfSpeech() { }
                @Override public void onRmsChanged(float rmsdB) { }
                @Override public void onBufferReceived(byte[] buffer) { }
                @Override public void onEndOfSpeech() { }
                @Override public void onEvent(int eventType, Bundle params) { }

                @Override
                public void onPartialResults(Bundle b) {
                    ArrayList<String> r = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                    if (r != null && !r.isEmpty()) srToWeb("partial", r.get(0));
                }

                @Override
                public void onResults(Bundle b) {
                    ArrayList<String> r = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                    if (r != null && !r.isEmpty()) srToWeb("final", r.get(0));
                    srToWeb("state", "idle:done");
                }

                @Override
                public void onError(int error) {
                    String reason;
                    if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) reason = "silence";
                    else if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) reason = "not_granted";
                    else reason = "error" + error;
                    srToWeb("state", "idle:" + reason);
                }
            });
        }
        Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US");
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "en-US");
        i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
        i.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
        recognizer.startListening(i);
    }

    /* ---------- 웹페이지에서 부르는 기능 ---------- */

    private class Bridge {
        @JavascriptInterface
        public boolean ready() { return ttsReady; }

        /** 설치된 미국·영국 영어 목소리 목록 (JSON) */
        @JavascriptInterface
        public String voices() {
            JSONArray out = new JSONArray();
            if (!ttsReady) return out.toString();
            try {
                Set<Voice> all = tts.getVoices();
                if (all == null) return out.toString();
                for (Voice v : all) {
                    Locale l = v.getLocale();
                    if (!"en".equals(l.getLanguage())) continue;
                    String c = l.getCountry();
                    if (!"US".equals(c) && !"GB".equals(c)) continue;
                    Set<String> f = v.getFeatures();
                    if (f != null && f.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)) continue;
                    JSONObject o = new JSONObject();
                    o.put("name", v.getName());
                    o.put("lang", "en-" + c);
                    o.put("network", v.isNetworkConnectionRequired());
                    o.put("quality", v.getQuality());
                    out.put(o);
                }
            } catch (Exception ignored) { }
            return out.toString();
        }

        @JavascriptInterface
        public void speak(final String id, final String text, final String voiceName, final float rate, final float pitch) {
            ui.post(() -> {
                if (!ttsReady) { toWeb("error", id); return; }
                try {
                    Voice chosen = null;
                    if (voiceName != null && !voiceName.isEmpty()) {
                        for (Voice v : tts.getVoices()) {
                            if (v.getName().equals(voiceName)) { chosen = v; break; }
                        }
                    }
                    if (chosen != null) tts.setVoice(chosen);
                    else tts.setLanguage(Locale.US);
                    tts.setSpeechRate(rate > 0 ? rate : 1f);
                    tts.setPitch(pitch > 0 ? pitch : 1f);
                    tts.speak(text, TextToSpeech.QUEUE_FLUSH, new Bundle(), id);
                } catch (Exception e) {
                    toWeb("error", id);
                }
            });
        }

        /** 폰에 설치된 음성 엔진 목록 (JSON) — name: 패키지, label: 이름, cur: 지금 쓰는 엔진 */
        @JavascriptInterface
        public String engines() {
            JSONArray out = new JSONArray();
            try {
                if (tts == null) return out.toString();
                for (TextToSpeech.EngineInfo e : tts.getEngines()) {
                    JSONObject o = new JSONObject();
                    o.put("name", e.name);
                    o.put("label", e.label);
                    o.put("cur", e.name.equals(engine));
                    out.put(o);
                }
            } catch (Exception ignored) { }
            return out.toString();
        }

        /** 음성 엔진 바꾸기. 준비되면 웹으로 'ready'를 보낸다 */
        @JavascriptInterface
        public void setEngine(final String pkg) {
            ui.post(() -> {
                prefs.edit().putString("engine", pkg == null ? "" : pkg).apply();
                startTts(pkg);
            });
        }

        @JavascriptInterface
        public void stop() {
            ui.post(() -> { if (tts != null) tts.stop(); });
        }

        @JavascriptInterface
        public boolean canListen() {
            return SpeechRecognizer.isRecognitionAvailable(MainActivity.this);
        }

        @JavascriptInterface
        public void listen() {
            ui.post(() -> {
                if (tts != null) tts.stop();
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    micAfterPermission = true;
                    requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
                } else {
                    startListening();
                }
            });
        }

        @JavascriptInterface
        public void stopListen() {
            ui.post(() -> { if (recognizer != null) recognizer.stopListening(); });
        }
    }

    /* ---------- 권한·파일·뒤로 가기 ---------- */

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        boolean granted = results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED;
        if (requestCode == REQ_CAMERA && pendingCamera != null) {
            if (granted) pendingCamera.grant(new String[]{PermissionRequest.RESOURCE_VIDEO_CAPTURE});
            else pendingCamera.deny();
            pendingCamera = null;
        } else if (requestCode == REQ_MIC) {
            if (granted && micAfterPermission) startListening();
            else if (!granted) srToWeb("state", "idle:not_granted");
            micAfterPermission = false;
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_FILE && fileCallback != null) {
            fileCallback.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data));
            fileCallback = null;
        }
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (tts != null) tts.stop();
        if (recognizer != null) recognizer.cancel();
    }

    @Override
    protected void onDestroy() {
        if (tts != null) tts.shutdown();
        if (recognizer != null) recognizer.destroy();
        if (web != null) { web.destroy(); web = null; }
        super.onDestroy();
    }
}
