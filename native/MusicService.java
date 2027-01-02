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
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Icon;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.MediaMetadataRetriever;
import android.media.MediaPlayer;
import android.media.audiofx.BassBoost;
import android.media.audiofx.Equalizer;
import android.media.audiofx.LoudnessEnhancer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MusicService extends Service {

    public static final String ACTION_PLAY = "com.clayhub.app.ACTION_PLAY";
    public static final String ACTION_PLAY_INDEX = "com.clayhub.app.ACTION_PLAY_INDEX";
    public static final String ACTION_PAUSE = "com.clayhub.app.ACTION_PAUSE";
    public static final String ACTION_RESUME = "com.clayhub.app.ACTION_RESUME";
    public static final String ACTION_TOGGLE = "com.clayhub.app.ACTION_TOGGLE";
    public static final String ACTION_NEXT = "com.clayhub.app.ACTION_NEXT";
    public static final String ACTION_PREV = "com.clayhub.app.ACTION_PREV";
    public static final String ACTION_SEEK = "com.clayhub.app.ACTION_SEEK";
    public static final String ACTION_MUTE = "com.clayhub.app.ACTION_MUTE";
    public static final String ACTION_EQ = "com.clayhub.app.ACTION_EQ";
    public static final String ACTION_STOP = "com.clayhub.app.ACTION_STOP";

    private static final String CHANNEL_ID = "clayhub_music_playback";
    private static final int NOTIF_ID = 2026;

    public interface ControlListener {
        void onControl(String action);
    }

    public static ControlListener listener = null;
    public static volatile List<String[]> queue = new ArrayList<>(); // [path, title, artist]
    public static volatile String repeat = "off"; // "off", "all", "one"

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
    private static LoudnessEnhancer loudnessEnhancer = null;

    public static volatile int index = 0;
    private boolean playWhenReady = false;
    private boolean resumeOnGain = false;
    private MediaSession mediaSession = null;
    private AudioManager audioManager = null;
    private AudioFocusRequest focusRequest = null;
    private boolean noisyReceiverRegistered = false;
    private final ExecutorService artExecutor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private void emit(String eventName) {
        ControlListener l = listener;
        if (l != null) {
            l.onControl(eventName);
        }
    }

    private final BroadcastReceiver noisyReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent != null && AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) {
                if (isCurrentlyPlaying() || playWhenReady) {
                    pausePlayback();
                }
            }
        }
    };

    private final AudioManager.OnAudioFocusChangeListener focusListener = focusChange -> {
        if (focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            boolean wasPlaying = playWhenReady || isCurrentlyPlaying();
            pausePlayback();
            resumeOnGain = wasPlaying;
        } else if (focusChange == AudioManager.AUDIOFOCUS_LOSS) {
            resumeOnGain = false;
            pausePlayback();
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
            }
        }
    };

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

    public static String getCurrentTitle() {
        return currentTitle;
    }

    public static String getCurrentArtist() {
        return currentArtist;
    }

    public static Bitmap getCurrentArtBitmap() {
        return currentArtBitmap;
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

    private int requestPlaybackAudioFocus() {
        try {
            if (audioManager == null) return AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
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
                return audioManager.requestAudioFocus(focusRequest);
            } else {
                return audioManager.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
            }
        } catch (Exception ignored) {
            return AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        }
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

    private void playAt(int i) {
        List<String[]> q = queue;
        int n = q == null ? 0 : q.size();
        if (n == 0) return;
        index = ((i % n) + n) % n;
        String[] t = q.get(index);
        if (t == null || t.length < 3 || t[0] == null || t[0].isEmpty()) return;
        currentTitle = (t[1] != null && !t[1].isEmpty()) ? t[1] : "ClayHub Music";
        currentArtist = (t[2] != null && !t[2].isEmpty()) ? t[2] : "Offline Library";
        playFile(t[0], 0);
        emit("track:" + index);
        emit("playing");
    }

    private void onEnded() {
        if ("one".equals(repeat)) {
            if (prepared && mediaPlayer != null) {
                playWhenReady = true;
                requestPlaybackAudioFocus();
                mediaPlayer.seekTo(0);
                mediaPlayer.start();
                updateMediaSessionState();
                showForegroundNotif();
                emit("playing");
            } else if (!currentPath.isEmpty()) {
                playFile(currentPath, 0);
                emit("playing");
            }
        } else if ("off".equals(repeat) && (queue == null || index >= queue.size() - 1)) {
            playWhenReady = false;
            emit("paused");
            updateMediaSessionState();
            showForegroundNotif();
        } else {
            playAt(index + 1);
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
                }

                @Override
                public void onPause() {
                    pausePlayback();
                }

                @Override
                public void onSkipToNext() {
                    if (queue != null && !queue.isEmpty()) playAt(index + 1);
                    else emit("next");
                }

                @Override
                public void onSkipToPrevious() {
                    if (queue != null && !queue.isEmpty()) playAt(index - 1);
                    else emit("prev");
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
                }
            });
            mediaSession.setActive(true);
        } catch (Exception ignored) {}
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || intent.getAction() == null) return START_NOT_STICKY;
        String action = intent.getAction();

        if (ACTION_PLAY_INDEX.equals(action)) {
            playAt(intent.getIntExtra("index", 0));
        } else if (ACTION_PLAY.equals(action)) {
            String path = intent.getStringExtra("path");
            String title = intent.getStringExtra("title");
            String artist = intent.getStringExtra("artist");
            int startSec = intent.getIntExtra("startSec", 0);
            if (title != null && !title.isEmpty()) currentTitle = title;
            if (artist != null && !artist.isEmpty()) currentArtist = artist;
            if (path != null && !path.isEmpty()) {
                syncIndexByPath(path);
                playFile(path, startSec);
            }
        } else if (ACTION_PAUSE.equals(action)) {
            pausePlayback();
        } else if (ACTION_RESUME.equals(action)) {
            resumePlayback();
        } else if (ACTION_TOGGLE.equals(action)) {
            if (isCurrentlyPlaying() || playWhenReady) {
                pausePlayback();
            } else {
                resumePlayback();
            }
        } else if (ACTION_NEXT.equals(action)) {
            if (queue != null && !queue.isEmpty()) playAt(index + 1);
            else emit("next");
        } else if (ACTION_PREV.equals(action)) {
            if (queue != null && !queue.isEmpty()) playAt(index - 1);
            else emit("prev");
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
        } else if (ACTION_STOP.equals(action)) {
            stopSelfAndPlayer();
        }

        return START_NOT_STICKY;
    }

    private void syncIndexByPath(String path) {
        List<String[]> q = queue;
        if (q == null || path == null) return;
        for (int i = 0; i < q.size(); i++) {
            String[] row = q.get(i);
            if (row != null && row.length > 0 && path.equals(row[0])) {
                index = i;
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
            if (path == null || path.isEmpty() || !new java.io.File(path).exists()) {
                playWhenReady = false;
                resumeOnGain = false;
                releasePlayer();
                currentPath = "";
                updateMediaSessionState();
                emit("error");
                return;
            }
            if (mediaPlayer != null && path.equals(currentPath)) {
                playWhenReady = true;
                resumeOnGain = false;
                if (!prepared) return;
                int af = requestPlaybackAudioFocus();
                if (af == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                    if (startSec > 0) mediaPlayer.seekTo(startSec * 1000);
                    mediaPlayer.start();
                } else if (af == AudioManager.AUDIOFOCUS_REQUEST_DELAYED) {
                    resumeOnGain = true;
                    playWhenReady = false;
                } else {
                    playWhenReady = false;
                }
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
                    int af = requestPlaybackAudioFocus();
                    if (af == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                        mp.start();
                    } else if (af == AudioManager.AUDIOFOCUS_REQUEST_DELAYED) {
                        resumeOnGain = true;
                        playWhenReady = false;
                    } else {
                        playWhenReady = false;
                    }
                }
                applyHardwareEq();
                updateMediaSessionMetadata();
                updateMediaSessionState();
                showForegroundNotif();
            });
            mediaPlayer.setOnCompletionListener(mp -> {
                playWhenReady = false;
                onEnded();
            });
            mediaPlayer.setOnErrorListener((mp, what, extra) -> {
                playWhenReady = false;
                resumeOnGain = false;
                releasePlayer();
                currentPath = "";
                updateMediaSessionState();
                showForegroundNotif();
                emit("error");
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
            emit("error");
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
            emit("paused");
        } catch (Exception ignored) {}
    }

    private void resumePlayback() {
        playWhenReady = true;
        if (!prepared) {
            emit("playing");
            return;
        }
        try {
            if (mediaPlayer != null && !mediaPlayer.isPlaying()) {
                requestPlaybackAudioFocus();
                mediaPlayer.start();
            }
            updateMediaSessionState();
            showForegroundNotif();
            emit("playing");
        } catch (Exception ignored) {}
    }

    private void releaseAudioEffects() {
        try {
            if (equalizer != null) { equalizer.release(); equalizer = null; }
        } catch (Exception ignored) { equalizer = null; }
        try {
            if (bassBoost != null) { bassBoost.release(); bassBoost = null; }
        } catch (Exception ignored) { bassBoost = null; }
        try {
            if (loudnessEnhancer != null) { loudnessEnhancer.release(); loudnessEnhancer = null; }
        } catch (Exception ignored) { loudnessEnhancer = null; }
    }

    private void applyHardwareEq() {
        try {
            if (!prepared || mediaPlayer == null) return;
            int sessionId = mediaPlayer.getAudioSessionId();
            if (sessionId <= 0) return;
            String p = currentEqPreset == null ? "balanced" : currentEqPreset.toLowerCase();
            boolean isBalanced = !(p.contains("bass") || p.contains("vocal") || p.contains("pop") || p.contains("rock") || p.contains("lo-fi") || p.contains("lofi") || p.contains("warm"));

            if (isBalanced) {
                // Bypass Equalizer/BassBoost on Balanced to avoid Android/MIUI -6dB DSP headroom drop
                try {
                    if (equalizer != null) { equalizer.setEnabled(false); equalizer.release(); equalizer = null; }
                } catch (Exception ignored) { equalizer = null; }
                try {
                    if (bassBoost != null) { bassBoost.setEnabled(false); bassBoost.release(); bassBoost = null; }
                } catch (Exception ignored) { bassBoost = null; }
            } else {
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
                } else {
                    curve = new int[]{350, 250, 100, -150, -300};
                    bassStr = 400;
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
            }

            // Clean loudness normalization so offline MP3s match Spotify/other music players' full volume
            try {
                if (loudnessEnhancer == null) {
                    loudnessEnhancer = new LoudnessEnhancer(sessionId);
                }
                loudnessEnhancer.setTargetGain(isBalanced ? 450 : 550);
                loudnessEnhancer.setEnabled(true);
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

    private Icon icPrev, icPlay, icPause, icNext;

    private Icon getNotifIcon(String kind) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return null;
        if ("prev".equals(kind) && icPrev != null) return icPrev;
        if ("play".equals(kind) && icPlay != null) return icPlay;
        if ("pause".equals(kind) && icPause != null) return icPause;
        if ("next".equals(kind) && icNext != null) return icNext;

        int sz = 72;
        Bitmap bmp = Bitmap.createBitmap(sz, sz, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        float cx = sz * 0.5f, cy = sz * 0.5f;
        float u = (sz * 0.68f) / 20f;

        Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        fill.setColor(0xFFFFFFFF);
        fill.setStyle(Paint.Style.FILL_AND_STROKE);
        fill.setStrokeJoin(Paint.Join.ROUND);
        fill.setStrokeCap(Paint.Cap.ROUND);
        fill.setStrokeWidth(2.4f * u);

        Paint solid = new Paint(Paint.ANTI_ALIAS_FLAG);
        solid.setColor(0xFFFFFFFF);
        solid.setStyle(Paint.Style.FILL);

        if ("play".equals(kind)) {
            Path p = new Path();
            p.moveTo(cx - 4.2f * u, cy - 5.6f * u);
            p.lineTo(cx + 5.4f * u, cy);
            p.lineTo(cx - 4.2f * u, cy + 5.6f * u);
            p.close();
            c.drawPath(p, fill);
        } else if ("pause".equals(kind)) {
            float bw = 3.2f * u, bh = 12.2f * u, gap = 2.4f * u, r = 1.4f * u;
            c.drawRoundRect(new RectF(cx - gap * 0.5f - bw, cy - bh * 0.5f, cx - gap * 0.5f, cy + bh * 0.5f), r, r, solid);
            c.drawRoundRect(new RectF(cx + gap * 0.5f, cy - bh * 0.5f, cx + gap * 0.5f + bw, cy + bh * 0.5f), r, r, solid);
        } else if ("next".equals(kind)) {
            fill.setStrokeWidth(2.0f * u);
            Path p = new Path();
            p.moveTo(cx - 6.0f * u, cy - 4.8f * u);
            p.lineTo(cx + 1.8f * u, cy);
            p.lineTo(cx - 6.0f * u, cy + 4.8f * u);
            p.close();
            c.drawPath(p, fill);
            float barW = 2.1f * u, barH = 11.2f * u, r = 1.05f * u;
            c.drawRoundRect(new RectF(cx + 4.4f * u, cy - barH * 0.5f, cx + 4.4f * u + barW, cy + barH * 0.5f), r, r, solid);
        } else if ("prev".equals(kind)) {
            fill.setStrokeWidth(2.0f * u);
            float barW = 2.1f * u, barH = 11.2f * u, r = 1.05f * u;
            c.drawRoundRect(new RectF(cx - 4.4f * u - barW, cy - barH * 0.5f, cx - 4.4f * u, cy + barH * 0.5f), r, r, solid);
            Path p = new Path();
            p.moveTo(cx + 6.0f * u, cy - 4.8f * u);
            p.lineTo(cx - 1.8f * u, cy);
            p.lineTo(cx + 6.0f * u, cy + 4.8f * u);
            p.close();
            c.drawPath(p, fill);
        }

        Icon icon = Icon.createWithBitmap(bmp);
        if ("prev".equals(kind)) icPrev = icon;
        else if ("play".equals(kind)) icPlay = icon;
        else if ("pause".equals(kind)) icPause = icon;
        else if ("next".equals(kind)) icNext = icon;
        return icon;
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
;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                b.addAction(new Notification.Action.Builder(getNotifIcon("prev"), "Previous", actionIntent(ACTION_PREV, 1)).build())
                    .addAction(new Notification.Action.Builder(getNotifIcon(playing ? "pause" : "play"), playing ? "Pause" : "Play", actionIntent(ACTION_TOGGLE, 2)).build())
                    .addAction(new Notification.Action.Builder(getNotifIcon("next"), "Next", actionIntent(ACTION_NEXT, 3)).build());
            } else {
                b.addAction(android.R.drawable.ic_media_previous, "Previous", actionIntent(ACTION_PREV, 1))
                    .addAction(playing ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play, playing ? "Pause" : "Play", actionIntent(ACTION_TOGGLE, 2))
                    .addAction(android.R.drawable.ic_media_next, "Next", actionIntent(ACTION_NEXT, 3));
            }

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
