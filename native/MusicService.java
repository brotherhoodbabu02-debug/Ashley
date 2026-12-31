package com.clayhub.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Shader;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.MediaMetadataRetriever;
import android.media.MediaPlayer;
import android.media.audiofx.BassBoost;
import android.media.audiofx.Equalizer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MusicService extends Service {

    public static final String ACTION_PLAY = "com.clayhub.app.ACTION_PLAY";
    public static final String ACTION_PAUSE = "com.clayhub.app.ACTION_PAUSE";
    public static final String ACTION_RESUME = "com.clayhub.app.ACTION_RESUME";
    public static final String ACTION_TOGGLE = "com.clayhub.app.ACTION_TOGGLE";
    public static final String ACTION_NEXT = "com.clayhub.app.ACTION_NEXT";
    public static final String ACTION_PREV = "com.clayhub.app.ACTION_PREV";
    public static final String ACTION_SEEK = "com.clayhub.app.ACTION_SEEK";
    public static final String ACTION_MUTE = "com.clayhub.app.ACTION_MUTE";
    public static final String ACTION_EQ = "com.clayhub.app.ACTION_EQ";
    public static final String ACTION_SET_QUEUE = "com.clayhub.app.ACTION_SET_QUEUE";
    public static final String ACTION_STOP = "com.clayhub.app.ACTION_STOP";

    private static final String CHANNEL_ID = "clayhub_music_playback";
    private static final int NOTIF_ID = 2026;

    public interface ControlListener {
        void onControl(String action);
    }

    public static ControlListener listener = null;
    private static MediaPlayer mediaPlayer = null;
    private static volatile boolean prepared = false;
    private static String currentPath = "";
    private static String currentTitle = "ClayHub Music";
    private static String currentArtist = "Offline Library";
    private static Bitmap currentArtBitmap = null;
    private static boolean isMuted = false;
    private static String currentEqPreset = "Balanced";
    private static Equalizer equalizer = null;
    private static BassBoost bassBoost = null;

    // Native background queue fallback when Activity is closed
    private static String[] queuePaths = new String[0];
    private static String[] queueTitles = new String[0];
    private static String[] queueArtists = new String[0];
    private static int queueIndex = -1;

    private boolean playWhenReady = false;
    private boolean resumeOnGain = false;
    private MediaSession mediaSession = null;
    private AudioManager audioManager = null;
    private AudioFocusRequest focusRequest = null;
    private boolean noisyReceiverRegistered = false;
    private final ExecutorService artExecutor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private final BroadcastReceiver noisyReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent != null && AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) {
                if (isCurrentlyPlaying() || playWhenReady) {
                    pausePlayback();
                    notifyState("paused");
                }
            }
        }
    };

    private final AudioManager.OnAudioFocusChangeListener focusListener = focusChange -> {
        if (focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            boolean wasPlaying = playWhenReady || isCurrentlyPlaying();
            pausePlayback();
            resumeOnGain = wasPlaying;
            notifyState("paused");
        } else if (focusChange == AudioManager.AUDIOFOCUS_LOSS) {
            resumeOnGain = false;
            pausePlayback();
            notifyState("paused");
        } else if (focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
            try {
                if (prepared && mediaPlayer != null && !isMuted) {
                    mediaPlayer.setVolume(0.25f, 0.25f);
                }
            } catch (Exception ignored) {}
        } else if (focusChange == AudioManager.AUDIOFOCUS_GAIN) {
            try {
                if (prepared && mediaPlayer != null && !isMuted) {
                    mediaPlayer.setVolume(1.0f, 1.0f);
                }
            } catch (Exception ignored) {}
            if (resumeOnGain) {
                resumeOnGain = false;
                resumePlayback();
                notifyState("playing");
            }
        }
    };

    private void notifyState(String eventName) {
        ControlListener l = listener;
        if (l != null) {
            l.onControl(eventName);
        }
    }

    public static boolean isCurrentlyPlaying() {
        try {
            return prepared && mediaPlayer != null && mediaPlayer.isPlaying();
        } catch (Exception e) {
            return false;
        }
    }

    public static int getCurrentPositionMs() {
        try {
            return (prepared && mediaPlayer != null) ? mediaPlayer.getCurrentPosition() : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    public static int getDurationMs() {
        try {
            return (prepared && mediaPlayer != null) ? mediaPlayer.getDuration() : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    public static String getCurrentPath() {
        return currentPath;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        createNotificationChannel();
        initMediaSession();
        try {
            IntentFilter filter = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(noisyReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(noisyReceiver, filter);
            }
            noisyReceiverRegistered = true;
        } catch (Exception ignored) {}
    }

    private void requestPlaybackAudioFocus() {
        try {
            if (audioManager == null) return;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build();
                focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(attrs)
                    .setAcceptsDelayedFocusGain(true)
                    .setOnAudioFocusChangeListener(focusListener)
                    .build();
                audioManager.requestAudioFocus(focusRequest);
            } else {
                audioManager.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
            }
        } catch (Exception ignored) {}
    }

    private void abandonPlaybackAudioFocus() {
        try {
            if (audioManager == null) return;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && focusRequest != null) {
                audioManager.abandonAudioFocusRequest(focusRequest);
            } else {
                audioManager.abandonAudioFocus(focusListener);
            }
        } catch (Exception ignored) {}
    }

    private void handleSkip(int delta) {
        if (listener != null) {
            listener.onControl(delta > 0 ? "next" : "prev");
            return;
        }
        // Fallback: Activity is closed/backgrounded, advance native queue directly
        if (queuePaths != null && queuePaths.length > 0) {
            int nextIdx = (queueIndex + delta) % queuePaths.length;
            if (nextIdx < 0) nextIdx += queuePaths.length;
            queueIndex = nextIdx;
            currentTitle = queueTitles[queueIndex];
            currentArtist = queueArtists[queueIndex];
            playFile(queuePaths[queueIndex], 0);
        }
    }

    private void initMediaSession() {
        try {
            mediaSession = new MediaSession(this, "ClayHubMusicSession");
            mediaSession.setFlags(
                MediaSession.FLAG_HANDLES_MEDIA_BUTTONS |
                MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS
            );
            mediaSession.setCallback(new MediaSession.Callback() {
                @Override
                public void onPlay() {
                    resumePlayback();
                    notifyState("playing");
                }

                @Override
                public void onPause() {
                    pausePlayback();
                    notifyState("paused");
                }

                @Override
                public void onSkipToNext() {
                    handleSkip(1);
                }

                @Override
                public void onSkipToPrevious() {
                    handleSkip(-1);
                }

                @Override
                public void onSeekTo(long pos) {
                    try {
                        if (prepared && mediaPlayer != null) {
                            mediaPlayer.seekTo((int) Math.max(0, pos));
                            updateMediaSessionState();
                            showForegroundNotif();
                        }
                    } catch (Exception ignored) {}
                }

                @Override
                public void onStop() {
                    pausePlayback();
                    notifyState("paused");
                }
            });
            mediaSession.setActive(true);
        } catch (Exception ignored) {}
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || intent.getAction() == null) return START_NOT_STICKY;
        String action = intent.getAction();

        if (ACTION_PLAY.equals(action)) {
            String path = intent.getStringExtra("path");
            String title = intent.getStringExtra("title");
            String artist = intent.getStringExtra("artist");
            int startSec = intent.getIntExtra("startSec", 0);
            if (title != null && !title.isEmpty()) currentTitle = title;
            if (artist != null && !artist.isEmpty()) currentArtist = artist;
            if (path != null && !path.isEmpty()) {
                syncQueueIndex(path);
                playFile(path, startSec);
            }
        } else if (ACTION_PAUSE.equals(action)) {
            pausePlayback();
        } else if (ACTION_RESUME.equals(action)) {
            resumePlayback();
        } else if (ACTION_TOGGLE.equals(action)) {
            if (isCurrentlyPlaying() || playWhenReady) {
                pausePlayback();
                notifyState("paused");
            } else {
                resumePlayback();
                notifyState("playing");
            }
        } else if (ACTION_NEXT.equals(action)) {
            handleSkip(1);
        } else if (ACTION_PREV.equals(action)) {
            handleSkip(-1);
        } else if (ACTION_SEEK.equals(action)) {
            int sec = intent.getIntExtra("sec", 0);
            try {
                if (prepared && mediaPlayer != null) {
                    mediaPlayer.seekTo(Math.max(0, sec * 1000));
                    updateMediaSessionState();
                    showForegroundNotif();
                }
            } catch (Exception ignored) {}
        } else if (ACTION_MUTE.equals(action)) {
            isMuted = intent.getBooleanExtra("muted", false);
            try {
                if (prepared && mediaPlayer != null) {
                    float vol = isMuted ? 0.0f : 1.0f;
                    mediaPlayer.setVolume(vol, vol);
                }
            } catch (Exception ignored) {}
        } else if (ACTION_EQ.equals(action)) {
            String preset = intent.getStringExtra("preset");
            if (preset != null && !preset.isEmpty()) {
                currentEqPreset = preset;
                applyHardwareEq();
            }
        } else if (ACTION_SET_QUEUE.equals(action)) {
            String qJson = intent.getStringExtra("queueJson");
            int idx = intent.getIntExtra("currentIndex", -1);
            loadNativeQueue(qJson, idx);
        } else if (ACTION_STOP.equals(action)) {
            stopSelfAndPlayer();
        }

        return START_NOT_STICKY;
    }

    private void loadNativeQueue(String qJson, int idx) {
        if (qJson == null || qJson.isEmpty()) return;
        try {
            JSONArray arr = new JSONArray(qJson);
            int n = arr.length();
            String[] paths = new String[n];
            String[] titles = new String[n];
            String[] artists = new String[n];
            for (int i = 0; i < n; i++) {
                JSONObject o = arr.optJSONObject(i);
                paths[i] = o != null ? o.optString("path", "") : "";
                titles[i] = o != null ? o.optString("title", "ClayHub Music") : "ClayHub Music";
                artists[i] = o != null ? o.optString("artist", "Offline Library") : "Offline Library";
            }
            queuePaths = paths;
            queueTitles = titles;
            queueArtists = artists;
            queueIndex = (idx >= 0 && idx < n) ? idx : 0;
        } catch (Exception ignored) {}
    }

    private void syncQueueIndex(String path) {
        if (queuePaths == null || path == null) return;
        for (int i = 0; i < queuePaths.length; i++) {
            if (path.equals(queuePaths[i])) {
                queueIndex = i;
                return;
            }
        }
    }

    private void loadAlbumArtAsync(final String targetPath) {
        currentArtBitmap = createFallbackArtwork();
        artExecutor.execute(() -> {
            Bitmap bmp = extractAlbumArt(targetPath);
            mainHandler.post(() -> {
                if (targetPath != null && targetPath.equals(currentPath)) {
                    currentArtBitmap = bmp;
                    updateMediaSessionMetadata();
                    showForegroundNotif();
                }
            });
        });
    }

    private Bitmap extractAlbumArt(String path) {
        MediaMetadataRetriever mmr = null;
        try {
            mmr = new MediaMetadataRetriever();
            mmr.setDataSource(path);
            byte[] pic = mmr.getEmbeddedPicture();
            if (pic != null && pic.length > 0) {
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(pic, 0, pic.length, opts);
                int sample = 1;
                while (opts.outWidth / sample > 512 || opts.outHeight / sample > 512) {
                    sample *= 2;
                }
                opts.inJustDecodeBounds = false;
                opts.inSampleSize = sample;
                Bitmap bmp = BitmapFactory.decodeByteArray(pic, 0, pic.length, opts);
                if (bmp != null) return bmp;
            }
        } catch (Exception ignored) {
        } finally {
            if (mmr != null) {
                try { mmr.release(); } catch (Exception ignored) {}
            }
        }
        return createFallbackArtwork();
    }

    private Bitmap createFallbackArtwork() {
        try {
            int size = 400;
            Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bmp);
            Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
            bg.setShader(new LinearGradient(
                0, 0, size, size,
                new int[]{0xFF2B4C59, 0xFF629F95, 0xFFF28A63},
                new float[]{0f, 0.55f, 1f},
                Shader.TileMode.CLAMP
            ));
            c.drawRect(0, 0, size, size, bg);

            Paint circle = new Paint(Paint.ANTI_ALIAS_FLAG);
            circle.setColor(0x33FFFFFF);
            c.drawCircle(size / 2f, size / 2f, 115f, circle);

            Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
            text.setColor(0xFFFFFFFF);
            text.setTextSize(150f);
            text.setTextAlign(Paint.Align.CENTER);
            c.drawText("\u266B", size / 2f, size / 2f + 54f, text);
            return bmp;
        } catch (Exception e) {
            return null;
        }
    }

    private void updateMediaSessionMetadata() {
        if (mediaSession == null) return;
        try {
            MediaMetadata.Builder mb = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, currentTitle)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, currentArtist)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, Math.max(0, getDurationMs()));
            if (currentArtBitmap != null) {
                mb.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, currentArtBitmap);
                mb.putBitmap(MediaMetadata.METADATA_KEY_ART, currentArtBitmap);
            }
            mediaSession.setMetadata(mb.build());
        } catch (Exception ignored) {}
    }

    private void updateMediaSessionState() {
        if (mediaSession == null) return;
        try {
            boolean playing = isCurrentlyPlaying();
            long actions = PlaybackState.ACTION_PLAY
                | PlaybackState.ACTION_PAUSE
                | PlaybackState.ACTION_PLAY_PAUSE
                | PlaybackState.ACTION_SKIP_TO_NEXT
                | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                | PlaybackState.ACTION_SEEK_TO
                | PlaybackState.ACTION_STOP;
            PlaybackState ps = new PlaybackState.Builder()
                .setActions(actions)
                .setState(
                    playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                    Math.max(0, getCurrentPositionMs()),
                    playing ? 1.0f : 0.0f
                )
                .build();
            mediaSession.setPlaybackState(ps);
        } catch (Exception ignored) {}
    }

    private void playFile(String path, int startSec) {
        try {
            if (mediaPlayer != null && path.equals(currentPath)) {
                playWhenReady = true;
                resumeOnGain = false;
                if (!prepared) return;
                requestPlaybackAudioFocus();
                if (startSec > 0) mediaPlayer.seekTo(startSec * 1000);
                mediaPlayer.start();
                updateMediaSessionMetadata();
                updateMediaSessionState();
                showForegroundNotif();
                return;
            }
            releasePlayer();
            currentPath = path;
            playWhenReady = true;
            resumeOnGain = false;
            prepared = false;
            loadAlbumArtAsync(path);

            mediaPlayer = new MediaPlayer();
            mediaPlayer.setWakeMode(getApplicationContext(), PowerManager.PARTIAL_WAKE_LOCK);
            mediaPlayer.setAudioAttributes(
                new AudioAttributes.Builder()
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .build()
            );
            mediaPlayer.setDataSource(path);
            mediaPlayer.setOnPreparedListener(mp -> {
                prepared = true;
                float vol = isMuted ? 0.0f : 1.0f;
                mp.setVolume(vol, vol);
                if (startSec > 0) mp.seekTo(startSec * 1000);
                if (playWhenReady) {
                    requestPlaybackAudioFocus();
                    mp.start();
                }
                applyHardwareEq();
                updateMediaSessionMetadata();
                updateMediaSessionState();
                showForegroundNotif();
            });
            mediaPlayer.setOnCompletionListener(mp -> {
                playWhenReady = false;
                if (listener != null) {
                    listener.onControl("ended");
                } else {
                    handleSkip(1);
                }
            });
            mediaPlayer.setOnErrorListener((mp, what, extra) -> {
                playWhenReady = false;
                resumeOnGain = false;
                releasePlayer();
                currentPath = "";
                updateMediaSessionState();
                showForegroundNotif();
                notifyState("error");
                return true;
            });
            mediaPlayer.prepareAsync();
            updateMediaSessionMetadata();
            updateMediaSessionState();
            showForegroundNotif();
        } catch (Exception e) {
            playWhenReady = false;
            releasePlayer();
            currentPath = "";
            notifyState("error");
        }
    }

    private void pausePlayback() {
        playWhenReady = false;
        resumeOnGain = false;
        try {
            if (prepared && mediaPlayer != null && mediaPlayer.isPlaying()) {
                mediaPlayer.pause();
            }
            updateMediaSessionState();
            showForegroundNotif();
        } catch (Exception ignored) {}
    }

    private void resumePlayback() {
        playWhenReady = true;
        if (!prepared) return;
        try {
            if (mediaPlayer != null && !mediaPlayer.isPlaying()) {
                requestPlaybackAudioFocus();
                mediaPlayer.start();
            }
            updateMediaSessionState();
            showForegroundNotif();
        } catch (Exception ignored) {}
    }

    private void releaseAudioEffects() {
        try {
            if (equalizer != null) { equalizer.release(); equalizer = null; }
        } catch (Exception ignored) { equalizer = null; }
        try {
            if (bassBoost != null) { bassBoost.release(); bassBoost = null; }
        } catch (Exception ignored) { bassBoost = null; }
    }

    private void applyHardwareEq() {
        try {
            if (!prepared || mediaPlayer == null) return;
            int sessionId = mediaPlayer.getAudioSessionId();
            if (sessionId <= 0) return;
            if (equalizer == null) {
                equalizer = new Equalizer(0, sessionId);
                equalizer.setEnabled(true);
            }
            if (bassBoost == null) {
                bassBoost = new BassBoost(0, sessionId);
                bassBoost.setEnabled(true);
            }
            short bands = equalizer.getNumberOfBands();
            short[] range = equalizer.getBandLevelRange();
            short minLv = range[0];
            short maxLv = range[1];
            String p = currentEqPreset == null ? "balanced" : currentEqPreset.toLowerCase();
            int[] curve;
            short bassStr = 0;
            if (p.contains("bass")) {
                curve = new int[]{650, 400, 50, 100, 200};
                bassStr = 750;
            } else if (p.contains("vocal")) {
                curve = new int[]{-150, 100, 450, 400, 150};
                bassStr = 100;
            } else if (p.contains("pop")) {
                curve = new int[]{200, 350, 200, 300, 400};
                bassStr = 350;
            } else if (p.contains("rock")) {
                curve = new int[]{450, 250, -100, 300, 500};
                bassStr = 450;
            } else if (p.contains("lo-fi") || p.contains("lofi") || p.contains("warm")) {
                curve = new int[]{350, 250, 100, -150, -300};
                bassStr = 400;
            } else {
                curve = new int[]{0, 0, 0, 0, 0};
                bassStr = 0;
            }
            for (short b = 0; b < bands; b++) {
                int target = curve[Math.min(b, curve.length - 1)];
                short clamped = (short) Math.max(minLv, Math.min(maxLv, target));
                equalizer.setBandLevel(b, clamped);
            }
            try {
                if (bassBoost.getStrengthSupported()) {
                    bassBoost.setStrength(bassStr);
                }
            } catch (Exception ignored) {}
        } catch (Exception ignored) {}
    }

    private void releasePlayer() {
        prepared = false;
        releaseAudioEffects();
        try {
            if (mediaPlayer != null) {
                if (mediaPlayer.isPlaying()) mediaPlayer.stop();
                mediaPlayer.reset();
                mediaPlayer.release();
                mediaPlayer = null;
            }
        } catch (Exception ignored) {
            mediaPlayer = null;
        }
    }

    private void stopSelfAndPlayer() {
        playWhenReady = false;
        resumeOnGain = false;
        releasePlayer();
        stopForeground(true);
        stopSelf();
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID,
                "ClayHub Music Playback",
                NotificationManager.IMPORTANCE_LOW
            );
            ch.setDescription("Spotify-style rich media player controls for ClayHub");
            ch.setShowBadge(false);
            ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    private PendingIntent actionIntent(String action, int reqCode) {
        Intent i = new Intent(this, MusicService.class);
        i.setAction(action);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getService(this, reqCode, i, flags);
    }

    private void showForegroundNotif() {
        try {
            Intent openApp = new Intent(this, MainActivity.class);
            openApp.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            PendingIntent contentPi = PendingIntent.getActivity(
                this, 0, openApp, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
            );

            boolean playing = isCurrentlyPlaying() || playWhenReady;
            Notification.Builder b = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);

            b.setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle(currentTitle)
                .setContentText(currentArtist)
                .setSubText("ClayHub Music")
                .setContentIntent(contentPi)
                .setOngoing(playing)
                .setOnlyAlertOnce(true)
                .setColor(0xFFF28A63)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .addAction(android.R.drawable.ic_media_previous, "Previous", actionIntent(ACTION_PREV, 1))
                .addAction(
                    playing ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play,
                    playing ? "Pause" : "Play",
                    actionIntent(ACTION_TOGGLE, 2)
                )
                .addAction(android.R.drawable.ic_media_next, "Next", actionIntent(ACTION_NEXT, 3));

            if (currentArtBitmap != null) {
                b.setLargeIcon(currentArtBitmap);
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                b.setColorized(true);
            }

            Notification.MediaStyle style = new Notification.MediaStyle()
                .setShowActionsInCompactView(0, 1, 2);
            if (mediaSession != null) {
                style.setMediaSession(mediaSession.getSessionToken());
            }
            b.setStyle(style);

            Notification notif = b.build();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTIF_ID, notif);
            }
        } catch (Exception ignored) {}
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        artExecutor.shutdownNow();
        if (noisyReceiverRegistered) {
            try { unregisterReceiver(noisyReceiver); } catch (Exception ignored) {}
            noisyReceiverRegistered = false;
        }
        abandonPlaybackAudioFocus();
        releasePlayer();
        if (mediaSession != null) {
            try {
                mediaSession.setActive(false);
                mediaSession.release();
            } catch (Exception ignored) {}
            mediaSession = null;
        }
        super.onDestroy();
    }
}
