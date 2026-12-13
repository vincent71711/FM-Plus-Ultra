/* Copyright (c) 2026 FM Plus Ultra contributors. SPDX-License-Identifier: GPL-3.0-only */
package me.zhanghai.android.files

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.ComponentName
import android.content.DialogInterface
import android.content.Context
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.media.MediaMetadataRetriever
import android.os.Bundle
import android.os.ResultReceiver
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import me.zhanghai.android.files.filelist.FileListAdapter
import androidx.recyclerview.widget.RecyclerView
import java8.nio.file.FileAlreadyExistsException
import java8.nio.file.Files
import java8.nio.file.Path
import java8.nio.file.Paths
import java8.nio.file.StandardCopyOption
import me.zhanghai.android.files.filelist.FileListActivity
import me.zhanghai.android.files.provider.common.*
import me.zhanghai.android.files.provider.smb.client.Authenticator
import me.zhanghai.android.files.provider.smb.client.Authority
import me.zhanghai.android.files.provider.smb.client.Client
import me.zhanghai.android.files.provider.smb.createSmbRootPath
import me.zhanghai.android.files.util.setDataSource
import java.io.File
import java.io.IOException
import me.zhanghai.android.files.filejob.FileJobErrorDialogActivity
import me.zhanghai.android.files.filejob.FileJobErrorDialogFragment
import me.zhanghai.android.files.filejob.FileJobService
import me.zhanghai.android.files.filejob.FileJobProgressStore
import me.zhanghai.android.files.filejob.FileJobProgressStatus
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.util.valueCompat
import java.nio.ByteBuffer
import java8.nio.file.StandardWatchEventKinds
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Explicit opt-in. The runner receives a loopback ADB tunnel to an approved disposable share. */
class LocalSmbSimulation(private val runner: Instrumentation) {
    private val context = runner.targetContext
    private val name = "Fixture 100% # café.mp4"
    private lateinit var fixtureDir: File
    private val runName = "fmpu-test-${UUID.randomUUID()}"

    fun run(args: Bundle) {
        val fixtureId = UUID.fromString(args.getString("fixtures"))
        fixtureDir = File(context.cacheDir, "fmpu-suite-$fixtureId")
        val port = args.getString("port")!!.toInt()
        val authority = Authority("127.0.0.1", port, "probe", null)
        val secondAuthority = args.getString("secondPort")?.let { Authority("127.0.0.1", it.toInt(), "probe", null) }
        val password = File(fixtureDir, "password").readText().trim()
        val bytes = File(fixtureDir, "sample.mp4").readBytes()
        val savedRecents = Settings.RECENT_LOCATIONS.valueCompat
        val saved = Client.authenticator
        val local = Paths.get(context.getExternalFilesDir(null)!!.path).resolve(runName)
        val remote = authority.createSmbRootPath().resolve("fixtures").resolve(runName)
        local.createDirectory()
        Client.authenticator = object : Authenticator {
            override fun getPassword(authorityToCheck: Authority): String? =
                if (authorityToCheck == authority || authorityToCheck == secondAuthority) password
                else saved.getPassword(authorityToCheck)
        }
        try {
            remote.createDirectory()
            try {
                val video = local.resolve(name)
                video.newOutputStream().use { it.write(bytes) }
                val uploaded = remote.resolve(name)
                video.copyTo(uploaded)
                check(uploaded.newInputStream().use { it.readBytes() }.contentEquals(bytes))
                val copy = local.resolve("download")
                uploaded.copyTo(copy)
                check(copy.newInputStream().use { it.readBytes() }.contentEquals(bytes))
                for (dir in listOf(local, remote)) exerciseDirectory(dir)
                for ((source, destination) in listOf(video to remote, uploaded to local, video to local, uploaded to remote)) {
                    verifyReplacement(source, destination, bytes)
                }
                if (secondAuthority != null) {
                    val secondDir = secondAuthority.createSmbRootPath().resolve("fixtures").resolve(runName)
                    verifyReplacement(uploaded, secondDir, bytes)
                    status("PASS SMB copy and replacement across two independent sessions")
                }
                val moved = remote.resolve("moved")
                copy.moveTo(moved)
                check(!copy.exists() && moved.size() == bytes.size.toLong())
                moved.moveTo(copy)
                check(!moved.exists() && copy.newInputStream().use { it.readBytes() }.contentEquals(bytes))
                copy.delete()
                status("PASS create/list/rename/delete, conflicts, round-trip bytes, cross-provider moves and failed/successful replacements")
                verifyLargeTransfer(local, remote)
                if (args.getString("diskFull") == "true") {
                    verifyDiskFull(local, remote)
                    verifyManualRetry(local, remote)
                }
                exerciseJobs(local, remote, bytes)
                verifyHistory(local)
                verifyHistory(remote)
                exerciseWatch(remote)
                if (args.getString("disconnect") == "true") exerciseDisconnect(uploaded, bytes)
                stressMetadata(video, uploaded)
                if (args.getString("storageOnly") == "true") return
                for (path in if (args.containsKey("player")) listOf(video, uploaded) else listOf(video, uploaded, uploaded, video)) {
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(path)
                        check(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE) == "Fixture embedded title")
                    } finally {
                        retriever.release()
                    }
                    playFromRow(path, bytes.size.toLong(), args.getString("player"))
                    status("PASS video row and player: ${path.fileSystem.provider().scheme}")
                }
            } finally {
                // Only recursively delete after exclusive creation of this UUID directory.
                deleteFixture(remote)
            }
        } finally {
            try {
                deleteFixture(local)
            } finally {
                Client.authenticator = saved
                runner.runOnMainSync { Settings.RECENT_LOCATIONS.putValue(savedRecents) }
            }
        }
    }

    private fun exerciseDirectory(parent: Path) {
        val dir = parent.resolve("nested").createDirectory()
        val empty = dir.resolve("empty").createFile()
        val renamed = dir.resolve("renamed")
        empty.moveTo(renamed, StandardCopyOption.ATOMIC_MOVE)
        check(dir.newDirectoryStream().use { it.toList() } == listOf(renamed))
        check(renamed.size() == 0L && !empty.exists())
        renamed.delete()
        dir.delete()
    }

    private fun verifyReplacement(source: Path, dir: Path, bytes: ByteArray) {
        val target = dir.resolve("replacement")
        val original = byteArrayOf(42, 11)
        target.newOutputStream().use { it.write(original) }
        try {
            source.copyTo(target)
            error("Copy ignored an existing destination")
        } catch (_: FileAlreadyExistsException) {}
        val interrupted = IOException("synthetic mid-copy failure")
        try {
            source.copyTo(target, StandardCopyOption.REPLACE_EXISTING, ProgressCopyOption(0) { throw interrupted })
            error("Expected injected failure")
        } catch (e: IOException) {
            check(generateSequence<Throwable>(e) { it.cause }.any { it === interrupted })
        }
        check(target.newInputStream().use { it.readBytes() }.contentEquals(original))
        check(dir.newDirectoryStream().use { entries -> entries.none { it.fileName.toString().startsWith(".fmpu-") } })
        source.copyTo(target, StandardCopyOption.REPLACE_EXISTING)
        check(target.newInputStream().use { it.readBytes() }.contentEquals(bytes))
        target.delete()
    }

    private fun verifyLargeTransfer(local: Path, remote: Path) {
        val data = ByteArray(8 * 1024 * 1024 + 13).also { java.util.Random(17).nextBytes(it) }
        val source = local.resolve("large")
        val upload = remote.resolve("large")
        val download = local.resolve("large-download")
        source.newOutputStream().use { it.write(data) }
        source.copyTo(upload)
        upload.copyTo(download)
        check(download.newInputStream().use { it.readBytes() }.contentEquals(data))
        source.delete()
        upload.delete()
        download.delete()
        status("PASS multi-block 8 MiB + 13 byte round trip")
    }

    private fun verifyDiskFull(local: Path, remote: Path) {
        val source = local.resolve("oversized")
        val target = remote.resolve("existing")
        val original = byteArrayOf(11, 22, 33)
        target.newOutputStream().use { it.write(original) }
        val block = ByteArray(512 * 1024).also { java.util.Random(31).nextBytes(it) }
        source.newOutputStream().use { output -> repeat(32) { output.write(block) } }
        try {
            source.copyTo(target, StandardCopyOption.REPLACE_EXISTING)
            error("Expected the disposable SMB share to run out of space")
        } catch (e: IOException) {
            check(generateSequence<Throwable>(e) { it.cause }.any {
                it is com.hierynomus.mssmb2.SMBApiException &&
                    it.status == com.hierynomus.mserref.NtStatus.STATUS_DISK_FULL
            }) { "Expected SMB disk-full response, got ${e.javaClass.simpleName}" }
        }
        check(target.newInputStream().use { it.readBytes() }.contentEquals(original))
        check(remote.newDirectoryStream().use { entries -> entries.none { it.fileName.toString().startsWith(".fmpu-") } })
        target.delete()
        source.delete()
        status("PASS real SMB disk-full response preserved the previous file and cleaned the partial copy")
    }

    private fun verifyManualRetry(local: Path, remote: Path) {
        val screen = runner.startActivitySync(FileListActivity.createViewIntent(local)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK))
        val monitor = runner.addMonitor(FileJobErrorDialogActivity::class.java.name, null, false)
        try {
            val source = local.resolve("retry.bin")
            val target = remote.resolve("retry.bin")
            val ballast = remote.resolve("ballast")
            val bytes = ByteArray(6 * 1024 * 1024).also { java.util.Random(32).nextBytes(it) }
            source.newOutputStream().use { it.write(bytes) }
            ballast.newOutputStream().use { output ->
                output.write(bytes)
                output.write(bytes, 0, 2 * 1024 * 1024)
            }
            val known = FileJobProgressStore.progresses.value.orEmpty().map { it.id }.toSet()
            runner.runOnMainSync { FileJobService.copy(listOf(source), remote, screen) }
            val prompt = runner.waitForMonitorWithTimeout(monitor, 20_000) as? FileJobErrorDialogActivity
                ?: error("Disk-full copy did not show Retry")
            runner.waitForIdleSync()
            val job = FileJobProgressStore.progresses.value.orEmpty().single { it.id !in known }
            check(job.transferredBytes == 0L && job.currentFileTransferredBytes == 0L)
            ballast.delete()
            runner.runOnMainSync {
                val fragment = prompt.supportFragmentManager.fragments.filterIsInstance<FileJobErrorDialogFragment>().single()
                val dialog = fragment.requireDialog() as androidx.appcompat.app.AlertDialog
                check(dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick())
            }
            repeat(400) {
                val progress = FileJobProgressStore.progresses.value.orEmpty().single { it.id == job.id }
                check(progress.transferredBytes <= bytes.size.toLong())
                if (progress.status.isFinished) {
                    check(progress.status == FileJobProgressStatus.COMPLETED && progress.percent == 100)
                    check(target.newInputStream().use { it.readBytes() }.contentEquals(bytes))
                    target.delete()
                    source.delete()
                    status("PASS manual Retry after disk full, progress rollback and byte-identical completion")
                    return
                }
                Thread.sleep(50)
            }
            error("Retried file job did not complete")
        } finally {
            runner.removeMonitor(monitor)
            runner.runOnMainSync { screen.finishAndRemoveTask() }
        }
    }

    private fun verifyHistory(dir: Path) {
        val parent = dir.resolve("History").createDirectory()
        val child = parent.resolve("Child").createDirectory()
        val leaf = child.resolve("Leaf").createDirectory()
        val screen = runner.startActivitySync(FileListActivity.createViewIntent(leaf)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK))
        fun crumb(label: String): View? {
            val bar = screen.findViewById<ViewGroup>(R.id.breadcrumbLayout) ?: return null
            val hits = arrayListOf<View>()
            bar.findViewsWithText(hits, label, View.FIND_VIEWS_WITH_TEXT)
            return hits.filterIsInstance<TextView>().firstOrNull { it.text == label }?.parent as? View
        }
        fun until(description: String, predicate: () -> Boolean) {
            repeat(100) {
                var ok = false
                runner.runOnMainSync { ok = predicate() }
                if (ok) return
                Thread.sleep(100)
            }
            var detail = ""
            runner.runOnMainSync {
                val parts = listOf("History", "Child", "Leaf").associateWith { crumb(it)?.isActivated }
                val error = screen.findViewById<TextView>(R.id.errorText)
                val failure = error?.text?.toString().orEmpty().substringBefore(':').substringAfterLast('.')
                detail = "breadcrumbs=$parts, errorShown=${error?.isShown}, failure=${failure.takeIf { it.matches(Regex("[a-zA-Z]{1,60}")) }}, focused=${screen.hasWindowFocus()}"
            }
            error("$description ($detail)")
        }
        try {
            until("Parent breadcrumb unavailable") { crumb("History")?.performClick() == true }
            until("Parent listing did not load") {
                val list = screen.findViewById<ViewGroup>(R.id.swipeRefreshLayout)
                    ?.findViewById<RecyclerView>(R.id.recyclerView)
                crumb("History")?.isActivated == true &&
                    (list?.adapter as? FileListAdapter)?.list?.any { it.path == child } == true
            }
            leaf.delete()
            until("Leaf breadcrumb unavailable") { crumb("Leaf")?.performClick() == true }
            until("Stale deep breadcrumb did not recover") {
                crumb("History")?.isActivated == true && crumb("Leaf") == null && crumb("Child") != null
            }
            child.delete()
            until("Deleted child was retained") {
                crumb("Child") == null && !screen.findViewById<View>(R.id.errorText).isShown
            }
            status("PASS stale breadcrumb tap and parent refresh: ${dir.fileSystem.provider().scheme}")
        } finally {
            runner.runOnMainSync { screen.finishAndRemoveTask() }
        }
    }

    private fun exerciseJobs(local: Path, remote: Path, bytes: ByteArray) {
        val screen = runner.startActivitySync(FileListActivity.createViewIntent(local)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK))
        try {
            val tree = local.resolve("tree").createDirectory()
            tree.resolve("small.mp4").newOutputStream().use { it.write(bytes) }
            tree.resolve("empty").createFile()
            val nested = tree.resolve("nested").createDirectory()
            nested.resolve("marker").createFile()
            val dest = local.resolve("moved-tree").createDirectory()
            transfer { FileJobService.copy(listOf(tree), remote, screen) }
            val uploaded = remote.resolve("tree")
            check(uploaded.resolve("nested/marker").size() == 0L)
            transfer { FileJobService.move(listOf(uploaded), dest, screen) }
            val moved = dest.resolve("tree")
            check(!uploaded.exists() && moved.resolve("small.mp4").newInputStream().use { it.readBytes() }.contentEquals(bytes))
            val empty = tree.resolve("empty")
            transfer { FileJobService.move(listOf(empty), local, screen) }
            check(!empty.exists() && local.resolve("empty").size() == 0L)
            runner.runOnMainSync { FileJobService.delete(listOf(dest), screen) }
            repeat(100) {
                if (!dest.exists()) {
                    status("PASS file-job recursive copy/move/delete and instant empty-file move at 100%")
                    return
                }
                Thread.sleep(100)
            }
            error("File-job recursive delete did not finish")
        } finally {
            runner.runOnMainSync { screen.finishAndRemoveTask() }
        }
    }

    private fun transfer(start: () -> Unit) {
        val known = FileJobProgressStore.progresses.value.orEmpty().map { it.id }.toSet()
        runner.runOnMainSync { start() }
        repeat(400) {
            val job = FileJobProgressStore.progresses.value.orEmpty().firstOrNull { it.id !in known }
            if (job != null && job.status.isFinished) {
                check(job.status == FileJobProgressStatus.COMPLETED && job.percent == 100) { "Transfer ended: ${job.status}" }
                return
            }
            Thread.sleep(50)
        }
        error("Transfer timed out")
    }

    private fun exerciseWatch(remote: Path) {
        val event = CountDownLatch(1)
        remote.observe(50L).use { watch ->
            watch.addObserver { event.countDown() }
            remote.resolve("watch-marker").createFile()
            check(event.await(5, TimeUnit.SECONDS)) { "No SMB directory change event" }
        }
        remote.fileSystem.newWatchService().use { service ->
            val key = remote.register(service, StandardWatchEventKinds.ENTRY_CREATE)
            key.cancel()
            check(!key.isValid)
        }
        status("PASS SMB folder change notification, key cancellation and watcher teardown")
    }

    private fun exerciseDisconnect(video: Path, bytes: ByteArray) {
        val paused = File(fixtureDir, "paused")
        val resumed = File(fixtureDir, "resumed")
        fun awaitMarker(marker: File) {
            repeat(300) {
                if (marker.exists()) return
                Thread.sleep(100)
            }
            error("Missing simulation signal: ${marker.name}")
        }
        video.newByteChannel().use { channel ->
            status("READY pause disposable Samba")
            awaitMarker(paused)
            try {
                channel.read(ByteBuffer.allocate(4096))
                error("A stalled read unexpectedly succeeded")
            } catch (e: FileReadTimeoutException) {
                check(channel.position() == 0L)
            } finally {
                status("READY resume disposable Samba")
                awaitMarker(resumed)
            }
        }
        check(video.parent!!.newDirectoryStream().use { video in it })
        check(video.newInputStream().use { it.readBytes() }.contentEquals(bytes))
        status("PASS real SMB read timeout, fresh listing and byte-identical reopen")
    }

    private fun stressMetadata(local: Path, remote: Path) {
        val workers = Executors.newFixedThreadPool(3)
        try {
            val reads = (0 until 24).map { i -> workers.submit {
                val metadata = MediaMetadataRetriever()
                try {
                    metadata.setDataSource(if (i % 2 == 0) local else remote)
                    check(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE) == "Fixture embedded title")
                    checkNotNull(metadata.getFrameAtTime(1_000_000)).recycle()
                } finally {
                    metadata.release()
                }
            } }
            reads.forEach { it.get(30, TimeUnit.SECONDS) }
        } finally {
            workers.shutdownNow()
        }
        status("PASS 24 concurrent local/SMB metadata and frame extractions with explicit release")
    }

    private fun playFromRow(path: Path, size: Long, player: String?) {
        val folder = runner.startActivitySync(FileListActivity.createViewIntent(path.parent!!)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK))
        val latch = CountDownLatch(1)
        var error: String? = null
        val receiver = object : ResultReceiver(null) {
            override fun onReceiveResult(code: Int, data: Bundle?) {
                if (code != Activity.RESULT_OK) error = data?.getString("error") ?: "Player failed"
                latch.countDown()
            }
        }
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action == Intent.ACTION_VIEW && intent.type == "video/mp4") {
                    if (player == null) {
                        intent.setClassName(runner.context.packageName, FixturePlayerActivity::class.java.name)
                        intent.putExtra("report", receiver).putExtra("expectedSize", size).putExtra("expectedName", name)
                    } else {
                        intent.component = android.content.ComponentName.unflattenFromString(player)
                        latch.countDown()
                    }
                }
                return null
            }
        }
        runner.addMonitor(monitor)
        try {
            var clicked = false
            var listed = false
            var rows = 0
            val deadline = android.os.SystemClock.elapsedRealtime() + 20_000
            while (!clicked && android.os.SystemClock.elapsedRealtime() < deadline) {
                runner.runOnMainSync {
                    val list = (folder.findViewById<View>(R.id.swipeRefreshLayout) as? ViewGroup)
                        ?.findViewById<RecyclerView>(R.id.recyclerView) ?: return@runOnMainSync
                    val adapter = list.adapter as? FileListAdapter ?: return@runOnMainSync
                    rows = adapter.itemCount
                    val index = adapter.list.indexOfFirst { it.path == path }
                    if (index < 0) return@runOnMainSync
                    listed = true
                    val holder = list.findViewHolderForAdapterPosition(index) as? FileListAdapter.ViewHolder
                    if (holder == null) list.scrollToPosition(index) else clicked = holder.itemLayout.performClick()
                }
                if (!clicked) Thread.sleep(100)
            }
            check(clicked) { "Video row was not clickable (listed=$listed, rows=$rows, resumed=${folder.hasWindowFocus()})" }
            check(latch.await(35, TimeUnit.SECONDS)) { "Player did not complete" }
            check(error == null) { error!! }
            if (player != null) verifyInstalledPlayer(ComponentName.unflattenFromString(player)!!.packageName)
        } finally {
            runner.removeMonitor(monitor)
            runner.runOnMainSync { folder.finishAndRemoveTask() }
        }
    }

    private fun verifyInstalledPlayer(playerPackage: String) {
        val sessions = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
        runner.uiAutomation.adoptShellPermissionIdentity("android.permission.MEDIA_CONTENT_CONTROL")
        try {
            var playing = false
            val expected = setOf(name, name.substringBeforeLast('.'), "Fixture embedded title")
            repeat(50) {
                val session = sessions.getActiveSessions(null).firstOrNull { it.packageName == playerPackage }
                playing = playing || session?.playbackState?.state == PlaybackState.STATE_PLAYING
                val title = session?.metadata?.description?.title?.toString()
                if (playing && title in expected) {
                    status("Installed player reports PLAYING and a matching title")
                    return
                }
                val window = runner.uiAutomation.rootInActiveWindow
                if (playing && window?.packageName == playerPackage && expected.any {
                        titleText -> window.findAccessibilityNodeInfosByText(titleText).any { node ->
                            node.text?.toString() in expected || node.contentDescription?.toString() in expected
                        }
                    }) {
                    status("Installed player reports PLAYING and displays a matching title")
                    return
                }
                Thread.sleep(120)
            }
            check(playing) { "Installed player did not report PLAYING in its Android media session" }
            error("Installed player did not expose a matching title in its session or foreground UI")
        } finally {
            runner.uiAutomation.dropShellPermissionIdentity()
        }
    }

    private fun status(message: String) {
        runner.sendStatus(0, Bundle().apply { putString("stream", "$message\n") })
    }

    private fun deleteFixture(path: Path) {
        if (Files.isDirectory(path)) path.newDirectoryStream().use { it.toList() }.forEach(::deleteFixture)
        path.delete()
    }
}
