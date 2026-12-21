package com.mufit.anlikceviri;

import android.annotation.SuppressLint;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;

import org.json.JSONObject;
import org.vosk.Model;
import org.vosk.Recognizer;

/**
 * "Uzaktaki ses" modu: mikrofonu doğrudan okur, sesi yazılımla yükseltir
 * (başka bir cihazın hoparlöründen gelen kısık sesler için) ve Vosk ile
 * çevrimdışı yazıya döker.
 */
final class FarListener {
    interface Events {
        void partial(String text);
        void fin(String text);
        void level(float level);   // 0..1, yükseltmeden önceki ses seviyesi
        void error(String code);
        void ended();
    }

    private static final int RATE = 16000;
    private volatile boolean go = false;
    private Thread th;

    boolean running() { return go; }

    void start(String modelDir, Events ev) {
        if (go) return;
        go = true;
        th = new Thread(() -> run(modelDir, ev), "far-listener");
        th.start();
    }

    void stop() { go = false; }

    @SuppressLint("MissingPermission")
    private void run(String modelDir, Events ev) {
        Model model = null;
        Recognizer rec = null;
        AudioRecord ar = null;
        try {
            model = new Model(modelDir);
            rec = new Recognizer(model, RATE);
            int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            // MIC kaynağı: gürültü/yankı bastırması en az olan genel mikrofon yolu
            ar = new AudioRecord(MediaRecorder.AudioSource.MIC, RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, Math.max(min * 4, RATE));
            if (ar.getState() != AudioRecord.STATE_INITIALIZED) throw new IllegalStateException("mic");
            ar.startRecording();

            short[] buf = new short[RATE / 10]; // 100 ms
            float gain = 1f;
            String lastPartial = "";
            long lastLevel = 0;
            while (go) {
                int n = ar.read(buf, 0, buf.length);
                if (n <= 0) continue;

                // ses seviyesi
                double sum = 0;
                for (int i = 0; i < n; i++) sum += (double) buf[i] * buf[i];
                double rms = Math.sqrt(sum / n);

                // basit otomatik kazanç: konuşma seviyesini ~3000 RMS'e çek (en fazla 12 kat)
                if (rms > 60) {
                    float want = (float) Math.min(12.0, Math.max(1.0, 3000.0 / rms));
                    gain = want < gain ? want : gain + (want - gain) * 0.1f; // hızlı düş, yavaş yüksel
                }
                if (gain > 1.01f) {
                    for (int i = 0; i < n; i++) {
                        int v = Math.round(buf[i] * gain);
                        buf[i] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, v));
                    }
                }

                long now = System.currentTimeMillis();
                if (now - lastLevel > 150) { lastLevel = now; ev.level((float) Math.min(1.0, Math.sqrt(rms / 4000.0))); }

                if (rec.acceptWaveForm(buf, n)) {
                    String t = field(rec.getResult(), "text");
                    lastPartial = "";
                    if (!t.isEmpty()) ev.fin(t);
                } else {
                    String p = field(rec.getPartialResult(), "partial");
                    if (!p.equals(lastPartial)) {
                        lastPartial = p;
                        if (p.split("\\s+").length >= 18) {
                            String t = field(rec.getFinalResult(), "text");
                            lastPartial = "";
                            if (!t.isEmpty()) ev.fin(t);
                        } else if (!p.isEmpty()) {
                            ev.partial(p);
                        }
                    }
                }
            }
            String t = field(rec.getFinalResult(), "text");
            if (!t.isEmpty()) ev.fin(t);
        } catch (Throwable e) {
            ev.error(e instanceof IllegalStateException ? "audio-capture" : "engine");
        } finally {
            go = false;
            try { if (ar != null) { ar.stop(); ar.release(); } } catch (Exception ignored) { }
            try { if (rec != null) rec.close(); } catch (Exception ignored) { }
            try { if (model != null) model.close(); } catch (Exception ignored) { }
            ev.level(0);
            ev.ended();
        }
    }

    private static String field(String json, String key) {
        try { return new JSONObject(json).optString(key, "").trim(); } catch (Exception e) { return ""; }
    }
}
