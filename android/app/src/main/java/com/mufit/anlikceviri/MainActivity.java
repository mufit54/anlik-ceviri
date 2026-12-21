package com.mufit.anlikceviri;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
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

    // ---------- ses tanıma ----------
    private void begin() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            js("error", "no-service");
            js("end", "");
            return;
        }
        listening = true;
        if (sr == null) {
            sr = SpeechRecognizer.createSpeechRecognizer(this);
            sr.setRecognitionListener(listener);
        }
        listen();
    }

    private void listen() {
        if (!listening || sr == null) return;
        Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, lang);
        i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
        i.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
        try { sr.startListening(i); } catch (Exception e) { h.postDelayed(listenR, 500); }
    }

    private void fail(String code) {
        listening = false;
        if (sr != null) { try { sr.cancel(); } catch (Exception ignored) { } }
        js("error", code);
        js("end", "");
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
            if (r != null && !r.isEmpty() && !r.get(0).isEmpty()) js("partial", r.get(0));
        }

        @Override public void onResults(Bundle b) {
            ArrayList<String> r = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
            if (r != null && !r.isEmpty() && !r.get(0).trim().isEmpty()) js("final", r.get(0));
            if (listening) h.postDelayed(listenR, 100);
        }

        @Override public void onError(int e) {
            if (!listening) return;
            switch (e) {
                case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS: fail("not-allowed"); break;
                case SpeechRecognizer.ERROR_AUDIO: fail("audio-capture"); break;
                case SpeechRecognizer.ERROR_NETWORK:
                case SpeechRecognizer.ERROR_NETWORK_TIMEOUT:
                case SpeechRecognizer.ERROR_SERVER: fail("network"); break;
                case SpeechRecognizer.ERROR_RECOGNIZER_BUSY:
                    try { sr.cancel(); } catch (Exception ignored) { }
                    h.postDelayed(listenR, 500);
                    break;
                default: // sessizlik, eşleşme yok vb.: dinlemeye devam
                    h.postDelayed(listenR, 250);
            }
        }
    };

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        if (code != REQ_MIC) return;
        boolean ok = res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED;
        if (pendingStart && ok) begin();
        else if (pendingStart) { js("error", "not-allowed"); js("end", ""); }
        pendingStart = false;
    }

    // ---------- sayfanın çağırdığı köprü ----------
    private class Bridge {
        @JavascriptInterface
        public void start(String l) {
            h.post(() -> {
                lang = (l == null || l.isEmpty()) ? "de-DE" : l;
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    pendingStart = true;
                    requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
                    return;
                }
                begin();
            });
        }

        @JavascriptInterface
        public void stop() {
            h.post(() -> {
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
        public void copy(String text) {
            h.post(() -> {
                ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Çeviri", text));
            });
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (listening) new Bridge().stop();
    }

    @Override
    public void onBackPressed() {
        if (web.canGoBack()) web.goBack(); else super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        if (sr != null) sr.destroy();
        if (tts != null) tts.shutdown();
        super.onDestroy();
    }
}
