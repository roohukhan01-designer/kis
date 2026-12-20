package com.roohu.clouddrive;

import android.app.Activity;
import android.app.DownloadManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.database.Cursor;
import android.net.Uri;
import android.os.Environment;
import androidx.activity.result.ActivityResult;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

@CapacitorPlugin(name = "NativePlayer")
public class NativePlayerPlugin extends Plugin {

    @PluginMethod
    public void play(PluginCall call) {
        Intent i = new Intent(getContext(), PlayerActivity.class);
        i.putExtra("url", call.getString("url"));
        i.putExtra("token", call.getString("token"));
        i.putExtra("cookie", call.getString("cookie"));
        i.putExtra("ua", call.getString("ua"));
        i.putExtra("referer", call.getString("referer"));
        i.putExtra("title", call.getString("title", ""));
        getActivity().startActivity(i);
        call.resolve();
    }

    static long enqueue(Context ctx, String url, String name, String token, String cookie, String ua, String ref) {
        // TeraBox (login cookie): many connections at once. Everything else (Drive): Android downloader.
        if (cookie != null && !cookie.isEmpty()) return FastDl.start(ctx, url, name, cookie, ua, ref);
        return enqueueDm(ctx, url, name, token, cookie, ua, ref);
    }

    static long enqueueDm(Context ctx, String url, String name, String token, String cookie, String ua, String ref) {
        if (name == null || name.isEmpty()) name = "video_" + System.currentTimeMillis();
        name = name.replaceAll("[\\\\/:*?\"<>|]", "_");
        DownloadManager.Request r = new DownloadManager.Request(Uri.parse(url));
        if (token != null && !token.isEmpty()) r.addRequestHeader("Authorization", "Bearer " + token);
        if (cookie != null && !cookie.isEmpty()) r.addRequestHeader("Cookie", cookie);
        if (ua != null && !ua.isEmpty()) r.addRequestHeader("User-Agent", ua);
        if (ref != null && !ref.isEmpty()) r.addRequestHeader("Referer", ref);
        r.setTitle(name);
        r.setDescription("Roohu Cloud Player");
        r.setAllowedOverMetered(true);
        r.setAllowedOverRoaming(true);
        r.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
        r.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name);
        DownloadManager dm = (DownloadManager) ctx.getSystemService(Context.DOWNLOAD_SERVICE);
        return dm.enqueue(r);
    }

    @PluginMethod
    public void download(PluginCall call) {
        try {
            if (Build.VERSION.SDK_INT >= 33 && getContext().checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
                getActivity().requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 4242);
            }
            long id = enqueue(getContext(), call.getString("url"), call.getString("name", "file"),
                    call.getString("token"), call.getString("cookie"), call.getString("ua"), call.getString("referer"));
            JSObject o = new JSObject();
            o.put("id", id);
            call.resolve(o);
        } catch (Exception e) {
            call.reject(String.valueOf(e.getMessage()));
        }
    }

    @PluginMethod
    public void listDownloads(PluginCall call) {
        Cursor c = null;
        try {
            DownloadManager dm = (DownloadManager) getContext().getSystemService(Context.DOWNLOAD_SERVICE);
            JSArray arr = new JSArray();
            for (FastDl.Task t : FastDl.snapshot(getContext())) {
                JSObject o = new JSObject();
                o.put("id", t.id);
                o.put("title", t.name);
                o.put("status", t.status);
                o.put("done", t.status == FastDl.ST_OK ? t.total : t.done.get());
                o.put("total", t.total);
                o.put("speed", t.speed);
                if (t.error != null && !t.error.isEmpty()) o.put("error", t.error);
                if (t.status == FastDl.ST_OK && t.uri != null && !t.uri.isEmpty()) o.put("uri", t.uri);
                arr.put(o);
            }
            c = dm.query(new DownloadManager.Query());
            while (c != null && c.moveToNext()) {
                long id = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_ID));
                int st = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
                JSObject o = new JSObject();
                o.put("id", id);
                o.put("title", c.getString(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TITLE)));
                o.put("status", st);
                o.put("done", c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)));
                o.put("total", c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)));
                if (st == DownloadManager.STATUS_SUCCESSFUL) {
                    Uri u = dm.getUriForDownloadedFile(id);
                    if (u != null) o.put("uri", u.toString());
                }
                arr.put(o);
            }
            JSObject res = new JSObject();
            res.put("items", arr);
            call.resolve(res);
        } catch (Exception e) {
            call.reject(String.valueOf(e.getMessage()));
        } finally {
            if (c != null) c.close();
        }
    }

    @PluginMethod
    public void removeDownload(PluginCall call) {
        try {
            long id = call.getData().optLong("id", -1);
            if (FastDl.remove(getContext(), id)) {
                call.resolve();
                return;
            }
            DownloadManager dm = (DownloadManager) getContext().getSystemService(Context.DOWNLOAD_SERVICE);
            dm.remove(id);
            call.resolve();
        } catch (Exception e) {
            call.reject(String.valueOf(e.getMessage()));
        }
    }

    @PluginMethod
    public void httpGet(final PluginCall call) {
        new Thread(new Runnable() {
            public void run() {
                try {
                    HttpURLConnection c = (HttpURLConnection) new URL(call.getString("url")).openConnection();
                    c.setRequestProperty("Cookie", call.getString("cookie", ""));
                    c.setRequestProperty("User-Agent", call.getString("ua", "Mozilla/5.0"));
                    c.setRequestProperty("Referer", "https://www.terabox.com/");
                    c.setConnectTimeout(20000);
                    c.setReadTimeout(30000);
                    InputStream in = c.getInputStream();
                    ByteArrayOutputStream o = new ByteArrayOutputStream();
                    byte[] b = new byte[8192];
                    int n;
                    while ((n = in.read(b)) > 0) o.write(b, 0, n);
                    JSObject res = new JSObject();
                    res.put("body", o.toString("UTF-8"));
                    call.resolve(res);
                } catch (Exception e) {
                    call.reject(String.valueOf(e.getMessage()));
                }
            }
        }).start();
    }

    @PluginMethod
    public void pickVideo(PluginCall call) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("video/*");
        startActivityForResult(call, i, "pickDone");
    }

    @ActivityCallback
    private void pickDone(PluginCall call, ActivityResult r) {
        if (call == null) return;
        Intent d = r.getData();
        if (r.getResultCode() != Activity.RESULT_OK || d == null || d.getData() == null) {
            call.resolve();
            return;
        }
        Intent i = new Intent(getContext(), PlayerActivity.class);
        i.putExtra("url", d.getData().toString());
        i.putExtra("title", "Video");
        getActivity().startActivity(i);
        call.resolve();
    }

    @PluginMethod
    public void teraLogin(PluginCall call) {
        startActivityForResult(call, new Intent(getContext(), TeraLoginActivity.class), "teraDone");
    }

    @ActivityCallback
    private void teraDone(PluginCall call, ActivityResult r) {
        if (call == null) return;
        JSObject o = new JSObject();
        if (r.getResultCode() == Activity.RESULT_OK) {
            SharedPreferences sp = getContext().getSharedPreferences("tera", Context.MODE_PRIVATE);
            o.put("url", sp.getString("url", ""));
            o.put("cookie", sp.getString("cookie", ""));
            o.put("ua", sp.getString("ua", ""));
        }
        call.resolve(o);
    }
}
