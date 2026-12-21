package com.mufit.anlikceviri;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.media.projection.MediaProjectionManager;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Locale;

/**
 * Sayfayı (assets/index.html) gösterir; ses tanıma ve sesli okumayı
 * Android'in kendi ücretsiz servisleriyle sayfaya köprüler.
 */
public class MainActivity extends Activity {
    private static final int REQ_MIC = 1;
    private static final int REQ_VIDEO = 2;
    private static final int REQ_PROJ = 3;
    private String vFrom = "en", vTo = "tr";
    private boolean downloading = false;

    private WebView web;
    private SpeechRecognizer sr;
    private TextToSpeech tts;
    private final Handler h = new Handler(Looper.getMainLooper());
    private boolean listening = false;
    private boolean pendingStart = false;
    private String lang = "de-DE";
    private int ttsId = 0;
    private final Runnable listenR = this::listen;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        web = new WebView(this);
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowUniversalAccessFromFileURLs(true);
        s.setMediaPlaybackRequiresUserGesture(false);

        web.setWebChromeClient(new WebChromeClient());
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if ("file".equals(u.getScheme())) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) { }
                return true;
            }
        });
        web.addJavascriptInterface(new Bridge(), "AndroidBridge");
        web.loadUrl("file:///android_asset/index.html");

        tts = new TextToSpeech(this, status -> { });
    }

    // ---------- sayfaya olay gönder ----------
    private void js(String type, String text) {
        String code = "window.__androidSR&&window.__androidSR(" + JSONObject.quote(type) + "," + JSONObject.quote(text == null ? "" : text) + ")";
        h.post(() -> web.evaluateJavascript(code, null));
    }

    private void msg(String text) {
        String code = "window.__androidMsg&&window.__androidMsg(" + JSONObject.quote(text) + ")";
        h.post(() -> web.evaluateJavascript(code, null));
    }

    // ---------- Video modu ----------
    private void startVideoFlow() {
        if (Build.VERSION.SDK_INT < 29) { msg("Video modu Android 10 ve üstünde çalışır."); return; }
        if (VideoService.running) { msg("Video modu zaten açık. Videoyu oynat; altyazı ekranda görünür."); return; }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
                || (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED && !askedNotif)) {
            askedNotif = true;
            String[] perms = Build.VERSION.SDK_INT >= 33
                    ? new String[]{Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS}
                    : new String[]{Manifest.permission.RECORD_AUDIO};
            requestPermissions(perms, REQ_VIDEO);
            return;
        }
        if (!Settings.canDrawOverlays(this)) {
            msg("Çevirinin videonun üstünde görünmesi için açılan ekranda Anlık Çeviri'ye 'Diğer uygulamaların üzerinde göster' iznini ver, sonra geri dönüp Video modu'na tekrar bas.");
            try { startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName()))); } catch (Exception ignored) { }
            return;
        }
        if (!Models.ready(this, vFrom)) {
            if (downloading) return;
            downloading = true;
            msg("Ses tanıma modeli indiriliyor (bir kereye mahsus, ~40 MB)…");
            final String lang = vFrom;
            new Thread(() -> {
                try {
                    Models.download(this, lang, pc -> msg("Ses tanıma modeli indiriliyor… %" + pc));
                    h.post(() -> { downloading = false; msg("Model hazır."); startVideoFlow(); });
                } catch (Exception e) {
                    h.post(() -> { downloading = false; msg("Model indirilemedi. İnternet bağlantını kontrol edip tekrar dene."); });
                }
            }).start();
            return;
        }
        MediaProjectionManager m = getSystemService(MediaProjectionManager.class);
        msg("Açılan pencerede 'Şimdi başlat'a bas. (Uygulama yalnızca telefonda çalan sesi kullanır.)");
        startActivityForResult(m.createScreenCaptureIntent(), REQ_PROJ);
    }
    private boolean askedNotif = false;

    // ---------- Uzaktaki ses modu (Vosk + mikrofon) ----------
    private final FarListener far = new FarListener();
    private String farLang = "en";
    private boolean pendingFar = false;

    private void startFarFlow() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingFar = true;
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
            return;
        }
        if (!Models.ready(this, farLang)) {
            if (downloading) return;
            downloading = true;
            msg("Bu dil için ses tanıma modeli indiriliyor (bir kereye mahsus, ~40 MB)…");
            final String lang = farLang;
            new Thread(() -> {
                try {
                    Models.download(this, lang, pc -> msg("Ses tanıma modeli indiriliyor… %" + pc));
                    h.post(() -> { downloading = false; msg(""); startFarFlow(); });
                } catch (Exception e) {
                    h.post(() -> { downloading = false; js("error", "model"); js("end", ""); });
                }
            }).start();
            return;
        }
        far.start(Models.dir(this, farLang).getAbsolutePath(), new FarListener.Events() {
            @Override public void partial(String t) { js("partial", t); }
            @Override public void fin(String t) { js("final", t); }
            @Override public void level(float l) { js("level", String.valueOf(l)); }
            @Override public void error(String code) { js("error", code); }
            @Override public void ended() { js("end", ""); }
        });
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_PROJ) return;
        if (res != RESULT_OK || data == null) { msg("Video modu iptal edildi."); return; }
        Intent svc = new Intent(this, VideoService.class)
                .putExtra("code", res).putExtra("data", data)
                .putExtra("from", vFrom).putExtra("to", vTo);
        startForegroundService(svc);
        msg("Video modu açık. Şimdi videoyu aç; çeviri ekranın altında kayan kutuda görünecek. Kapatmak için kutudaki ✕'e bas.");
        h.postDelayed(() -> moveTaskToBack(true), 1500);
    }

    // ---------- ses tanıma ----------
    // Android 13+: cihaz içi tanıma ve kesintisiz (bölümlü) oturum denenir;
    // desteklenmezse otomatik olarak klasik yönteme dönülür.
    private boolean onDeviceFailed = false;
    private boolean segmentedFailed = false;
    private boolean usingOnDevice = false;
    private boolean usingSegmented = false;
    private boolean gotResult = false;

    private boolean canOnDevice() {
        return Build.VERSION.SDK_INT >= 33 && !onDeviceFailed
                && SpeechRecognizer.isOnDeviceRecognitionAvailable(this);
    }

    private void makeRecognizer() {
        if (sr != null) { try { sr.destroy(); } catch (Exception ignored) { } sr = null; }
        usingOnDevice = canOnDevice();
        sr = usingOnDevice ? SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
                           : SpeechRecognizer.createSpeechRecognizer(this);
        sr.setRecognitionListener(listener);
    }

    private void begin() {
        if (!SpeechRecognizer.isRecognitionAvailable(this) && !canOnDevice()) {
            js("error", "no-service");
            js("end", "");
            return;
        }
        listening = true;
        if (sr == null || usingOnDevice != canOnDevice()) makeRecognizer();
        listen();
    }

    private Intent intent() {
        Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, lang);
        i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
        i.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
        // Kısa duraklamalarda bitirmesin
        i.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L);
        i.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1000L);
        usingSegmented = Build.VERSION.SDK_INT >= 33 && !segmentedFailed;
        if (usingSegmented) {
            // Oturum en az 10 dakika sürer; her duraklamada bir bölüm sonucu gelir
            i.putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS);
            i.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 600000L);
        }
        return i;
    }

    private void listen() {
        if (!listening || sr == null) return;
        gotResult = false;
        try { sr.startListening(intent()); } catch (Exception e) { h.postDelayed(listenR, 500); }
    }

    private void fail(String code) {
        listening = false;
        if (sr != null) { try { sr.cancel(); } catch (Exception ignored) { } }
        js("error", code);
        js("end", "");
    }

    private void sendFinal(Bundle b) {
        ArrayList<String> r = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        if (r != null && !r.isEmpty() && !r.get(0).trim().isEmpty()) { gotResult = true; js("final", r.get(0)); }
    }

    private final RecognitionListener listener = new RecognitionListener() {
        @Override public void onReadyForSpeech(Bundle b) { }
        @Override public void onBeginningOfSpeech() { }
        @Override public void onRmsChanged(float v) { }
        @Override public void onBufferReceived(byte[] b) { }
        @Override public void onEndOfSpeech() { }
        @Override public void onEvent(int t, Bundle b) { }

        @Override public void onPartialResults(Bundle b) {
            ArrayList<String> r = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
            if (r != null && !r.isEmpty() && !r.get(0).isEmpty()) { gotResult = true; js("partial", r.get(0)); }
        }

        @Override public void onResults(Bundle b) {
            sendFinal(b);
            if (listening) h.post(listenR);
        }

        @Override public void onSegmentResults(Bundle b) { sendFinal(b); }

        @Override public void onEndOfSegmentedSession() { if (listening) h.post(listenR); }

        @Override public void onError(int e) {
            if (!listening) return;
            // Cihaz içi tanıma bu dili bilmiyor: dil paketini indirmeyi iste, şimdilik internetten tanı
            if (usingOnDevice && (e == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED
                    || e == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE
                    || e == SpeechRecognizer.ERROR_SERVER_DISCONNECTED
                    || e == SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT)) {
                if (e == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE && Build.VERSION.SDK_INT >= 33) {
                    try { sr.triggerModelDownload(intent()); } catch (Exception ignored) { }
                }
                onDeviceFailed = true;
                makeRecognizer();
                h.postDelayed(listenR, 200);
                return;
            }
            // Bölümlü oturum hiç sonuç vermeden hata verdiyse klasik yönteme dön
            if (usingSegmented && !gotResult && e != SpeechRecognizer.ERROR_NO_MATCH
                    && e != SpeechRecognizer.ERROR_SPEECH_TIMEOUT && e != SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                segmentedFailed = true;
                try { sr.cancel(); } catch (Exception ignored) { }
                h.postDelayed(listenR, 200);
                return;
            }
            switch (e) {
                case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS: fail("not-allowed"); break;
                case SpeechRecognizer.ERROR_AUDIO: fail("audio-capture"); break;
                case SpeechRecognizer.ERROR_NETWORK:
                case SpeechRecognizer.ERROR_NETWORK_TIMEOUT:
                case SpeechRecognizer.ERROR_SERVER: fail("network"); break;
                case SpeechRecognizer.ERROR_RECOGNIZER_BUSY:
                    try { sr.cancel(); } catch (Exception ignored) { }
                    h.postDelayed(listenR, 400);
                    break;
                default: // sessizlik, eşleşme yok vb.: hemen dinlemeye devam
                    h.post(listenR);
            }
        }
    };

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        if (code == REQ_VIDEO) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startVideoFlow();
            else msg("Video modu için ses izni gerekiyor.");
            return;
        }
        if (code != REQ_MIC) return;
        boolean ok = res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED;
        if (pendingFar) {
            pendingFar = false;
            if (ok) startFarFlow(); else { js("error", "not-allowed"); js("end", ""); }
            return;
        }
        if (pendingStart && ok) begin();
        else if (pendingStart) { js("error", "not-allowed"); js("end", ""); }
        pendingStart = false;
    }

    // ---------- sayfanın çağırdığı köprü ----------
    private class Bridge {
        @JavascriptInterface
        public void start(String l) {
            h.post(() -> {
                String nl = (l == null || l.isEmpty()) ? "de-DE" : l;
                if (!nl.equals(lang)) { onDeviceFailed = false; segmentedFailed = false; }
                lang = nl;
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    pendingStart = true;
                    requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
                    return;
                }
                begin();
            });
        }

        @JavascriptInterface
        public void startFar(String l) {
            h.post(() -> {
                farLang = (l == null || l.isEmpty()) ? "en" : l;
                startFarFlow();
            });
        }

        @JavascriptInterface
        public void stop() {
            h.post(() -> {
                if (far.running() || downloading) { far.stop(); if (!far.running()) js("end", ""); return; }
                listening = false;
                h.removeCallbacks(listenR);
                if (sr != null) { try { sr.cancel(); } catch (Exception ignored) { } }
                js("end", "");
            });
        }

        @JavascriptInterface
        public void speak(String text, String l) {
            h.post(() -> {
                if (tts == null || text == null) return;
                try { tts.setLanguage(Locale.forLanguageTag(l == null ? "tr-TR" : l)); } catch (Exception ignored) { }
                tts.speak(text, TextToSpeech.QUEUE_ADD, null, "u" + (ttsId++));
            });
        }

        @JavascriptInterface
        public void videoMode(String from, String to) {
            h.post(() -> {
                vFrom = (from == null || from.isEmpty()) ? "en" : from;
                vTo = (to == null || to.isEmpty()) ? "tr" : to;
                startVideoFlow();
            });
        }

        @JavascriptInterface
        public void stopVideo() {
            h.post(() -> stopService(new Intent(MainActivity.this, VideoService.class)));
        }

        @JavascriptInterface
        public void copy(String text) {
            h.post(() -> {
                ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Çeviri", text));
            });
        }
    }

    // Bölünmüş ekranda (video + çeviri) dinleme sürsün: yalnızca ekrandan tamamen çıkınca dur
    @Override
    protected void onStop() {
        super.onStop();
        if (listening || far.running()) new Bridge().stop();
    }

    @Override
    public void onBackPressed() {
        if (web.canGoBack()) web.goBack(); else super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        far.stop();
        if (sr != null) sr.destroy();
        if (tts != null) tts.shutdown();
        super.onDestroy();
    }
}
