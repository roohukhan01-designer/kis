package com.roohu.clouddrive;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.ui.PlayerView;
import java.util.HashMap;
import java.util.Map;

public class PlayerActivity extends Activity {
    private ExoPlayer player;
    private PlayerView pv;
    private LinearLayout bar, errBox;
    private TextView errText;
    private String url, title, token, cookie, ua, referer;
    private long resumeAt = 0;

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        url = getIntent().getStringExtra("url");
        title = getIntent().getStringExtra("title");
        token = getIntent().getStringExtra("token");
        cookie = getIntent().getStringExtra("cookie");
        ua = getIntent().getStringExtra("ua");
        referer = getIntent().getStringExtra("referer");
        if (title == null || title.isEmpty()) title = "video";

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        pv = new PlayerView(this);
        root.addView(pv, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // top bar: Back, title, Download
        bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(0xAA000000);
        bar.setPadding(dp(8), dp(6), dp(8), dp(6));
        Button back = new Button(this);
        back.setText("\u2190 Back");
        back.setAllCaps(false);
        back.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { finish(); }
        });
        TextView tv = new TextView(this);
        tv.setText(title);
        tv.setTextColor(Color.WHITE);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setPadding(dp(10), 0, dp(10), 0);
        bar.addView(back);
        bar.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (url != null && url.startsWith("http")) {
            Button dl = new Button(this);
            dl.setText("\u2B07 Download");
            dl.setAllCaps(false);
            dl.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { startDownload(); }
            });
            bar.addView(dl);
        }
        root.addView(bar, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));

        // error box
        errBox = new LinearLayout(this);
        errBox.setOrientation(LinearLayout.VERTICAL);
        errBox.setGravity(Gravity.CENTER);
        errBox.setPadding(dp(24), dp(24), dp(24), dp(24));
        errBox.setVisibility(View.GONE);
        errText = new TextView(this);
        errText.setTextColor(0xFFFF8A8A);
        errText.setTextSize(16);
        errText.setGravity(Gravity.CENTER);
        Button retry = new Button(this);
        retry.setText("Try again");
        retry.setAllCaps(false);
        retry.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { start(); }
        });
        errBox.addView(errText);
        errBox.addView(retry);
        root.addView(errBox, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));

        setContentView(root);

        pv.setControllerVisibilityListener(new PlayerView.ControllerVisibilityListener() {
            @Override
            public void onVisibilityChanged(int visibility) {
                bar.setVisibility(visibility);
            }
        });

        start();
    }

    private void startDownload() {
        try {
            NativePlayerPlugin.enqueue(this, url, title, token, cookie, ua, referer);
            Toast.makeText(this, "Download started. See the Downloads tab in the app.", Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            Toast.makeText(this, "Download failed: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void start() {
        errBox.setVisibility(View.GONE);
        if (player != null) {
            resumeAt = player.getCurrentPosition();
            player.release();
            player = null;
        }
        Map<String, String> h = new HashMap<>();
        if (token != null && !token.isEmpty()) h.put("Authorization", "Bearer " + token);
        if (cookie != null && !cookie.isEmpty()) h.put("Cookie", cookie);
        if (referer != null && !referer.isEmpty()) h.put("Referer", referer);
        DefaultHttpDataSource.Factory df = new DefaultHttpDataSource.Factory()
                .setDefaultRequestProperties(h)
                .setConnectTimeoutMs(20000)
                .setReadTimeoutMs(30000)
                .setAllowCrossProtocolRedirects(true);
        if (ua != null && !ua.isEmpty()) df.setUserAgent(ua);
        DefaultRenderersFactory rf = new DefaultRenderersFactory(this).setEnableDecoderFallback(true);
        player = new ExoPlayer.Builder(this, rf)
                .setMediaSourceFactory(new DefaultMediaSourceFactory(new DefaultDataSource.Factory(this, df)))
                .build();
        player.addListener(new Player.Listener() {
            @Override
            public void onPlayerError(PlaybackException e) {
                errText.setText(explain(e));
                errBox.setVisibility(View.VISIBLE);
                bar.setVisibility(View.VISIBLE);
            }
        });
        pv.setPlayer(player);
        player.setMediaItem(MediaItem.fromUri(url), resumeAt);
        player.prepare();
        player.play();
    }

    private String explain(PlaybackException e) {
        Throwable c = e.getCause();
        if (c instanceof HttpDataSource.InvalidResponseCodeException) {
            int code = ((HttpDataSource.InvalidResponseCodeException) c).responseCode;
            if (code == 401) return "Login expired (401). Log out, log in again, and try again.";
            if (code == 403) return "Access blocked (403). Log in again. If it still fails, this file may have too many views. Try later.";
            if (code == 404) return "File not found (404).";
            if (code == 429) return "Too many requests (429). Wait a few minutes and try again.";
            return "Server error " + code + ".";
        }
        if (c instanceof HttpDataSource.HttpDataSourceException) {
            return "Network problem. Check your internet and tap Try again.";
        }
        switch (e.errorCode) {
            case PlaybackException.ERROR_CODE_DECODER_INIT_FAILED:
            case PlaybackException.ERROR_CODE_DECODING_FAILED:
            case PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED:
            case PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED:
                return "This video format is not supported on this phone. Download it and open it with another player.";
            default:
                return "Cannot play this video (" + e.getErrorCodeName() + ").";
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (player != null) player.pause();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (player != null) player.release();
    }
}
