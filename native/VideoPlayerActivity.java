package com.clayhub.app;

import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.database.Cursor;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.text.TextUtils;
import android.app.AlertDialog;
import android.app.PictureInPictureParams;
import android.content.res.Configuration;
import android.util.Rational;
import android.util.TypedValue;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AppCompatActivity;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.TrackGroup;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.Tracks;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.ui.AspectRatioFrameLayout;
import androidx.media3.ui.PlayerView;

import java.io.File;
import java.util.Collections;
import java.util.Locale;

public class VideoPlayerActivity extends AppCompatActivity {

    private ExoPlayer player;
    private PlayerView playerView;
    private FrameLayout hudOverlay;
    private FrameLayout unlockWrap;
    private TextView gestureBadge;
    private LinearLayout meterBox;
    private TextView meterTitle;
    private View meterFill;
    private TextView meterPct;
    private IconButton playPauseBtn;
    private IconButton muteBtn;
    private TextView speedLabel;
    private TextView aspectLabel;
    private TextView subLabel;
    private static final int REQ_SUBTITLE_PICKER = 9104;
    private Uri currentVideoUri;
    private Uri currentSubtitleUri;
    private boolean subtitlesEnabled = true;
    private TextView elapsedView;
    private TextView durationView;
    private SeekBar seekBar;

    private AudioManager audioManager;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private String videoKey = "";
    private boolean isLandscape = false;
    private boolean isLocked = false;
    private boolean hudVisible = true;
    private boolean isDraggingSeek = false;
    private boolean isMuted = false;
    private float savedVolume = 1.0f;
    private int speedIdx = 1;
    private final float[] speeds = new float[]{0.5f, 1.0f, 1.25f, 1.5f, 2.0f};
    private int resizeIdx = 0;
    private final int[] resizeModes = new int[]{
        AspectRatioFrameLayout.RESIZE_MODE_FIT,
        AspectRatioFrameLayout.RESIZE_MODE_ZOOM,
        AspectRatioFrameLayout.RESIZE_MODE_FILL
    };
    private final String[] resizeNames = new String[]{"Fit", "Full / Crop", "Stretch"};

    private float touchStartX = 0f;
    private float touchStartY = 0f;
    private int gestureMode = 0; // 0 = none, 1 = brightness, 2 = volume, 3 = horizontal seek
    private boolean isSpeedBoosting = false;
    private float preBoostSpeed = 1.0f;
    private long seekStartPos = 0L;
    private long pendingSeekPos = -1L;
    private boolean isLoopOn = false;
    private int sleepTimerMins = 0;
    private final Runnable sleepTimerTask = () -> {
        sleepTimerMins = 0;
        if (player != null && player.isPlaying()) player.pause();
        showBadge("Sleep Timer: Paused");
    };
    private float startBrightness = 0.5f;
    private int startVol = 5;
    private int maxVol = 15;

    private final Runnable hideHudTask = () -> setHudVisible(false);
    private final Runnable hideUnlockTask = () -> {
        if (unlockWrap != null) unlockWrap.setVisibility(View.GONE);
    };
    private final Runnable hideBadgeTask = () -> {
        if (gestureBadge != null) gestureBadge.setVisibility(View.GONE);
        if (meterBox != null) meterBox.setVisibility(View.GONE);
    };
    private final Runnable tickTask = new Runnable() {
        @Override
        public void run() {
            updateProgressUi();
            if (player != null && player.isPlaying()) {
                handler.postDelayed(this, 400);
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        isLandscape = getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        if (audioManager != null) {
            maxVol = Math.max(1, audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        }

        long mediaId = getIntent().getLongExtra("mediaId", 0);
        String filePath = getIntent().getStringExtra("filePath");
        String title = getIntent().getStringExtra("title");
        if (title == null || title.isEmpty()) title = "ClayHub Cinema";
        videoKey = (filePath != null && !filePath.isEmpty()) ? filePath : String.valueOf(mediaId);

        Uri videoUri = null;
        if (mediaId > 0) {
            videoUri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, mediaId);
        } else if (filePath != null && !filePath.isEmpty()) {
            videoUri = Uri.fromFile(new File(filePath));
        }
        if (videoUri == null) {
            finish();
            return;
        }

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        // 1. Hardware-accelerated Media3 ExoPlayer surface (custom HUD replaces stock controls)
        playerView = new PlayerView(this);
        playerView.setBackgroundColor(Color.BLACK);
        playerView.setUseController(false);
        playerView.setKeepScreenOn(true);
        playerView.setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_FIT);
        root.addView(playerView, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ));

        // 2. Full-screen Gesture Layer (MX Player / VLC / PLAYit swipes & double-taps)
        View gestureLayer = new View(this);
        gestureLayer.setBackgroundColor(Color.TRANSPARENT);
        setupGestureTouch(gestureLayer);
        root.addView(gestureLayer, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ));

        // 3. Premium Custom Cinema HUD Overlay
        hudOverlay = new FrameLayout(this);
        hudOverlay.setClickable(false);
        buildPremiumHud(hudOverlay, title);
        root.addView(hudOverlay, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ));

        // 4. Floating Gesture Pill (Volume %, Brightness %, Fit/Crop, +/-10s)
        gestureBadge = new TextView(this);
        gestureBadge.setTextColor(Color.WHITE);
        gestureBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        gestureBadge.setTypeface(Typeface.DEFAULT_BOLD);
        gestureBadge.setPadding(dp(20), dp(10), dp(20), dp(10));
        GradientDrawable badgeBg = new GradientDrawable();
        badgeBg.setCornerRadius(dp(24));
        badgeBg.setColor(Color.argb(200, 18, 22, 32));
        badgeBg.setStroke(dp(1), Color.argb(70, 255, 255, 255));
        gestureBadge.setBackground(badgeBg);
        gestureBadge.setVisibility(View.GONE);
        FrameLayout.LayoutParams badgeLp = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER_HORIZONTAL | Gravity.TOP
        );
        badgeLp.topMargin = dp(86);
        root.addView(gestureBadge, badgeLp);

        // 4b. MX Player / VLC style Vertical Brightness & Volume Meter HUD
        meterBox = new LinearLayout(this);
        meterBox.setOrientation(LinearLayout.VERTICAL);
        meterBox.setGravity(Gravity.CENTER_HORIZONTAL);
        meterBox.setPadding(dp(14), dp(14), dp(14), dp(14));
        GradientDrawable mBg = new GradientDrawable();
        mBg.setCornerRadius(dp(22));
        mBg.setColor(Color.argb(210, 16, 20, 30));
        mBg.setStroke(dp(1), Color.argb(75, 255, 255, 255));
        meterBox.setBackground(mBg);
        meterBox.setVisibility(View.GONE);

        meterTitle = new TextView(this);
        meterTitle.setText("VOL");
        meterTitle.setTextColor(Color.WHITE);
        meterTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        meterTitle.setTypeface(Typeface.DEFAULT_BOLD);
        meterBox.addView(meterTitle);

        FrameLayout barTrack = new FrameLayout(this);
        GradientDrawable trackBg = new GradientDrawable();
        trackBg.setCornerRadius(dp(6));
        trackBg.setColor(Color.argb(70, 255, 255, 255));
        barTrack.setBackground(trackBg);
        LinearLayout.LayoutParams btLp = new LinearLayout.LayoutParams(dp(10), dp(130));
        btLp.topMargin = dp(8);
        btLp.bottomMargin = dp(8);
        barTrack.setLayoutParams(btLp);

        meterFill = new View(this);
        GradientDrawable fillBg = new GradientDrawable();
        fillBg.setCornerRadius(dp(6));
        fillBg.setColor(Color.parseColor("#F28A63"));
        meterFill.setBackground(fillBg);
        barTrack.addView(meterFill, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, dp(65), Gravity.BOTTOM
        ));
        meterBox.addView(barTrack);

        meterPct = new TextView(this);
        meterPct.setText("50%");
        meterPct.setTextColor(Color.WHITE);
        meterPct.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        meterPct.setTypeface(Typeface.DEFAULT_BOLD);
        meterBox.addView(meterPct);

        FrameLayout.LayoutParams mbxLp = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        );
        root.addView(meterBox, mbxLp);

        // 5. Screen Lock Unlock Button Overlay
        unlockWrap = new FrameLayout(this);
        unlockWrap.setVisibility(View.GONE);
        LinearLayout unlockPill = new LinearLayout(this);
        unlockPill.setOrientation(LinearLayout.HORIZONTAL);
        unlockPill.setGravity(Gravity.CENTER_VERTICAL);
        unlockPill.setPadding(dp(14), dp(8), dp(16), dp(8));
        GradientDrawable uBg = new GradientDrawable();
        uBg.setCornerRadius(dp(22));
        uBg.setColor(Color.argb(190, 20, 24, 34));
        uBg.setStroke(dp(1), Color.argb(90, 255, 255, 255));
        unlockPill.setBackground(uBg);
        IconButton unlockIcon = new IconButton(this, "lock", dp(20), false);
        unlockPill.addView(unlockIcon);
        TextView unlockTxt = new TextView(this);
        unlockTxt.setText("Unlock");
        unlockTxt.setTextColor(Color.WHITE);
        unlockTxt.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        unlockTxt.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams utLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        );
        utLp.leftMargin = dp(6);
        unlockPill.addView(unlockTxt, utLp);
        unlockPill.setOnClickListener(v -> {
            isLocked = false;
            unlockWrap.setVisibility(View.GONE);
            setHudVisible(true);
            showBadge("Screen Unlocked");
        });
        FrameLayout.LayoutParams upLp = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP | Gravity.START
        );
        upLp.leftMargin = dp(18);
        upLp.topMargin = dp(28);
        unlockWrap.addView(unlockPill, upLp);
        root.addView(unlockWrap, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ));

        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            getWindow().setAttributes(lp);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            getWindow().setDecorFitsSystemWindows(false);
        }
        setContentView(root);
        hideSystemBars();
        getWindow().getDecorView().post(this::hideSystemBars);

        // 6. Initialize Media3 ExoPlayer with auto-resume & auto-.srt detection
        currentVideoUri = videoUri;
        if (filePath != null && !filePath.isEmpty()) {
            int dot = filePath.lastIndexOf('.');
            if (dot > 0) {
                String base = filePath.substring(0, dot);
                File srt1 = new File(base + ".srt");
                File srt2 = new File(base + ".SRT");
                if (srt1.exists() && srt1.canRead()) {
                    currentSubtitleUri = Uri.fromFile(srt1);
                } else if (srt2.exists() && srt2.canRead()) {
                    currentSubtitleUri = Uri.fromFile(srt2);
                }
            }
        }
        if (currentSubtitleUri == null && !videoKey.isEmpty()) {
            try {
                String savedSub = getSharedPreferences("clayhub_vid_sub", MODE_PRIVATE).getString(videoKey, "");
                if (savedSub != null && !savedSub.isEmpty()) {
                    currentSubtitleUri = Uri.parse(savedSub);
                }
            } catch (Exception ignored) {}
        }

        player = new ExoPlayer.Builder(this)
            .setAudioAttributes(
                new AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                true
            )
            .setHandleAudioBecomingNoisy(true)
            .build();
        playerView.setPlayer(player);
        player.setMediaItem(buildMediaItem(currentVideoUri, currentSubtitleUri));
        if (subLabel != null && currentSubtitleUri != null) {
            subLabel.setText("ON");
        }
        player.addListener(new Player.Listener() {
            @Override
            public void onIsPlayingChanged(boolean isPlaying) {
                if (playPauseBtn != null) {
                    playPauseBtn.setIconType(isPlaying ? "pause" : "play");
                }
                handler.removeCallbacks(progressTask);
                updateProgressUi();
                if (isPlaying) {
                    handler.postDelayed(progressTask, 400);
                    scheduleAutoHideHud();
                }
            }

            @Override
            public void onPlayerError(PlaybackException e) {
                showBadge("Can't play this video");
            }

            @Override
            public void onTracksChanged(Tracks t) {
                if (t.containsType(C.TRACK_TYPE_AUDIO) && !t.isTypeSupported(C.TRACK_TYPE_AUDIO)) {
                    showBadge("Audio format not supported");
                }
            }
        });

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (isLocked) {
                    showUnlockTemporarily();
                    showBadge("Unlock screen first");
                } else {
                    finish();
                }
            }
        });

        SharedPreferences prefs = getSharedPreferences("clayhub_vid_pos", MODE_PRIVATE);
        long savedMs = prefs.getLong(videoKey, 0L);
        if (savedMs > 3000L) {
            player.seekTo(savedMs);
        }

        player.prepare();
        player.setPlayWhenReady(true);
        handler.post(tickTask);
        scheduleAutoHideHud();
    }

    private void buildPremiumHud(FrameLayout parent, String title) {
        // --- TOP GRADIENT BAR (Pure minimalist floating white icons matching user's reference icon set) ---
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(14), dp(22), dp(14), dp(18));
        topBar.setBackground(new GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            new int[]{Color.argb(215, 0, 0, 0), Color.TRANSPARENT}
        ));

        IconButton backBtn = new IconButton(this, "back", dp(42), false);
        backBtn.setOnClickListener(v -> finish());
        topBar.addView(backBtn);

        TextView titleView = new TextView(this);
        titleView.setText(title);
        titleView.setTextColor(Color.WHITE);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        tLp.setMargins(dp(8), 0, dp(10), 0);
        topBar.addView(titleView, tLp);

        // Settings / Audio Track icon (gear icon from reference set)
        IconButton settingsBtn = new IconButton(this, "settings", dp(40), false);
        LinearLayout.LayoutParams setLp = new LinearLayout.LayoutParams(dp(40), dp(40));
        setLp.leftMargin = dp(6);
        settingsBtn.setLayoutParams(setLp);
        settingsBtn.setOnClickListener(v -> showVlcSettingsMenu());
        topBar.addView(settingsBtn);

        // Volume / Mute icon (exact reference speaker icon)
        muteBtn = new IconButton(this, "vol_on", dp(40), false);
        LinearLayout.LayoutParams mbLp = new LinearLayout.LayoutParams(dp(40), dp(40));
        mbLp.leftMargin = dp(8);
        muteBtn.setLayoutParams(mbLp);
        muteBtn.setOnClickListener(v -> {
            isMuted = !isMuted;
            if (player != null) {
                if (isMuted) {
                    savedVolume = player.getVolume();
                    player.setVolume(0f);
                } else {
                    player.setVolume(savedVolume > 0f ? savedVolume : 1f);
                }
            }
            muteBtn.setIconType(isMuted ? "vol_off" : "vol_on");
            showBadge(isMuted ? "Muted" : "Sound On");
            scheduleAutoHideHud();
        });
        topBar.addView(muteBtn);

        // Picture-in-Picture icon (exact reference PiP icon)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            IconButton pipBtn = new IconButton(this, "pip", dp(40), false);
            LinearLayout.LayoutParams pipLp = new LinearLayout.LayoutParams(dp(40), dp(40));
            pipLp.leftMargin = dp(8);
            pipBtn.setLayoutParams(pipLp);
            pipBtn.setOnClickListener(v -> enterPipSafe());
            topBar.addView(pipBtn);
        }

        parent.addView(topBar, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP
        ));

        // --- CENTER PURE WHITE REWIND / PLAY-PAUSE / FORWARD ROW (zero circles/blobs) ---
        LinearLayout centerRow = new LinearLayout(this);
        centerRow.setOrientation(LinearLayout.HORIZONTAL);
        centerRow.setGravity(Gravity.CENTER);

        IconButton rwBtn = new IconButton(this, "rewind", dp(48), false);
        rwBtn.setOnClickListener(v -> seekRelative(-10000L));
        centerRow.addView(rwBtn);

        playPauseBtn = new IconButton(this, "pause", dp(56), false);
        LinearLayout.LayoutParams ppLp = new LinearLayout.LayoutParams(dp(56), dp(56));
        ppLp.setMargins(dp(34), 0, dp(34), 0);
        playPauseBtn.setLayoutParams(ppLp);
        playPauseBtn.setOnClickListener(v -> {
            if (player != null) {
                if (player.getPlaybackState() == Player.STATE_ENDED) {
                    player.seekTo(0);
                    player.play();
                } else if (player.isPlaying()) {
                    player.pause();
                } else {
                    player.play();
                }
            }
            scheduleAutoHideHud();
        });
        centerRow.addView(playPauseBtn);

        IconButton fwBtn = new IconButton(this, "forward", dp(48), false);
        fwBtn.setOnClickListener(v -> seekRelative(10000L));
        centerRow.addView(fwBtn);

        parent.addView(centerRow, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        ));

        // --- BOTTOM SEEKBAR & PURE WHITE MINIMALIST ICON BAR ---
        LinearLayout bottomBox = new LinearLayout(this);
        bottomBox.setOrientation(LinearLayout.VERTICAL);
        bottomBox.setPadding(dp(18), dp(22), dp(18), dp(16));
        bottomBox.setBackground(new GradientDrawable(
            GradientDrawable.Orientation.BOTTOM_TOP,
            new int[]{Color.argb(225, 0, 0, 0), Color.TRANSPARENT}
        ));

        LinearLayout seekRow = new LinearLayout(this);
        seekRow.setOrientation(LinearLayout.HORIZONTAL);
        seekRow.setGravity(Gravity.CENTER_VERTICAL);

        elapsedView = new TextView(this);
        elapsedView.setText("0:00");
        elapsedView.setTextColor(Color.WHITE);
        elapsedView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        elapsedView.setTypeface(Typeface.DEFAULT_BOLD);
        seekRow.addView(elapsedView);

        seekBar = new SeekBar(this);
        seekBar.setMax(1000);
        if (seekBar.getProgressDrawable() != null) {
            seekBar.getProgressDrawable().setColorFilter(Color.parseColor("#F28A63"), PorterDuff.Mode.SRC_IN);
        }
        if (seekBar.getThumb() != null) {
            seekBar.getThumb().setColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN);
        }
        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (fromUser && player != null && player.getDuration() > 0) {
                    long target = (player.getDuration() * progress) / 1000L;
                    elapsedView.setText(formatMs(target));
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar sb) {
                isDraggingSeek = true;
                handler.removeCallbacks(hideHudTask);
            }

            @Override
            public void onStopTrackingTouch(SeekBar sb) {
                isDraggingSeek = false;
                if (player != null && player.getDuration() > 0) {
                    long target = (player.getDuration() * sb.getProgress()) / 1000L;
                    player.seekTo(target);
                }
                scheduleAutoHideHud();
            }
        });
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        sbLp.setMargins(dp(10), 0, dp(10), 0);
        seekRow.addView(seekBar, sbLp);

        durationView = new TextView(this);
        durationView.setText("0:00");
        durationView.setTextColor(Color.argb(215, 255, 255, 255));
        durationView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        durationView.setTypeface(Typeface.DEFAULT_BOLD);
        seekRow.addView(durationView);

        bottomBox.addView(seekRow);

        // Pure White Minimalist Bottom Action Row (Lock, Speed, Subtitles VLC-style, Aspect, Rotate)
        LinearLayout actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        actionRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams arLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        );
        arLp.topMargin = dp(8);
        actionRow.setLayoutParams(arLp);

        // Left: Lock icon (exact reference padlock)
        IconButton lockBtn = new IconButton(this, "unlock", dp(40), false);
        lockBtn.setOnClickListener(v -> {
            isLocked = true;
            setHudVisible(false);
            showUnlockTemporarily();
            showBadge("Screen Locked");
        });
        actionRow.addView(lockBtn);

        // Speed icon + tiny 1x label (no pill background)
        LinearLayout speedWrap = new LinearLayout(this);
        speedWrap.setOrientation(LinearLayout.HORIZONTAL);
        speedWrap.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        );
        swLp.leftMargin = dp(12);
        speedWrap.setLayoutParams(swLp);
        IconButton speedIcon = new IconButton(this, "speed", dp(36), false);
        speedWrap.addView(speedIcon);
        speedLabel = new TextView(this);
        speedLabel.setText("1x");
        speedLabel.setTextColor(Color.WHITE);
        speedLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        speedLabel.setTypeface(Typeface.DEFAULT_BOLD);
        speedWrap.addView(speedLabel);
        speedWrap.setOnClickListener(v -> {
            speedIdx = (speedIdx + 1) % speeds.length;
            float sp = speeds[speedIdx];
            if (player != null) player.setPlaybackParameters(new PlaybackParameters(sp));
            String lbl = (sp == 1.0f) ? "1x" : (sp == 2.0f ? "2x" : sp + "x");
            speedLabel.setText(lbl);
            showBadge("Speed " + lbl);
            scheduleAutoHideHud();
        });
        actionRow.addView(speedWrap);

        // Spacer
        View spacer = new View(this);
        actionRow.addView(spacer, new LinearLayout.LayoutParams(0, dp(1), 1f));

        // Right: VLC-style Subtitles (exact reference CC rectangle icon — opens On/Off + Tracks + Pick .srt)
        LinearLayout subWrap = new LinearLayout(this);
        subWrap.setOrientation(LinearLayout.HORIZONTAL);
        subWrap.setGravity(Gravity.CENTER_VERTICAL);
        IconButton subIcon = new IconButton(this, "subtitle", dp(40), false);
        subWrap.addView(subIcon);
        subLabel = new TextView(this);
        subLabel.setText("");
        subLabel.setTextColor(Color.parseColor("#F28A63"));
        subLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        subLabel.setTypeface(Typeface.DEFAULT_BOLD);
        subWrap.addView(subLabel);
        subWrap.setOnClickListener(v -> showVlcSubtitleMenu());
        actionRow.addView(subWrap);

        // Aspect Ratio / Fullscreen Corners icon (exact reference 4-corner icon)
        IconButton aspectBtn = new IconButton(this, "aspect", dp(40), false);
        LinearLayout.LayoutParams abLp = new LinearLayout.LayoutParams(dp(40), dp(40));
        abLp.leftMargin = dp(12);
        aspectBtn.setLayoutParams(abLp);
        aspectBtn.setOnClickListener(v -> {
            resizeIdx = (resizeIdx + 1) % resizeModes.length;
            playerView.setResizeMode(resizeModes[resizeIdx]);
            showBadge("Screen: " + resizeNames[resizeIdx]);
            scheduleAutoHideHud();
        });
        actionRow.addView(aspectBtn);

        // Rotate icon (exact reference phone-rotate icon)
        IconButton rotBtn = new IconButton(this, "rotate", dp(40), false);
        LinearLayout.LayoutParams rbLp = new LinearLayout.LayoutParams(dp(40), dp(40));
        rbLp.leftMargin = dp(12);
        rotBtn.setLayoutParams(rbLp);
        rotBtn.setOnClickListener(v -> {
            isLandscape = !isLandscape;
            setRequestedOrientation(isLandscape
                ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                : ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
            showBadge(isLandscape ? "Landscape Mode" : "Portrait Mode");
            scheduleAutoHideHud();
        });
        actionRow.addView(rotBtn);

        bottomBox.addView(actionRow);

        parent.addView(bottomBox, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM
        ));
    }

    // VLC-Style Subtitle Dialog: Subtitles OFF + All Embedded MKV/MP4 Subtitle Tracks + Select .srt/.vtt File
    private void showVlcSubtitleMenu() {
        if (player == null) return;
        handler.removeCallbacks(hideHudTask);

        final java.util.ArrayList<String> labels = new java.util.ArrayList<>();
        final java.util.ArrayList<Tracks.Group> groups = new java.util.ArrayList<>();
        final java.util.ArrayList<Integer> trackIndices = new java.util.ArrayList<>();

        boolean isTextDisabled = player.getTrackSelectionParameters().disabledTrackTypes.contains(C.TRACK_TYPE_TEXT);
        labels.add((isTextDisabled ? "\u2713 " : "   ") + "Subtitles OFF");
        groups.add(null);
        trackIndices.add(-1);

        Tracks tracks = player.getCurrentTracks();
        int subNum = 1;
        for (Tracks.Group grp : tracks.getGroups()) {
            if (grp.getType() == C.TRACK_TYPE_TEXT) {
                for (int i = 0; i < grp.length; i++) {
                    androidx.media3.common.Format fmt = grp.getTrackFormat(i);
                    String name = fmt.label;
                    if (name == null || name.trim().isEmpty()) {
                        if (fmt.language != null && !fmt.language.trim().isEmpty() && !"und".equalsIgnoreCase(fmt.language)) {
                            name = new Locale(fmt.language).getDisplayLanguage(Locale.ENGLISH);
                        } else {
                            name = "Subtitle Track " + subNum;
                        }
                    }
                    boolean selected = !isTextDisabled && grp.isTrackSelected(i);
                    labels.add((selected ? "\u2713 " : "   ") + name);
                    groups.add(grp);
                    trackIndices.add(i);
                    subNum++;
                }
            }
        }

        labels.add("+ Select subtitle file (.srt / .vtt)");

        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Subtitles (VLC Mode)")
            .setItems(labels.toArray(new String[0]), (dialog, which) -> {
                if (which == 0) {
                    subtitlesEnabled = false;
                    player.setTrackSelectionParameters(
                        player.getTrackSelectionParameters()
                            .buildUpon()
                            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                            .build()
                    );
                    if (subLabel != null) subLabel.setText("");
                    showBadge("Subtitles OFF");
                } else if (which == labels.size() - 1) {
                    openSubtitlePicker();
                } else {
                    Tracks.Group chosenGrp = groups.get(which);
                    int chosenIdx = trackIndices.get(which);
                    if (chosenGrp != null && chosenIdx >= 0) {
                        subtitlesEnabled = true;
                        player.setTrackSelectionParameters(
                            player.getTrackSelectionParameters()
                                .buildUpon()
                                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                                .setOverrideForType(new TrackSelectionOverride(chosenGrp.getMediaTrackGroup(), chosenIdx))
                                .build()
                        );
                        if (subLabel != null) subLabel.setText("ON");
                        showBadge("Subtitles ON");
                    }
                }
                hideSystemBars();
                scheduleAutoHideHud();
            })
            .setOnCancelListener(d -> {
                hideSystemBars();
                scheduleAutoHideHud();
            })
            .show();
    }

    // Full VLC-Style Settings Menu (Audio Track, Subtitles, Sleep Timer, Loop Video, Speed)
    private void showVlcSettingsMenu() {
        if (player == null) return;
        handler.removeCallbacks(hideHudTask);
        String loopLbl = isLoopOn ? "Loop Video: ON" : "Loop Video: OFF";
        String sleepLbl = sleepTimerMins > 0 ? ("Sleep Timer: " + sleepTimerMins + "m") : "Sleep Timer: OFF";
        String curSp = (speeds[speedIdx] == 1.0f) ? "1x" : (speeds[speedIdx] == 2.0f ? "2x" : speeds[speedIdx] + "x");
        String[] items = new String[]{
            "Audio Track (Dual Audio)",
            "Subtitles (On / Off / .srt)",
            sleepLbl,
            loopLbl,
            "Playback Speed (" + curSp + ")"
        };
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Player Settings (VLC)")
            .setItems(items, (dialog, which) -> {
                if (which == 0) {
                    showAudioTrackMenu();
                } else if (which == 1) {
                    showVlcSubtitleMenu();
                } else if (which == 2) {
                    int[] opts = new int[]{0, 15, 30, 60};
                    int next = 0;
                    for (int i = 0; i < opts.length; i++) {
                        if (opts[i] == sleepTimerMins) { next = opts[(i + 1) % opts.length]; break; }
                    }
                    sleepTimerMins = next;
                    handler.removeCallbacks(sleepTimerTask);
                    if (sleepTimerMins > 0) {
                        handler.postDelayed(sleepTimerTask, sleepTimerMins * 60000L);
                        showBadge("Sleep Timer: " + sleepTimerMins + " min");
                    } else {
                        showBadge("Sleep Timer OFF");
                    }
                    hideSystemBars();
                    scheduleAutoHideHud();
                } else if (which == 3) {
                    isLoopOn = !isLoopOn;
                    player.setRepeatMode(isLoopOn ? Player.REPEAT_MODE_ONE : Player.REPEAT_MODE_OFF);
                    showBadge(isLoopOn ? "Loop Video: ON" : "Loop Video: OFF");
                    hideSystemBars();
                    scheduleAutoHideHud();
                } else if (which == 4) {
                    speedIdx = (speedIdx + 1) % speeds.length;
                    float sp = speeds[speedIdx];
                    player.setPlaybackParameters(new PlaybackParameters(sp));
                    String lbl = (sp == 1.0f) ? "1x" : (sp == 2.0f ? "2x" : sp + "x");
                    if (speedLabel != null) speedLabel.setText(lbl);
                    showBadge("Speed " + lbl);
                    hideSystemBars();
                    scheduleAutoHideHud();
                }
            })
            .setOnCancelListener(d -> {
                hideSystemBars();
                scheduleAutoHideHud();
            })
            .show();
    }

    // VLC-Style Audio Track Selector (Dual Audio MKV support via Settings gear icon)
    private void showAudioTrackMenu() {
        if (player == null) return;
        handler.removeCallbacks(hideHudTask);

        final java.util.ArrayList<String> labels = new java.util.ArrayList<>();
        final java.util.ArrayList<Tracks.Group> groups = new java.util.ArrayList<>();
        final java.util.ArrayList<Integer> trackIndices = new java.util.ArrayList<>();

        Tracks tracks = player.getCurrentTracks();
        int audNum = 1;
        for (Tracks.Group grp : tracks.getGroups()) {
            if (grp.getType() == C.TRACK_TYPE_AUDIO) {
                for (int i = 0; i < grp.length; i++) {
                    androidx.media3.common.Format fmt = grp.getTrackFormat(i);
                    String name = fmt.label;
                    if (name == null || name.trim().isEmpty()) {
                        if (fmt.language != null && !fmt.language.trim().isEmpty() && !"und".equalsIgnoreCase(fmt.language)) {
                            name = new Locale(fmt.language).getDisplayLanguage(Locale.ENGLISH);
                        } else {
                            name = "Audio Track " + audNum;
                        }
                    }
                    boolean selected = grp.isTrackSelected(i);
                    labels.add((selected ? "\u2713 " : "   ") + name);
                    groups.add(grp);
                    trackIndices.add(i);
                    audNum++;
                }
            }
        }

        if (labels.isEmpty()) {
            showBadge("Single Audio Track");
            scheduleAutoHideHud();
            return;
        }

        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Audio Track")
            .setItems(labels.toArray(new String[0]), (dialog, which) -> {
                Tracks.Group chosenGrp = groups.get(which);
                int chosenIdx = trackIndices.get(which);
                if (chosenGrp != null && chosenIdx >= 0) {
                    player.setTrackSelectionParameters(
                        player.getTrackSelectionParameters()
                            .buildUpon()
                            .setOverrideForType(new TrackSelectionOverride(chosenGrp.getMediaTrackGroup(), chosenIdx))
                            .build()
                    );
                    showBadge("Audio: " + labels.get(which).trim());
                }
                hideSystemBars();
                scheduleAutoHideHud();
            })
            .setOnCancelListener(d -> {
                hideSystemBars();
                scheduleAutoHideHud();
            })
            .show();
    }

    private void setupGestureTouch(View view) {
        ScaleGestureDetector scaleDetector = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector d) {
                if (isLocked || isSpeedBoosting) return true;
                float sf = d.getScaleFactor();
                if (sf > 1.12f && resizeIdx != 1) {
                    resizeIdx = 1;
                    playerView.setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_ZOOM);
                    showBadge("Zoom: Full / Crop");
                } else if (sf < 0.88f && resizeIdx != 0) {
                    resizeIdx = 0;
                    playerView.setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_FIT);
                    showBadge("Zoom: Fit");
                }
                return true;
            }
        });

        GestureDetector detector = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onSingleTapConfirmed(MotionEvent e) {
                if (isLocked) {
                    showUnlockTemporarily();
                    return true;
                }
                setHudVisible(!hudVisible);
                return true;
            }

            @Override
            public void onLongPress(MotionEvent e) {
                if (isLocked || player == null || gestureMode != 0) return;
                isSpeedBoosting = true;
                preBoostSpeed = speeds[speedIdx];
                player.setPlaybackParameters(new PlaybackParameters(2.0f));
                if (player.getPlaybackState() != Player.STATE_ENDED && !player.isPlaying()) {
                    player.play();
                }
                handler.removeCallbacks(hideBadgeTask);
                if (gestureBadge != null) {
                    gestureBadge.setText("\u23E9 2x Speed");
                    gestureBadge.setVisibility(View.VISIBLE);
                }
            }

            @Override
            public boolean onDoubleTap(MotionEvent e) {
                if (isLocked) return true;
                int w = view.getWidth();
                if (e.getX() < w * 0.45f) {
                    seekRelative(-10000L);
                } else if (e.getX() > w * 0.55f) {
                    seekRelative(10000L);
                } else if (player != null) {
                    if (player.getPlaybackState() == Player.STATE_ENDED) {
                        player.seekTo(0);
                        player.play();
                    } else if (player.isPlaying()) {
                        player.pause();
                    } else {
                        player.play();
                    }
                }
                return true;
            }
        });

        view.setOnTouchListener((v, event) -> {
            scaleDetector.onTouchEvent(event);
            detector.onTouchEvent(event);
            if (isLocked) return true;

            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                touchStartX = event.getX();
                touchStartY = event.getY();
                gestureMode = 0;
                pendingSeekPos = -1L;
                seekStartPos = (player != null) ? player.getCurrentPosition() : 0L;
                WindowManager.LayoutParams lp = getWindow().getAttributes();
                startBrightness = lp.screenBrightness < 0 ? 0.5f : lp.screenBrightness;
                if (audioManager != null) {
                    startVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
                }
            } else if (action == MotionEvent.ACTION_MOVE) {
                if (isSpeedBoosting || event.getPointerCount() > 1) return true;
                float dx = event.getX() - touchStartX;
                float dy = touchStartY - event.getY();
                if (gestureMode == 0) {
                    if (Math.abs(dy) > dp(18) && Math.abs(dy) > Math.abs(dx) * 1.2f) {
                        gestureMode = (touchStartX < v.getWidth() / 2f) ? 1 : 2;
                    } else if (Math.abs(dx) > dp(24) && Math.abs(dx) > Math.abs(dy) * 1.4f) {
                        gestureMode = 3;
                    }
                }
                float h = Math.max(dp(220), v.getHeight() * 0.65f);
                if (gestureMode == 1) {
                    float newBr = Math.max(0.05f, Math.min(1.0f, startBrightness + (dy / h)));
                    WindowManager.LayoutParams lp = getWindow().getAttributes();
                    lp.screenBrightness = newBr;
                    getWindow().setAttributes(lp);
                    showMeter("☀️", Math.round(newBr * 100), true);
                } else if (gestureMode == 2 && audioManager != null) {
                    int deltaVol = Math.round((dy / h) * maxVol);
                    int targetVol = Math.max(0, Math.min(maxVol, startVol + deltaVol));
                    audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0);
                    int pct = Math.round((targetVol * 100f) / maxVol);
                    showMeter("🔊", pct, false);
                } else if (gestureMode == 3 && player != null) {
                    long dur = player.getDuration();
                    float w = Math.max(dp(260), v.getWidth());
                    long deltaMs = Math.round((dx / w) * 90000L);
                    long target = Math.max(0L, seekStartPos + deltaMs);
                    if (dur > 0) target = Math.min(dur, target);
                    pendingSeekPos = target;
                    long secDiff = (target - seekStartPos) / 1000L;
                    String sign = secDiff >= 0 ? "+" : "-";
                    showBadge(formatMs(target) + " (" + sign + Math.abs(secDiff) + "s)");
                }
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                if (isSpeedBoosting) {
                    isSpeedBoosting = false;
                    if (player != null) {
                        player.setPlaybackParameters(new PlaybackParameters(preBoostSpeed));
                    }
                    if (gestureBadge != null) gestureBadge.setVisibility(View.GONE);
                }
                if (gestureMode == 3 && pendingSeekPos >= 0L && player != null) {
                    player.seekTo(pendingSeekPos);
                    updateProgressUi();
                    pendingSeekPos = -1L;
                }
                gestureMode = 0;
            }
            return true;
        });
    }

    private void adjustSystemVolume(int delta) {
        if (audioManager == null) return;
        int cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
        int next = Math.max(0, Math.min(maxVol, cur + delta));
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0);
        int pct = Math.round((next * 100f) / maxVol);
        showMeter("🔊", pct, false);
        scheduleAutoHideHud();
    }

    private void seekRelative(long deltaMs) {
        if (player == null) return;
        long dur = player.getDuration();
        long target = Math.max(0L, player.getCurrentPosition() + deltaMs);
        if (dur > 0) target = Math.min(dur, target);
        player.seekTo(target);
        updateProgressUi();
        showBadge(deltaMs < 0 ? "<< -10s" : "+10s >>");
        scheduleAutoHideHud();
    }

    private void setHudVisible(boolean visible) {
        hudVisible = visible;
        if (hudOverlay != null) {
            hudOverlay.setVisibility(visible ? View.VISIBLE : View.GONE);
        }
        if (visible) scheduleAutoHideHud();
        else handler.removeCallbacks(hideHudTask);
    }

    private void scheduleAutoHideHud() {
        handler.removeCallbacks(hideHudTask);
        if (player != null && player.isPlaying()) {
            handler.postDelayed(hideHudTask, 4000);
        }
    }

    private void showMeter(String iconLabel, int percent, boolean isLeft) {
        if (meterBox == null) return;
        int clamped = Math.max(0, Math.min(100, percent));
        if (gestureBadge != null) gestureBadge.setVisibility(View.GONE);
        meterTitle.setText(iconLabel);
        meterPct.setText(clamped + "%");
        FrameLayout.LayoutParams flp = (FrameLayout.LayoutParams) meterFill.getLayoutParams();
        flp.height = Math.max(dp(4), Math.round((dp(130) * clamped) / 100f));
        meterFill.setLayoutParams(flp);
        FrameLayout.LayoutParams blp = (FrameLayout.LayoutParams) meterBox.getLayoutParams();
        blp.gravity = Gravity.CENTER_VERTICAL | (isLeft ? Gravity.START : Gravity.END);
        blp.leftMargin = isLeft ? dp(28) : 0;
        blp.rightMargin = isLeft ? 0 : dp(28);
        meterBox.setLayoutParams(blp);
        meterBox.setVisibility(View.VISIBLE);
        handler.removeCallbacks(hideBadgeTask);
        handler.postDelayed(hideBadgeTask, 1100);
    }

    private void showBadge(String text) {
        if (meterBox != null) meterBox.setVisibility(View.GONE);
        if (gestureBadge == null) return;
        gestureBadge.setText(text);
        gestureBadge.setVisibility(View.VISIBLE);
        handler.removeCallbacks(hideBadgeTask);
        handler.postDelayed(hideBadgeTask, 1100);
    }

    private void updateProgressUi() {
        if (player == null || isDraggingSeek) return;
        long pos = Math.max(0L, player.getCurrentPosition());
        long dur = Math.max(0L, player.getDuration());
        if (elapsedView != null) elapsedView.setText(formatMs(pos));
        if (durationView != null && dur > 0) durationView.setText(formatMs(dur));
        if (seekBar != null && dur > 0) {
            seekBar.setProgress((int) ((pos * 1000L) / dur));
        }
    }

    private String formatMs(long ms) {
        long totalSec = Math.max(0L, ms / 1000L);
        long hrs = totalSec / 3600L;
        long mins = (totalSec % 3600L) / 60L;
        long secs = totalSec % 60L;
        if (hrs > 0) return String.format(Locale.US, "%d:%02d:%02d", hrs, mins, secs);
        return String.format(Locale.US, "%d:%02d", mins, secs);
    }

    private LinearLayout makeControlPill() {
        LinearLayout pill = new LinearLayout(this);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setPadding(dp(11), dp(7), dp(11), dp(7));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(18));
        bg.setColor(Color.argb(120, 255, 255, 255));
        pill.setBackground(bg);
        return pill;
    }

    private TextView makePillText(String s) {
        TextView tv = new TextView(this);
        tv.setText(s);
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        return tv;
    }

    private int dp(int val) {
        return Math.round(TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, val, getResources().getDisplayMetrics()
        ));
    }

    private void hideSystemBars() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                getWindow().setDecorFitsSystemWindows(false);
                WindowInsetsController ctrl = getWindow().getInsetsController();
                if (ctrl != null) {
                    ctrl.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                    ctrl.hide(WindowInsets.Type.systemBars());
                }
            }
            getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            );
        } catch (Exception ignored) {}
    }

    private void saveProgress() {
        try {
            if (player != null && !videoKey.isEmpty()) {
                long pos = player.getCurrentPosition();
                long dur = player.getDuration();
                SharedPreferences prefs = getSharedPreferences("clayhub_vid_pos", MODE_PRIVATE);
                if (dur > 0 && pos >= dur - 5000L) {
                    prefs.edit().remove(videoKey).apply();
                } else if (pos > 2000L) {
                    prefs.edit().putLong(videoKey, pos).apply();
                }
            }
        } catch (Exception ignored) {}
    }

    private void showUnlockTemporarily() {
        if (unlockWrap == null) return;
        unlockWrap.setVisibility(View.VISIBLE);
        handler.removeCallbacks(hideUnlockTask);
        handler.postDelayed(hideUnlockTask, 3000L);
    }

    private String resolveSubtitleName(Uri uri) {
        if (uri == null) return "";
        if ("content".equalsIgnoreCase(uri.getScheme())) {
            Cursor c = null;
            try {
                c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null);
                if (c != null && c.moveToFirst()) {
                    String name = c.getString(0);
                    if (name != null) return name.toLowerCase(Locale.US);
                }
            } catch (Exception ignored) {
            } finally {
                if (c != null) try { c.close(); } catch (Exception ignored) {}
            }
        }
        return uri.toString().toLowerCase(Locale.US);
    }

    private MediaItem buildMediaItem(Uri videoUri, Uri subUri) {
        MediaItem.Builder mb = new MediaItem.Builder().setUri(videoUri);
        if (subUri != null) {
            String subName = resolveSubtitleName(subUri);
            String mime = subName.endsWith(".vtt") ? MimeTypes.TEXT_VTT : MimeTypes.APPLICATION_SUBRIP;
            MediaItem.SubtitleConfiguration subCfg = new MediaItem.SubtitleConfiguration.Builder(subUri)
                .setMimeType(mime)
                .setLanguage("en")
                .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                .build();
            mb.setSubtitleConfigurations(Collections.singletonList(subCfg));
        }
        return mb.build();
    }

    private void openSubtitlePicker() {
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            startActivityForResult(intent, REQ_SUBTITLE_PICKER);
        } catch (Exception e) {
            showBadge("Cannot open subtitle picker");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_SUBTITLE_PICKER && resultCode == RESULT_OK && data != null && data.getData() != null) {
            Uri picked = data.getData();
            try {
                getContentResolver().takePersistableUriPermission(picked, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) {}
            currentSubtitleUri = picked;
            subtitlesEnabled = true;
            if (!videoKey.isEmpty()) {
                try {
                    getSharedPreferences("clayhub_vid_sub", MODE_PRIVATE)
                        .edit()
                        .putString(videoKey, picked.toString())
                        .apply();
                } catch (Exception ignored) {}
            }
            if (player != null && currentVideoUri != null) {
                long pos = player.getCurrentPosition();
                boolean playNow = player.isPlaying();
                player.setTrackSelectionParameters(
                    player.getTrackSelectionParameters()
                        .buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                        .build()
                );
                player.setMediaItem(buildMediaItem(currentVideoUri, currentSubtitleUri), pos);
                player.prepare();
                player.setPlayWhenReady(playNow);
            }
            if (subLabel != null) subLabel.setText("ON");
            showBadge("Subtitles Loaded");
            scheduleAutoHideHud();
        }
    }

    private void enterPipSafe() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                setHudVisible(false);
                if (unlockWrap != null) unlockWrap.setVisibility(View.GONE);
                PictureInPictureParams params = new PictureInPictureParams.Builder()
                    .setAspectRatio(new Rational(16, 9))
                    .build();
                enterPictureInPictureMode(params);
            }
        } catch (Exception ignored) {}
    }

    @Override
    public void onPictureInPictureModeChanged(boolean isInPip, Configuration newConfig) {
        super.onPictureInPictureModeChanged(isInPip, newConfig);
        if (isInPip) {
            setHudVisible(false);
            if (unlockWrap != null) unlockWrap.setVisibility(View.GONE);
        } else {
            hideSystemBars();
            setHudVisible(true);
        }
    }

    @Override
    protected void onUserLeaveHint() {
        super.onUserLeaveHint();
        if (player != null && player.isPlaying() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            enterPipSafe();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        hideSystemBars();
        getWindow().getDecorView().post(this::hideSystemBars);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            hideSystemBars();
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        hideSystemBars();
        getWindow().getDecorView().post(this::hideSystemBars);
    }

    @Override
    protected void onPause() {
        super.onPause();
        saveProgress();
        boolean inPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode();
        if (!inPip && player != null) {
            player.pause();
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        saveProgress();
        if (player != null) player.pause();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        saveProgress();
        if (player != null) {
            player.release();
            player = null;
        }
        super.onDestroy();
    }

    // Custom Minimalist Rounded White Vector Icon View (matches user's reference Icon Set)
    private static class IconButton extends View {
        private String type;
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        IconButton(Context ctx, String iconType, int sizePx, boolean circleBg) {
            super(ctx);
            this.type = iconType;
            setLayoutParams(new LinearLayout.LayoutParams(sizePx, sizePx));
            fillPaint.setColor(Color.WHITE);
            fillPaint.setStyle(Paint.Style.FILL);
            fillPaint.setStrokeJoin(Paint.Join.ROUND);
            fillPaint.setStrokeCap(Paint.Cap.ROUND);

            strokePaint.setColor(Color.WHITE);
            strokePaint.setStyle(Paint.Style.STROKE);
            strokePaint.setStrokeJoin(Paint.Join.ROUND);
            strokePaint.setStrokeCap(Paint.Cap.ROUND);

            if (circleBg) {
                GradientDrawable bg = new GradientDrawable();
                bg.setShape(GradientDrawable.OVAL);
                bg.setColor(Color.argb(110, 255, 255, 255));
                setBackground(bg);
            }
        }

        void setIconType(String newType) {
            this.type = newType;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            super.onDraw(c);
            float w = getWidth();
            float h = getHeight();
            float cx = w / 2f;
            float cy = h / 2f;
            // Cute compact minimalist scale (keeps generous touch target while drawing sleek dainty icons matching reference)
            float u = (Math.min(w, h) * 0.62f) / 20f;
            strokePaint.setStrokeWidth(Math.max(1.5f, 1.75f * u));

            if ("play".equals(type)) {
                Path p = new Path();
                p.moveTo(cx - 3.5f * u, cy - 5.5f * u);
                p.lineTo(cx + 6.0f * u, cy);
                p.lineTo(cx - 3.5f * u, cy + 5.5f * u);
                p.close();
                fillPaint.setStyle(Paint.Style.FILL_AND_STROKE);
                fillPaint.setStrokeWidth(1.8f * u);
                c.drawPath(p, fillPaint);
            } else if ("pause".equals(type)) {
                fillPaint.setStyle(Paint.Style.FILL);
                c.drawRoundRect(new RectF(cx - 4.6f * u, cy - 5.5f * u, cx - 1.4f * u, cy + 5.5f * u), 1.4f * u, 1.4f * u, fillPaint);
                c.drawRoundRect(new RectF(cx + 1.4f * u, cy - 5.5f * u, cx + 4.6f * u, cy + 5.5f * u), 1.4f * u, 1.4f * u, fillPaint);
            } else if ("rewind".equals(type)) {
                fillPaint.setStyle(Paint.Style.FILL_AND_STROKE);
                fillPaint.setStrokeWidth(1.3f * u);
                Path p1 = new Path();
                p1.moveTo(cx - 0.5f * u, cy - 4.2f * u);
                p1.lineTo(cx - 6.8f * u, cy);
                p1.lineTo(cx - 0.5f * u, cy + 4.2f * u);
                p1.close();
                c.drawPath(p1, fillPaint);
                Path p2 = new Path();
                p2.moveTo(cx + 6.2f * u, cy - 4.2f * u);
                p2.lineTo(cx - 0.1f * u, cy);
                p2.lineTo(cx + 6.2f * u, cy + 4.2f * u);
                p2.close();
                c.drawPath(p2, fillPaint);
            } else if ("forward".equals(type)) {
                fillPaint.setStyle(Paint.Style.FILL_AND_STROKE);
                fillPaint.setStrokeWidth(1.3f * u);
                Path p1 = new Path();
                p1.moveTo(cx - 6.2f * u, cy - 4.2f * u);
                p1.lineTo(cx + 0.1f * u, cy);
                p1.lineTo(cx - 6.2f * u, cy + 4.2f * u);
                p1.close();
                c.drawPath(p1, fillPaint);
                Path p2 = new Path();
                p2.moveTo(cx + 0.5f * u, cy - 4.2f * u);
                p2.lineTo(cx + 6.8f * u, cy);
                p2.lineTo(cx + 0.5f * u, cy + 4.2f * u);
                p2.close();
                c.drawPath(p2, fillPaint);
            } else if ("back".equals(type)) {
                Path p = new Path();
                p.moveTo(cx + 2.5f * u, cy - 5.2f * u);
                p.lineTo(cx - 3.2f * u, cy);
                p.lineTo(cx + 2.5f * u, cy + 5.2f * u);
                c.drawPath(p, strokePaint);
            } else if ("vol_on".equals(type) || "vol_off".equals(type)) {
                Path spk = new Path();
                spk.moveTo(cx - 6f * u, cy - 2.2f * u);
                spk.lineTo(cx - 3f * u, cy - 2.2f * u);
                spk.lineTo(cx + 1f * u, cy - 5.2f * u);
                spk.lineTo(cx + 1f * u, cy + 5.2f * u);
                spk.lineTo(cx - 3f * u, cy + 2.2f * u);
                spk.lineTo(cx - 6f * u, cy + 2.2f * u);
                spk.close();
                c.drawPath(spk, strokePaint);
                if ("vol_on".equals(type)) {
                    c.drawArc(new RectF(cx + 1.5f * u, cy - 3.2f * u, cx + 5.2f * u, cy + 3.2f * u), -55, 110, false, strokePaint);
                    c.drawArc(new RectF(cx + 2.0f * u, cy - 5.8f * u, cx + 7.5f * u, cy + 5.8f * u), -55, 110, false, strokePaint);
                } else {
                    c.drawLine(cx + 3.5f * u, cy - 2.4f * u, cx + 7.2f * u, cy + 2.4f * u, strokePaint);
                    c.drawLine(cx + 7.2f * u, cy - 2.4f * u, cx + 3.5f * u, cy + 2.4f * u, strokePaint);
                }
            } else if ("lock".equals(type) || "unlock".equals(type)) {
                c.drawRoundRect(new RectF(cx - 4.8f * u, cy - 0.5f * u, cx + 4.8f * u, cy + 6.2f * u), 2f * u, 2f * u, strokePaint);
                if ("lock".equals(type)) {
                    c.drawArc(new RectF(cx - 3.0f * u, cy - 6.0f * u, cx + 3.0f * u, cy + 0.5f * u), 180, 180, false, strokePaint);
                } else {
                    c.drawArc(new RectF(cx - 1.5f * u, cy - 6.2f * u, cx + 4.5f * u, cy + 0.2f * u), 195, 165, false, strokePaint);
                }
            } else if ("aspect".equals(type)) {
                float r = 5.8f * u;
                float l = 2.8f * u;
                c.drawLine(cx - r, cy - r, cx - r + l, cy - r, strokePaint);
                c.drawLine(cx - r, cy - r, cx - r, cy - r + l, strokePaint);
                c.drawLine(cx + r, cy - r, cx + r - l, cy - r, strokePaint);
                c.drawLine(cx + r, cy - r, cx + r, cy - r + l, strokePaint);
                c.drawLine(cx - r, cy + r, cx - r + l, cy + r, strokePaint);
                c.drawLine(cx - r, cy + r, cx - r, cy + r - l, strokePaint);
                c.drawLine(cx + r, cy + r, cx + r - l, cy + r, strokePaint);
                c.drawLine(cx + r, cy + r, cx + r, cy + r - l, strokePaint);
            } else if ("speed".equals(type)) {
                c.drawArc(new RectF(cx - 5.5f * u, cy - 5.5f * u, cx + 5.5f * u, cy + 5.5f * u), -120, 290, false, strokePaint);
                Path tri = new Path();
                tri.moveTo(cx - 1.5f * u, cy - 2.6f * u);
                tri.lineTo(cx + 3.0f * u, cy);
                tri.lineTo(cx - 1.5f * u, cy + 2.6f * u);
                tri.close();
                fillPaint.setStyle(Paint.Style.FILL);
                c.drawPath(tri, fillPaint);
            } else if ("pip".equals(type)) {
                c.drawRoundRect(new RectF(cx - 6.0f * u, cy - 4.8f * u, cx + 6.0f * u, cy + 4.8f * u), 2f * u, 2f * u, strokePaint);
                fillPaint.setStyle(Paint.Style.FILL);
                c.drawRoundRect(new RectF(cx + 0.2f * u, cy + 0.2f * u, cx + 4.8f * u, cy + 3.6f * u), 1.1f * u, 1.1f * u, fillPaint);
            } else if ("subtitle".equals(type)) {
                c.drawRoundRect(new RectF(cx - 6.2f * u, cy - 4.5f * u, cx + 6.2f * u, cy + 4.5f * u), 2.2f * u, 2.2f * u, strokePaint);
                c.drawLine(cx - 3.6f * u, cy - 1.0f * u, cx + 0.6f * u, cy - 1.0f * u, strokePaint);
                c.drawLine(cx + 2.2f * u, cy - 1.0f * u, cx + 3.6f * u, cy - 1.0f * u, strokePaint);
                c.drawLine(cx - 3.6f * u, cy + 1.8f * u, cx - 1.2f * u, cy + 1.8f * u, strokePaint);
                c.drawLine(cx + 0.4f * u, cy + 1.8f * u, cx + 3.6f * u, cy + 1.8f * u, strokePaint);
            } else if ("settings".equals(type)) {
                c.drawCircle(cx, cy, 2.1f * u, strokePaint);
                Path gear = new Path();
                int steps = 72;
                for (int i = 0; i <= steps; i++) {
                    double a = (2.0 * Math.PI * i) / steps;
                    float r = (5.4f + 0.95f * (float) Math.cos(6.0 * a)) * u;
                    float gx = cx + (float) Math.cos(a) * r;
                    float gy = cy + (float) Math.sin(a) * r;
                    if (i == 0) gear.moveTo(gx, gy);
                    else gear.lineTo(gx, gy);
                }
                gear.close();
                c.drawPath(gear, strokePaint);
            } else if ("rotate".equals(type)) {
                c.drawRoundRect(new RectF(cx - 5.8f * u, cy - 3.6f * u, cx + 5.8f * u, cy + 3.6f * u), 2f * u, 2f * u, strokePaint);
                c.drawCircle(cx + 3.0f * u, cy, 0.9f * u, fillPaint);
            }
        }
    }
}
