package com.clayhub.app;

import android.Manifest;
import android.app.AppOpsManager;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStats;
import android.app.usage.NetworkStats;
import android.app.usage.NetworkStatsManager;
import android.app.usage.UsageStatsManager;
import android.net.ConnectivityManager;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.database.Cursor;
import android.media.MediaScannerConnection;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.media.MediaMetadataRetriever;
import android.media.ThumbnailUtils;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Process;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Base64;
import android.util.Size;
import android.webkit.JavascriptInterface;
import android.graphics.Color;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.Window;
import android.view.WindowInsetsController;
import android.webkit.WebView;

import androidx.activity.OnBackPressedCallback;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import com.getcapacitor.BridgeActivity;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public class MainActivity extends BridgeActivity implements SensorEventListener {

    private static final int REQ_PERMS = 1001;
    private static final int REQ_ACTIVITY_PERM = 1002;
    private SensorManager sensorManager;
    private int currentStepsToday = 0;
    private boolean stepSensorRegistered = false;
    private String activeStepSensorMode = "none";
    private float accelGravity = 9.81f;
    private float accelFiltered = 0f;
    private long lastAccelStepMs = 0L;
    private long lastJsStepPushMs = 0L;
    private final java.util.concurrent.ExecutorService io = java.util.concurrent.Executors.newFixedThreadPool(3);
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private ContentObserver mediaObserver;
    private final Runnable mediaReloadRunnable = () -> {
        if (this.bridge != null && this.bridge.getWebView() != null) {
            this.bridge.getWebView().evaluateJavascript(
                "if(window.onClayMediaStoreChanged){window.onClayMediaStoreChanged();}", null
            );
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        applySystemBars(false);
        if (this.bridge != null && this.bridge.getWebView() != null) {
            WebView wv = this.bridge.getWebView();
            wv.addJavascriptInterface(new ClayNativeBridge(this), "ClayNative");
            wv.setOverScrollMode(View.OVER_SCROLL_NEVER);
            wv.setVerticalScrollBarEnabled(false);
            wv.setHorizontalScrollBarEnabled(false);
            wv.setHapticFeedbackEnabled(true);
        }

        requestRuntimePermissions();
        initStepSensor();
        registerMediaObserver();

        MusicService.listener = action -> runOnUiThread(() -> {
            if (this.bridge != null && this.bridge.getWebView() != null) {
                this.bridge.getWebView().evaluateJavascript(
                    "if(window.onClayNativeAudioEvent){window.onClayNativeAudioEvent('" + action + "');}", null
                );
            }
        });

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (MainActivity.this.bridge != null && MainActivity.this.bridge.getWebView() != null) {
                    MainActivity.this.bridge.getWebView().evaluateJavascript(
                        "(function(){return window.onClayAndroidBack ? window.onClayAndroidBack() : 'exit';})()",
                        value -> {
                            if (value != null && value.contains("exit")) {
                                moveTaskToBack(true);
                            }
                        }
                    );
                } else {
                    moveTaskToBack(true);
                }
            }
        });
    }

    @Override
    public void onDestroy() {
        MusicService.listener = null;
        try {
            if (sensorManager != null) sensorManager.unregisterListener(this);
            stepSensorRegistered = false;
        } catch (Exception ignored) {}
        try {
            mainHandler.removeCallbacks(mediaReloadRunnable);
            if (mediaObserver != null) {
                getContentResolver().unregisterContentObserver(mediaObserver);
                mediaObserver = null;
            }
        } catch (Exception ignored) {}
        io.shutdownNow();
        super.onDestroy();
    }

    private void applySystemBars(boolean dark) {
        try {
            Window w = getWindow();
            int bg = dark ? Color.parseColor("#1D1B1E") : Color.parseColor("#FBF6EF");
            w.setStatusBarColor(bg);
            w.setNavigationBarColor(bg);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowInsetsController ctrl = w.getInsetsController();
                if (ctrl != null) {
                    int lightMask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                    ctrl.setSystemBarsAppearance(dark ? 0 : lightMask, lightMask);
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                int flags = w.getDecorView().getSystemUiVisibility();
                int lightFlags = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                w.getDecorView().setSystemUiVisibility(dark ? (flags & ~lightFlags) : (flags | lightFlags));
            }
        } catch (Exception ignored) {}
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code == REQ_PERMS || code == REQ_ACTIVITY_PERM) {
            initStepSensor();
            if (this.bridge != null && this.bridge.getWebView() != null) {
                runOnUiThread(() -> {
                    this.bridge.getWebView().evaluateJavascript(
                        "if(window.onClayPermissionsUpdated){window.onClayPermissionsUpdated();}", null
                    );
                });
            }
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        if (!stepSensorRegistered || "no_permission".equals(activeStepSensorMode)) {
            initStepSensor();
        } else if (sensorManager != null) {
            try { sensorManager.flush(this); } catch (Exception ignored) {}
        }
        if (this.bridge != null && this.bridge.getWebView() != null) {
            this.bridge.getWebView().postDelayed(() -> {
                if (this.bridge != null && this.bridge.getWebView() != null) {
                    this.bridge.getWebView().evaluateJavascript(
                        "if(window.onClayNativeReady){window.onClayNativeReady();}", null
                    );
                }
            }, 400);
        }
    }

    private void requestRuntimePermissions() {
        List<String> needed = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.READ_MEDIA_AUDIO);
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_VIDEO) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.READ_MEDIA_VIDEO);
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS);
            }
            if (Build.VERSION.SDK_INT >= 34) {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) != PackageManager.PERMISSION_GRANTED) {
                    needed.add(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED);
                }
            }
        } else {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.READ_EXTERNAL_STORAGE);
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACTIVITY_RECOGNITION) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.ACTIVITY_RECOGNITION);
            }
        }
        if (!needed.isEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toArray(new String[0]), REQ_PERMS);
        }
    }

    private void registerMediaObserver() {
        try {
            if (mediaObserver != null) return;
            mediaObserver = new ContentObserver(mainHandler) {
                @Override
                public void onChange(boolean selfChange) {
                    mainHandler.removeCallbacks(mediaReloadRunnable);
                    mainHandler.postDelayed(mediaReloadRunnable, 2000L);
                }
            };
            getContentResolver().registerContentObserver(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, true, mediaObserver);
            getContentResolver().registerContentObserver(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, mediaObserver);
        } catch (Exception ignored) {}
    }

    private void collectMediaFiles(File dir, int depth, String[] exts, long minBytes, Set<String> seenPaths, List<File> found) {
        if (dir == null || !dir.exists() || !dir.isDirectory() || depth > 2) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.isHidden()) continue;
            String name = f.getName();
            if (name.startsWith(".")) continue;
            if (f.isDirectory()) {
                String lowerDir = name.toLowerCase(Locale.US);
                if (lowerDir.equals("android") || lowerDir.equals("thumbnails") || lowerDir.equals(".thumbnails")) continue;
                collectMediaFiles(f, depth + 1, exts, minBytes, seenPaths, found);
            } else if (f.isFile() && f.length() >= minBytes) {
                String abs = f.getAbsolutePath();
                if (seenPaths.contains(abs)) continue;
                String lower = name.toLowerCase(Locale.US);
                for (String ext : exts) {
                    if (lower.endsWith(ext)) {
                        seenPaths.add(abs);
                        found.add(f);
                        break;
                    }
                }
            }
        }
    }

    private boolean hasActivityRecognitionPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return true;
        return ContextCompat.checkSelfPermission(this, Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED;
    }

    private void initStepSensor() {
        try {
            if (sensorManager != null && stepSensorRegistered) {
                try { sensorManager.unregisterListener(this); } catch (Exception ignored) {}
                stepSensorRegistered = false;
            }
            sensorManager = (SensorManager) getSystemService(Context.SENSOR_SERVICE);
            if (sensorManager == null) {
                activeStepSensorMode = "none";
                return;
            }
            Sensor stepCounter = sensorManager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER);
            Sensor stepDetector = sensorManager.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR);
            boolean hasPerm = hasActivityRecognitionPermission();

            if (stepCounter != null) {
                if (!hasPerm) {
                    activeStepSensorMode = "no_permission";
                    return;
                }
                boolean ok = sensorManager.registerListener(this, stepCounter, SensorManager.SENSOR_DELAY_UI, 0);
                if (ok) {
                    stepSensorRegistered = true;
                    activeStepSensorMode = "counter";
                    try { sensorManager.flush(this); } catch (Exception ignored) {}
                    return;
                }
            }
            if (stepDetector != null) {
                if (!hasPerm) {
                    activeStepSensorMode = "no_permission";
                    return;
                }
                boolean ok = sensorManager.registerListener(this, stepDetector, SensorManager.SENSOR_DELAY_UI, 0);
                if (ok) {
                    stepSensorRegistered = true;
                    activeStepSensorMode = "detector";
                    return;
                }
            }
            Sensor accel = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
            if (accel != null) {
                boolean ok = sensorManager.registerListener(this, accel, SensorManager.SENSOR_DELAY_UI);
                if (ok) {
                    stepSensorRegistered = true;
                    activeStepSensorMode = "accel";
                    return;
                }
            }
            activeStepSensorMode = "none";
        } catch (Exception ignored) {
            activeStepSensorMode = "none";
        }
    }

    private void incrementStepAndSave() {
        String today = new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
        SharedPreferences prefs = getSharedPreferences("clayhub_steps", MODE_PRIVATE);
        String savedDay = prefs.getString("day", "");
        if (!today.equals(savedDay)) {
            currentStepsToday = 0;
            prefs.edit().putString("day", today).putInt("today_steps", 0).apply();
        } else if (currentStepsToday == 0) {
            currentStepsToday = prefs.getInt("today_steps", 0);
        }
        currentStepsToday++;
        prefs.edit().putString("day", today).putInt("today_steps", currentStepsToday).apply();
        pushStepsToWeb(currentStepsToday);
    }

    private void pushStepsToWeb(final int steps) {
        long now = System.currentTimeMillis();
        if (now - lastJsStepPushMs < 400L) return;
        lastJsStepPushMs = now;
        if (this.bridge != null && this.bridge.getWebView() != null) {
            runOnUiThread(() -> {
                if (this.bridge != null && this.bridge.getWebView() != null) {
                    this.bridge.getWebView().evaluateJavascript(
                        "if(window.onClayStepsUpdated){window.onClayStepsUpdated(" + steps + ");}", null
                    );
                }
            });
        }
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (event == null || event.sensor == null || event.values == null || event.values.length == 0) return;
        int type = event.sensor.getType();
        if (type == Sensor.TYPE_STEP_COUNTER) {
            int totalSinceBoot = (int) event.values[0];
            String today = new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
            SharedPreferences prefs = getSharedPreferences("clayhub_steps", MODE_PRIVATE);
            String savedDay = prefs.getString("day", "");
            int baseSteps = prefs.getInt("base", -1);
            int prevSteps = currentStepsToday;
            if (!today.equals(savedDay) || baseSteps < 0 || totalSinceBoot < baseSteps) {
                baseSteps = totalSinceBoot;
                prefs.edit().putString("day", today).putInt("base", baseSteps).putInt("today_steps", 0).apply();
            }
            currentStepsToday = Math.max(0, totalSinceBoot - baseSteps);
            prefs.edit().putString("day", today).putInt("today_steps", currentStepsToday).apply();
            if (currentStepsToday != prevSteps) {
                pushStepsToWeb(currentStepsToday);
            }
        } else if (type == Sensor.TYPE_STEP_DETECTOR) {
            incrementStepAndSave();
        } else if (type == Sensor.TYPE_ACCELEROMETER && event.values.length >= 3) {
            float x = event.values[0];
            float y = event.values[1];
            float z = event.values[2];
            float mag = (float) Math.sqrt(x * x + y * y + z * z);
            accelGravity = 0.9f * accelGravity + 0.1f * mag;
            float delta = mag - accelGravity;
            accelFiltered = 0.6f * accelFiltered + 0.4f * delta;
            long now = System.currentTimeMillis();
            if (accelFiltered > 2.2f && (now - lastAccelStepMs) > 350L) {
                lastAccelStepMs = now;
                incrementStepAndSave();
            }
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {}

    public class ClayNativeBridge {
        private final Context ctx;

        ClayNativeBridge(Context ctx) {
            this.ctx = ctx;
        }

        private String bitmapToDataUri(Bitmap bmp, int maxW, int maxH, int quality) {
            if (bmp == null) return "";
            try {
                int w = bmp.getWidth();
                int h = bmp.getHeight();
                if (w <= 0 || h <= 0) return "";
                float scale = Math.min(1.0f, Math.min((float) maxW / w, (float) maxH / h));
                Bitmap outBmp = bmp;
                if (scale < 1.0f) {
                    int nw = Math.max(1, Math.round(w * scale));
                    int nh = Math.max(1, Math.round(h * scale));
                    outBmp = Bitmap.createScaledBitmap(bmp, nw, nh, true);
                }
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                outBmp.compress(Bitmap.CompressFormat.JPEG, quality, baos);
                if (outBmp != bmp) outBmp.recycle();
                bmp.recycle();
                return "data:image/jpeg;base64," + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
            } catch (Exception e) {
                return "";
            }
        }

        private String extractAudioArtBase64(String dataPath) {
            if (dataPath == null || dataPath.isEmpty()) return "";
            MediaMetadataRetriever mmr = new MediaMetadataRetriever();
            try {
                mmr.setDataSource(dataPath);
                byte[] pic = mmr.getEmbeddedPicture();
                if (pic != null && pic.length > 0) {
                    BitmapFactory.Options opts = new BitmapFactory.Options();
                    opts.inJustDecodeBounds = true;
                    BitmapFactory.decodeByteArray(pic, 0, pic.length, opts);
                    int sample = 1;
                    while (opts.outWidth / sample > 960 || opts.outHeight / sample > 960) {
                        sample *= 2;
                    }
                    opts.inJustDecodeBounds = false;
                    opts.inSampleSize = sample;
                    Bitmap bmp = BitmapFactory.decodeByteArray(pic, 0, pic.length, opts);
                    return bitmapToDataUri(bmp, 480, 480, 88);
                }
            } catch (Exception ignored) {
            } finally {
                try { mmr.release(); } catch (Exception ignored) {}
            }
            return "";
        }

        private String extractVideoThumbBase64(ContentResolver cr, long mediaId, String dataPath) {
            try {
                Bitmap thumb = null;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && mediaId > 0) {
                    Uri itemUri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, mediaId);
                    try {
                        thumb = cr.loadThumbnail(itemUri, new Size(640, 640), null);
                    } catch (Exception ignored) {}
                }
                if (thumb == null && dataPath != null) {
                    thumb = ThumbnailUtils.createVideoThumbnail(dataPath, MediaStore.Images.Thumbnails.MINI_KIND);
                }
                if (thumb != null) {
                    return bitmapToDataUri(thumb, 600, 800, 88);
                }
            } catch (Exception ignored) {}
            return "";
        }

        @JavascriptInterface
        public void playNativeAudio(String filePath, String title, String artist, int startSec) {
            if (filePath == null || filePath.isEmpty()) return;
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(ctx, MusicService.class);
                    i.setAction(MusicService.ACTION_PLAY);
                    i.putExtra("path", filePath);
                    i.putExtra("title", title != null ? title : "ClayHub Music");
                    i.putExtra("artist", artist != null ? artist : "Offline Library");
                    i.putExtra("startSec", Math.max(0, startSec));
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        ctx.startForegroundService(i);
                    } else {
                        ctx.startService(i);
                    }
                } catch (Exception ignored) {}
            });
        }

        @JavascriptInterface
        public void pauseNativeAudio() {
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(ctx, MusicService.class);
                    i.setAction(MusicService.ACTION_PAUSE);
                    ctx.startService(i);
                } catch (Exception ignored) {}
            });
        }

        @JavascriptInterface
        public void seekNativeAudio(int sec) {
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(ctx, MusicService.class);
                    i.setAction(MusicService.ACTION_SEEK);
                    i.putExtra("sec", Math.max(0, sec));
                    ctx.startService(i);
                } catch (Exception ignored) {}
            });
        }

        @JavascriptInterface
        public void setNativeAudioMuted(boolean muted) {
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(ctx, MusicService.class);
                    i.setAction(MusicService.ACTION_MUTE);
                    i.putExtra("muted", muted);
                    ctx.startService(i);
                } catch (Exception ignored) {}
            });
        }

        @JavascriptInterface
        public void playQueue(String json, int start) {
            if (json == null || json.isEmpty()) return;
            runOnUiThread(() -> {
                try {
                    JSONArray a = new JSONArray(json);
                    List<String[]> q = new ArrayList<>();
                    for (int i = 0; i < a.length(); i++) {
                        JSONObject o = a.getJSONObject(i);
                        q.add(new String[]{
                            o.optString("path", ""),
                            o.optString("title", "ClayHub Music"),
                            o.optString("artist", "Offline Library")
                        });
                    }
                    MusicService.queue = q;
                    Intent intent = new Intent(ctx, MusicService.class)
                        .setAction(MusicService.ACTION_PLAY_INDEX)
                        .putExtra("index", Math.max(0, start));
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        ctx.startForegroundService(intent);
                    } else {
                        ctx.startService(intent);
                    }
                } catch (Exception ignored) {}
            });
        }

        @JavascriptInterface
        public void updateQueue(String json, int currentIdx) {
            if (json == null || json.isEmpty()) return;
            try {
                JSONArray a = new JSONArray(json);
                List<String[]> q = new ArrayList<>();
                for (int i = 0; i < a.length(); i++) {
                    JSONObject o = a.getJSONObject(i);
                    q.add(new String[]{
                        o.optString("path", ""),
                        o.optString("title", "ClayHub Music"),
                        o.optString("artist", "Offline Library")
                    });
                }
                MusicService.queue = q;
                if (currentIdx >= 0 && currentIdx < q.size()) {
                    MusicService.index = currentIdx;
                }
            } catch (Exception ignored) {}
        }

        @JavascriptInterface
        public void setRepeat(String mode) {
            MusicService.repeat = (mode != null && !mode.isEmpty()) ? mode : "off";
        }

        @JavascriptInterface
        public void setNativeEqPreset(String preset) {
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(ctx, MusicService.class);
                    i.setAction(MusicService.ACTION_EQ);
                    i.putExtra("preset", preset != null ? preset : "Balanced");
                    ctx.startService(i);
                } catch (Exception ignored) {}
            });
        }

        @JavascriptInterface
        public String fetchSongLyricsJson(String title, String artist) {
            JSONObject out = new JSONObject();
            try {
                String cleanTitle = title == null ? "" : title.trim();
                String cleanArtist = artist == null ? "" : artist.trim();
                if (cleanTitle.isEmpty()) {
                    out.put("found", false);
                    return out.toString();
                }
                String key = cacheKey(cleanTitle + "_" + cleanArtist);
                File dir = new File(ctx.getFilesDir(), "lyrics");
                if (!dir.exists()) dir.mkdirs();
                File cacheFile = new File(dir, key + ".txt");
                if (cacheFile.exists() && cacheFile.length() > 10) {
                    byte[] rawBytes = new byte[(int) cacheFile.length()];
                    java.io.FileInputStream fis = new java.io.FileInputStream(cacheFile);
                    fis.read(rawBytes);
                    fis.close();
                    out.put("found", true);
                    out.put("lyrics", new String(rawBytes, "UTF-8"));
                    out.put("cached", true);
                    return out.toString();
                }

                String query = cleanTitle;
                if (!cleanArtist.isEmpty() && !cleanArtist.equalsIgnoreCase("Unknown Artist")) {
                    query = cleanTitle + " " + cleanArtist.split("[,&•]")[0].trim();
                }
                String apiUrl = "https://lrclib.net/api/search?q=" + java.net.URLEncoder.encode(query, "UTF-8");
                java.net.HttpURLConnection conn = (java.net.HttpURLConnection) new java.net.URL(apiUrl).openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(7000);
                conn.setReadTimeout(7000);
                conn.setRequestProperty("User-Agent", "ClayHubAndroid/1.0");
                int code = conn.getResponseCode();
                if (code == 200) {
                    java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(conn.getInputStream(), "UTF-8"));
                    StringBuilder sb = new StringBuilder();
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line);
                    br.close();
                    org.json.JSONArray arr = new org.json.JSONArray(sb.toString());
                    for (int idx = 0; idx < arr.length(); idx++) {
                        JSONObject item = arr.getJSONObject(idx);
                        String plain = item.optString("plainLyrics", "").trim();
                        if (!plain.isEmpty()) {
                            java.io.FileOutputStream fos = new java.io.FileOutputStream(cacheFile);
                            fos.write(plain.getBytes("UTF-8"));
                            fos.close();
                            out.put("found", true);
                            out.put("lyrics", plain);
                            out.put("trackName", item.optString("trackName", cleanTitle));
                            out.put("artistName", item.optString("artistName", cleanArtist));
                            return out.toString();
                        }
                    }
                }
                out.put("found", false);
            } catch (Exception e) {
                try { out.put("found", false); } catch (Exception ignored) {}
            }
            return out.toString();
        }

        @JavascriptInterface
        public String getWeeklyUsageJson() {
            org.json.JSONArray arr = new org.json.JSONArray();
            try {
                UsageStatsManager usm = (UsageStatsManager) ctx.getSystemService(Context.USAGE_STATS_SERVICE);
                if (usm == null) return arr.toString();
                String[] dayNames = new String[]{"Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat"};
                java.util.Calendar cal = java.util.Calendar.getInstance();
                cal.set(java.util.Calendar.HOUR_OF_DAY, 0);
                cal.set(java.util.Calendar.MINUTE, 0);
                cal.set(java.util.Calendar.SECOND, 0);
                cal.set(java.util.Calendar.MILLISECOND, 0);
                for (int offset = 6; offset >= 0; offset--) {
                    java.util.Calendar startCal = (java.util.Calendar) cal.clone();
                    startCal.add(java.util.Calendar.DAY_OF_YEAR, -offset);
                    long startMs = startCal.getTimeInMillis();
                    long endMs = (offset == 0) ? System.currentTimeMillis() : (startMs + 86400000L);
                    java.util.List<UsageStats> stats = usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, startMs, endMs);
                    long totalMs = 0;
                    if (stats != null) {
                        for (UsageStats us : stats) {
                            long fg = us.getTotalTimeInForeground();
                            if (fg > 0 && us.getLastTimeUsed() >= startMs) {
                                totalMs += fg;
                            }
                        }
                    }
                    int mins = (int) Math.min(960, totalMs / 60000L);
                    JSONObject dayObj = new JSONObject();
                    dayObj.put("day", offset == 0 ? "Today" : dayNames[startCal.get(java.util.Calendar.DAY_OF_WEEK) - 1]);
                    dayObj.put("minutes", mins);
                    dayObj.put("hours", Math.round((mins / 60.0) * 10.0) / 10.0);
                    arr.put(dayObj);
                }
            } catch (Exception ignored) {}
            return arr.toString();
        }

        @JavascriptInterface
        public String getNativeAudioStateJson() {
            JSONObject obj = new JSONObject();
            try {
                obj.put("playing", MusicService.isCurrentlyPlaying());
                obj.put("positionMs", MusicService.getCurrentPositionMs());
                obj.put("durationMs", MusicService.getDurationMs());
                obj.put("path", MusicService.getCurrentPath() != null ? MusicService.getCurrentPath() : "");
            } catch (Exception ignored) {}
            return obj.toString();
        }

        @JavascriptInterface
        public void requestAllPermissions() {
            runOnUiThread(() -> requestRuntimePermissions());
        }

        @JavascriptInterface
        public boolean hasUsagePermission() {
            try {
                AppOpsManager appOps = (AppOpsManager) ctx.getSystemService(Context.APP_OPS_SERVICE);
                if (appOps != null) {
                    int mode;
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        mode = appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.getPackageName());
                    } else {
                        mode = appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.getPackageName());
                    }
                    if (mode == AppOpsManager.MODE_ALLOWED) return true;
                    if (mode == AppOpsManager.MODE_DEFAULT) {
                        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.PACKAGE_USAGE_STATS) == PackageManager.PERMISSION_GRANTED) {
                            return true;
                        }
                    }
                }
                // Fallback probe for MIUI/OEM ROMs where AppOps lags behind actual grant state
                UsageStatsManager usm = (UsageStatsManager) ctx.getSystemService(Context.USAGE_STATS_SERVICE);
                if (usm != null) {
                    long now = System.currentTimeMillis();
                    List<UsageStats> probe = usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, now - 86400000L, now);
                    if (probe != null && !probe.isEmpty()) return true;
                }
                return false;
            } catch (Exception e) {
                return false;
            }
        }

        @JavascriptInterface
        public void openUsageAccessSettings() {
            runOnUiThread(() -> {
                try {
                    Intent intent = new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS);
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    ctx.startActivity(intent);
                } catch (Exception ignored) {}
            });
        }

        @JavascriptInterface
        public void haptic(String style) {
            runOnUiThread(() -> {
                try {
                    View v = (MainActivity.this.bridge != null && MainActivity.this.bridge.getWebView() != null)
                        ? MainActivity.this.bridge.getWebView()
                        : getWindow().getDecorView();
                    int code = HapticFeedbackConstants.CLOCK_TICK;
                    if ("medium".equals(style)) code = HapticFeedbackConstants.VIRTUAL_KEY;
                    else if ("heavy".equals(style)) code = HapticFeedbackConstants.LONG_PRESS;
                    v.performHapticFeedback(code, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING);
                } catch (Exception ignored) {}
            });
        }

        @JavascriptInterface
        public void setSystemBarTheme(boolean dark) {
            runOnUiThread(() -> applySystemBars(dark));
        }

        @JavascriptInterface
        public int getBatteryLevel() {
            try {
                BatteryManager bm = (BatteryManager) ctx.getSystemService(Context.BATTERY_SERVICE);
                if (bm != null) {
                    return bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
                }
            } catch (Exception ignored) {}
            return -1;
        }

        @JavascriptInterface
        public int getStepsToday() {
            try {
                if (sensorManager != null && stepSensorRegistered) {
                    try { sensorManager.flush(MainActivity.this); } catch (Exception ignored) {}
                }
                String today = new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
                SharedPreferences prefs = ctx.getSharedPreferences("clayhub_steps", MODE_PRIVATE);
                String savedDay = prefs.getString("day", "");
                if (!today.equals(savedDay)) {
                    currentStepsToday = 0;
                    return 0;
                }
                int saved = prefs.getInt("today_steps", 0);
                if (saved > currentStepsToday) currentStepsToday = saved;
            } catch (Exception ignored) {}
            return currentStepsToday;
        }

        @JavascriptInterface
        public String getStepSensorStatus() {
            if (!hasActivityRecognitionPermission() && "no_permission".equals(activeStepSensorMode)) {
                return "no_permission";
            }
            return activeStepSensorMode != null ? activeStepSensorMode : "none";
        }

        @JavascriptInterface
        public void requestActivityPermission() {
            runOnUiThread(() -> {
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !hasActivityRecognitionPermission()) {
                        SharedPreferences p = getSharedPreferences("clayhub_steps", MODE_PRIVATE);
                        boolean askedBefore = p.getBoolean("asked_activity_perm", false);
                        if (!askedBefore || ActivityCompat.shouldShowRequestPermissionRationale(MainActivity.this, Manifest.permission.ACTIVITY_RECOGNITION)) {
                            p.edit().putBoolean("asked_activity_perm", true).apply();
                            ActivityCompat.requestPermissions(MainActivity.this, new String[]{Manifest.permission.ACTIVITY_RECOGNITION}, REQ_ACTIVITY_PERM);
                        } else {
                            Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                            intent.setData(Uri.fromParts("package", getPackageName(), null));
                            startActivity(intent);
                        }
                    } else {
                        initStepSensor();
                    }
                } catch (Exception ignored) {}
            });
        }

        @JavascriptInterface
        public void launchApp(String pkg) {
            if (pkg == null || pkg.isEmpty()) return;
            runOnUiThread(() -> {
                try {
                    Intent launch = ctx.getPackageManager().getLaunchIntentForPackage(pkg);
                    if (launch != null) {
                        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        ctx.startActivity(launch);
                    }
                } catch (Exception ignored) {}
            });
        }

        @JavascriptInterface
        public String getUsageStatsJson() {
            JSONObject result = new JSONObject();
            JSONArray appsArr = new JSONArray();
            int unlocks = 0;
            try {
                if (!hasUsagePermission()) return result.toString();
                UsageStatsManager usm = (UsageStatsManager) ctx.getSystemService(Context.USAGE_STATS_SERVICE);
                if (usm == null) return result.toString();

                Calendar cal = Calendar.getInstance();
                cal.set(Calendar.HOUR_OF_DAY, 0);
                cal.set(Calendar.MINUTE, 0);
                cal.set(Calendar.SECOND, 0);
                cal.set(Calendar.MILLISECOND, 0);
                long start = cal.getTimeInMillis();
                long end = System.currentTimeMillis();

                Map<String, Long> pkgTimeMs = new HashMap<>();
                Map<String, Integer> pkgOpens = new HashMap<>();
                Map<String, Long> activeStart = new HashMap<>();

                UsageEvents events = usm.queryEvents(start, end);
                UsageEvents.Event ev = new UsageEvents.Event();
                while (events != null && events.hasNextEvent()) {
                    events.getNextEvent(ev);
                    int t = ev.getEventType();
                    String pkg = ev.getPackageName();
                    long ts = ev.getTimeStamp();
                    if (t == UsageEvents.Event.KEYGUARD_HIDDEN) {
                        unlocks++;
                    } else if (t == UsageEvents.Event.ACTIVITY_RESUMED || t == UsageEvents.Event.MOVE_TO_FOREGROUND) {
                        if (pkg != null) {
                            pkgOpens.put(pkg, pkgOpens.getOrDefault(pkg, 0) + 1);
                            activeStart.put(pkg, ts);
                        }
                    } else if (t == UsageEvents.Event.ACTIVITY_PAUSED || t == UsageEvents.Event.MOVE_TO_BACKGROUND) {
                        if (pkg != null && activeStart.containsKey(pkg)) {
                            long began = activeStart.remove(pkg);
                            long delta = ts - began;
                            if (delta > 0 && delta < 4 * 3600000L) {
                                pkgTimeMs.put(pkg, pkgTimeMs.getOrDefault(pkg, 0L) + delta);
                            }
                        }
                    }
                }
                for (Map.Entry<String, Long> openEntry : activeStart.entrySet()) {
                    long delta = end - openEntry.getValue();
                    if (delta > 0 && delta < 4 * 3600000L) {
                        pkgTimeMs.put(openEntry.getKey(), pkgTimeMs.getOrDefault(openEntry.getKey(), 0L) + delta);
                    }
                }
                if (pkgTimeMs.isEmpty()) {
                    List<UsageStats> stats = usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, start, end);
                    if (stats != null) {
                        for (UsageStats s : stats) {
                            long fg = s.getTotalTimeInForeground();
                            if (fg >= 60000) {
                                String pkg = s.getPackageName();
                                pkgTimeMs.put(pkg, pkgTimeMs.getOrDefault(pkg, 0L) + fg);
                            }
                        }
                    }
                }

                // Real per-app Mobile & Wi-Fi data usage from today 00:00 -> now via NetworkStatsManager
                Map<Integer, Long> uidMobileBytes = new HashMap<>();
                Map<Integer, Long> uidWifiBytes = new HashMap<>();
                long totalMobileBytes = 0L;
                long totalWifiBytes = 0L;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    try {
                        NetworkStatsManager nsm = (NetworkStatsManager) ctx.getSystemService(Context.NETWORK_STATS_SERVICE);
                        if (nsm != null) {
                            int[] netTypes = new int[]{ ConnectivityManager.TYPE_MOBILE, ConnectivityManager.TYPE_WIFI };
                            for (int nt : netTypes) {
                                try {
                                    NetworkStats ns = nsm.querySummary(nt, null, start, end);
                                    if (ns != null) {
                                        NetworkStats.Bucket bkt = new NetworkStats.Bucket();
                                        while (ns.hasNextBucket()) {
                                            ns.getNextBucket(bkt);
                                            long bytes = bkt.getRxBytes() + bkt.getTxBytes();
                                            if (bytes <= 0) continue;
                                            int uid = bkt.getUid();
                                            if (nt == ConnectivityManager.TYPE_MOBILE) {
                                                totalMobileBytes += bytes;
                                                uidMobileBytes.put(uid, uidMobileBytes.getOrDefault(uid, 0L) + bytes);
                                            } else {
                                                totalWifiBytes += bytes;
                                                uidWifiBytes.put(uid, uidWifiBytes.getOrDefault(uid, 0L) + bytes);
                                            }
                                        }
                                        ns.close();
                                    }
                                } catch (Exception ignored) {}
                            }
                        }
                    } catch (Exception ignored) {}
                }

                List<String> pkgs = new ArrayList<>(pkgTimeMs.keySet());
                Collections.sort(pkgs, (a, b) -> Long.compare(pkgTimeMs.get(b), pkgTimeMs.get(a)));

                PackageManager pm = ctx.getPackageManager();
                int count = 0;
                for (String pkg : pkgs) {
                    if (count >= 12) break;
                    if (pkg.contains("launcher") || pkg.equals("com.android.systemui")) continue;
                    String label = pkg;
                    int uid = -1;
                    try {
                        ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
                        label = pm.getApplicationLabel(ai).toString();
                        uid = ai.uid;
                    } catch (Exception ignored) {}

                    long msVal = pkgTimeMs.get(pkg);
                    int mins = (int) Math.max(1, msVal / 60000L);
                    double mMb = uid >= 0 ? Math.round((uidMobileBytes.getOrDefault(uid, 0L) / 1048576.0) * 10.0) / 10.0 : 0.0;
                    double wMb = uid >= 0 ? Math.round((uidWifiBytes.getOrDefault(uid, 0L) / 1048576.0) * 10.0) / 10.0 : 0.0;
                    JSONObject obj = new JSONObject();
                    obj.put("pkg", pkg);
                    obj.put("name", label);
                    obj.put("minutes", mins);
                    obj.put("opens", pkgOpens.getOrDefault(pkg, 1));
                    obj.put("mobileMb", mMb);
                    obj.put("wifiMb", wMb);
                    obj.put("dataMb", Math.round((mMb + wMb) * 10.0) / 10.0);
                    obj.put("icon", pickEmojiForApp(label));
                    appsArr.put(obj);
                    count++;
                }

                // Top apps by real data usage today
                JSONArray dataAppsArr = new JSONArray();
                Map<Integer, Long> uidTotalBytes = new HashMap<>();
                for (Map.Entry<Integer, Long> e : uidMobileBytes.entrySet()) {
                    uidTotalBytes.put(e.getKey(), uidTotalBytes.getOrDefault(e.getKey(), 0L) + e.getValue());
                }
                for (Map.Entry<Integer, Long> e : uidWifiBytes.entrySet()) {
                    uidTotalBytes.put(e.getKey(), uidTotalBytes.getOrDefault(e.getKey(), 0L) + e.getValue());
                }
                List<Integer> uids = new ArrayList<>(uidTotalBytes.keySet());
                Collections.sort(uids, (a, b) -> Long.compare(uidTotalBytes.get(b), uidTotalBytes.get(a)));
                int dCount = 0;
                for (int uid : uids) {
                    if (dCount >= 10) break;
                    if (uid < 10000) continue;
                    String[] pNames = pm.getPackagesForUid(uid);
                    if (pNames == null || pNames.length == 0) continue;
                    String pkg = pNames[0];
                    String label = pkg;
                    try {
                        ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
                        label = pm.getApplicationLabel(ai).toString();
                    } catch (Exception ignored) {}
                    double mMb = Math.round((uidMobileBytes.getOrDefault(uid, 0L) / 1048576.0) * 10.0) / 10.0;
                    double wMb = Math.round((uidWifiBytes.getOrDefault(uid, 0L) / 1048576.0) * 10.0) / 10.0;
                    if (mMb + wMb < 0.1) continue;
                    JSONObject dobj = new JSONObject();
                    dobj.put("pkg", pkg);
                    dobj.put("name", label);
                    dobj.put("mobileMb", mMb);
                    dobj.put("wifiMb", wMb);
                    dobj.put("icon", pickEmojiForApp(label));
                    dataAppsArr.put(dobj);
                    dCount++;
                }

                result.put("dateKey", new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date()));
                result.put("unlocks", unlocks);
                result.put("totalMobileMb", Math.round((totalMobileBytes / 1048576.0) * 10.0) / 10.0);
                result.put("totalWifiMb", Math.round((totalWifiBytes / 1048576.0) * 10.0) / 10.0);
                result.put("apps", appsArr);
                result.put("dataApps", dataAppsArr);
            } catch (Exception ignored) {}
            return result.toString();
        }

        private String pickEmojiForApp(String name) {
            String n = name.toLowerCase(Locale.US);
            if (n.contains("youtube")) return "▶️";
            if (n.contains("insta")) return "📸";
            if (n.contains("whats")) return "💬";
            if (n.contains("chrome") || n.contains("browser")) return "🌐";
            if (n.contains("music") || n.contains("spotify") || n.contains("oto")) return "🎵";
            if (n.contains("termux") || n.contains("code")) return "💻";
            if (n.contains("telegram")) return "✈️";
            if (n.contains("camera") || n.contains("gallery") || n.contains("photo")) return "🖼️";
            if (n.contains("clayhub")) return "✨";
            return "📱";
        }

        @JavascriptInterface
        public boolean shareNativeMedia(long mediaId, String filePath, String mimeType, String title) {
            try {
                boolean isVideo = mimeType != null && mimeType.startsWith("video");
                Uri shareUri = null;
                if (mediaId > 0) {
                    Uri base = isVideo
                        ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                        : MediaStore.Audio.Media.EXTERNAL_CONTENT_URI;
                    shareUri = android.content.ContentUris.withAppendedId(base, mediaId);
                } else if (filePath != null && !filePath.isEmpty()) {
                    Uri base = isVideo
                        ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                        : MediaStore.Audio.Media.EXTERNAL_CONTENT_URI;
                    Cursor cur = ctx.getContentResolver().query(
                        base,
                        new String[]{MediaStore.MediaColumns._ID},
                        MediaStore.MediaColumns.DATA + "=?",
                        new String[]{filePath},
                        null
                    );
                    if (cur != null) {
                        if (cur.moveToFirst()) {
                            long foundId = cur.getLong(0);
                            shareUri = android.content.ContentUris.withAppendedId(base, foundId);
                        }
                        cur.close();
                    }
                }
                if (shareUri == null) return false;
                final Uri finalUri = shareUri;
                final String finalMime = (mimeType != null && !mimeType.isEmpty()) ? mimeType : (isVideo ? "video/*" : "audio/*");
                final String finalTitle = (title != null && !title.isEmpty()) ? title : "Share Media";
                runOnUiThread(() -> {
                    try {
                        Intent send = new Intent(Intent.ACTION_SEND);
                        send.setType(finalMime);
                        send.putExtra(Intent.EXTRA_STREAM, finalUri);
                        send.putExtra(Intent.EXTRA_SUBJECT, finalTitle);
                        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        Intent chooser = Intent.createChooser(send, "Share " + finalTitle);
                        chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        ctx.startActivity(chooser);
                    } catch (Exception ignored) {}
                });
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        @JavascriptInterface
        public void loadLibrary(String type) {
            io.execute(() -> {
                try {
                    boolean music = "music".equals(type);
                    String json = music ? getOfflineMusicJson() : getOfflineVideosJson();
                    runOnUiThread(() -> {
                        if (MainActivity.this.bridge != null && MainActivity.this.bridge.getWebView() != null) {
                            MainActivity.this.bridge.getWebView().evaluateJavascript(
                                "if(window.onClayLibrary){window.onClayLibrary('" + (music ? "music" : "video") + "'," + json + ");}",
                                null
                            );
                        }
                    });
                } catch (Exception ignored) {}
            });
        }

        @JavascriptInterface
        public void fetchSongLyricsAsync(String reqId, String title, String artist) {
            io.execute(() -> {
                try {
                    String json = fetchSongLyricsJson(title, artist);
                    String safeId = reqId == null ? "" : reqId.replaceAll("[^a-zA-Z0-9_-]", "");
                    runOnUiThread(() -> {
                        if (MainActivity.this.bridge != null && MainActivity.this.bridge.getWebView() != null) {
                            MainActivity.this.bridge.getWebView().evaluateJavascript(
                                "if(window.onClayAsyncResult){window.onClayAsyncResult('" + safeId + "'," + json + ");}",
                                null
                            );
                        }
                    });
                } catch (Exception ignored) {}
            });
        }

        @JavascriptInterface
        public void fetchMoviePosterAsync(String reqId, String query, boolean forceRefresh) {
            io.execute(() -> {
                try {
                    String json = fetchMoviePosterJsonForce(query, forceRefresh);
                    String safeId = reqId == null ? "" : reqId.replaceAll("[^a-zA-Z0-9_-]", "");
                    runOnUiThread(() -> {
                        if (MainActivity.this.bridge != null && MainActivity.this.bridge.getWebView() != null) {
                            MainActivity.this.bridge.getWebView().evaluateJavascript(
                                "if(window.onClayAsyncResult){window.onClayAsyncResult('" + safeId + "'," + json + ");}",
                                null
                            );
                        }
                    });
                } catch (Exception ignored) {}
            });
        }

        @JavascriptInterface
        public String getOfflineMusicJson() {
            JSONArray arr = new JSONArray();
            Map<String, String> albumArtCache = new HashMap<>();
            Set<String> seenPaths = new HashSet<>();
            try {
                ContentResolver cr = ctx.getContentResolver();
                Uri uri = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI;
                String[] proj = {
                    MediaStore.Audio.Media.TITLE,
                    MediaStore.Audio.Media.ARTIST,
                    MediaStore.Audio.Media.ALBUM,
                    MediaStore.Audio.Media.DURATION,
                    MediaStore.Audio.Media.SIZE,
                    MediaStore.Audio.Media.DATA,
                    MediaStore.Audio.Media._ID
                };
                String sel = "(" + MediaStore.Audio.Media.IS_MUSIC + " != 0 OR "
                    + MediaStore.Audio.Media.DATA + " LIKE '%/Download/%' OR "
                    + MediaStore.Audio.Media.DATA + " LIKE '%/Music/%' OR "
                    + MediaStore.Audio.Media.DATA + " LIKE '%/Telegram/%') AND ("
                    + MediaStore.Audio.Media.DURATION + " > 15000 OR "
                    + MediaStore.Audio.Media.DURATION + " = 0 OR "
                    + MediaStore.Audio.Media.DURATION + " IS NULL)";
                Cursor c = cr.query(uri, proj, sel, null, MediaStore.Audio.Media.DATE_ADDED + " DESC");
                if (c != null) {
                    while (c.moveToNext()) {
                        String title = c.getString(0);
                        String artist = c.getString(1);
                        String album = c.getString(2);
                        long dur = c.getLong(3);
                        long size = c.getLong(4);
                        String dataPath = c.getString(5);
                        if (dataPath == null) continue;
                        String lowPath = dataPath.toLowerCase(Locale.US);
                        if (lowPath.contains("/ringtones/") || lowPath.contains("/notifications/")
                            || lowPath.contains("/alarms/") || lowPath.contains("/whatsapp voice notes/")
                            || lowPath.contains("/callrecord") || lowPath.contains("/miui/sound_recorder")) continue;
                        File f = new File(dataPath);
                        if (!f.exists() || f.length() < 150000L) continue;
                        seenPaths.add(f.getAbsolutePath());
                        String folder = (f.getParentFile() != null) ? f.getParentFile().getName() : "Music";
                        String albName = (album != null && !album.equals("<unknown>")) ? album : folder;

                        String artKey = albName.equalsIgnoreCase("Download") ? dataPath : albName;
                        String artB64;
                        if (albumArtCache.containsKey(artKey)) {
                            artB64 = albumArtCache.get(artKey);
                        } else {
                            artB64 = extractAudioArtBase64(dataPath);
                            albumArtCache.put(artKey, artB64);
                        }

                        long audioId = c.getLong(6);
                        JSONObject obj = new JSONObject();
                        obj.put("mediaId", audioId);
                        obj.put("title", title != null ? title : f.getName());
                        obj.put("artist", (artist != null && !artist.equals("<unknown>")) ? artist : "Unknown Artist");
                        obj.put("album", albName);
                        obj.put("durationMs", dur > 0 ? dur : 180000L);
                        obj.put("sizeMb", String.format(Locale.US, "%.1f", size / (1024.0 * 1024.0)));
                        obj.put("folder", folder);
                        obj.put("path", dataPath);
                        obj.put("artBase64", artB64);
                        arr.put(obj);
                    }
                    c.close();
                }

                // Direct folder fallback for newly downloaded songs not yet indexed by MediaStore
                File root = Environment.getExternalStorageDirectory();
                if (root != null && root.exists()) {
                    String[] dirs = {"Download", "Music", "Telegram/Telegram Audio", "Documents", "ADM", "1DM", "Snaptube/download/SnapTube Audio", "VidMate/download"};
                    String[] audioExts = {".mp3", ".m4a", ".flac", ".wav", ".aac", ".ogg", ".opus"};
                    List<File> extra = new ArrayList<>();
                    for (String d : dirs) {
                        collectMediaFiles(new File(root, d), 0, audioExts, 200000L, seenPaths, extra);
                    }
                    Collections.sort(extra, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
                    List<String> toScan = new ArrayList<>();
                    for (File f : extra) {
                        String p = f.getAbsolutePath();
                        toScan.add(p);
                        String folder = (f.getParentFile() != null) ? f.getParentFile().getName() : "Download";
                        String artB64 = extractAudioArtBase64(p);
                        JSONObject obj = new JSONObject();
                        obj.put("mediaId", 0);
                        obj.put("title", f.getName());
                        obj.put("artist", "Unknown Artist");
                        obj.put("album", folder);
                        obj.put("durationMs", 180000L);
                        obj.put("sizeMb", String.format(Locale.US, "%.1f", f.length() / (1024.0 * 1024.0)));
                        obj.put("folder", folder);
                        obj.put("path", p);
                        obj.put("artBase64", artB64);
                        arr.put(obj);
                    }
                    if (!toScan.isEmpty()) {
                        try {
                            MediaScannerConnection.scanFile(ctx, toScan.toArray(new String[0]), null, null);
                        } catch (Exception ignored) {}
                    }
                }
            } catch (Exception ignored) {}
            return arr.toString();
        }

        private String httpGetText(String urlStr) {
            HttpURLConnection conn = null;
            try {
                URL url = new URL(urlStr);
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(6000);
                conn.setReadTimeout(6000);
                conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Android 14; Mobile)");
                if (conn.getResponseCode() != 200) return "";
                BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), "UTF-8"));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                br.close();
                return sb.toString();
            } catch (Exception ignored) {
                return "";
            } finally {
                if (conn != null) conn.disconnect();
            }
        }

        private String cacheKey(String s) {
            if (s == null || s.trim().isEmpty()) return "empty";
            return java.util.UUID.nameUUIDFromBytes(
                s.trim().toLowerCase(Locale.US).getBytes(java.nio.charset.StandardCharsets.UTF_8)
            ).toString();
        }

        private String posterCacheKey(String title) {
            return cacheKey(title);
        }

        private File getPosterCacheFile(String key) {
            File dir = new File(ctx.getFilesDir(), "posters");
            if (!dir.exists()) dir.mkdirs();
            return new File(dir, posterCacheKey(key) + ".jpg");
        }

        private String readCachedPosterDataUri(String key) {
            try {
                File f = getPosterCacheFile(key);
                if (!f.exists() || f.length() < 500) return "";
                FileInputStream fis = new FileInputStream(f);
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = fis.read(buf)) != -1) baos.write(buf, 0, n);
                fis.close();
                return "data:image/jpeg;base64," + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
            } catch (Exception ignored) {
                return "";
            }
        }

        private String downloadAndCachePoster(String imgUrl, String cacheKey) {
            HttpURLConnection conn = null;
            try {
                URL url = new URL(imgUrl);
                conn = (HttpURLConnection) url.openConnection();
                conn.setConnectTimeout(7000);
                conn.setReadTimeout(7000);
                conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Android 14; Mobile)");
                if (conn.getResponseCode() != 200) return imgUrl;
                InputStream is = conn.getInputStream();
                Bitmap bmp = BitmapFactory.decodeStream(is);
                is.close();
                if (bmp == null) return imgUrl;
                int w = bmp.getWidth();
                int h = bmp.getHeight();
                float scale = Math.min(1.0f, Math.min(600.0f / w, 900.0f / h));
                Bitmap outBmp = bmp;
                if (scale < 1.0f) {
                    outBmp = Bitmap.createScaledBitmap(bmp, Math.max(1, Math.round(w * scale)), Math.max(1, Math.round(h * scale)), true);
                }
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                outBmp.compress(Bitmap.CompressFormat.JPEG, 90, baos);
                if (outBmp != bmp) outBmp.recycle();
                bmp.recycle();
                byte[] jpegBytes = baos.toByteArray();
                File f = getPosterCacheFile(cacheKey);
                FileOutputStream fos = new FileOutputStream(f);
                fos.write(jpegBytes);
                fos.close();
                return "data:image/jpeg;base64," + Base64.encodeToString(jpegBytes, Base64.NO_WRAP);
            } catch (Exception ignored) {
                return imgUrl;
            } finally {
                if (conn != null) conn.disconnect();
            }
        }

        @JavascriptInterface
        public String getCachedPosterDataUri(String key) {
            return readCachedPosterDataUri(key);
        }

        @JavascriptInterface
        public void playNativeVideoInApp(long mediaId, String filePath, String title) {
            runOnUiThread(() -> {
                try {
                    // Pause background music if playing
                    Intent pauseMusic = new Intent(ctx, MusicService.class);
                    pauseMusic.setAction(MusicService.ACTION_PAUSE);
                    ctx.startService(pauseMusic);

                    Intent intent = new Intent(ctx, VideoPlayerActivity.class);
                    intent.putExtra("mediaId", mediaId);
                    intent.putExtra("filePath", filePath != null ? filePath : "");
                    intent.putExtra("title", title != null ? title : "ClayHub Cinema");
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    ctx.startActivity(intent);
                } catch (Exception ignored) {}
            });
        }

        @JavascriptInterface
        public String fetchMoviePosterJsonForce(String query, boolean forceRefresh) {
            if (forceRefresh && query != null && !query.trim().isEmpty()) {
                try {
                    File f = getPosterCacheFile(query.trim());
                    if (f.exists()) f.delete();
                } catch (Exception ignored) {}
            }
            return fetchMoviePosterJson(query);
        }

        @JavascriptInterface
        public String fetchMoviePosterJson(String query) {
            JSONObject out = new JSONObject();
            if (query == null || query.trim().isEmpty()) return out.toString();
            try {
                String q = query.trim();
                // 1. Return permanent offline cached poster immediately if already saved on phone!
                String cached = readCachedPosterDataUri(q);
                if (!cached.isEmpty()) {
                    out.put("poster", cached);
                    out.put("title", q);
                    out.put("cached", true);
                    return out.toString();
                }

                int targetYear = -1;
                java.util.regex.Matcher ym = java.util.regex.Pattern.compile("\\b(19\\d{2}|20\\d{2})\\b").matcher(q);
                if (ym.find()) {
                    try { targetYear = Integer.parseInt(ym.group(1)); } catch (Exception ignored) {}
                }
                String cleanTitle = q.replaceAll("\\b(19\\d{2}|20\\d{2}|telugu|tamil|hindi|malayalam|kannada|movie|hd|1080p|720p|480p|webrip|hdrip|dvdrip|bluray|x264|hevc|esub|dual\\s*audio)\\b", " ")
                    .replaceAll("[^a-zA-Z0-9\\s]", " ").replaceAll("\\s+", " ").trim();
                if (cleanTitle.isEmpty()) cleanTitle = q;
                String normTarget = cleanTitle.toLowerCase(Locale.US);

                String[] searchQueries = (targetYear > 0)
                    ? new String[]{ cleanTitle + " " + targetYear, cleanTitle }
                    : new String[]{ cleanTitle + " Telugu", cleanTitle };

                JSONObject bestItem = null;
                int bestScore = Integer.MIN_VALUE;
                for (String sq : searchQueries) {
                    String encSq = URLEncoder.encode(sq, "UTF-8").replace("+", "%20");
                    char first = Character.toLowerCase(sq.charAt(0));
                    if (first < 'a' || first > 'z') first = 'x';
                    String imdbUrl = "https://v3.sg.media-imdb.com/suggestion/" + first + "/" + encSq + ".json";
                    String body = httpGetText(imdbUrl);
                    if (body.isEmpty()) continue;
                    JSONObject root = new JSONObject(body);
                    JSONArray list = root.optJSONArray("d");
                    if (list == null) continue;
                    for (int i = 0; i < list.length(); i++) {
                        JSONObject item = list.optJSONObject(i);
                        if (item == null || item.optJSONObject("i") == null) continue;
                        String qid = item.optString("qid", "");
                        if (!"movie".equalsIgnoreCase(qid) && !"tvMovie".equalsIgnoreCase(qid) && !"tvSeries".equalsIgnoreCase(qid) && !"tvMiniSeries".equalsIgnoreCase(qid)) continue;
                        String label = item.optString("l", "").toLowerCase(Locale.US).replaceAll("[^a-z0-9\\s]", " ").replaceAll("\\s+", " ").trim();
                        int y = item.optInt("y", 0);
                        int score = 0;
                        if (label.equals(normTarget)) score += 120;
                        else if (label.startsWith(normTarget) || normTarget.startsWith(label)) score += 60;
                        else if (label.contains(normTarget)) score += 30;
                        if ("movie".equalsIgnoreCase(qid) || "tvMovie".equalsIgnoreCase(qid)) score += 25;
                        if (targetYear > 0 && y > 0) {
                            int diff = Math.abs(y - targetYear);
                            if (diff == 0) score += 160;
                            else if (diff == 1) score += 70;
                            else if (diff > 3) score -= 90;
                        } else if (y >= 2020) {
                            score += 35;
                        }
                        if (sq.endsWith("Telugu")) score += 45;
                        if (score > bestScore) {
                            bestScore = score;
                            bestItem = item;
                        }
                    }
                    if (bestItem != null && bestScore >= 140) break;
                }
                String enc = URLEncoder.encode(cleanTitle, "UTF-8").replace("+", "%20");
                if (bestItem != null) {
                    JSONObject img = bestItem.optJSONObject("i");
                    if (img != null) {
                        String imgUrl = img.optString("imageUrl", "");
                        if (!imgUrl.isEmpty()) {
                            if (imgUrl.contains("._V1_.")) {
                                imgUrl = imgUrl.replace("._V1_.", "._V1_UX800.");
                            }
                            String localDataUri = downloadAndCachePoster(imgUrl, q);
                            out.put("poster", localDataUri);
                            out.put("title", bestItem.optString("l", q));
                            out.put("year", bestItem.optInt("y", 2026));
                            out.put("cached", true);
                            return out.toString();
                        }
                    }
                }
                // Fallback: iTunes India Movies 600x900 vertical poster
                String itunesUrl = "https://itunes.apple.com/search?term=" + enc + "&entity=movie&country=IN&limit=3";
                String ibody = httpGetText(itunesUrl);
                if (!ibody.isEmpty()) {
                    JSONObject iroot = new JSONObject(ibody);
                    JSONArray res = iroot.optJSONArray("results");
                    if (res != null && res.length() > 0) {
                        JSONObject hit = res.optJSONObject(0);
                        if (hit != null) {
                            String art = hit.optString("artworkUrl100", "");
                            if (!art.isEmpty()) {
                                String localDataUri = downloadAndCachePoster(art.replace("100x100bb", "600x900bb"), q);
                                out.put("poster", localDataUri);
                                out.put("title", hit.optString("trackName", q));
                                String rel = hit.optString("releaseDate", "");
                                if (rel.length() >= 4) {
                                    try { out.put("year", Integer.parseInt(rel.substring(0, 4))); } catch (Exception ignored) {}
                                }
                                out.put("cached", true);
                                return out.toString();
                            }
                        }
                    }
                }
            } catch (Exception ignored) {}
            return out.toString();
        }

        @JavascriptInterface
        public void openVideoExternalById(long mediaId, String filePath) {
            runOnUiThread(() -> {
                try {
                    Uri videoUri = null;
                    if (mediaId > 0) {
                        videoUri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, mediaId);
                    } else if (filePath != null && !filePath.isEmpty()) {
                        ContentResolver cr = ctx.getContentResolver();
                        String[] proj = { MediaStore.Video.Media._ID };
                        Cursor c = cr.query(
                            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                            proj,
                            MediaStore.Video.Media.DATA + "=?",
                            new String[]{ filePath },
                            null
                        );
                        if (c != null) {
                            if (c.moveToFirst()) {
                                videoUri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, c.getLong(0));
                            }
                            c.close();
                        }
                    }
                    if (videoUri != null) {
                        Intent intent = new Intent(Intent.ACTION_VIEW);
                        intent.setDataAndType(videoUri, "video/*");
                        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                        ctx.startActivity(Intent.createChooser(intent, "Play video with"));
                    }
                } catch (Exception ignored) {}
            });
        }

        @JavascriptInterface
        public void openVideoExternal(String filePath) {
            if (filePath == null || filePath.isEmpty()) return;
            runOnUiThread(() -> {
                try {
                    ContentResolver cr = ctx.getContentResolver();
                    Uri videoUri = null;
                    String[] proj = { MediaStore.Video.Media._ID };
                    Cursor c = cr.query(
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                        proj,
                        MediaStore.Video.Media.DATA + "=?",
                        new String[]{ filePath },
                        null
                    );
                    if (c != null) {
                        if (c.moveToFirst()) {
                            long id = c.getLong(0);
                            videoUri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id);
                        }
                        c.close();
                    }
                    if (videoUri != null) {
                        Intent intent = new Intent(Intent.ACTION_VIEW);
                        intent.setDataAndType(videoUri, "video/*");
                        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                        ctx.startActivity(Intent.createChooser(intent, "Play video with"));
                    }
                } catch (Exception ignored) {}
            });
        }

        @JavascriptInterface
        public String getContinueWatchingJson() {
            JSONObject out = new JSONObject();
            try {
                SharedPreferences prefs = ctx.getSharedPreferences("clayhub_vid_pos", Context.MODE_PRIVATE);
                Map<String, ?> all = prefs.getAll();
                if (all != null) {
                    for (String k : all.keySet()) {
                        Object v = all.get(k);
                        if (v instanceof Long) {
                            long ms = (Long) v;
                            if (ms > 3000L) out.put(k, ms);
                        }
                    }
                }
            } catch (Exception ignored) {}
            return out.toString();
        }

        @JavascriptInterface
        public String getOfflineVideosJson() {
            JSONArray arr = new JSONArray();
            Set<String> seenPaths = new HashSet<>();
            try {
                ContentResolver cr = ctx.getContentResolver();
                Uri uri = MediaStore.Video.Media.EXTERNAL_CONTENT_URI;
                String[] proj = {
                    MediaStore.Video.Media._ID,
                    MediaStore.Video.Media.DISPLAY_NAME,
                    MediaStore.Video.Media.DURATION,
                    MediaStore.Video.Media.SIZE,
                    MediaStore.Video.Media.DATA
                };
                Cursor c = cr.query(uri, proj, null, null, MediaStore.Video.Media.DATE_ADDED + " DESC");
                if (c != null) {
                    while (c.moveToNext()) {
                        long mediaId = c.getLong(0);
                        String name = c.getString(1);
                        long dur = c.getLong(2);
                        long size = c.getLong(3);
                        String dataPath = c.getString(4);
                        if (dataPath == null) continue;
                        File f = new File(dataPath);
                        if (!f.exists()) continue;
                        seenPaths.add(f.getAbsolutePath());
                        String folder = (f.getParentFile() != null) ? f.getParentFile().getName() : "Movies";
                        String thumbB64 = extractVideoThumbBase64(cr, mediaId, dataPath);

                        JSONObject obj = new JSONObject();
                        obj.put("mediaId", mediaId);
                        obj.put("title", name != null ? name : f.getName());
                        obj.put("durationMs", dur);
                        obj.put("sizeMb", String.format(Locale.US, "%.1f", size / (1024.0 * 1024.0)));
                        obj.put("folder", folder);
                        obj.put("path", dataPath);
                        obj.put("thumbBase64", thumbB64);
                        arr.put(obj);
                    }
                    c.close();
                }

                // Direct folder fallback for newly downloaded movies/videos not yet indexed by MediaStore
                File root = Environment.getExternalStorageDirectory();
                if (root != null && root.exists()) {
                    String[] dirs = {"Download", "Movies", "DCIM", "Telegram/Telegram Video", "Documents", "ADM", "1DM", "Snaptube/download/SnapTube Video", "VidMate/download"};
                    String[] videoExts = {".mp4", ".mkv", ".webm", ".avi", ".mov", ".3gp", ".ts", ".m4v"};
                    List<File> extra = new ArrayList<>();
                    for (String d : dirs) {
                        collectMediaFiles(new File(root, d), 0, videoExts, 500000L, seenPaths, extra);
                    }
                    Collections.sort(extra, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
                    List<String> toScan = new ArrayList<>();
                    for (File f : extra) {
                        String p = f.getAbsolutePath();
                        toScan.add(p);
                        String folder = (f.getParentFile() != null) ? f.getParentFile().getName() : "Movies";
                        String thumbB64 = extractVideoThumbBase64(cr, 0L, p);
                        JSONObject obj = new JSONObject();
                        obj.put("mediaId", 0);
                        obj.put("title", f.getName());
                        obj.put("durationMs", 0L);
                        obj.put("sizeMb", String.format(Locale.US, "%.1f", f.length() / (1024.0 * 1024.0)));
                        obj.put("folder", folder);
                        obj.put("path", p);
                        obj.put("thumbBase64", thumbB64);
                        arr.put(obj);
                    }
                    if (!toScan.isEmpty()) {
                        try {
                            MediaScannerConnection.scanFile(ctx, toScan.toArray(new String[0]), null, null);
                        } catch (Exception ignored) {}
                    }
                }
            } catch (Exception ignored) {}
            return arr.toString();
        }
    }
}
