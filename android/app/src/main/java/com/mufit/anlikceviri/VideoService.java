package com.mufit.anlikceviri;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;
import org.vosk.Model;
import org.vosk.Recognizer;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Video modu: telefonda çalan sesi (YouTube vb.) doğrudan yakalar,
 * Vosk ile çevrimdışı yazıya döker, ücretsiz çeviriyle çevirir ve
 * diğer uygulamaların üstünde kayan bir altyazı olarak gösterir.
 */
public class VideoService extends Service {
    static volatile boolean running = false;
    private static final int RATE = 16000;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService netFinal = Executors.newSingleThreadExecutor();
    private final ExecutorService netLive = Executors.newSingleThreadExecutor();

    private MediaProjection mp;
    private Thread worker;
    private volatile boolean go = false;
    private String from = "en", to = "tr";

    private WindowManager wm;
    private LinearLayout box;
    private TextView tvFinal, tvLive;
    private WindowManager.LayoutParams lp;
    private String prev = "", cur = "";

    private volatile String livePending = null;
    private volatile boolean liveBusy = false;
    private volatile long lastAudio = 0;

    @Override public IBinder onBind(Intent i) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || "stop".equals(intent.getAction())) { stopSelf(); return START_NOT_STICKY; }
        if (running) return START_NOT_STICKY;

        from = intent.getStringExtra("from") == null ? "en" : intent.getStringExtra("from");
        to = intent.getStringExtra("to") == null ? "tr" : intent.getStringExtra("to");

        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("video", "Video modu", NotificationManager.IMPORTANCE_LOW));
        PendingIntent stop = PendingIntent.getService(this, 0,
                new Intent(this, VideoService.class).setAction("stop"), PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, "video")
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("Anlık Çeviri — Video modu açık")
                .setContentText("Telefonda çalan ses çevriliyor. Durdurmak için dokun.")
                .setContentIntent(stop)
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        else startForeground(1, n);

        try {
            MediaProjectionManager m = getSystemService(MediaProjectionManager.class);
            mp = m.getMediaProjection(intent.getIntExtra("code", 0), intent.getParcelableExtra("data"));
        } catch (Exception e) { mp = null; }
        if (mp == null || Build.VERSION.SDK_INT < 29) { stopSelf(); return START_NOT_STICKY; }
        mp.registerCallback(new MediaProjection.Callback() {
            @Override public void onStop() { ui.post(VideoService.this::stopSelf); }
        }, ui);

        running = true;
        showOverlay();
        setText("", "Ses tanıma hazırlanıyor…");
        go = true;
        worker = new Thread(this::loop, "video-capture");
        worker.start();
        return START_NOT_STICKY;
    }

    // ---------- ses yakalama ve tanıma ----------
    @SuppressLint("MissingPermission")
    private void loop() {
        Model model = null;
        Recognizer rec = null;
        AudioRecord ar = null;
        try {
            model = new Model(Models.dir(this, from).getAbsolutePath());
            rec = new Recognizer(model, RATE);

            AudioPlaybackCaptureConfiguration cfg = new AudioPlaybackCaptureConfiguration.Builder(mp)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build();
            AudioFormat fmt = new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build();
            int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            ar = new AudioRecord.Builder()
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(Math.max(min * 4, RATE))
                    .setAudioPlaybackCaptureConfig(cfg)
                    .build();
            ar.startRecording();
            setText("", "Dinleniyor — videoyu oynat.");

            short[] buf = new short[RATE / 10]; // 100 ms
            String lastPartial = "";
            long started = System.currentTimeMillis();
            boolean warned = false;
            while (go) {
                int n = ar.read(buf, 0, buf.length);
                if (n <= 0) continue;
                for (int i = 0; i < n; i++) if (Math.abs(buf[i]) > 200) { lastAudio = System.currentTimeMillis(); break; }
                if (!warned && lastAudio == 0 && System.currentTimeMillis() - started > 8000) {
                    warned = true;
                    setText("", "Ses gelmiyor. Video oynuyor mu? Bazı uygulamalar (ör. Netflix) seslerinin yakalanmasına izin vermez.");
                }
                if (rec.acceptWaveForm(buf, n)) {
                    String t = field(rec.getResult(), "text");
                    lastPartial = "";
                    if (!t.isEmpty()) onFinal(t);
                } else {
                    String p = field(rec.getPartialResult(), "partial");
                    if (!p.equals(lastPartial)) {
                        lastPartial = p;
                        // Sürekli konuşmada çok uzamasın: ~18 kelimede cümleyi kes
                        if (p.split("\\s+").length >= 18) {
                            String t = field(rec.getFinalResult(), "text");
                            lastPartial = "";
                            if (!t.isEmpty()) onFinal(t);
                        } else if (!p.isEmpty()) {
                            onPartial(p);
                        }
                    }
                }
            }
        } catch (Throwable e) {
            setText("", "Video modu başlatılamadı: " + e.getClass().getSimpleName());
            ui.postDelayed(this::stopSelf, 6000);
        } finally {
            try { if (ar != null) { ar.stop(); ar.release(); } } catch (Exception ignored) { }
            try { if (rec != null) rec.close(); } catch (Exception ignored) { }
            try { if (model != null) model.close(); } catch (Exception ignored) { }
        }
    }

    private static String field(String json, String key) {
        try { return new JSONObject(json).optString(key, "").trim(); } catch (Exception e) { return ""; }
    }

    // ---------- çeviri ----------
    private void onFinal(String text) {
        livePending = null;
        netFinal.execute(() -> {
            String tr = Net.translate(text, from, to);
            ui.post(() -> {
                prev = cur;
                cur = tr != null ? tr : "(çevrilemedi) " + text;
                setTextUi(prev.isEmpty() ? cur : prev + "\n" + cur, "");
            });
        });
    }

    private void onPartial(String text) {
        if (text.split("\\s+").length < 3) return;
        livePending = text;
        if (liveBusy) return;
        liveBusy = true;
        netLive.execute(() -> {
            while (true) {
                String t = livePending;
                if (t == null) break;
                livePending = null;
                String tr = Net.translate(t, from, to);
                if (tr != null && livePending == null) {
                    ui.post(() -> { if (tvLive != null) tvLive.setText(tr + " …"); });
                }
                try { Thread.sleep(700); } catch (InterruptedException e) { break; }
            }
            liveBusy = false;
        });
    }

    // ---------- kayan altyazı ----------
    private int dp(float v) { return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()); }

    @SuppressLint("ClickableViewAccessibility")
    private void showOverlay() {
        wm = getSystemService(WindowManager.class);
        box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(14), dp(8), dp(14), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.argb(215, 0, 0, 0));
        bg.setCornerRadius(dp(14));
        box.setBackground(bg);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(this);
        title.setText("Anlık Çeviri · sürükle");
        title.setTextColor(Color.argb(150, 255, 255, 255));
        title.setTextSize(12);
        top.addView(title, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        TextView close = new TextView(this);
        close.setText("✕");
        close.setTextColor(Color.WHITE);
        close.setTextSize(20);
        close.setPadding(dp(16), dp(4), dp(4), dp(4));
        close.setOnClickListener(v -> stopSelf());
        top.addView(close);
        box.addView(top);

        tvFinal = new TextView(this);
        tvFinal.setTextColor(Color.WHITE);
        tvFinal.setTextSize(19);
        tvFinal.setMaxLines(4);
        box.addView(tvFinal);
        tvLive = new TextView(this);
        tvLive.setTextColor(Color.argb(170, 255, 255, 255));
        tvLive.setTextSize(17);
        tvLive.setMaxLines(3);
        box.addView(tvLive);

        lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.BOTTOM;
        lp.y = dp(90);
        lp.horizontalMargin = 0.03f;

        final float[] down = new float[2];
        box.setOnTouchListener((v, e) -> {
            switch (e.getAction()) {
                case MotionEvent.ACTION_DOWN: down[0] = e.getRawY(); down[1] = lp.y; return true;
                case MotionEvent.ACTION_MOVE:
                    lp.y = Math.max(0, (int) (down[1] - (e.getRawY() - down[0])));
                    try { wm.updateViewLayout(box, lp); } catch (Exception ignored) { }
                    return true;
            }
            return false;
        });
        try { wm.addView(box, lp); } catch (Exception e) { box = null; }
    }

    private void setText(String fin, String live) { ui.post(() -> setTextUi(fin, live)); }

    private void setTextUi(String fin, String live) {
        if (tvFinal == null) return;
        tvFinal.setText(fin);
        tvFinal.setVisibility(fin.isEmpty() ? View.GONE : View.VISIBLE);
        tvLive.setText(live);
    }

    @Override
    public void onDestroy() {
        go = false;
        running = false;
        if (worker != null) { try { worker.join(1500); } catch (InterruptedException ignored) { } }
        netFinal.shutdownNow();
        netLive.shutdownNow();
        try { if (mp != null) mp.stop(); } catch (Exception ignored) { }
        try { if (box != null) wm.removeView(box); } catch (Exception ignored) { }
        box = null; tvFinal = null; tvLive = null;
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }
}
