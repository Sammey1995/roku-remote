package com.samuelfalk.rokuremote;

import android.util.Xml;

import org.xmlpull.v1.XmlPullParser;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.StringReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Minimal Roku External Control Protocol (ECP) client.
 * Mirrors the behavior of Samuel's ~/bin/roku helper (Python):
 * same endpoints, same key names, same 6-second timeouts.
 */
public class RokuClient {

    private static final int TIMEOUT_MS = 6000;

    private final String host;

    public RokuClient(String host) {
        this.host = host;
    }

    private String base() {
        return "http://" + host + ":8060";
    }

    /** POST an ECP path; returns the HTTP status code. */
    public int post(String path) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(base() + path).openConnection();
        try {
            c.setRequestMethod("POST");
            c.setConnectTimeout(TIMEOUT_MS);
            c.setReadTimeout(TIMEOUT_MS);
            // ECP commands carry everything in the URL and no body at
            // all. Saying so explicitly stops the stack from using
            // chunked transfer, which a Roku can leave unanswered —
            // the command would then look lost when it was only the
            // framing the TV didn't accept.
            c.setRequestProperty("Content-Length", "0");
            return c.getResponseCode();
        } finally {
            c.disconnect();
        }
    }

    /** GET an ECP path; returns the response body as text. */
    public String get(String path) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(base() + path).openConnection();
        try {
            c.setConnectTimeout(TIMEOUT_MS);
            c.setReadTimeout(TIMEOUT_MS);
            int code = c.getResponseCode();
            // On an error status getInputStream() itself throws, which
            // would hide the real HTTP code behind an IOException; read
            // the error stream instead so the body is drained and the
            // status the TV actually sent is what gets reported/thrown.
            InputStream in = code >= 200 && code < 300 ? c.getInputStream() : c.getErrorStream();
            if (in == null) {
                throw new Exception("HTTP " + code + " (no body)");
            }
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    sb.append(line).append('\n');
                }
            }
            if (code < 200 || code >= 300) {
                throw new Exception("HTTP " + code);
            }
            return sb.toString();
        } finally {
            c.disconnect();
        }
    }

    /** GET an ECP path; returns the raw response bytes (used for channel icons). */
    public byte[] getBytes(String path) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(base() + path).openConnection();
        try {
            c.setConnectTimeout(TIMEOUT_MS);
            c.setReadTimeout(TIMEOUT_MS);
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new Exception("HTTP " + code);
            }
            InputStream in = c.getInputStream();
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                bos.write(buf, 0, n);
            }
            in.close();
            return bos.toByteArray();
        } finally {
            c.disconnect();
        }
    }

    /** Channel artwork the TV itself serves for an app id (PNG bytes). */
    public byte[] icon(String appId) throws Exception {
        return getBytes("/query/icon/" + URLEncoder.encode(appId, "UTF-8"));
    }

    public int keypress(String keyName) throws Exception {
        return post("/keypress/" + keyName);
    }

    public int launch(String appId) throws Exception {
        return post("/launch/" + appId);
    }

    public int launchWithContent(String appId, String contentId) throws Exception {
        return post("/launch/" + appId + "?contentId="
                + URLEncoder.encode(contentId, "UTF-8"));
    }

    /** Type text char-by-char with Lit_ keypresses, like the helper's cmd_type. */
    public void typeText(String text) throws Exception {
        for (int i = 0; i < text.length(); i++) {
            String ch = String.valueOf(text.charAt(i));
            // URLEncoder is form encoding, which writes a space as '+'.
            // That is only valid in a query string — in this URL *path*
            // a '+' is a literal plus sign, so without the rewrite every
            // typed space would arrive at the TV as '+'.
            post("/keypress/Lit_" + URLEncoder.encode(ch, "UTF-8").replace("+", "%20"));
        }
    }

    public int search(String keyword) throws Exception {
        // No '+' rewrite here, unlike typeText: the keyword travels in a
        // query parameter, where form encoding's '+' for a space is
        // exactly what the TV's query parser expects.
        return post("/search/browse?keyword=" + URLEncoder.encode(keyword, "UTF-8"));
    }

    // ------------------------------------------------------------------
    // Query parsing (device-info, active-app, apps)
    // ------------------------------------------------------------------

    public static class DeviceInfo {
        // Fields start as "?" rather than null/empty so a TV answer that
        // omits a field degrades to a visible "unknown" in the UI instead
        // of a blank line or a NullPointerException downstream.
        public String friendlyName = "?";
        public String modelName = "?";
        public String powerMode = "?";
        public String softwareVersion = "?";
    }

    public DeviceInfo deviceInfo() throws Exception {
        String xml = get("/query/device-info");
        DeviceInfo d = new DeviceInfo();
        XmlPullParser p = Xml.newPullParser();
        p.setInput(new StringReader(xml));
        int ev;
        String tag = null;
        while ((ev = p.next()) != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.START_TAG) {
                tag = p.getName();
            } else if (ev == XmlPullParser.TEXT && tag != null) {
                String t = p.getText().trim();
                switch (tag) {
                    case "friendly-device-name": d.friendlyName = t; break;
                    case "model-name": d.modelName = t; break;
                    case "power-mode": d.powerMode = t; break;
                    case "software-version": d.softwareVersion = t; break;
                    default: break;
                }
            } else if (ev == XmlPullParser.END_TAG) {
                tag = null;
            }
        }
        return d;
    }

    /** Returns {id, name} of the active app, or null if none / home screen. */
    public String[] activeApp() throws Exception {
        String xml = get("/query/active-app");
        return firstApp(xml);
    }

    public List<String[]> apps() throws Exception {
        String xml = get("/query/apps");
        List<String[]> out = new ArrayList<>();
        XmlPullParser p = Xml.newPullParser();
        p.setInput(new StringReader(xml));
        int ev;
        String curId = null;
        while ((ev = p.next()) != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.START_TAG && "app".equals(p.getName())) {
                curId = p.getAttributeValue(null, "id");
            } else if (ev == XmlPullParser.TEXT && curId != null) {
                String name = p.getText().trim();
                if (!name.isEmpty()) {
                    out.add(new String[]{curId, name});
                    // Clear the pending id once its name is captured:
                    // otherwise stray text later in the document could
                    // be paired with this id and invent a duplicate app.
                    curId = null;
                }
            }
        }
        return out;
    }

    private String[] firstApp(String xml) throws Exception {
        XmlPullParser p = Xml.newPullParser();
        p.setInput(new StringReader(xml));
        int ev;
        String curId = null;
        while ((ev = p.next()) != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.START_TAG && "app".equals(p.getName())) {
                curId = p.getAttributeValue(null, "id");
            } else if (ev == XmlPullParser.TEXT && curId != null) {
                String name = p.getText().trim();
                if (!name.isEmpty()) {
                    return new String[]{curId, name};
                }
            }
        }
        return null;
    }

    /** Extract a YouTube video id from a bare id or URL (v=, youtu.be/, /shorts/). */
    public static String parseYouTubeId(String input) {
        String s = input.trim();
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?:v=|youtu\\.be/|/shorts/)([\\w-]{6,})").matcher(s);
        if (m.find()) {
            return m.group(1);
        }
        // No URL pattern matched: assume the user pasted a bare video id
        // already and pass it through, rather than rejecting input the
        // launch would have accepted.
        return s;
    }
}
