package com.mufit.anlikceviri;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/** Ücretsiz çevrimiçi çeviri: önce Google Çeviri'nin herkese açık adresi, olmazsa MyMemory. */
final class Net {
    private Net() { }

    static String translate(String text, String from, String to) {
        try { return google(text, from, to); } catch (Exception e) { }
        try { return myMemory(text, from, to); } catch (Exception e) { }
        return null;
    }

    private static String get(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(8000);
        c.setInstanceFollowRedirects(false);
        try {
            if (c.getResponseCode() != 200) throw new Exception("http " + c.getResponseCode());
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) sb.append(line);
            }
            return sb.toString();
        } finally {
            c.disconnect();
        }
    }

    private static String enc(String s) throws Exception { return URLEncoder.encode(s, "UTF-8"); }

    private static String google(String text, String from, String to) throws Exception {
        String body = get("https://translate.googleapis.com/translate_a/single?client=gtx&dt=t&sl="
                + from + "&tl=" + to + "&q=" + enc(text));
        JSONArray parts = new JSONArray(body).getJSONArray(0);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length(); i++) sb.append(parts.getJSONArray(i).optString(0, ""));
        String out = sb.toString().trim();
        if (out.isEmpty()) throw new Exception("empty");
        return out;
    }

    private static String myMemory(String text, String from, String to) throws Exception {
        String body = get("https://api.mymemory.translated.net/get?langpair=" + from + "%7C" + to + "&q=" + enc(text));
        JSONObject j = new JSONObject(body);
        String out = j.getJSONObject("responseData").optString("translatedText", "").trim();
        if (out.isEmpty() || j.optInt("responseStatus", 0) != 200) throw new Exception("empty");
        return out;
    }
}
