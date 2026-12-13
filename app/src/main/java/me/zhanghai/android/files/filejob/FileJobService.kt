/*
 * Copyright (c) 2019 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 * Modified 2026-10-04 for FM Plus Ultra.
 */

package me.zhanghai.android.files.filejob

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.annotation.MainThread
import java8.nio.file.Path
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.navigation.findRecentLocationSource
import me.zhanghai.android.files.provider.common.PosixFileModeBit
import me.zhanghai.android.files.provider.common.PosixGroup
import me.zhanghai.android.files.provider.common.PosixUser
import me.zhanghai.android.files.util.ForegroundNotificationManager
import me.zhanghai.android.files.util.WakeWifiLock
import me.zhanghai.android.files.util.removeFirst
import java.util.concurrent.Executors
import java.util.concurrent.Future
import me.zhanghai.android.files.compat.removeFirstCompat

class FileJobService : Service() {
    private lateinit var wakeWifiLock: WakeWifiLock

    internal lateinit var notificationManager: ForegroundNotificationManager
        private set

    private val executorService = Executors.newCachedThreadPool()

    private val runningJobs = mutableMapOf<FileJob, Future<*>>()

    override fun onCreate() {
        super.onCreate()

        wakeWifiLock = WakeWifiLock(FileJobService::class.java.simpleName)
        notificationManager = ForegroundNotificationManager(this)
        instance = this

        while (pendingJobs.isNotEmpty()) {
            startJob(pendingJobs.removeFirstCompat())
        }
    }

    override fun onBind(intent: Intent): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    private val jobCount: Int
        get() = synchronized(runningJobs) { runningJobs.size }

    private fun startJob(job: FileJob) {
        // Synchronize on runningJobs to prevent a job from removing itself before being added.
        synchronized(runningJobs) {
            val future = executorService.submit {
                job.runOn(this)
                synchronized(runningJobs) {
                    runningJobs.remove(job)
                    updateWakeWifiLockLocked()
                }
            }
            runningJobs[job] = future
            updateWakeWifiLockLocked()
        }
    }

    private fun cancelJob(id: Int) {
        synchronized(runningJobs) {
            runningJobs.removeFirst { it.key.id == id }?.value?.cancel(true)
            updateWakeWifiLockLocked()
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Android 15+ permits only a short grace period: interrupt work, but never join it here.
        notificationManager.shutdown()
        cancelAllJobs()
        stopSelf()
    }

    private fun cancelAllJobs() {
        synchronized(runningJobs) {
            while (runningJobs.isNotEmpty()) {
                val (job, future) = runningJobs.removeFirst()
                FileJobProgressStore.markCancelling(job.id)
                future.cancel(true)
            }
            updateWakeWifiLockLocked()
        }
    }

    override fun onDestroy() {
        super.onDestroy()

        instance = null

        notificationManager.shutdown()
        cancelAllJobs()
        executorService.shutdownNow()
    }

    // Synchronize on runningJobs to avoid the potential race condition that the lock is
    // acquired after all jobs are finished in a very short time.
    private fun updateWakeWifiLockLocked() {
        wakeWifiLock.isAcquired = jobCount > 0
    }

    companion object {
        private var instance: FileJobService? = null

        private val pendingJobs = mutableListOf<FileJob>()

        val runningJobCount: Int
            @MainThread
            get() = instance?.jobCount ?: 0

        @MainThread
        private fun startJob(job: FileJob, context: Context) {
            val instance = instance
            if (instance != null) {
                instance.startJob(job)
            } else {
                pendingJobs.add(job)
                context.startService(Intent(context, FileJobService::class.java))
            }
        }

        @MainThread
        private fun startTransferJob(
            job: FileJob,
            operation: String,
            sources: List<Path>,
            targetDirectory: Path,
            context: Context
        ) {
            val sourceSchemes = sources.map { it.fileSystem.provider().scheme }.distinct()
            val targetScheme = targetDirectory.fileSystem.provider().scheme
            val direction = "${sourceSchemes.joinToString("+") { providerLabel(it) }} -> " +
                providerLabel(targetScheme)
            val source = if (sources.size == 1) {
                displayEndpoint(sources.single(), context)
            } else {
                context.resources.getQuantityString(
                    me.zhanghai.android.files.R.plurals.file_job_progress_source_items,
                    sources.size,
                    sourceSchemes.joinToString(" + ") { providerLabel(it) },
                    sources.size
                )
            }
            FileJobProgressStore.start(
                job.id, operation, direction, source, displayEndpoint(targetDirectory, context)
            )
            startJob(job, context)
            FileJobProgressActivity.show(job.id, context)
        }

        private fun providerLabel(scheme: String): String = when (scheme.lowercase()) {
            "smb" -> "SMB"
            "file", "linux" -> "Internal storage"
            "root" -> "Root"
            else -> scheme.uppercase()
        }

        private fun displayEndpoint(path: Path, context: Context): String {
            val provider = providerLabel(path.fileSystem.provider().scheme)
            val storage = findRecentLocationSource(path)
            if (storage != null) {
                val storageName = storage.getName(context)
                val label = if (storage.isRemote &&
                    !storageName.contains(provider, ignoreCase = true)) {
                    "$storageName ($provider)"
                } else {
                    storageName
                }
                val relativePath = try {
                    storage.path!!.relativize(path).toString().trimStart('/', '\\')
                } catch (_: RuntimeException) {
                    ""
                }.replace('\\', '/')
                return if (relativePath.isEmpty()) label else "$label / $relativePath"
            }
            val displayPath = path.toString().trimStart('/', '\\').replace('\\', '/')
            return if (displayPath.isEmpty()) provider else "$provider / $displayPath"
        }

        fun archive(
            sources: List<Path>,
            archiveFile: Path,
            format: Int,
            filter: Int,
            password: String?,
            context: Context
        ) {
            startJob(ArchiveFileJob(sources, archiveFile, format, filter, password), context)
        }

        fun copy(sources: List<Path>, targetDirectory: Path, context: Context) {
            startTransferJob(
                CopyFileJob(sources, targetDirectory),
                context.getString(me.zhanghai.android.files.R.string.file_job_progress_copying),
                sources,
                targetDirectory,
                context
            )
        }

        fun create(path: Path, createDirectory: Boolean, context: Context) {
            startJob(CreateFileJob(path, createDirectory), context)
        }

        fun delete(paths: List<Path>, context: Context) {
            startJob(DeleteFileJob(paths), context)
        }

        fun move(sources: List<Path>, targetDirectory: Path, context: Context) {
            startTransferJob(
                MoveFileJob(sources, targetDirectory),
                context.getString(me.zhanghai.android.files.R.string.file_job_progress_moving),
                sources,
                targetDirectory,
                context
            )
        }

        fun installApk(file: Path, context: Context) {
            startJob(InstallApkJob(file), context)
        }

        fun open(file: Path, mimeType: MimeType, withChooser: Boolean, context: Context) {
            startJob(OpenFileJob(file, mimeType, withChooser), context)
        }

        fun rename(path: Path, newName: String, context: Context) {
            startJob(RenameFileJob(path, newName), context)
        }

        fun restoreSeLinuxContext(path: Path, recursive: Boolean, context: Context) {
            startJob(RestoreFileSeLinuxContextJob(path, recursive), context)
        }

        fun save(source: Path, target: Path, context: Context) {
            startJob(SaveFileJob(source, target), context)
        }

        fun setGroup(path: Path, group: PosixGroup, recursive: Boolean, context: Context) {
            startJob(SetFileGroupJob(path, group, recursive), context)
        }

        fun setMode(
            path: Path,
            mode: Set<PosixFileModeBit>,
            recursive: Boolean,
            uppercaseX: Boolean,
            context: Context
        ) {
            startJob(SetFileModeJob(path, mode, recursive, uppercaseX), context)
        }

        fun setOwner(path: Path, owner: PosixUser, recursive: Boolean, context: Context) {
            startJob(SetFileOwnerJob(path, owner, recursive), context)
        }

        fun setSeLinuxContext(
            path: Path,
            seLinuxContext: String,
            recursive: Boolean,
            context: Context
        ) {
            startJob(SetFileSeLinuxContextJob(path, seLinuxContext, recursive), context)
        }

        fun write(
            file: Path,
            content: ByteArray,
            context: Context,
            listener: ((Boolean) -> Unit)?
        ) {
            startJob(WriteFileJob(file, content, listener), context)
        }

        @MainThread
        fun cancelJob(id: Int) {
            FileJobProgressStore.markCancelling(id)
            val pendingJob = pendingJobs.removeFirst { it.id == id }
            if (pendingJob != null) {
                FileJobProgressStore.finish(id, FileJobProgressStatus.CANCELLED)
            }
            instance?.cancelJob(id)
        }
    }
}
