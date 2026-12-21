package com.mufit.anlikceviri;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Vosk ses tanıma modelleri: dil başına bir kez indirilir, sonra çevrimdışı çalışır. */
final class Models {
    private Models() { }

    interface Progress { void on(int percent); }

    static String url(String lang) {
        switch (lang) {
            case "de": return "https://alphacephei.com/vosk/models/vosk-model-small-de-0.15.zip";
            case "tr": return "https://alphacephei.com/vosk/models/vosk-model-small-tr-0.3.zip";
            default:   return "https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip";
        }
    }

    static File dir(Context c, String lang) { return new File(c.getFilesDir(), "model-" + lang); }

    static boolean ready(Context c, String lang) { return new File(dir(c, lang), ".ok").exists(); }

    private static void wipe(File f) {
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) wipe(k);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    /** İndirir ve açar. Uzun sürer: ana iş parçacığında çağırma. */
    static void download(Context c, String lang, Progress p) throws IOException {
        File dir = dir(c, lang);
        wipe(dir);
        if (!dir.mkdirs()) throw new IOException("klasör oluşturulamadı");
        String canon = dir.getCanonicalPath() + File.separator;

        String u = url(lang);
        HttpURLConnection con = null;
        for (int hop = 0; hop < 5; hop++) {
            con = (HttpURLConnection) new URL(u).openConnection();
            con.setConnectTimeout(15000);
            con.setReadTimeout(30000);
            con.setInstanceFollowRedirects(false);
            int code = con.getResponseCode();
            if (code >= 300 && code < 400) { u = new URL(new URL(u), con.getHeaderField("Location")).toString(); con.disconnect(); continue; }
            if (code != 200) throw new IOException("HTTP " + code);
            break;
        }
        final long total = con.getContentLengthLong();
        final long[] read = {0};
        final int[] last = {-1};
        InputStream raw = new FilterInputStream(con.getInputStream()) {
            @Override public int read(byte[] b, int off, int len) throws IOException {
                int n = super.read(b, off, len);
                if (n > 0 && total > 0) {
                    read[0] += n;
                    int pc = (int) (read[0] * 100 / total);
                    if (pc != last[0]) { last[0] = pc; p.on(pc); }
                }
                return n;
            }
        };
        byte[] buf = new byte[64 * 1024];
        try (ZipInputStream zin = new ZipInputStream(raw)) {
            ZipEntry e;
            while ((e = zin.getNextEntry()) != null) {
                String name = e.getName();
                int slash = name.indexOf('/');
                name = slash >= 0 ? name.substring(slash + 1) : name; // üst klasörü at
                if (name.isEmpty()) continue;
                File out = new File(dir, name);
                if (!out.getCanonicalPath().startsWith(canon)) throw new IOException("geçersiz dosya yolu");
                if (e.isDirectory()) { out.mkdirs(); continue; }
                File parent = out.getParentFile();
                if (parent != null) parent.mkdirs();
                try (FileOutputStream fo = new FileOutputStream(out)) {
                    int n;
                    while ((n = zin.read(buf)) > 0) fo.write(buf, 0, n);
                }
            }
        } finally {
            con.disconnect();
        }
        if (!new File(dir, ".ok").createNewFile()) throw new IOException("tamamlanamadı");
    }
}
