package com.roohu.clouddrive;

import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.system.Os;
import android.webkit.MimeTypeMap;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Multi-connection downloader. TeraBox limits the speed of every single connection,
 * so the file is cut into chunks and many connections fetch different chunks at once
 * (HTTP Range). If the server does not support Range it falls back to one stream.
 */
public class FastDl {
    static final int CONNECTIONS = 8;
    static final long CHUNK = 4L * 1024 * 1024;
    static final int ST_WAIT = 1, ST_RUN = 2, ST_OK = 8, ST_FAIL = 16;

    static class Task {
        long id;
        String name, url, cookie, ua, ref;
        volatile String finalUrl;
        String uri = "";
        String error = "";
        volatile long total = 0;
        final AtomicLong done = new AtomicLong();
        volatile int status = ST_WAIT;
        volatile boolean cancel = false;
        volatile boolean abort = false;
        long lastDone = 0, lastTime = 0;
        volatile long speed = 0;
        Uri mediaUri;
        File file;
        ParcelFileDescriptor pfd;
        FileChannel ch;
    }

    static class Fatal extends RuntimeException {
        Fatal(String m) { super(m); }
    }

    static class HttpCode extends IOException {
        final int code;
        HttpCode(int c) { super("HTTP " + c); code = c; }
    }

    private static final List<Task> tasks = new ArrayList<Task>();
    private static boolean loaded = false;
    private static final ExecutorService runner = Executors.newCachedThreadPool();

    /* ---------------- public API ---------------- */

    static long start(final Context app, String url, String name, String cookie, String ua, String ref) {
        final Context ctx = app.getApplicationContext();
        load(ctx);
        if (name == null || name.isEmpty()) name = "video_" + System.currentTimeMillis();
        name = name.replaceAll("[\\\\/:*?\"<>|]", "_");
        final Task t = new Task();
        t.id = System.currentTimeMillis();
        t.name = name;
        t.url = url;
        t.cookie = cookie;
        t.ua = (ua == null || ua.isEmpty()) ? "Mozilla/5.0" : ua;
        t.ref = ref;
        synchronized (tasks) {
            while (find(t.id) != null) t.id++;
            tasks.add(0, t);
        }
        DownloadService.start(ctx);
        runner.submit(new Runnable() {
            public void run() { runTask(ctx, t); }
        });
        return t.id;
    }

    static List<Task> snapshot(Context ctx) {
        load(ctx);
        synchronized (tasks) {
            for (Task t : tasks) updateSpeed(t);
            return new ArrayList<Task>(tasks);
        }
    }

    static int activeCount() {
        int n = 0;
        synchronized (tasks) {
            for (Task t : tasks) if (t.status == ST_WAIT || t.status == ST_RUN) n++;
        }
        return n;
    }

    static long activeSpeed() {
        long s = 0;
        synchronized (tasks) {
            for (Task t : tasks) if (t.status == ST_RUN) { updateSpeed(t); s += t.speed; }
        }
        return s;
    }

    /** Returns the first running task (for the notification text), or null. */
    static Task firstActive() {
        synchronized (tasks) {
            for (Task t : tasks) if (t.status == ST_WAIT || t.status == ST_RUN) return t;
        }
        return null;
    }

    static boolean has(long id) {
        synchronized (tasks) { return find(id) != null; }
    }

    static boolean remove(Context ctx, long id) {
        Task t;
        synchronized (tasks) {
            t = find(id);
            if (t == null) return false;
            tasks.remove(t);
        }
        t.cancel = true;
        // a finished file is deleted too (the app asks the user first); a running one cleans itself up
        if (t.status == ST_OK) deleteOutput(ctx, t);
        save(ctx);
        return true;
    }

    /* ---------------- engine ---------------- */

    private static Task find(long id) {
        for (Task t : tasks) if (t.id == id) return t;
        return null;
    }

    private static void updateSpeed(Task t) {
        long now = System.currentTimeMillis();
        if (t.status != ST_RUN) { t.speed = 0; return; }
        if (t.lastTime == 0) { t.lastTime = now; t.lastDone = t.done.get(); return; }
        long dt = now - t.lastTime;
        if (dt >= 1000) {
            long d = t.done.get();
            t.speed = Math.max(0, (d - t.lastDone) * 1000 / dt);
            t.lastDone = d;
            t.lastTime = now;
        }
    }

    private static void runTask(Context ctx, Task t) {
        boolean started = false;
        try {
            t.status = ST_RUN;
            long[] info = probe(t);              // {total, rangeOk}
            t.total = info[0];
            boolean ranges = info[1] == 1 && t.total > 0;
            t.ch = openOut(ctx, t);
            started = true;
            if (t.total > 0) {
                try { Os.ftruncate(chFd(t), t.total); } catch (Throwable ignore) { }
            }
            if (ranges) parallel(t); else single(t);
            if (t.cancel) throw new Fatal("Cancelled");
            if (t.total > 0 && t.done.get() < t.total) throw new Fatal("Download incomplete");
            closeOut(t);
            finishOut(ctx, t);
            t.status = ST_OK;
            t.speed = 0;
            DownloadService.notifyDone(ctx, t.name, true, t.id);
        } catch (Throwable e) {
            closeOut(t);
            if (t.cancel) {
                deleteOutput(ctx, t);
                synchronized (tasks) { tasks.remove(t); }
            } else if (!started) {
                // could not even start: let the normal Android downloader try instead
                synchronized (tasks) { tasks.remove(t); }
                try {
                    NativePlayerPlugin.enqueueDm(ctx, t.url, t.name, null, t.cookie, t.ua, t.ref);
                } catch (Throwable e2) {
                    t.error = String.valueOf(e.getMessage());
                    t.status = ST_FAIL;
                    synchronized (tasks) { tasks.add(0, t); }
                    DownloadService.notifyDone(ctx, t.name, false, t.id);
                }
            } else {
                deleteOutput(ctx, t);
                t.error = String.valueOf(e.getMessage());
                t.status = ST_FAIL;
                t.speed = 0;
                DownloadService.notifyDone(ctx, t.name, false, t.id);
            }
        }
        save(ctx);
    }

    /** Asks for the first byte only. Learns file size and whether Range works. */
    private static long[] probe(Task t) throws Exception {
        HttpURLConnection c = null;
        try {
            c = open(t, t.url, 0, 0);
            int code = c.getResponseCode();
            String type = String.valueOf(c.getContentType()).toLowerCase(Locale.ROOT);
            if (code == 206) {
                String cr = c.getHeaderField("Content-Range");   // bytes 0-0/12345
                long total = -1;
                if (cr != null && cr.indexOf('/') > 0) {
                    try { total = Long.parseLong(cr.substring(cr.indexOf('/') + 1).trim()); } catch (Exception ignore) { }
                }
                return new long[]{total, total > 0 ? 1 : 0};
            }
            if (code == 200) {
                if (type.contains("json") || type.contains("html") || type.startsWith("text/")) {
                    throw new Fatal("TeraBox did not send the file: " + readSnippet(c));
                }
                return new long[]{c.getContentLengthLong(), 0};
            }
            if (code == 401 || code == 403) throw new Fatal("Link expired or access blocked (" + code + "). Log in to TeraBox again.");
            if (code == 404) throw new Fatal("File not found (404).");
            if (code == 416) return new long[]{-1, 0};
            throw new Fatal("Server error " + code);
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static String readSnippet(HttpURLConnection c) {
        try {
            InputStream in = c.getInputStream();
            byte[] b = new byte[300];
            int n = in.read(b);
            return n > 0 ? new String(b, 0, n, "UTF-8").replaceAll("\\s+", " ") : "empty reply";
        } catch (Exception e) {
            return "unreadable reply";
        }
    }

    private static void parallel(final Task t) throws Exception {
        final ConcurrentLinkedQueue<long[]> q = new ConcurrentLinkedQueue<long[]>();
        for (long s = 0; s < t.total; s += CHUNK) q.add(new long[]{s, Math.min(t.total - 1, s + CHUNK - 1)});
        int n = (int) Math.min(CONNECTIONS, q.size());
        final Throwable[] err = new Throwable[1];
        Thread[] w = new Thread[n];
        for (int i = 0; i < n; i++) {
            w[i] = new Thread(new Runnable() {
                public void run() {
                    try {
                        long[] r;
                        while (err[0] == null && !t.cancel && (r = q.poll()) != null) {
                            fetchRange(t, r[0], r[1]);
                        }
                    } catch (Throwable e) {
                        synchronized (err) { if (err[0] == null) err[0] = e; }
                        t.abort = true;
                    }
                }
            }, "fastdl-" + i);
            w[i].start();
        }
        for (Thread x : w) x.join();
        if (err[0] != null) {
            if (err[0] instanceof Exception) throw (Exception) err[0];
            throw new Exception(String.valueOf(err[0]));
        }
    }

    private static void fetchRange(Task t, long start, long end) throws Exception {
        long pos = start;
        int tries = 0;
        byte[] buf = new byte[65536];
        while (pos <= end && !t.cancel && !t.abort) {
            HttpURLConnection c = null;
            long before = pos;
            try {
                String from = t.finalUrl != null ? t.finalUrl : t.url;
                c = open(t, from, pos, end);
                int code = c.getResponseCode();
                if (code != 206) throw new HttpCode(code);
                if (t.finalUrl == null) t.finalUrl = lastUrl(c);
                InputStream in = c.getInputStream();
                int n;
                while (pos <= end && !t.cancel && !t.abort && (n = in.read(buf)) > 0) {
                    int len = (int) Math.min(n, end - pos + 1);
                    write(t.ch, ByteBuffer.wrap(buf, 0, len), pos);
                    pos += len;
                    t.done.addAndGet(len);
                }
                if (pos <= end && !t.cancel && !t.abort) throw new IOException("Connection closed early");
            } catch (HttpCode e) {
                if (t.cancel || t.abort) return;
                if ((e.code == 401 || e.code == 403 || e.code == 410) && t.finalUrl != null) {
                    t.finalUrl = null;            // CDN link went stale: start again from the TeraBox link
                } else if (e.code == 401 || e.code == 403) {
                    throw new Fatal("Link expired or access blocked (" + e.code + "). Log in to TeraBox again.");
                } else if (e.code == 404 || e.code == 416) {
                    throw new Fatal("Server refused the download (" + e.code + ").");
                }
                if (pos > before) tries = 0;
                if (++tries > 8) throw e;
                Thread.sleep(Math.min(8000, 700L * tries));
            } catch (IOException e) {
                if (t.cancel || t.abort) return;
                if (pos > before) tries = 0;
                if (++tries > 8) throw e;
                Thread.sleep(Math.min(8000, 500L * tries));
            } finally {
                if (c != null) c.disconnect();
            }
        }
    }

    /** One connection, used only when the server cannot do Range. Cannot resume. */
    private static void single(Task t) throws Exception {
        HttpURLConnection c = null;
        try {
            c = open(t, t.url, -1, -1);
            int code = c.getResponseCode();
            if (code != 200) throw new Fatal("Server error " + code);
            if (t.total <= 0) t.total = c.getContentLengthLong();
            InputStream in = c.getInputStream();
            byte[] buf = new byte[65536];
            long pos = 0;
            int n;
            while (!t.cancel && (n = in.read(buf)) > 0) {
                write(t.ch, ByteBuffer.wrap(buf, 0, n), pos);
                pos += n;
                t.done.addAndGet(n);
            }
            if (t.total <= 0) t.total = pos;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /* ---------------- http ---------------- */

    private static String hostOf(String u) {
        try { return new URL(u).getHost().toLowerCase(Locale.ROOT); } catch (Exception e) { return ""; }
    }

    private static String site(String host) {
        String[] p = host.split("\\.");
        return p.length >= 2 ? p[p.length - 2] + "." + p[p.length - 1] : host;
    }

    private static final ThreadLocal<String> LAST = new ThreadLocal<String>();

    private static String lastUrl(HttpURLConnection c) {
        String s = LAST.get();
        return s != null ? s : c.getURL().toString();
    }

    /** Opens a connection and follows redirects by hand so the login cookie only goes to TeraBox hosts. */
    private static HttpURLConnection open(Task t, String startUrl, long from, long to) throws IOException {
        String cur = startUrl;
        String home = site(hostOf(t.url));
        for (int hop = 0; hop < 8; hop++) {
            HttpURLConnection c = (HttpURLConnection) new URL(cur).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(20000);
            c.setReadTimeout(30000);
            c.setRequestProperty("User-Agent", t.ua);
            c.setRequestProperty("Accept-Encoding", "identity");
            c.setRequestProperty("Connection", "keep-alive");
            if (t.cookie != null && !t.cookie.isEmpty() && site(hostOf(cur)).equals(home)) {
                c.setRequestProperty("Cookie", t.cookie);
            }
            if (t.ref != null && !t.ref.isEmpty()) c.setRequestProperty("Referer", t.ref);
            if (from >= 0) c.setRequestProperty("Range", "bytes=" + from + "-" + (to >= 0 ? String.valueOf(to) : ""));
            int code = c.getResponseCode();
            if (code >= 300 && code < 400) {
                String loc = c.getHeaderField("Location");
                c.disconnect();
                if (loc == null) throw new IOException("Redirect without location");
                cur = new URL(new URL(cur), loc).toString();
                continue;
            }
            LAST.set(cur);
            return c;
        }
        throw new IOException("Too many redirects");
    }

    /* ---------------- file output ---------------- */

    private static void write(FileChannel ch, ByteBuffer b, long pos) throws IOException {
        while (b.hasRemaining()) pos += ch.write(b, pos);
    }

    private static java.io.FileDescriptor chFd(Task t) {
        try {
            if (t.pfd != null) return t.pfd.getFileDescriptor();
        } catch (Throwable ignore) { }
        return null;
    }

    private static String mime(String name) {
        int dot = name.lastIndexOf('.');
        String ext = dot >= 0 ? name.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
        String m = ext.isEmpty() ? null : MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
        if (m == null && ext.equals("mkv")) m = "video/x-matroska";
        return m != null ? m : "application/octet-stream";
    }

    private static FileChannel openOut(Context ctx, Task t) throws Exception {
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, t.name);
            v.put(MediaStore.MediaColumns.MIME_TYPE, mime(t.name));
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
            v.put(MediaStore.MediaColumns.IS_PENDING, 1);
            Uri u = ctx.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (u == null) throw new IOException("Cannot create the file in Downloads");
            t.mediaUri = u;
            t.pfd = ctx.getContentResolver().openFileDescriptor(u, "rw");
            if (t.pfd == null) throw new IOException("Cannot open the file for writing");
            return new FileOutputStream(t.pfd.getFileDescriptor()).getChannel();
        }
        File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("Cannot use the Downloads folder");
        File f = new File(dir, t.name);
        int i = 1;
        while (f.exists()) {
            int dot = t.name.lastIndexOf('.');
            String base = dot > 0 ? t.name.substring(0, dot) : t.name;
            String ext = dot > 0 ? t.name.substring(dot) : "";
            f = new File(dir, base + " (" + (i++) + ")" + ext);
        }
        t.file = f;
        return new RandomAccessFile(f, "rw").getChannel();
    }

    private static void closeOut(Task t) {
        try { if (t.ch != null) t.ch.close(); } catch (Throwable ignore) { }
        try { if (t.pfd != null) t.pfd.close(); } catch (Throwable ignore) { }
        t.ch = null;
        t.pfd = null;
    }

    private static void finishOut(Context ctx, Task t) {
        if (t.mediaUri != null) {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.IS_PENDING, 0);
            ctx.getContentResolver().update(t.mediaUri, v, null, null);
            t.uri = t.mediaUri.toString();
        } else if (t.file != null) {
            t.uri = Uri.fromFile(t.file).toString();
            MediaScannerConnection.scanFile(ctx, new String[]{t.file.getAbsolutePath()}, null, null);
        }
    }

    private static void deleteOutput(Context ctx, Task t) {
        try {
            if (t.mediaUri != null) ctx.getContentResolver().delete(t.mediaUri, null, null);
            else if (t.uri != null && t.uri.startsWith("content:")) ctx.getContentResolver().delete(Uri.parse(t.uri), null, null);
            else if (t.file != null) t.file.delete();
            else if (t.uri != null && t.uri.startsWith("file:")) new File(Uri.parse(t.uri).getPath()).delete();
        } catch (Throwable ignore) { }
    }

    /* ---------------- history ---------------- */

    private static void load(Context ctx) {
        synchronized (tasks) {
            if (loaded) return;
            loaded = true;
            try {
                SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences("fastdl", Context.MODE_PRIVATE);
                JSONArray a = new JSONArray(sp.getString("h", "[]"));
                for (int i = 0; i < a.length(); i++) {
                    JSONObject o = a.getJSONObject(i);
                    Task t = new Task();
                    t.id = o.getLong("id");
                    t.name = o.getString("name");
                    t.total = o.optLong("total", 0);
                    t.status = o.optInt("status", ST_FAIL);
                    t.uri = o.optString("uri", "");
                    t.error = o.optString("error", "");
                    if (t.status == ST_OK) t.done.set(t.total);
                    tasks.add(t);
                }
            } catch (Throwable ignore) { }
        }
    }

    private static void save(Context ctx) {
        try {
            JSONArray a = new JSONArray();
            synchronized (tasks) {
                for (Task t : tasks) {
                    if (t.status != ST_OK && t.status != ST_FAIL) continue;
                    JSONObject o = new JSONObject();
                    o.put("id", t.id);
                    o.put("name", t.name);
                    o.put("total", t.total);
                    o.put("status", t.status);
                    o.put("uri", t.uri);
                    o.put("error", t.error);
                    a.put(o);
                    if (a.length() >= 50) break;
                }
            }
            ctx.getApplicationContext().getSharedPreferences("fastdl", Context.MODE_PRIVATE)
                    .edit().putString("h", a.toString()).apply();
        } catch (Throwable ignore) { }
    }
}
