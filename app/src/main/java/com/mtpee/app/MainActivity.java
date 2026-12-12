package com.mtpee.app;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.util.Base64;
import android.util.Log;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebView;

import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.Player;
import androidx.media3.session.MediaController;
import androidx.media3.session.SessionToken;

import com.google.common.util.concurrent.ListenableFuture;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class MainActivity extends Activity {
    private static final int PICK_FILE = 100;
    private static final int REQ_NOTIFICATIONS = 101;
    private static final String PREFS_TRACK_URIS = "mtpee_track_uris";

    private WebView webView;
    private ValueCallback<Uri[]> pendingFileSelection;
    private ListenableFuture<MediaController> playbackControllerFuture;
    private MediaController activeController;

    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final Map<String, String> pickedUrisByName = new HashMap<>();
    private final List<String> recentPickedUris = new ArrayList<>();

    private String pendingTracksJson = null;
    private int pendingActiveIndex = 0;
    private boolean pendingAutoPlay = false;

    private final Runnable progressSyncRunnable = new Runnable() {
        @Override
        public void run() {
            pushNativeStateToWeb();
            if (activeController != null && activeController.isPlaying()) {
                uiHandler.postDelayed(this, 500);
            }
        }
    };

    private final Player.Listener playerListener = new Player.Listener() {
        @Override
        public void onIsPlayingChanged(boolean isPlaying) {
            pushNativeStateToWeb();
            uiHandler.removeCallbacks(progressSyncRunnable);
            if (isPlaying) {
                uiHandler.postDelayed(progressSyncRunnable, 500);
            }
        }

        @Override
        public void onMediaItemTransition(MediaItem mediaItem, int reason) {
            pushNativeStateToWeb();
        }

        @Override
        public void onPlaybackStateChanged(int playbackState) {
            pushNativeStateToWeb();
        }

        @Override
        public void onShuffleModeEnabledChanged(boolean shuffleModeEnabled) {
            pushNativeStateToWeb();
        }

        @Override
        public void onRepeatModeChanged(int repeatMode) {
            pushNativeStateToWeb();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFICATIONS);
        }

        webView = new WebView(this);
        webView.getSettings().setJavaScriptEnabled(true);
        webView.getSettings().setDomStorageEnabled(true);
        webView.getSettings().setMediaPlaybackRequiresUserGesture(false);
        webView.addJavascriptInterface(new PlaybackBridge(), "AndroidPlayback");

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(
                    WebView view,
                    ValueCallback<Uri[]> callback,
                    FileChooserParams params) {
                if (pendingFileSelection != null) {
                    pendingFileSelection.onReceiveValue(null);
                }
                pendingFileSelection = callback;

                try {
                    Intent picker = params.createIntent();
                    if (params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE) {
                        picker = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                        picker.addCategory(Intent.CATEGORY_OPENABLE);
                        picker.setType("audio/*");
                        picker.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                        picker.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                    }
                    startActivityForResult(picker, PICK_FILE);
                } catch (ActivityNotFoundException e) {
                    pendingFileSelection = null;
                    callback.onReceiveValue(null);
                }
                return true;
            }
        });

        webView.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 35
                    && getApplicationInfo().targetSdkVersion >= 35) {
                android.graphics.Insets bars = insets.getInsets(
                        android.view.WindowInsets.Type.systemBars()
                                | android.view.WindowInsets.Type.displayCutout());
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            }
            return insets;
        });

        setContentView(webView);
        webView.loadUrl("file:///android_asset/MTPEE_Anh_Nen.html");
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);

        if (requestCode == PICK_FILE && pendingFileSelection != null) {
            ValueCallback<Uri[]> callback = pendingFileSelection;
            pendingFileSelection = null;
            if (resultCode == RESULT_OK && data != null && data.getClipData() != null) {
                ClipData selection = data.getClipData();
                Uri[] files = new Uri[selection.getItemCount()];
                for (int i = 0; i < files.length; i++) {
                    files[i] = selection.getItemAt(i).getUri();
                    recordPickedUri(files[i]);
                }
                callback.onReceiveValue(files);
            } else {
                Uri[] parsed = WebChromeClient.FileChooserParams.parseResult(resultCode, data);
                if (parsed != null) {
                    for (Uri u : parsed) {
                        recordPickedUri(u);
                    }
                }
                callback.onReceiveValue(parsed);
            }
        }
    }

    private void recordPickedUri(Uri uri) {
        if (uri == null) return;
        try {
            getContentResolver().takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Exception ignored) {
        }
        recentPickedUris.add(uri.toString());
        String displayName = queryDisplayName(uri);
        if (displayName != null) {
            pickedUrisByName.put(displayName, uri.toString());
            pickedUrisByName.put(stripExtension(displayName), uri.toString());
        }
    }

    private String queryDisplayName(Uri uri) {
        try (Cursor cursor = getContentResolver().query(
                uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) return cursor.getString(idx);
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static String stripExtension(String name) {
        if (name == null) return "";
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    @Override
    protected void onStart() {
        super.onStart();

        SessionToken token = new SessionToken(
                this, new ComponentName(this, PlaybackService.class));
        playbackControllerFuture = new MediaController.Builder(this, token)
                .buildAsync();
        ListenableFuture<MediaController> future = playbackControllerFuture;
        future.addListener(() -> {
            if (playbackControllerFuture != future) return;
            try {
                activeController = future.get();
                activeController.addListener(playerListener);
                if (pendingTracksJson != null) {
                    String json = pendingTracksJson;
                    int idx = pendingActiveIndex;
                    boolean play = pendingAutoPlay;
                    pendingTracksJson = null;
                    applyPlaylistToController(json, idx, play);
                } else {
                    pushNativeStateToWeb();
                }
                if (activeController.isPlaying()) {
                    uiHandler.removeCallbacks(progressSyncRunnable);
                    uiHandler.postDelayed(progressSyncRunnable, 500);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                Log.e("MTPEE", "Cannot connect to PlaybackService", e);
            }
        }, getMainExecutor());
    }

    @Override
    protected void onStop() {
        uiHandler.removeCallbacks(progressSyncRunnable);
        if (activeController != null) {
            activeController.removeListener(playerListener);
            activeController = null;
        }
        if (playbackControllerFuture != null) {
            MediaController.releaseFuture(playbackControllerFuture);
            playbackControllerFuture = null;
        }
        super.onStop();
    }

    private void pushNativeStateToWeb() {
        if (webView == null || activeController == null) return;
        try {
            JSONObject obj = new JSONObject();
            obj.put("isPlaying", activeController.isPlaying());
            obj.put("currentIndex", activeController.getCurrentMediaItemIndex());
            obj.put("positionMs", Math.max(0L, activeController.getCurrentPosition()));
            long dur = activeController.getDuration();
            obj.put("durationMs", dur > 0 ? dur : 0L);
            obj.put("trackCount", activeController.getMediaItemCount());
            String js = "if(window.__onNativePlaybackState){window.__onNativePlaybackState("
                    + obj.toString() + ");}";
            webView.evaluateJavascript(js, null);
        } catch (Exception ignored) {
        }
    }

    private void applyPlaylistToController(String tracksJson, int activeIndex, boolean autoPlay) {
        if (activeController == null) {
            pendingTracksJson = tracksJson;
            pendingActiveIndex = activeIndex;
            pendingAutoPlay = autoPlay;
            return;
        }

        try {
            JSONArray arr = new JSONArray(tracksJson);
            SharedPreferences prefs = getSharedPreferences(PREFS_TRACK_URIS, MODE_PRIVATE);
            SharedPreferences.Editor editor = prefs.edit();
            List<MediaItem> mediaItems = new ArrayList<>();
            JSONArray missingIds = new JSONArray();

            for (int i = 0; i < arr.length(); i++) {
                JSONObject item = arr.getJSONObject(i);
                String id = item.optString("id", "");
                String name = item.optString("name", "MTPEE Track");
                String uriStr = prefs.getString(id, null);

                if (uriStr == null) {
                    uriStr = pickedUrisByName.get(name);
                    if (uriStr == null) {
                        uriStr = pickedUrisByName.get(stripExtension(name));
                    }
                    if (uriStr != null) {
                        editor.putString(id, uriStr);
                    }
                }

                if (uriStr == null) {
                    File cached = new File(new File(getFilesDir(), "tracks"), id + ".audio");
                    if (cached.exists()) {
                        uriStr = Uri.fromFile(cached).toString();
                        editor.putString(id, uriStr);
                    }
                }

                if (uriStr == null) {
                    missingIds.put(id);
                } else {
                    MediaMetadata.Builder metaBuilder = new MediaMetadata.Builder()
                            .setTitle(name)
                            .setArtist("MTPEE");
                    byte[] artBytes = readCachedArtworkBytes();
                    if (artBytes != null && artBytes.length > 0) {
                        metaBuilder.setArtworkData(artBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER);
                    }
                    MediaMetadata meta = metaBuilder.build();
                    mediaItems.add(new MediaItem.Builder()
                            .setMediaId(id)
                            .setUri(Uri.parse(uriStr))
                            .setMediaMetadata(meta)
                            .build());
                }
            }
            editor.apply();

            if (missingIds.length() > 0 && webView != null) {
                String js = "if(window.__onNativeMissingTrackIds){window.__onNativeMissingTrackIds("
                        + missingIds.toString() + ");}";
                webView.evaluateJavascript(js, null);
                return;
            }

            if (mediaItems.isEmpty()) {
                activeController.stop();
                activeController.clearMediaItems();
                pushNativeStateToWeb();
                return;
            }

            int safeIndex = Math.max(0, Math.min(activeIndex, mediaItems.size() - 1));
            startService(new Intent(this, PlaybackService.class));
            activeController.setMediaItems(mediaItems, safeIndex, 0L);
            activeController.prepare();
            if (autoPlay) {
                activeController.play();
            } else {
                activeController.pause();
            }
            pushNativeStateToWeb();
        } catch (Exception e) {
            Log.e("MTPEE", "Failed to apply playlist", e);
        }
    }

    public class PlaybackBridge {
        @JavascriptInterface
        public void syncPlaylist(String tracksJson, int activeIndex, boolean autoPlay) {
            runOnUiThread(() -> applyPlaylistToController(tracksJson, activeIndex, autoPlay));
        }

        @JavascriptInterface
        public void saveTrackBase64(String trackId, String base64Data) {
            if (trackId == null || base64Data == null) return;
            try {
                File dir = new File(getFilesDir(), "tracks");
                if (!dir.exists()) dir.mkdirs();
                File outFile = new File(dir, trackId + ".audio");
                byte[] bytes = Base64.decode(base64Data, Base64.DEFAULT);
                try (FileOutputStream fos = new FileOutputStream(outFile)) {
                    fos.write(bytes);
                }
                getSharedPreferences(PREFS_TRACK_URIS, MODE_PRIVATE)
                        .edit()
                        .putString(trackId, Uri.fromFile(outFile).toString())
                        .apply();
            } catch (Exception e) {
                Log.e("MTPEE", "Failed to save track data", e);
            }
        }

        @JavascriptInterface
        public void play() {
            runOnUiThread(() -> {
                if (activeController != null) {
                    startService(new Intent(MainActivity.this, PlaybackService.class));
                    if (activeController.getPlaybackState() == Player.STATE_IDLE) {
                        activeController.prepare();
                    }
                    activeController.play();
                }
            });
        }

        @JavascriptInterface
        public void pause() {
            runOnUiThread(() -> {
                if (activeController != null) {
                    activeController.pause();
                }
            });
        }

        @JavascriptInterface
        public void playTrackAt(int index, boolean autoPlay) {
            runOnUiThread(() -> {
                if (activeController != null && activeController.getMediaItemCount() > 0) {
                    int safeIdx = Math.max(0, Math.min(index, activeController.getMediaItemCount() - 1));
                    startService(new Intent(MainActivity.this, PlaybackService.class));
                    activeController.seekTo(safeIdx, 0L);
                    activeController.prepare();
                    if (autoPlay) activeController.play();
                    else activeController.pause();
                }
            });
        }

        @JavascriptInterface
        public void next() {
            runOnUiThread(() -> {
                if (activeController != null && activeController.hasNextMediaItem()) {
                    activeController.seekToNextMediaItem();
                    activeController.play();
                } else if (activeController != null && activeController.getMediaItemCount() > 0) {
                    activeController.seekTo(0, 0L);
                    activeController.play();
                }
            });
        }

        @JavascriptInterface
        public void previous() {
            runOnUiThread(() -> {
                if (activeController != null) {
                    if (activeController.getCurrentPosition() > 3000) {
                        activeController.seekTo(0L);
                    } else if (activeController.hasPreviousMediaItem()) {
                        activeController.seekToPreviousMediaItem();
                        activeController.play();
                    } else if (activeController.getMediaItemCount() > 0) {
                        activeController.seekTo(activeController.getMediaItemCount() - 1, 0L);
                        activeController.play();
                    }
                }
            });
        }

        @JavascriptInterface
        public void seekTo(long positionMs) {
            runOnUiThread(() -> {
                if (activeController != null) {
                    activeController.seekTo(Math.max(0L, positionMs));
                }
            });
        }

        @JavascriptInterface
        public void setShuffle(boolean enabled) {
            runOnUiThread(() -> {
                if (activeController != null) {
                    activeController.setShuffleModeEnabled(enabled);
                }
            });
        }

        @JavascriptInterface
        public void setRepeatMode(String mode) {
            runOnUiThread(() -> {
                if (activeController != null) {
                    int repeatMode = Player.REPEAT_MODE_OFF;
                    if ("one".equals(mode)) repeatMode = Player.REPEAT_MODE_ONE;
                    else if ("all".equals(mode)) repeatMode = Player.REPEAT_MODE_ALL;
                    activeController.setRepeatMode(repeatMode);
                }
            });
        }

        @JavascriptInterface
        public void startFocusTimer(long durationMs, boolean stopMusicOnFinish) {
            Intent i = new Intent(MainActivity.this, PlaybackService.class);
            i.setAction(PlaybackService.ACTION_START_TIMER);
            i.putExtra(PlaybackService.EXTRA_DURATION_MS, durationMs);
            i.putExtra(PlaybackService.EXTRA_STOP_MUSIC, stopMusicOnFinish);
            startService(i);
        }

        @JavascriptInterface
        public void pauseFocusTimer() {
            Intent i = new Intent(MainActivity.this, PlaybackService.class);
            i.setAction(PlaybackService.ACTION_PAUSE_TIMER);
            startService(i);
        }

        @JavascriptInterface
        public void cancelFocusTimer() {
            Intent i = new Intent(MainActivity.this, PlaybackService.class);
            i.setAction(PlaybackService.ACTION_CANCEL_TIMER);
            startService(i);
        }

        @JavascriptInterface
        public void setArtworkBase64(String base64Data) {
            try {
                File artFile = new File(getFilesDir(), PlaybackService.ARTWORK_FILE_NAME);
                if (base64Data == null || base64Data.isEmpty()) {
                    if (artFile.exists()) artFile.delete();
                } else {
                    byte[] bytes = Base64.decode(base64Data, Base64.DEFAULT);
                    try (FileOutputStream fos = new FileOutputStream(artFile)) {
                        fos.write(bytes);
                    }
                }
                Intent i = new Intent(MainActivity.this, PlaybackService.class);
                i.setAction(PlaybackService.ACTION_SET_ARTWORK);
                startService(i);
            } catch (Exception e) {
                Log.e("MTPEE", "Failed to save artwork", e);
            }
        }
    }

    private byte[] readCachedArtworkBytes() {
        File f = new File(getFilesDir(), PlaybackService.ARTWORK_FILE_NAME);
        if (!f.exists() || f.length() == 0) return null;
        try (java.io.FileInputStream fis = new java.io.FileInputStream(f);
             java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int len;
            while ((len = fis.read(buf)) != -1) {
                bos.write(buf, 0, len);
            }
            return bos.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }
}
