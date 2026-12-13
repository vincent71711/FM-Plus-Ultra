/* Copyright (c) 2026 FM Plus Ultra contributors. SPDX-License-Identifier: GPL-3.0-only */
package me.zhanghai.android.files;

import android.app.Activity;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Bundle;
import android.os.ResultReceiver;
import android.provider.OpenableColumns;
import android.widget.VideoView;

/** Runs in the test APK's own UID, with only the file manager's VIEW grant. */
public class FixturePlayerActivity extends Activity {
    private ResultReceiver receiver;
    private VideoView video;
    private boolean sought;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        receiver = getIntent().getParcelableExtra("report");
        if (receiver == null) { finish(); return; }
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        video = new VideoView(this);
        setContentView(video);
        new Thread(() -> {
            try {
                verifyMetadata();
                runOnUiThread(this::play);
            } catch (Exception e) {
                runOnUiThread(() -> report(e.toString()));
            }
        }).start();
    }

    private static void check(boolean condition, String field) {
        if (!condition) throw new IllegalStateException("Incorrect " + field);
    }

    private void verifyMetadata() throws Exception {
        Intent intent = getIntent();
        Uri uri = intent.getData();
        String name = intent.getStringExtra("expectedName");
        check(Intent.ACTION_VIEW.equals(intent.getAction()) && "video/mp4".equals(intent.getType()), "intent");
        check((intent.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0, "URI read grant");
        check("content".equals(uri.getScheme()) && name.equals(uri.getLastPathSegment()), "URI filename");
        check(name.equals(intent.getStringExtra(Intent.EXTRA_TITLE)), "intent title");
        check("video/mp4".equals(getContentResolver().getType(uri)), "provider MIME");
        String[] columns = {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        try (Cursor cursor = getContentResolver().query(uri, columns, null, null, null)) {
            check(cursor != null && cursor.moveToFirst() && name.equals(cursor.getString(0)), "display name");
            check(cursor.getLong(1) == intent.getLongExtra("expectedSize", -1), "size");
        }
        MediaMetadataRetriever metadata = new MediaMetadataRetriever();
        try {
            metadata.setDataSource(this, uri);
            check("Fixture embedded title".equals(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)), "embedded title");
            check("FM test artist".equals(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)), "embedded artist");
            long duration = Long.parseLong(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
            check(duration >= 4900 && duration <= 5100, "duration");
            check("320".equals(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)), "width");
            check("180".equals(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)), "height");
            Bitmap frame = metadata.getFrameAtTime(1_000_000);
            check(frame != null, "decoded frame");
            frame.recycle();
        } finally {
            metadata.release();
        }
    }

    private void play() {
        video.setOnErrorListener((mp, what, extra) -> { report("MediaPlayer error " + what + "/" + extra); return true; });
        video.setOnPreparedListener(player -> {
            player.setVolume(0f, 0f);
            player.setOnSeekCompleteListener(mp -> {
                int position = mp.getCurrentPosition();
                sought = position >= 1500 && position <= 3000;
                mp.start();
            });
            player.seekTo(2000);
        });
        video.setOnCompletionListener(mp -> report(sought ? null : "Playback ended without verified seek"));
        video.setVideoURI(getIntent().getData());
    }

    private void report(String error) {
        Bundle result = new Bundle();
        result.putString("error", error);
        receiver.send(error == null ? RESULT_OK : RESULT_CANCELED, result);
        finish();
    }

    @Override protected void onDestroy() {
        if (video != null) video.stopPlayback();
        super.onDestroy();
    }
}
