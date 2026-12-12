package com.mtpee.app;

import android.app.PendingIntent;
import android.content.Intent;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.session.MediaSession;
import androidx.media3.session.MediaSessionService;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.util.Locale;

public class PlaybackService extends MediaSessionService {
    public static final String ACTION_START_TIMER = "com.mtpee.app.ACTION_START_TIMER";
    public static final String ACTION_PAUSE_TIMER = "com.mtpee.app.ACTION_PAUSE_TIMER";
    public static final String ACTION_CANCEL_TIMER = "com.mtpee.app.ACTION_CANCEL_TIMER";
    public static final String ACTION_SET_ARTWORK = "com.mtpee.app.ACTION_SET_ARTWORK";
    public static final String EXTRA_DURATION_MS = "extra_duration_ms";
    public static final String EXTRA_STOP_MUSIC = "extra_stop_music";
    public static final String ARTWORK_FILE_NAME = "vinyl_artwork.jpg";

    private ExoPlayer player;
    private MediaSession session;
    private final Handler timerHandler = new Handler(Looper.getMainLooper());
    private long timerEndElapsedMs = 0L;
    private boolean stopMusicOnFinish = true;
    private byte[] artworkBytes = null;
    private String currentTimerSubtitle = null;

    private final Runnable timerTickRunnable = new Runnable() {
        @Override
        public void run() {
            if (timerEndElapsedMs <= 0L) {
                return;
            }
            long remainingMs = timerEndElapsedMs - SystemClock.elapsedRealtime();
            if (remainingMs <= 0L) {
                timerEndElapsedMs = 0L;
                currentTimerSubtitle = null;
                if (stopMusicOnFinish && player != null) {
                    player.pause();
                    player.seekTo(0);
                }
                updateAllMediaItemsMetadata();
                playCompletionChime();
                return;
            }
            long totalSec = (remainingMs + 999L) / 1000L;
            currentTimerSubtitle = "MTPEE • Còn " + formatCountdown(totalSec);
            updateCurrentMediaItemMetadata();
            timerHandler.postDelayed(this, 1000L);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        loadArtworkFromDisk();

        AudioAttributes audioAttributes = new AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .build();

        player = new ExoPlayer.Builder(this).build();
        player.setAudioAttributes(audioAttributes, true);
        player.setHandleAudioBecomingNoisy(true);
        player.setWakeMode(C.WAKE_MODE_LOCAL);

        Intent openAppIntent = new Intent(this, MainActivity.class);
        openAppIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent sessionActivity = PendingIntent.getActivity(
                this,
                0,
                openAppIntent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        session = new MediaSession.Builder(this, player)
                .setSessionActivity(sessionActivity)
                .build();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.getAction() != null) {
            String action = intent.getAction();
            if (ACTION_START_TIMER.equals(action)) {
                long durationMs = intent.getLongExtra(EXTRA_DURATION_MS, 0L);
                stopMusicOnFinish = intent.getBooleanExtra(EXTRA_STOP_MUSIC, true);
                scheduleFocusTimer(durationMs);
            } else if (ACTION_PAUSE_TIMER.equals(action) || ACTION_CANCEL_TIMER.equals(action)) {
                cancelFocusTimer();
            } else if (ACTION_SET_ARTWORK.equals(action)) {
                loadArtworkFromDisk();
                updateAllMediaItemsMetadata();
            }
        }
        return super.onStartCommand(intent, flags, startId);
    }

    private void loadArtworkFromDisk() {
        File f = new File(getFilesDir(), ARTWORK_FILE_NAME);
        if (!f.exists() || f.length() == 0) {
            artworkBytes = null;
            return;
        }
        try (FileInputStream fis = new FileInputStream(f);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int len;
            while ((len = fis.read(buf)) != -1) {
                bos.write(buf, 0, len);
            }
            artworkBytes = bos.toByteArray();
        } catch (Exception e) {
            artworkBytes = null;
        }
    }

    private void scheduleFocusTimer(long durationMs) {
        timerHandler.removeCallbacks(timerTickRunnable);
        if (durationMs <= 0L) {
            timerEndElapsedMs = 0L;
            currentTimerSubtitle = null;
            updateCurrentMediaItemMetadata();
            return;
        }
        timerEndElapsedMs = SystemClock.elapsedRealtime() + durationMs;
        long totalSec = (durationMs + 999L) / 1000L;
        currentTimerSubtitle = "MTPEE • Còn " + formatCountdown(totalSec);
        updateCurrentMediaItemMetadata();
        timerHandler.postDelayed(timerTickRunnable, 1000L);
    }

    private void cancelFocusTimer() {
        timerHandler.removeCallbacks(timerTickRunnable);
        timerEndElapsedMs = 0L;
        currentTimerSubtitle = null;
        updateAllMediaItemsMetadata();
    }

    private void updateCurrentMediaItemMetadata() {
        if (player == null || player.getMediaItemCount() == 0) return;
        int idx = player.getCurrentMediaItemIndex();
        if (idx >= 0 && idx < player.getMediaItemCount()) {
            replaceItemMetadata(idx);
        }
    }

    private void updateAllMediaItemsMetadata() {
        if (player == null) return;
        int count = player.getMediaItemCount();
        for (int i = 0; i < count; i++) {
            replaceItemMetadata(i);
        }
    }

    private void replaceItemMetadata(int index) {
        MediaItem item = player.getMediaItemAt(index);
        String artistText = (currentTimerSubtitle != null && !currentTimerSubtitle.isEmpty())
                ? currentTimerSubtitle
                : "MTPEE";
        MediaMetadata.Builder metaBuilder = item.mediaMetadata.buildUpon()
                .setArtist(artistText);
        if (artworkBytes != null && artworkBytes.length > 0) {
            metaBuilder.setArtworkData(artworkBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER);
        } else {
            metaBuilder.setArtworkData(null, null);
        }
        player.replaceMediaItem(
                index,
                item.buildUpon().setMediaMetadata(metaBuilder.build()).build());
    }

    private static String formatCountdown(long totalSeconds) {
        long hours = totalSeconds / 3600L;
        long mins = (totalSeconds % 3600L) / 60L;
        long secs = totalSeconds % 60L;
        if (hours > 0L) {
            return String.format(Locale.US, "%d:%02d:%02d", hours, mins, secs);
        }
        return String.format(Locale.US, "%02d:%02d", mins, secs);
    }

    private void playCompletionChime() {
        try {
            ToneGenerator tg = new ToneGenerator(AudioManager.STREAM_MUSIC, 85);
            tg.startTone(ToneGenerator.TONE_PROP_BEEP2, 650);
            timerHandler.postDelayed(tg::release, 800);
        } catch (Exception ignored) {
        }
    }

    @Override
    public MediaSession onGetSession(MediaSession.ControllerInfo controllerInfo) {
        return session;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        if (player == null || !player.getPlayWhenReady()) {
            stopSelf();
        }
    }

    @Override
    public void onDestroy() {
        timerHandler.removeCallbacks(timerTickRunnable);
        if (session != null) {
            session.release();
        }
        if (player != null) {
            player.release();
        }
        super.onDestroy();
    }
}
