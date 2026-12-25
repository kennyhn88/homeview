package com.homeview.frame;

/* Built-in HomeView server: the Java twin of server.py + *_api.py, so the APK runs
 * standalone with no computer and no address to type in.
 *
 * Listens on 127.0.0.1 only (random port). Serves the frame/ pages from APK assets
 * (build-apk.sh copies frame/, samples/photos and wallpapers/ into assets) and the
 * same /api/* documents the Python server serves:
 *   /api/frame                 weather + AQI from Open-Meteo (direct, no key), no calendars
 *   /api/hv/state|timer|command|wallpapers
 *   /api/meals/*               TheMealDB proxy + plan/shopping kept in filesDir
 *   /api/frame/photos, /api/frame/photo/<id>.jpg   the bundled sample photos
 *   /api/frame/music*, /api/frame/spotify/*        not configured: empty shapes, never a crash
 * /frame/hv/config.js is generated here (device time zone, default place/units).
 * Timers, the meal plan and the shopping list persist in the app's filesDir. */

import android.content.Context;
import android.content.res.AssetManager;
import android.graphics.BitmapFactory;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLEncoder;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.UUID;

public class LocalServer {
    private static final String UA = "HomeView/1 (built-in Android server)";
    private static final String[] SCREENS = {"dinner", "shopping", "standby", "today", "timer",
            "meals", "weather", "calendar", "music", "photos"};

    private final Context ctx;
    private final AssetManager assets;
    private ServerSocket socket;
    private volatile boolean running;
    private int port;

    // persisted state (hv_state.json / meal_plan.json in filesDir), guarded by stateLock
    private final Object stateLock = new Object();
    private JSONObject hvState;    // {timers:[], command:null, seq:0}
    private JSONObject mealPlan;   // {days:{}, checked:{}, added:{}}

    // weather / AQI / TheMealDB caches
    private JSONObject weatherCache; private long weatherAt;
    private JSONObject aqiCache; private long aqiAt;
    private final Map<String, Object[]> mealCache = new HashMap<String, Object[]>();

    public LocalServer(Context context) {
        ctx = context.getApplicationContext();
        assets = ctx.getAssets();
    }

    public synchronized int start() throws IOException {
        if (socket != null) return port;
        socket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        port = socket.getLocalPort();
        running = true;
        Thread t = new Thread(new Runnable() {
            public void run() {
                while (running) {
                    try {
                        final Socket s = socket.accept();
                        Thread c = new Thread(new Runnable() {
                            public void run() { handle(s); }
                        });
                        c.setDaemon(true);
                        c.start();
                    } catch (IOException e) {
                        if (running) { try { Thread.sleep(200); } catch (InterruptedException ignored) {} }
                    }
                }
            }
        });
        t.setDaemon(true);
        t.start();
        return port;
    }

    public synchronized void stop() {
        running = false;
        if (socket != null) { try { socket.close(); } catch (IOException ignored) {} socket = null; }
    }

    public String homeUrl() { return "http://127.0.0.1:" + port + "/frame/hv/"; }

    // ------------------------------------------------------------------ HTTP plumbing

    private static class Req {
        String method, path, rawQuery = "";
        Map<String, String> headers = new HashMap<String, String>();
        Map<String, String> query = new HashMap<String, String>();
        byte[] body = new byte[0];
        boolean head() { return "HEAD".equals(method); }
    }

    private void handle(Socket s) {
        try {
            s.setSoTimeout(20000);
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            Req r = readRequest(in);
            if (r != null) dispatch(r, out);
            out.flush();
        } catch (Exception ignored) {
        } finally {
            try { s.close(); } catch (IOException ignored) {}
        }
    }

    private Req readRequest(InputStream in) throws IOException {
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int state = 0; // progress through \r\n\r\n
        int b;
        while ((b = in.read()) != -1) {
            head.write(b);
            if (head.size() > 32768) return null;
            if ((state == 0 || state == 2) && b == '\r') state++;
            else if ((state == 1 || state == 3) && b == '\n') { state++; if (state == 4) break; }
            else state = (b == '\r') ? 1 : 0;
        }
        if (head.size() == 0) return null;
        String[] lines = new String(head.toByteArray(), "UTF-8").split("\r\n");
        if (lines.length == 0) return null;
        String[] first = lines[0].split(" ");
        if (first.length < 2) return null;
        Req r = new Req();
        r.method = first[0].toUpperCase(Locale.US);
        String target = first[1];
        int q = target.indexOf('?');
        r.path = Uri.decode(q >= 0 ? target.substring(0, q) : target);
        r.rawQuery = q >= 0 ? target.substring(q + 1) : "";
        for (String pair : r.rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) r.query.put(Uri.decode(pair.substring(0, eq)),
                    java.net.URLDecoder.decode(pair.substring(eq + 1), "UTF-8"));
        }
        int length = 0;
        for (int i = 1; i < lines.length; i++) {
            int c = lines[i].indexOf(':');
            if (c > 0) {
                String k = lines[i].substring(0, c).trim().toLowerCase(Locale.US);
                String v = lines[i].substring(c + 1).trim();
                r.headers.put(k, v);
                if (k.equals("content-length")) { try { length = Integer.parseInt(v); } catch (Exception ignored) {} }
            }
        }
        if (length > 0) {
            if (length > 65536) return null;
            r.body = readN(in, length);
        }
        return r;
    }

    private static byte[] readN(InputStream in, int n) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(n);
        byte[] tmp = new byte[8192];
        while (buf.size() < n) {
            int got = in.read(tmp, 0, Math.min(tmp.length, n - buf.size()));
            if (got < 0) break;
            buf.write(tmp, 0, got);
        }
        return buf.toByteArray();
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] tmp = new byte[16384];
        int got;
        while ((got = in.read(tmp)) >= 0) buf.write(tmp, 0, got);
        return buf.toByteArray();
    }

    private void send(Req r, OutputStream out, int code, String type, byte[] body,
                      String cache, String etag) throws IOException {
        String reason = code == 200 ? "OK" : code == 302 ? "Found" : code == 304 ? "Not Modified"
                : code == 400 ? "Bad Request" : code == 403 ? "Forbidden" : code == 404 ? "Not Found"
                : code == 405 ? "Method Not Allowed" : code == 502 ? "Bad Gateway" : "Service Unavailable";
        StringBuilder h = new StringBuilder();
        h.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n");
        if (type != null) h.append("Content-Type: ").append(type).append("\r\n");
        h.append("Content-Length: ").append(code == 304 ? 0 : body.length).append("\r\n");
        if (cache != null) h.append("Cache-Control: ").append(cache).append("\r\n");
        if (etag != null) h.append("ETag: ").append(etag).append("\r\n");
        h.append("Connection: close\r\n\r\n");
        out.write(h.toString().getBytes("UTF-8"));
        if (!r.head() && code != 304) out.write(body);
    }

    private void sendJson(Req r, OutputStream out, int code, JSONObject doc) throws IOException {
        byte[] body = doc.toString().getBytes("UTF-8");
        String etag = null;
        if (code == 200 && "GET".equals(r.method)) {
            etag = "\"" + md5(body) + "\"";
            if (etag.equals(r.headers.get("if-none-match"))) {
                send(r, out, 304, null, new byte[0], "no-store", etag);
                return;
            }
        }
        send(r, out, code, "application/json", body, "no-store", etag);
    }

    private void sendErr(Req r, OutputStream out, int code, String msg) throws IOException {
        JSONObject d = new JSONObject();
        try { d.put("ok", false); d.put("error", msg); } catch (JSONException ignored) {}
        sendJson(r, out, code, d);
    }

    private static String md5(byte[] data) {
        try {
            byte[] d = MessageDigest.getInstance("MD5").digest(data);
            StringBuilder sb = new StringBuilder();
            for (byte x : d) sb.append(String.format(Locale.US, "%02x", x));
            return sb.toString();
        } catch (Exception e) { return "0"; }
    }

    private static String sha1Hex(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-1").digest(s.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (byte x : d) sb.append(String.format(Locale.US, "%02x", x));
            return sb.toString();
        } catch (Exception e) { return "0"; }
    }

    private boolean sameOrigin(Req r) {
        String origin = r.headers.get("origin");
        if (origin == null || origin.isEmpty()) return true; // loopback only; curl/tests have no Origin
        String host = r.headers.get("host");
        int i = origin.indexOf("://");
        String netloc = i >= 0 ? origin.substring(i + 3) : origin;
        int slash = netloc.indexOf('/');
        if (slash >= 0) netloc = netloc.substring(0, slash);
        return netloc.equals(host);
    }

    private JSONObject jsonBody(Req r) throws Exception {
        if (r.body.length == 0) return new JSONObject();
        return new JSONObject(new String(r.body, "UTF-8"));
    }

    // ------------------------------------------------------------------ routing

    private void dispatch(Req r, OutputStream out) throws Exception {
        String route = r.path;
        if ("POST".equals(r.method)) { dispatchPost(r, out, route); return; }
        if (!"GET".equals(r.method) && !r.head()) { sendErr(r, out, 405, "Method not allowed"); return; }

        if (route.equals("") || route.equals("/") || route.equals("/frame") || route.equals("/frame/")) {
            String h = "HTTP/1.1 302 Found\r\nLocation: /frame/hv/\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
            out.write(h.getBytes("UTF-8"));
            return;
        }
        if (route.equals("/frame/hv/config.js")) {
            byte[] body = ("window.HV_CONFIG=" + publicConfig().toString() + ";\n").getBytes("UTF-8");
            send(r, out, 200, "application/javascript; charset=utf-8", body, "no-cache", null);
            return;
        }
        if (route.equals("/api/health")) { sendJson(r, out, 200, ok()); return; }
        if (route.equals("/api/frame") || route.equals("/api/frame/")) { sendJson(r, out, 200, frameDoc()); return; }
        if (route.equals("/api/hv/state")) { sendJson(r, out, 200, stateDoc()); return; }
        if (route.equals("/api/hv/wallpapers")) { sendJson(r, out, 200, wallpapersDoc()); return; }
        if (route.startsWith("/frame/hv/wallpapers/")) {
            serveAsset(r, out, "wallpapers/" + safeName(route.substring("/frame/hv/wallpapers/".length())),
                    "public, max-age=2592000");
            return;
        }
        if (route.matches("/frame/hv/fonts/(sf-pro|sf-rounded)\\.woff2")) {
            serveAsset(r, out, "fonts/" + route.substring("/frame/hv/fonts/".length()),
                    "public, max-age=2592000");
            return;
        }
        if (route.equals("/api/frame/photos")) { sendJson(r, out, 200, photosDoc()); return; }
        if (route.matches("/api/frame/photo/[0-9a-f]{32}\\.jpg")) {
            String id = route.substring("/api/frame/photo/".length(), route.length() - 4);
            String name = photoNameForId(id);
            if (name == null) { sendErr(r, out, 404, "Not found"); return; }
            serveAsset(r, out, "samples/photos/" + name, "private, max-age=86400");
            return;
        }
        if (route.equals("/api/frame/music-qr.svg") || route.equals("/api/frame/send-qr.svg")) {
            String svg = "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"240\" height=\"240\">"
                    + "<rect width=\"240\" height=\"240\" fill=\"#fff\"/>"
                    + "<text x=\"120\" y=\"118\" font-family=\"sans-serif\" font-size=\"17\" fill=\"#111\""
                    + " text-anchor=\"middle\">Built-in server</text>"
                    + "<text x=\"120\" y=\"142\" font-family=\"sans-serif\" font-size=\"13\" fill=\"#555\""
                    + " text-anchor=\"middle\">no phone page needed</text></svg>";
            send(r, out, 200, "image/svg+xml", svg.getBytes("UTF-8"), "no-cache", null);
            return;
        }
        if (route.startsWith("/api/frame/spotify/")) { spotifyGet(r, out, route); return; }
        if (route.equals("/api/frame/music") || route.startsWith("/api/frame/music/")
                || route.startsWith("/api/frame/favorites/")) {
            JSONObject d = ok();
            d.put("ok", false); d.put("enabled", false); d.put("rooms", new JSONArray());
            d.put("favorites", new JSONArray()); d.put("items", new JSONArray());
            d.put("error", "Sonos is not set up in the built-in server");
            sendJson(r, out, 200, d);
            return;
        }
        if (route.startsWith("/api/meals/")) { mealsGet(r, out, route); return; }
        if (route.startsWith("/api/")) { sendErr(r, out, 404, "Not found"); return; }
        if (route.startsWith("/frame/")) { serveFrame(r, out, route); return; }
        sendErr(r, out, 404, "Not found");
    }

    private void dispatchPost(Req r, OutputStream out, String route) throws Exception {
        boolean known = route.equals("/api/hv/timer") || route.equals("/api/hv/command")
                || route.equals("/api/meals/plan") || route.equals("/api/meals/shopping")
                || route.equals("/api/frame/music")
                || route.equals("/api/frame/spotify/play") || route.equals("/api/frame/spotify/control");
        if (!known) { sendErr(r, out, 404, "Not found"); return; }
        if (!sameOrigin(r)) { sendErr(r, out, 403, "Open the frame app to use its controls"); return; }
        JSONObject p;
        try { p = jsonBody(r); }
        catch (Exception e) { sendErr(r, out, 400, "Expected a JSON object"); return; }
        try {
            if (route.equals("/api/hv/timer")) {
                String action = p.optString("action");
                if (action.equals("start")) sendJson(r, out, 200, startTimer(p.optString("label"), p.optInt("seconds", 0)));
                else if (action.equals("cancel")) sendJson(r, out, 200, cancelTimer(p.optString("id")));
                else sendErr(r, out, 400, "Unknown timer action");
            } else if (route.equals("/api/hv/command")) {
                sendJson(r, out, 200, sendCommand(p));
            } else if (route.equals("/api/meals/plan")) {
                Object id = p.has("id") && !p.isNull("id") ? p.optString("id") : null;
                sendJson(r, out, 200, setDay(p.optString("date"), (String) id));
            } else if (route.equals("/api/meals/shopping")) {
                JSONObject res;
                if (p.has("add")) res = addItem(p.optString("add"));
                else if (p.has("remove")) res = removeItem(p.optString("remove"));
                else res = checkItem(p.optString("key", null), p.optBoolean("checked", true),
                        p.optBoolean("clear_checked", false));
                JSONObject merged = ok();
                java.util.Iterator<String> it = res.keys();
                while (it.hasNext()) { String k = it.next(); merged.put(k, res.get(k)); }
                sendJson(r, out, 200, merged);
            } else if (route.equals("/api/frame/music")) {
                sendErr(r, out, 400, "Sonos is not set up in the built-in server");
            } else { // spotify play/control
                sendErr(r, out, 503, "Spotify is not signed in");
            }
        } catch (IllegalArgumentException e) {
            sendErr(r, out, 400, e.getMessage());
        } catch (MealsDown e) {
            sendErr(r, out, 503, e.getMessage());
        } catch (Exception e) {
            sendErr(r, out, 503, "The service did not respond. Try again.");
        }
    }

    private static JSONObject ok() throws JSONException {
        JSONObject d = new JSONObject();
        d.put("ok", true);
        return d;
    }

    private static String safeName(String name) {
        // one path segment only, no traversal
        if (name.contains("/") || name.contains("\\") || name.contains("..") || name.startsWith(".")) return ".not-served";
        return name;
    }

    private void serveFrame(Req r, OutputStream out, String route) throws IOException {
        String rel = route.substring(1); // frame/...
        if (rel.contains("..") || rel.contains("\\")) { sendErr(r, out, 404, "Not found"); return; }
        if (rel.endsWith("/")) rel += "index.html";
        else if (!rel.substring(rel.lastIndexOf('/') + 1).contains(".")) rel += "/index.html";
        serveAsset(r, out, rel, "no-cache");
    }

    private void serveAsset(Req r, OutputStream out, String assetPath, String cache) throws IOException {
        byte[] body;
        try {
            InputStream in = assets.open(assetPath);
            try { body = readAll(in); } finally { in.close(); }
        } catch (IOException e) {
            sendErr(r, out, 404, "Not found");
            return;
        }
        send(r, out, 200, mime(assetPath), body, cache, null);
    }

    private static String mime(String path) {
        String p = path.toLowerCase(Locale.US);
        if (p.endsWith(".html")) return "text/html; charset=utf-8";
        if (p.endsWith(".css")) return "text/css; charset=utf-8";
        if (p.endsWith(".js")) return "application/javascript; charset=utf-8";
        if (p.endsWith(".json")) return "application/json";
        if (p.endsWith(".jpg") || p.endsWith(".jpeg")) return "image/jpeg";
        if (p.endsWith(".png")) return "image/png";
        if (p.endsWith(".webp")) return "image/webp";
        if (p.endsWith(".gif")) return "image/gif";
        if (p.endsWith(".svg")) return "image/svg+xml";
        if (p.endsWith(".woff2")) return "font/woff2";
        if (p.endsWith(".mp4")) return "video/mp4";
        return "application/octet-stream";
    }

    private List<String> assetList(String dir) {
        try {
            String[] names = assets.list(dir);
            if (names == null) return Collections.emptyList();
            List<String> out = new ArrayList<String>(Arrays.asList(names));
            Collections.sort(out);
            return out;
        } catch (IOException e) { return Collections.emptyList(); }
    }

    private static boolean isImage(String name) {
        String n = name.toLowerCase(Locale.US);
        return n.endsWith(".jpg") || n.endsWith(".jpeg") || n.endsWith(".png") || n.endsWith(".webp");
    }

    // ------------------------------------------------------------------ defaults / config.js

    /* Default place for the device time zone (config.py defaults: New York, Fahrenheit).
     * China time zones get Shanghai + Celsius so a frame there shows sensible weather
     * with zero setup; the external Python server stays the place for exact config. */
    private static class Place { String name; double lat, lon; boolean celsius; }
    private Place place() {
        String tz = TimeZone.getDefault().getID();
        String country = Locale.getDefault().getCountry();
        Place p = new Place();
        if (tz.startsWith("Asia/Shanghai") || tz.startsWith("Asia/Chongqing") || tz.equals("Asia/Hong_Kong")
                || tz.equals("Asia/Taipei") || "CN".equals(country) || "HK".equals(country) || "TW".equals(country)) {
            p.name = "Shanghai"; p.lat = 31.2304; p.lon = 121.4737; p.celsius = true;
        } else if (tz.equals("America/Chicago")) {
            p.name = "Chicago"; p.lat = 41.8781; p.lon = -87.6298; p.celsius = false;
        } else if (tz.startsWith("Europe/")) {
            p.name = "London"; p.lat = 51.5074; p.lon = -0.1278; p.celsius = true;
        } else if (tz.startsWith("Asia/") || tz.startsWith("Australia/")) {
            p.name = "Home"; p.lat = 31.2304; p.lon = 121.4737; p.celsius = true;
        } else {
            p.name = "New York"; p.lat = 40.7128; p.lon = -74.0060; p.celsius = false;
        }
        return p;
    }

    private JSONObject publicConfig() throws JSONException {
        Place p = place();
        JSONObject d = new JSONObject();
        d.put("home_name", "Home");
        d.put("timezone", TimeZone.getDefault().getID());
        d.put("place", p.name);
        d.put("temp_unit", p.celsius ? "C" : "F");
        d.put("wind_unit", p.celsius ? "kmh" : "mph");
        d.put("sonos", false);
        d.put("spotify", false);
        JSONArray timers = new JSONArray();
        String[][] t = {{"Pasta", "600"}, {"Eggs", "420"}, {"Rice", "1080"}, {"Tea", "240"}};
        for (String[] x : t) {
            JSONObject o = new JSONObject();
            o.put("label", x[0]); o.put("seconds", Integer.parseInt(x[1]));
            timers.put(o);
        }
        d.put("timers", timers);
        d.put("calendars", new JSONArray());
        return d;
    }

    // ------------------------------------------------------------------ /api/frame (weather)

    private JSONObject fetchJson(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(15000);
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Accept", "application/json");
        try {
            int code = c.getResponseCode();
            InputStream in = code >= 200 && code < 300 ? c.getInputStream() : c.getErrorStream();
            String text = in == null ? "" : new String(readAll(in), "UTF-8");
            if (code < 200 || code >= 300) throw new IOException("HTTP " + code);
            return new JSONObject(text.isEmpty() ? "{}" : text);
        } finally { c.disconnect(); }
    }

    private JSONObject frameDoc() throws JSONException {
        TimeZone tz = TimeZone.getDefault();
        SimpleDateFormat dayFmt = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        dayFmt.setTimeZone(tz);
        SimpleDateFormat isoFmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US);
        isoFmt.setTimeZone(tz);
        Date now = new Date();
        JSONObject doc = ok();
        doc.put("date", dayFmt.format(now));
        doc.put("collected_at", isoFmt.format(now));

        JSONObject weather = null; long at = 0;
        synchronized (this) { weather = weatherCache; at = weatherAt; }
        if (weather == null || System.currentTimeMillis() - at > 600000) {
            try {
                weather = shapeWeather(fetchJson(weatherUrl()), tz);
                synchronized (this) { weatherCache = weather; weatherAt = System.currentTimeMillis(); }
                at = System.currentTimeMillis();
            } catch (Exception e) {
                if (weather == null) doc.put("warnings",
                        new JSONArray().put("Weather is unavailable; check the internet connection"));
                else doc.put("warnings", new JSONArray().put("Weather is unavailable; showing the last forecast"));
            }
        }
        doc.put("weather", weather == null ? JSONObject.NULL : weather);
        doc.put("weather_at", at == 0 ? JSONObject.NULL : at / 1000.0);

        JSONObject aqi;
        synchronized (this) { aqi = aqiCache; }
        if (aqi == null || System.currentTimeMillis() - aqiAt > 1800000) {
            try {
                JSONObject cur = fetchJson(aqiUrl()).optJSONObject("current");
                if (cur != null && !cur.isNull("us_aqi")) {
                    double v = cur.optDouble("us_aqi");
                    aqi = new JSONObject();
                    aqi.put("us_aqi", v);
                    aqi.put("band", aqiBand(v));
                } else aqi = null;
                synchronized (this) { aqiCache = aqi; aqiAt = System.currentTimeMillis(); }
            } catch (Exception ignored) { /* keep last copy */ }
        }
        doc.put("aqi", aqi == null ? JSONObject.NULL : aqi);
        doc.put("calendar_events", new JSONArray());
        doc.put("calendars", new JSONArray());
        doc.put("sources", new JSONObject());
        doc.put("stale", at == 0 || System.currentTimeMillis() - at > 1800000);
        return doc;
    }

    private String weatherUrl() throws Exception {
        Place p = place();
        return "https://api.open-meteo.com/v1/forecast?latitude=" + p.lat + "&longitude=" + p.lon
                + "&timezone=" + URLEncoder.encode(TimeZone.getDefault().getID(), "UTF-8")
                + "&temperature_unit=" + (p.celsius ? "celsius" : "fahrenheit")
                + "&wind_speed_unit=" + (p.celsius ? "kmh" : "mph")
                + "&current=temperature_2m,apparent_temperature,weather_code,is_day,wind_speed_10m"
                + "&hourly=temperature_2m,weather_code,precipitation_probability,is_day"
                + "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max,sunrise,sunset"
                + "&forecast_days=7";
    }

    private String aqiUrl() throws Exception {
        Place p = place();
        return "https://air-quality-api.open-meteo.com/v1/air-quality?latitude=" + p.lat + "&longitude=" + p.lon
                + "&current=us_aqi&timezone=" + URLEncoder.encode(TimeZone.getDefault().getID(), "UTF-8");
    }

    private static String aqiBand(double v) {
        if (v <= 50) return "good";
        if (v <= 100) return "moderate";
        if (v <= 150) return "unhealthy for sensitive groups";
        if (v <= 200) return "unhealthy";
        if (v <= 300) return "very unhealthy";
        return "hazardous";
    }

    /* Same shape as weather_api.shape_weather (the _f names are kept; values are in the configured unit). */
    private JSONObject shapeWeather(JSONObject d, TimeZone tz) throws JSONException {
        JSONObject cur = d.getJSONObject("current");
        JSONObject hr = d.getJSONObject("hourly");
        JSONObject day = d.getJSONObject("daily");
        JSONArray times = hr.getJSONArray("time");
        SimpleDateFormat hourFmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:00", Locale.US);
        hourFmt.setTimeZone(tz);
        String thisHour = hourFmt.format(new Date());
        int start = 0;
        for (int i = 0; i < times.length(); i++) if (thisHour.equals(times.optString(i))) { start = i; break; }

        JSONObject w = new JSONObject();
        w.put("temp_f", cur.opt("temperature_2m"));
        w.put("temp_source", "open-meteo");
        w.put("feels_f", cur.opt("apparent_temperature"));
        w.put("code", cur.opt("weather_code"));
        w.put("is_day", cur.opt("is_day"));
        w.put("wind_mph", cur.opt("wind_speed_10m"));
        w.put("hi_f", day.getJSONArray("temperature_2m_max").opt(0));
        w.put("lo_f", day.getJSONArray("temperature_2m_min").opt(0));
        w.put("precip_pct", numOr0(day.getJSONArray("precipitation_probability_max").opt(0)));
        w.put("sunrise", day.getJSONArray("sunrise").opt(0));
        w.put("sunset", day.getJSONArray("sunset").opt(0));
        JSONArray sunrises = day.getJSONArray("sunrise");
        w.put("next_sunrise", sunrises.length() > 1 ? sunrises.opt(1) : JSONObject.NULL);
        w.put("hourly", hours(hr, start, 7));
        w.put("hours24", hours(hr, start, 24));
        JSONArray days = new JSONArray();
        JSONArray dtime = day.getJSONArray("time");
        for (int i = 0; i < dtime.length(); i++) {
            JSONObject o = new JSONObject();
            o.put("date", dtime.opt(i));
            o.put("code", day.getJSONArray("weather_code").opt(i));
            o.put("hi_f", day.getJSONArray("temperature_2m_max").opt(i));
            o.put("lo_f", day.getJSONArray("temperature_2m_min").opt(i));
            o.put("precip_pct", numOr0(day.getJSONArray("precipitation_probability_max").opt(i)));
            days.put(o);
        }
        w.put("days", days);
        return w;
    }

    private JSONArray hours(JSONObject hr, int start, int count) throws JSONException {
        JSONArray times = hr.getJSONArray("time");
        JSONArray out = new JSONArray();
        for (int i = start; i < Math.min(start + count, times.length()); i++) {
            JSONObject o = new JSONObject();
            o.put("t", times.opt(i));
            o.put("temp_f", hr.getJSONArray("temperature_2m").opt(i));
            o.put("code", hr.getJSONArray("weather_code").opt(i));
            o.put("is_day", hr.getJSONArray("is_day").opt(i));
            o.put("precip_pct", numOr0(hr.getJSONArray("precipitation_probability").opt(i)));
            out.put(o);
        }
        return out;
    }

    private static Object numOr0(Object v) {
        return (v == null || v == JSONObject.NULL) ? Integer.valueOf(0) : v;
    }

    // ------------------------------------------------------------------ persisted JSON files

    private JSONObject loadFile(String name, JSONObject fallback) {
        try {
            File f = new File(ctx.getFilesDir(), name);
            if (f.isFile()) {
                InputStream in = new FileInputStream(f);
                try { return new JSONObject(new String(readAll(in), "UTF-8")); }
                finally { in.close(); }
            }
        } catch (Exception ignored) {}
        return fallback;
    }

    private void saveFile(String name, JSONObject doc) {
        try {
            File tmp = new File(ctx.getFilesDir(), name + ".tmp");
            FileOutputStream out = new FileOutputStream(tmp);
            try { out.write(doc.toString().getBytes("UTF-8")); } finally { out.close(); }
            tmp.renameTo(new File(ctx.getFilesDir(), name));
        } catch (Exception ignored) {}
    }

    // ------------------------------------------------------------------ /api/hv/* (state, timers)

    private JSONObject hv() throws JSONException {
        if (hvState == null) {
            hvState = loadFile("hv_state.json", new JSONObject());
            if (!hvState.has("timers")) hvState.put("timers", new JSONArray());
            if (!hvState.has("command")) hvState.put("command", JSONObject.NULL);
            if (!hvState.has("seq")) hvState.put("seq", 0);
        }
        // keep a finished timer a minute so it can ring (hv_api._load)
        double now = System.currentTimeMillis() / 1000.0;
        JSONArray timers = hvState.getJSONArray("timers");
        JSONArray kept = new JSONArray();
        for (int i = 0; i < timers.length(); i++) {
            JSONObject t = timers.optJSONObject(i);
            if (t != null && t.optDouble("ends") > now - 60) kept.put(t);
        }
        hvState.put("timers", kept);
        return hvState;
    }

    private JSONObject stateDoc() throws JSONException {
        synchronized (stateLock) {
            JSONObject d = hv();
            JSONObject out = ok();
            out.put("now", Math.round(System.currentTimeMillis() / 100.0) / 10.0);
            out.put("timers", d.getJSONArray("timers"));
            out.put("command", d.opt("command"));
            return out;
        }
    }

    private JSONObject startTimer(String label, int seconds) throws JSONException {
        label = label == null ? "" : label.trim();
        if (label.length() > 24) label = label.substring(0, 24);
        if (label.isEmpty()) label = "Timer";
        if (seconds < 5 || seconds > 6 * 3600)
            throw new IllegalArgumentException("Timer length must be between 5 seconds and 6 hours");
        synchronized (stateLock) {
            JSONObject d = hv();
            JSONArray timers = d.getJSONArray("timers");
            if (timers.length() >= 6) throw new IllegalArgumentException("Six timers are already running");
            JSONObject t = new JSONObject();
            t.put("id", UUID.randomUUID().toString().replace("-", "").substring(0, 8));
            t.put("label", label);
            t.put("total", seconds);
            t.put("ends", Math.round((System.currentTimeMillis() / 1000.0 + seconds) * 10) / 10.0);
            timers.put(t);
            saveFile("hv_state.json", d);
            JSONObject out = ok();
            out.put("timer", t);
            return out;
        }
    }

    private JSONObject cancelTimer(String id) throws JSONException {
        synchronized (stateLock) {
            JSONObject d = hv();
            JSONArray timers = d.getJSONArray("timers");
            JSONArray kept = new JSONArray();
            for (int i = 0; i < timers.length(); i++) {
                JSONObject t = timers.optJSONObject(i);
                if (t != null && !t.optString("id").equals(id)) kept.put(t);
            }
            int removed = timers.length() - kept.length();
            d.put("timers", kept);
            saveFile("hv_state.json", d);
            JSONObject out = ok();
            out.put("removed", removed);
            return out;
        }
    }

    private JSONObject sendCommand(JSONObject p) throws JSONException {
        String screen = p.optString("screen");
        boolean known = false;
        for (String s : SCREENS) if (s.equals(screen)) known = true;
        if (!"open".equals(p.optString("action")) || !known)
            throw new IllegalArgumentException("Unknown command");
        synchronized (stateLock) {
            JSONObject d = hv();
            int seq = d.optInt("seq") + 1;
            d.put("seq", seq);
            JSONObject cmd = new JSONObject();
            cmd.put("seq", seq);
            cmd.put("action", "open");
            cmd.put("screen", screen);
            cmd.put("at", Math.round(System.currentTimeMillis() / 100.0) / 10.0);
            d.put("command", cmd);
            saveFile("hv_state.json", d);
            JSONObject out = ok();
            out.put("command", cmd);
            return out;
        }
    }

    private JSONObject wallpapersDoc() throws JSONException {
        JSONArray walls = new JSONArray();
        for (String name : assetList("wallpapers")) {
            if (!isImage(name) || name.startsWith(".")) continue;
            JSONObject w = new JSONObject();
            w.put("id", name);
            String stem = name.substring(0, name.lastIndexOf('.')).replace('-', ' ').replace('_', ' ');
            w.put("name", stem);
            w.put("url", "/frame/hv/wallpapers/" + name);
            walls.put(w);
        }
        JSONObject out = ok();
        out.put("wallpapers", walls);
        return out;
    }

    // ------------------------------------------------------------------ photos (bundled samples)

    private List<String> photoNames() {
        List<String> out = new ArrayList<String>();
        for (String name : assetList("samples/photos"))
            if (isImage(name) && !name.startsWith(".")) out.add(name);
        return out;
    }

    private String photoNameForId(String id) {
        for (String name : photoNames())
            if (sha1Hex(name).substring(0, 32).equals(id)) return name;
        return null;
    }

    private JSONObject photosDoc() throws JSONException {
        JSONArray items = new JSONArray();
        List<String> names = photoNames();
        for (int i = 0; i < names.size(); i++) {
            String name = names.get(i);
            String id = sha1Hex(name).substring(0, 32);
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("kind", "photo");
            o.put("url", "/api/frame/photo/" + id + ".jpg");
            int[] wh = imageSize("samples/photos/" + name);
            o.put("w", wh[0] > 0 ? Integer.valueOf(wh[0]) : JSONObject.NULL);
            o.put("h", wh[1] > 0 ? Integer.valueOf(wh[1]) : JSONObject.NULL);
            o.put("t", names.size() - i); // stable order, newest first like photos_doc
            items.put(o);
        }
        JSONObject out = ok();
        out.put("photos", items);
        out.put("media", items);
        out.put("folder", "samples/photos (built into the app)");
        return out;
    }

    private int[] imageSize(String assetPath) {
        try {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inJustDecodeBounds = true;
            InputStream in = assets.open(assetPath);
            try { BitmapFactory.decodeStream(in, null, opts); } finally { in.close(); }
            return new int[]{opts.outWidth, opts.outHeight};
        } catch (Exception e) { return new int[]{0, 0}; }
    }

    // ------------------------------------------------------------------ Spotify (not configured)

    private void spotifyGet(Req r, OutputStream out, String route) throws Exception {
        String name = route.substring("/api/frame/spotify/".length());
        if (name.endsWith("/")) name = name.substring(0, name.length() - 1);
        JSONObject d = ok();
        if (name.equals("status")) {
            d.put("signed_in", false);
        } else if (name.equals("devices")) {
            d.put("devices", new JSONArray());
        } else if (name.equals("player")) {
            JSONObject player = new JSONObject();
            player.put("playing", false);
            d.put("player", player);
        } else if (name.equals("search")) {
            d.put("results", new JSONObject());
        } else if (name.equals("playlists") || name.equals("albums") || name.equals("tracks")
                || name.equals("recent") || name.equals("top") || name.equals("artists")) {
            d.put("items", new JSONArray());
        } else if (name.equals("artist") || name.equals("playlist") || name.equals("album")) {
            d.put(name, JSONObject.NULL);
        } else {
            sendErr(r, out, 404, "Not found");
            return;
        }
        sendJson(r, out, 200, d);
    }

    // ------------------------------------------------------------------ /api/meals/* (TheMealDB)

    private static class MealsDown extends Exception {
        MealsDown() { super("TheMealDB did not answer. Check the internet connection."); }
    }

    private JSONObject mealApi(String endpointAndQuery, long ttlMs) throws MealsDown {
        synchronized (mealCache) {
            Object[] hit = mealCache.get(endpointAndQuery);
            if (hit != null && ttlMs > 0 && System.currentTimeMillis() - (Long) hit[0] < ttlMs)
                return (JSONObject) hit[1];
        }
        JSONObject data;
        try {
            data = fetchJson("https://www.themealdb.com/api/json/v1/1/" + endpointAndQuery);
        } catch (Exception e) {
            synchronized (mealCache) {
                Object[] hit = mealCache.get(endpointAndQuery);
                if (hit != null) return (JSONObject) hit[1]; // stale beats nothing
            }
            throw new MealsDown();
        }
        if (ttlMs > 0) synchronized (mealCache) {
            mealCache.put(endpointAndQuery, new Object[]{System.currentTimeMillis(), data});
        }
        return data;
    }

    private static JSONArray mealsOf(JSONObject data) {
        JSONArray m = data == null ? null : data.optJSONArray("meals");
        return m == null ? new JSONArray() : m;
    }

    private static JSONObject brief(JSONObject m) throws JSONException {
        JSONObject o = new JSONObject();
        o.put("id", m.optString("idMeal"));
        o.put("name", m.optString("strMeal").trim());
        o.put("thumb", m.optString("strMealThumb"));
        o.put("category", m.optString("strCategory"));
        String area = m.optString("strArea");
        o.put("area", area.isEmpty() ? m.optString("strCountry") : area);
        return o;
    }

    private static JSONArray briefs(JSONArray meals) throws JSONException {
        JSONArray out = new JSONArray();
        for (int i = 0; i < meals.length(); i++) {
            JSONObject m = meals.optJSONObject(i);
            if (m != null) out.put(brief(m));
        }
        return out;
    }

    private static List<String> steps(String text) {
        List<String> out = new ArrayList<String>();
        if (text == null) return out;
        String norm = text.replace("\r\n", "\n").replace("\r", "\n");
        for (String part : norm.split("\\n\\s*\\n|\\n(?=\\s*(?:step\\s*)?\\d+[.):]?\\s)")) {
            String p = part.trim()
                    .replaceFirst("(?i)^\\s*(?:step\\s*)?\\d+\\s*[.):]?\\s*(?=\\S)", "")
                    .replaceAll("\\s*\\n\\s*", " ").trim();
            if (!p.isEmpty() && !p.matches("(?i)(?:step\\s*)?\\d+")) out.add(p);
        }
        if (out.size() == 1 && out.get(0).length() > 420) {
            List<String> grouped = new ArrayList<String>();
            StringBuilder buf = new StringBuilder();
            for (String s : out.get(0).split("(?<=[.!?])\\s+(?=[A-Z])")) {
                if (buf.length() > 0) buf.append(' ');
                buf.append(s);
                if (buf.length() > 220) { grouped.add(buf.toString()); buf.setLength(0); }
            }
            if (buf.length() > 0) grouped.add(buf.toString());
            return grouped;
        }
        return out;
    }

    private static JSONObject recipeDoc(JSONObject m) throws JSONException {
        JSONObject r = brief(m);
        JSONArray ings = new JSONArray();
        for (int i = 1; i <= 20; i++) {
            String name = m.optString("strIngredient" + i).trim();
            if (!name.isEmpty()) {
                JSONObject g = new JSONObject();
                g.put("name", name);
                g.put("measure", m.optString("strMeasure" + i).trim());
                ings.put(g);
            }
        }
        r.put("ingredients", ings);
        JSONArray st = new JSONArray();
        for (String s : steps(m.optString("strInstructions"))) st.put(s);
        r.put("steps", st);
        JSONArray tags = new JSONArray();
        for (String t : m.optString("strTags").split(","))
            if (!t.trim().isEmpty()) tags.put(t.trim());
        r.put("tags", tags);
        r.put("youtube", m.optString("strYoutube"));
        r.put("source", m.optString("strSource"));
        return r;
    }

    private JSONObject recipe(String rid) throws Exception {
        if (rid == null || !rid.matches("\\d{1,8}"))
            throw new IllegalArgumentException("Unknown recipe");
        JSONArray ms = mealsOf(mealApi("lookup.php?i=" + rid, 30L * 86400000L));
        if (ms.length() == 0) throw new IllegalArgumentException("That recipe is not in TheMealDB any more");
        return recipeDoc(ms.getJSONObject(0));
    }

    private void mealsGet(Req r, OutputStream out, String route) throws Exception {
        try {
            JSONObject d;
            if (route.equals("/api/meals/plan")) {
                d = planDoc();
            } else if (route.equals("/api/meals/categories")) {
                d = ok();
                JSONArray cats = new JSONArray();
                JSONArray raw = mealApi("categories.php", 7L * 86400000L).optJSONArray("categories");
                if (raw != null) for (int i = 0; i < raw.length(); i++) {
                    JSONObject c = raw.optJSONObject(i);
                    if (c == null) continue;
                    JSONObject o = new JSONObject();
                    o.put("name", c.optString("strCategory"));
                    o.put("thumb", c.optString("strCategoryThumb"));
                    String about = c.optString("strCategoryDescription").split("\\. ")[0];
                    o.put("about", about.length() > 160 ? about.substring(0, 160) : about);
                    cats.put(o);
                }
                d.put("categories", cats);
                List<String> areas = new ArrayList<String>();
                JSONArray am = mealsOf(mealApi("list.php?a=list", 7L * 86400000L));
                for (int i = 0; i < am.length(); i++) {
                    String a = am.optJSONObject(i) == null ? "" : am.optJSONObject(i).optString("strArea");
                    if (!a.isEmpty()) areas.add(a);
                }
                Collections.sort(areas);
                d.put("areas", new JSONArray(areas));
            } else if (route.equals("/api/meals/search")) {
                String q = r.query.get("q");
                q = q == null ? "" : q.trim();
                if (q.length() > 60) q = q.substring(0, 60);
                d = ok();
                if (q.isEmpty()) {
                    d.put("results", new JSONArray());
                } else {
                    JSONArray found = mealsOf(mealApi("search.php?s=" + URLEncoder.encode(q, "UTF-8"), 7L * 86400000L));
                    if (found.length() == 0)
                        found = mealsOf(mealApi("filter.php?i=" + URLEncoder.encode(
                                q.toLowerCase(Locale.US).replace(" ", "_"), "UTF-8"), 7L * 86400000L));
                    d.put("results", briefs(found));
                }
            } else if (route.equals("/api/meals/browse")) {
                String category = r.query.get("category");
                String area = r.query.get("area");
                String ep;
                if (category != null && !category.isEmpty())
                    ep = "filter.php?c=" + URLEncoder.encode(category.substring(0, Math.min(40, category.length())), "UTF-8");
                else if (area != null && !area.isEmpty())
                    ep = "filter.php?a=" + URLEncoder.encode(area.substring(0, Math.min(40, area.length())), "UTF-8");
                else ep = "filter.php?c=Chicken";
                JSONArray results = briefs(mealsOf(mealApi(ep, 7L * 86400000L)));
                if (category != null && !category.isEmpty())
                    for (int i = 0; i < results.length(); i++) {
                        JSONObject o = results.getJSONObject(i);
                        if (o.optString("category").isEmpty()) o.put("category", category);
                    }
                d = ok();
                d.put("results", results);
            } else if (route.equals("/api/meals/random")) {
                d = ok();
                d.put("results", briefs(mealsOf(mealApi("random.php", 0))));
            } else if (route.equals("/api/meals/recipe")) {
                d = ok();
                d.put("recipe", recipe(r.query.get("id")));
            } else if (route.equals("/api/meals/shopping")) {
                String n = r.query.get("days");
                int days = 7;
                if (n != null && n.matches("\\d+")) days = Integer.parseInt(n);
                d = shoppingDoc(days);
            } else {
                sendErr(r, out, 404, "Not found");
                return;
            }
            sendJson(r, out, 200, d);
        } catch (IllegalArgumentException e) {
            sendErr(r, out, 404, e.getMessage());
        } catch (MealsDown e) {
            sendErr(r, out, 503, e.getMessage());
        }
    }

    // ---- meal plan + shopping list (meal_plan.json in filesDir)

    private JSONObject plan() throws JSONException {
        if (mealPlan == null) {
            mealPlan = loadFile("meal_plan.json", new JSONObject());
            if (!mealPlan.has("days")) mealPlan.put("days", new JSONObject());
            if (!mealPlan.has("checked")) mealPlan.put("checked", new JSONObject());
            if (!mealPlan.has("added")) mealPlan.put("added", new JSONObject());
        }
        return mealPlan;
    }

    private static String dateStr(Calendar c) {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        f.setTimeZone(TimeZone.getDefault());
        return f.format(c.getTime());
    }

    private JSONObject planDoc() throws JSONException {
        synchronized (stateLock) {
            JSONObject daysAll = plan().getJSONObject("days");
            Calendar today = Calendar.getInstance();
            Calendar from = (Calendar) today.clone(); from.add(Calendar.DAY_OF_YEAR, -14);
            Calendar to = (Calendar) today.clone(); to.add(Calendar.DAY_OF_YEAR, 42);
            JSONObject days = new JSONObject();
            java.util.Iterator<String> it = daysAll.keys();
            while (it.hasNext()) {
                String k = it.next();
                if (k.compareTo(dateStr(from)) >= 0 && k.compareTo(dateStr(to)) <= 0)
                    days.put(k, daysAll.get(k));
            }
            JSONArray week = new JSONArray();
            int planned = 0;
            for (int i = 0; i < 7; i++) {
                Calendar c = (Calendar) today.clone();
                c.add(Calendar.DAY_OF_YEAR, i);
                String ds = dateStr(c);
                JSONObject o = new JSONObject();
                o.put("date", ds);
                o.put("meal", days.has(ds) ? days.get(ds) : JSONObject.NULL);
                if (days.has(ds)) planned++;
                week.put(o);
            }
            Calendar tomorrow = (Calendar) today.clone();
            tomorrow.add(Calendar.DAY_OF_YEAR, 1);
            JSONObject out = ok();
            out.put("today", dateStr(today));
            out.put("tonight", days.has(dateStr(today)) ? days.get(dateStr(today)) : JSONObject.NULL);
            out.put("tomorrow", days.has(dateStr(tomorrow)) ? days.get(dateStr(tomorrow)) : JSONObject.NULL);
            out.put("week", week);
            out.put("days", days);
            out.put("planned_7", planned);
            return out;
        }
    }

    private JSONObject setDay(String day, String rid) throws Exception {
        if (day == null || !day.matches("\\d{4}-\\d{2}-\\d{2}"))
            throw new IllegalArgumentException("Pick a date");
        if (rid == null || rid.isEmpty()) {
            synchronized (stateLock) {
                plan().getJSONObject("days").remove(day);
                saveFile("meal_plan.json", mealPlan);
            }
            return planDoc();
        }
        JSONObject rec = recipe(rid); // may fetch; outside the lock
        JSONObject brief = new JSONObject();
        for (String k : new String[]{"id", "name", "thumb", "category", "area"}) brief.put(k, rec.opt(k));
        synchronized (stateLock) {
            plan().getJSONObject("days").put(day, brief);
            saveFile("meal_plan.json", mealPlan);
        }
        return planDoc();
    }

    private static String ingredientKey(String name) {
        String s = (name == null ? "" : name).trim().toLowerCase(Locale.US).replaceAll("\\s+", " ");
        String[] words = s.split(" ");
        if (words.length == 0) return s;
        String w = words[words.length - 1];
        if (w.length() > 4 && w.endsWith("ies")) w = w.substring(0, w.length() - 3) + "y";
        else if (w.length() > 4 && w.endsWith("oes")) w = w.substring(0, w.length() - 2);
        else if (w.length() > 3 && w.endsWith("s") && !w.endsWith("ss") && !w.endsWith("us") && !w.endsWith("is"))
            w = w.substring(0, w.length() - 1);
        words[words.length - 1] = w;
        StringBuilder sb = new StringBuilder();
        for (String x : words) { if (sb.length() > 0) sb.append(' '); sb.append(x); }
        return sb.toString();
    }

    private JSONObject shoppingDoc(int days) throws Exception {
        days = Math.max(1, Math.min(days, 21));
        Calendar today = Calendar.getInstance();
        Calendar end = (Calendar) today.clone();
        end.add(Calendar.DAY_OF_YEAR, days - 1);
        String startS = dateStr(today), endS = dateStr(end);

        List<String[]> planned = new ArrayList<String[]>(); // [date, id, name]
        JSONObject checked, added;
        synchronized (stateLock) {
            JSONObject p = plan();
            JSONObject daysObj = p.getJSONObject("days");
            List<String> keys = new ArrayList<String>();
            java.util.Iterator<String> it = daysObj.keys();
            while (it.hasNext()) keys.add(it.next());
            Collections.sort(keys);
            for (String k : keys) {
                if (k.compareTo(startS) >= 0 && k.compareTo(endS) <= 0) {
                    JSONObject m = daysObj.optJSONObject(k);
                    if (m != null) planned.add(new String[]{k, m.optString("id"), m.optString("name")});
                }
            }
            checked = new JSONObject(p.getJSONObject("checked").toString());
            added = new JSONObject(p.getJSONObject("added").toString());
        }

        Map<String, JSONObject> items = new LinkedHashMap<String, JSONObject>();
        Map<String, List<String>> amounts = new HashMap<String, List<String>>();
        Map<String, List<String>> itemMeals = new HashMap<String, List<String>>();
        JSONArray meals = new JSONArray();
        JSONArray missing = new JSONArray();
        for (String[] pm : planned) {
            JSONObject rec;
            try { rec = recipe(pm[1]); }
            catch (Exception e) { missing.put(pm[2].isEmpty() ? pm[1] : pm[2]); continue; }
            JSONObject meal = new JSONObject();
            meal.put("date", pm[0]); meal.put("id", rec.optString("id")); meal.put("name", rec.optString("name"));
            meals.put(meal);
            JSONArray ings = rec.optJSONArray("ingredients");
            if (ings == null) continue;
            for (int i = 0; i < ings.length(); i++) {
                JSONObject g = ings.optJSONObject(i);
                if (g == null) continue;
                String key = ingredientKey(g.optString("name"));
                if (!items.containsKey(key)) {
                    JSONObject item = new JSONObject();
                    String nm = g.optString("name").trim();
                    item.put("key", key);
                    item.put("name", nm.isEmpty() ? nm : Character.toUpperCase(nm.charAt(0)) + nm.substring(1));
                    items.put(key, item);
                    amounts.put(key, new ArrayList<String>());
                    itemMeals.put(key, new ArrayList<String>());
                }
                String measure = g.optString("measure").trim();
                if (!measure.isEmpty() && !amounts.get(key).contains(measure)) amounts.get(key).add(measure);
                if (!itemMeals.get(key).contains(rec.optString("name"))) itemMeals.get(key).add(rec.optString("name"));
            }
        }
        java.util.Iterator<String> ait = added.keys();
        while (ait.hasNext()) {
            String k = ait.next();
            if (!items.containsKey(k)) {
                JSONObject item = new JSONObject();
                item.put("key", k);
                item.put("name", added.optJSONObject(k) == null ? k : added.optJSONObject(k).optString("name", k));
                items.put(k, item);
                amounts.put(k, new ArrayList<String>());
                itemMeals.put(k, new ArrayList<String>());
            }
            items.get(k).put("added", true);
        }
        List<JSONObject> outItems = new ArrayList<JSONObject>();
        int left = 0;
        for (Map.Entry<String, JSONObject> e : items.entrySet()) {
            JSONObject item = e.getValue();
            StringBuilder amt = new StringBuilder();
            for (String a : amounts.get(e.getKey())) { if (amt.length() > 0) amt.append(" + "); amt.append(a); }
            item.put("amount", amt.toString());
            item.put("meals", new JSONArray(itemMeals.get(e.getKey())));
            if (!item.has("added")) item.put("added", false);
            boolean isChecked = checked.optBoolean(e.getKey(), false);
            item.put("checked", isChecked);
            if (!isChecked) left++;
            outItems.add(item);
        }
        Collections.sort(outItems, new java.util.Comparator<JSONObject>() {
            public int compare(JSONObject a, JSONObject b) {
                int c = Boolean.compare(a.optBoolean("checked"), b.optBoolean("checked"));
                return c != 0 ? c : a.optString("name").compareToIgnoreCase(b.optString("name"));
            }
        });
        JSONObject out = ok();
        out.put("start", startS);
        out.put("end", endS);
        out.put("meals", meals);
        out.put("items", new JSONArray(outItems));
        out.put("missing", missing);
        out.put("left", left);
        return out;
    }

    private JSONObject addItem(String name) throws JSONException {
        name = (name == null ? "" : name).trim().replaceAll("\\s+", " ");
        if (name.length() > 60) name = name.substring(0, 60);
        if (name.isEmpty()) throw new IllegalArgumentException("Type an item to add");
        String key = ingredientKey(name);
        synchronized (stateLock) {
            JSONObject added = plan().getJSONObject("added");
            if (!added.has(key) && added.length() >= 100)
                throw new IllegalArgumentException("The list is full: clear the checked items first");
            JSONObject o = new JSONObject();
            o.put("name", Character.toUpperCase(name.charAt(0)) + name.substring(1));
            added.put(key, o);
            plan().getJSONObject("checked").remove(key);
            saveFile("meal_plan.json", mealPlan);
        }
        JSONObject out = ok();
        out.put("key", key);
        return out;
    }

    private JSONObject removeItem(String key) throws JSONException {
        key = key == null ? "" : key.substring(0, Math.min(80, key.length()));
        synchronized (stateLock) {
            JSONObject added = plan().getJSONObject("added");
            if (!added.has(key)) throw new IllegalArgumentException("Only items added by hand can be removed");
            added.remove(key);
            plan().getJSONObject("checked").remove(key);
            saveFile("meal_plan.json", mealPlan);
        }
        return ok();
    }

    private JSONObject checkItem(String key, boolean isChecked, boolean clearChecked) throws JSONException {
        synchronized (stateLock) {
            JSONObject p = plan();
            if (clearChecked) {
                JSONObject added = p.getJSONObject("added");
                JSONObject checked = p.getJSONObject("checked");
                List<String> drop = new ArrayList<String>();
                java.util.Iterator<String> it = added.keys();
                while (it.hasNext()) { String k = it.next(); if (checked.optBoolean(k)) drop.add(k); }
                for (String k : drop) added.remove(k);
                p.put("checked", new JSONObject());
            } else {
                if (key == null || key.isEmpty()) throw new IllegalArgumentException("Unknown item");
                key = key.substring(0, Math.min(80, key.length()));
                if (isChecked) p.getJSONObject("checked").put(key, true);
                else p.getJSONObject("checked").remove(key);
            }
            saveFile("meal_plan.json", mealPlan);
        }
        return ok();
    }
}
