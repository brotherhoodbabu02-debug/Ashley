package com.clayhub.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

public class MusicService extends Service {

    public static final String ACTION_PLAY = "com.clayhub.app.ACTION_PLAY";
    public static final String ACTION_PAUSE = "com.clayhub.app.ACTION_PAUSE";
    public static final String ACTION_RESUME = "com.clayhub.app.ACTION_RESUME";
    public static final String ACTION_TOGGLE = "com.clayhub.app.ACTION_TOGGLE";
    public static final String ACTION_NEXT = "com.clayhub.app.ACTION_NEXT";
    public static final String ACTION_PREV = "com.clayhub.app.ACTION_PREV";
    public static final String ACTION_SEEK = "com.clayhub.app.ACTION_SEEK";
    public static final String ACTION_MUTE = "com.clayhub.app.ACTION_MUTE";
    public static final String ACTION_STOP = "com.clayhub.app.ACTION_STOP";

    private static final String CHANNEL_ID = "clayhub_music_playback";
    private static final int NOTIF_ID = 2026;

    public interface ControlListener {
        void onControl(String action);
    }

    public static ControlListener listener = null;
    private static MediaPlayer mediaPlayer = null;
    private static String currentPath = "";
    private static String currentTitle = "ClayHub Music";
    private static String currentArtist = "Offline Library";
    private static boolean isMuted = false;

    public static boolean isCurrentlyPlaying() {
        try {
            return mediaPlayer != null && mediaPlayer.isPlaying();
        } catch (Exception e) {
            return false;
        }
    }

    public static int getCurrentPositionMs() {
        try {
            return mediaPlayer != null ? mediaPlayer.getCurrentPosition() : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    public static int getDurationMs() {
        try {
            return mediaPlayer != null ? mediaPlayer.getDuration() : 0;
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
        createNotificationChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || intent.getAction() == null) return START_STICKY;
        String action = intent.getAction();

        if (ACTION_PLAY.equals(action)) {
            String path = intent.getStringExtra("path");
            String title = intent.getStringExtra("title");
            String artist = intent.getStringExtra("artist");
            int startSec = intent.getIntExtra("startSec", 0);
            if (title != null && !title.isEmpty()) currentTitle = title;
            if (artist != null && !artist.isEmpty()) currentArtist = artist;
            if (path != null && !path.isEmpty()) {
                playFile(path, startSec);
            }
        } else if (ACTION_PAUSE.equals(action)) {
            pausePlayback();
        } else if (ACTION_RESUME.equals(action)) {
            resumePlayback();
        } else if (ACTION_TOGGLE.equals(action)) {
            if (isCurrentlyPlaying()) {
                pausePlayback();
            } else {
                resumePlayback();
            }
            if (listener != null) listener.onControl("toggle");
        } else if (ACTION_NEXT.equals(action)) {
            if (listener != null) listener.onControl("next");
        } else if (ACTION_PREV.equals(action)) {
            if (listener != null) listener.onControl("prev");
        } else if (ACTION_SEEK.equals(action)) {
            int sec = intent.getIntExtra("sec", 0);
            try {
                if (mediaPlayer != null) mediaPlayer.seekTo(Math.max(0, sec * 1000));
            } catch (Exception ignored) {}
        } else if (ACTION_MUTE.equals(action)) {
            isMuted = intent.getBooleanExtra("muted", false);
            try {
                if (mediaPlayer != null) {
                    float vol = isMuted ? 0.0f : 1.0f;
                    mediaPlayer.setVolume(vol, vol);
                }
            } catch (Exception ignored) {}
        } else if (ACTION_STOP.equals(action)) {
            stopSelfAndPlayer();
        }

        return START_STICKY;
    }

    private void playFile(String path, int startSec) {
        try {
            if (mediaPlayer != null && path.equals(currentPath)) {
                if (startSec > 0) mediaPlayer.seekTo(startSec * 1000);
                mediaPlayer.start();
                showForegroundNotif();
                return;
            }
            releasePlayer();
            currentPath = path;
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
                float vol = isMuted ? 0.0f : 1.0f;
                mp.setVolume(vol, vol);
                if (startSec > 0) mp.seekTo(startSec * 1000);
                mp.start();
                showForegroundNotif();
            });
            mediaPlayer.setOnCompletionListener(mp -> {
                if (listener != null) listener.onControl("ended");
            });
            mediaPlayer.setOnErrorListener((mp, what, extra) -> true);
            mediaPlayer.prepareAsync();
            showForegroundNotif();
        } catch (Exception ignored) {}
    }

    private void pausePlayback() {
        try {
            if (mediaPlayer != null && mediaPlayer.isPlaying()) {
                mediaPlayer.pause();
            }
            showForegroundNotif();
        } catch (Exception ignored) {}
    }

    private void resumePlayback() {
        try {
            if (mediaPlayer != null && !mediaPlayer.isPlaying()) {
                mediaPlayer.start();
            }
            showForegroundNotif();
        } catch (Exception ignored) {}
    }

    private void releasePlayer() {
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
            ch.setDescription("Background music controls for ClayHub");
            ch.setShowBadge(false);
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

            boolean playing = isCurrentlyPlaying();
            Notification.Builder b = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);

            b.setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle(currentTitle)
                .setContentText(currentArtist)
                .setContentIntent(contentPi)
                .setOngoing(playing)
                .setOnlyAlertOnce(true)
                .addAction(android.R.drawable.ic_media_previous, "Prev", actionIntent(ACTION_PREV, 1))
                .addAction(
                    playing ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play,
                    playing ? "Pause" : "Play",
                    actionIntent(ACTION_TOGGLE, 2)
                )
                .addAction(android.R.drawable.ic_media_next, "Next", actionIntent(ACTION_NEXT, 3));

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                b.setStyle(new Notification.MediaStyle().setShowActionsInCompactView(0, 1, 2));
            }

            Notification notif = b.build();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTIF_ID, notif);
            }
        } catch (Exception ignored) {}
    }

    @Override
    public void onDestroy() {
        releasePlayer();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
