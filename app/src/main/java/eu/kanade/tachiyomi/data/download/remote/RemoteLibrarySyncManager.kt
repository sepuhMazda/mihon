package eu.kanade.tachiyomi.data.download.remote

import android.content.Context
import android.net.Uri
import android.os.Build
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.backup.BackupNotifier
import eu.kanade.tachiyomi.data.backup.create.BackupCreator
import eu.kanade.tachiyomi.data.backup.create.BackupOptions
import eu.kanade.tachiyomi.data.backup.restore.BackupRestorer
import eu.kanade.tachiyomi.data.backup.restore.RestoreOptions
import eu.kanade.tachiyomi.data.download.DownloadCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Coordinates manual library, reading-progress, bookmark, and extension-repo sync
 * against the Jetson Nano NAS server using Mihon's native Protobuf backup format.
 */
@Inject
@SingleIn(AppScope::class)
class RemoteLibrarySyncManager(
    private val context: Context,
    private val client: RemoteStorageClient,
    private val remoteDownloadCache: RemoteDownloadCache,
    private val downloadCache: DownloadCache,
    private val backupCreatorFactory: BackupCreator.Factory,
    private val backupRestorerFactory: BackupRestorer.Factory,
    private val backupNotifier: BackupNotifier,
) {

    private val syncMutex = Mutex()

    suspend fun getRemoteMeta(): Result<RemoteSyncMetaResponse> = runCatching {
        client.getSyncMeta()
    }

    /**
     * Pulls and merges the remote snapshot if present, then uploads the merged local state back to NAS.
     */
    suspend fun syncMerge(): Result<RemoteSyncMetaResponse> = runCatching {
        syncMutex.withLock {
            withContext(Dispatchers.IO) {
                val remoteMeta = client.getSyncMeta()
                if (remoteMeta.exists) {
                    pullAndRestoreLocked()
                }
                val pushed = createAndPushLocked()
                remoteDownloadCache.refresh(force = true)
                downloadCache.invalidateCache()
                pushed
            }
        }
    }

    /**
     * Pulls the latest snapshot from NAS and merges it into the local database without pushing back.
     */
    suspend fun pullFromServer(): Result<RemoteSyncMetaResponse> = runCatching {
        syncMutex.withLock {
            withContext(Dispatchers.IO) {
                val meta = client.getSyncMeta()
                if (!meta.exists) {
                    throw IllegalStateException("No library snapshot found on NAS yet. Push from a device first.")
                }
                pullAndRestoreLocked()
                remoteDownloadCache.refresh(force = true)
                downloadCache.invalidateCache()
                meta
            }
        }
    }

    /**
     * Creates a snapshot of the current device's library, progress, bookmarks, and extension repos,
     * and uploads it to NAS (which keeps 5 rolling history backups).
     */
    suspend fun pushToServer(): Result<RemoteSyncMetaResponse> = runCatching {
        syncMutex.withLock {
            withContext(Dispatchers.IO) {
                val meta = createAndPushLocked()
                remoteDownloadCache.refresh(force = true)
                meta
            }
        }
    }

    private suspend fun pullAndRestoreLocked() {
        val tempFile = File(context.cacheDir, "remote_sync_pull_${System.nanoTime()}.tachibk")
        try {
            client.downloadSyncSnapshot(tempFile)
            val restorer = backupRestorerFactory.create(backupNotifier, isSync = true)
            restorer.restore(Uri.fromFile(tempFile), SYNC_RESTORE_OPTIONS)
        } finally {
            tempFile.delete()
        }
    }

    private suspend fun createAndPushLocked(): RemoteSyncMetaResponse {
        val tempFile = File(context.cacheDir, "remote_sync_push_${System.nanoTime()}.tachibk")
        try {
            // BackupCreator requires the target file to exist before opening it via UniFile.
            tempFile.createNewFile()
            val creator = backupCreatorFactory.create(isAutoBackup = false)
            creator.backup(Uri.fromFile(tempFile), SYNC_BACKUP_OPTIONS)
            return client.uploadSyncSnapshot(tempFile, Build.MODEL.orEmpty())
        } finally {
            tempFile.delete()
        }
    }

    companion object {
        // Excludes appSettings so device-specific URLs/paths are never overwritten across devices.
        private val SYNC_BACKUP_OPTIONS = BackupOptions(
            libraryEntries = true,
            categories = true,
            chapters = true,
            tracking = true,
            history = true,
            readEntries = true,
            appSettings = false,
            extensionStores = true,
            sourceSettings = true,
            privateSettings = false,
        )

        private val SYNC_RESTORE_OPTIONS = RestoreOptions(
            libraryEntries = true,
            categories = true,
            appSettings = false,
            extensionStores = true,
            sourceSettings = true,
        )
    }
}
