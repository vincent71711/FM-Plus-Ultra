/*
 * Copyright (c) 2026 FM Plus Ultra contributors
 * SPDX-License-Identifier: GPL-3.0-only
 * Added 2026-10-04 for FM Plus Ultra.
 * Modified 2026-12-13 to cover folder history.
 */
package me.zhanghai.android.files;

import android.app.Activity;
import android.app.Instrumentation;
import android.app.Notification;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Bundle;
import java.io.InterruptedIOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import me.zhanghai.android.files.filejob.FileJob;
import me.zhanghai.android.files.filejob.FileJobService;
import me.zhanghai.android.files.util.ForegroundNotificationManager;

/** Runs only when explicitly invoked on a selected test device. Uses no user files or network. */
public class PlayTimeoutInstrumentation extends Instrumentation {
    private Bundle arguments;
    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        this.arguments = arguments;
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        try {
            if (arguments != null && "local-smb".equals(arguments.getString("suite"))) {
                new LocalSmbSimulation(this).run(arguments);
                result.putString("stream", "PASS local and SMB simulation\n");
                finish(Activity.RESULT_OK, result);
                return;
            }
            runOnMainSync(() -> {
                for (float fontScale : new float[] {1f, 2f}) {
                    android.content.res.Configuration config = new android.content.res.Configuration(
                            getTargetContext().getResources().getConfiguration());
                    config.fontScale = fontScale;
                    android.content.Context context = new android.view.ContextThemeWrapper(
                            getTargetContext().createConfigurationContext(config),
                            androidx.appcompat.R.style.Theme_AppCompat_Light);
                    android.view.View tile = android.view.LayoutInflater.from(context)
                            .inflate(R.layout.home_dashboard_item, null);
                    android.widget.TextView title = tile.findViewById(R.id.titleText);
                    android.widget.TextView subtitle = tile.findViewById(R.id.subtitleText);
                    title.setText("Internal shared storage");
                    subtitle.setText("1.32 GB / 10.41 GB");
                    int width = (int) (100 * context.getResources().getDisplayMetrics().density);
                    tile.measure(android.view.View.MeasureSpec.makeMeasureSpec(width,
                                    android.view.View.MeasureSpec.EXACTLY),
                            android.view.View.MeasureSpec.makeMeasureSpec(0,
                                    android.view.View.MeasureSpec.UNSPECIFIED));
                    tile.layout(0, 0, tile.getMeasuredWidth(), tile.getMeasuredHeight());
                    android.graphics.Rect rect = new android.graphics.Rect();
                    subtitle.getDrawingRect(rect);
                    ((android.view.ViewGroup) tile).offsetDescendantRectToMyCoords(subtitle, rect);
                    if (rect.bottom > tile.getHeight() || subtitle.getHeight()
                            < subtitle.getLayout().getHeight() + subtitle.getCompoundPaddingTop()
                            + subtitle.getCompoundPaddingBottom()) {
                        throw new AssertionError("Home subtitle clipped at font scale " + fontScale);
                    }
                }
            });
            runOnMainSync(() -> {
                java8.nio.file.Path storage = java8.nio.file.Paths.get(
                        android.os.Environment.getExternalStorageDirectory().getAbsolutePath());
                me.zhanghai.android.files.filelist.TrailLiveData trail =
                        new me.zhanghai.android.files.filelist.TrailLiveData();
                trail.resetTo(storage);
                me.zhanghai.android.files.filelist.FileListViewModel model =
                        new me.zhanghai.android.files.filelist.FileListViewModel();
                androidx.lifecycle.Observer<java8.nio.file.Path> pathObserver = value -> {};
                model.getCurrentPathLiveData().observeForever(pathObserver);
                try {
                    java8.nio.file.Path shortcut = storage.resolve("DCIM");
                    model.resetTo(shortcut);
                    if (model.getShouldReturnHomeOnBack()) throw new AssertionError("Browsing became a shortcut");
                    model.setHomeShortcutPath(shortcut);
                    if (!model.getShouldReturnHomeOnBack()) throw new AssertionError("Home entry was lost");
                    model.resetTo(shortcut.resolve("Sample"));
                    if (model.getShouldReturnHomeOnBack()) throw new AssertionError("Nested Back skipped folder");
                    model.navigateUp();
                    if (!model.getShouldReturnHomeOnBack()) throw new AssertionError("Nested return lost Home entry");
                    model.setHomeShortcutPath(null);
                    if (model.getShouldReturnHomeOnBack()) throw new AssertionError("Old shortcut persisted");
                } finally {
                    model.getCurrentPathLiveData().removeObserver(pathObserver);
                }
                // Going back retains descendants. Losing one must keep the selected folder
                // and remove the missing folder together with its saved forward history.
                java8.nio.file.Path parent = storage.resolve("HistoryFixture");
                java8.nio.file.Path child = parent.resolve("Child");
                trail.resetTo(child.resolve("Leaf"));
                trail.navigateUp();
                trail.navigateUp();
                trail.restore(trail.getValue().withoutDirectory(child));
                if (!trail.getValue().getCurrentPath().equals(parent)
                        || trail.getValue().getTrail().contains(child)
                        || trail.getValue().getTrail().contains(child.resolve("Leaf"))) {
                    throw new AssertionError("Deleted forward history survived");
                }
                me.zhanghai.android.files.filelist.BreadcrumbLiveData crumbs =
                        new me.zhanghai.android.files.filelist.BreadcrumbLiveData(trail);
                androidx.lifecycle.Observer<me.zhanghai.android.files.filelist.BreadcrumbData> observer = value -> {};
                crumbs.observeForever(observer);
                try {
                    for (String folder : new String[] {"DCIM", "Download", "Movies", "Pictures"}) {
                        trail.resetTo(storage.resolve(folder));
                        me.zhanghai.android.files.filelist.BreadcrumbData value = crumbs.getValue();
                        int index = value.getSelectedIndex();
                        if (index < 1 || !value.getPaths().get(index - 1).equals(storage)) {
                            throw new AssertionError("Shortcut hides parent: " + folder);
                        }
                        if (!trail.navigateUp() || !trail.getValue().getCurrentPath().equals(storage)
                                || crumbs.getValue().getSelectedIndex() != 0) {
                            throw new AssertionError("Back does not stop at internal storage");
                        }
                    }
                } finally {
                    crumbs.removeObserver(observer);
                }
            });
            Field instance = FileJobService.class.getDeclaredField("instance");
            instance.setAccessible(true);
            runOnMainSync(() -> getTargetContext().startService(
                    new Intent(getTargetContext(), FileJobService.class)));
            FileJobService service = null;
            for (int i = 0; i < 100 && service == null; ++i) {
                service = (FileJobService) instance.get(null);
                if (service == null) Thread.sleep(50);
            }
            if (service == null) throw new AssertionError("Service did not start");
            FileJobService target = service;
            Field managerField = FileJobService.class.getDeclaredField("notificationManager");
            managerField.setAccessible(true);
            ForegroundNotificationManager manager =
                    (ForegroundNotificationManager) managerField.get(target);
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch interrupted = new CountDownLatch(1);
            FileJob job = new FileJob() {
                @Override protected void run() throws InterruptedIOException {
                    started.countDown();
                    try {
                        new CountDownLatch(1).await();
                    } catch (InterruptedException e) {
                        interrupted.countDown();
                        throw new InterruptedIOException("Synthetic timeout cancellation");
                    }
                }
            };
            Method startJob = FileJobService.class.getDeclaredMethod("startJob", FileJob.class);
            startJob.setAccessible(true);
            startJob.invoke(target, job);
            if (!started.await(5, TimeUnit.SECONDS)) throw new AssertionError("Job did not start");
            runOnMainSync(() -> target.onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC));
            if (!interrupted.await(5, TimeUnit.SECONDS)) throw new AssertionError("Job not interrupted");
            for (int i = 0; i < 100 && instance.get(null) != null; ++i) Thread.sleep(50);
            if (instance.get(null) != null) throw new AssertionError("Service did not stop");
            // An invalid notification would fail if late workers could restart foreground mode.
            manager.notify(9127, new Notification());
            Field notifications = ForegroundNotificationManager.class.getDeclaredField("notifications");
            notifications.setAccessible(true);
            if (!((java.util.Map<?, ?>) notifications.get(manager)).isEmpty()) {
                throw new AssertionError("Late notification was retained");
            }
            result.putString("stream", "PASS: folder shortcuts retain parent; Home tiles fit at normal/large text; timeout interrupts work, stops service, suppresses late notifications\n");
            finish(Activity.RESULT_OK, result);
        } catch (Throwable error) {
            result.putString("stream", "FAIL: " + error + "\n");
            finish(Activity.RESULT_CANCELED, result);
        }
    }
}
