/*
 * Copyright (c) 2018 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 * Modified 2026-12-13 for FM Plus Ultra folder history.
 * Modified 2026-10-04 for FM Plus Ultra.
 */

package me.zhanghai.android.files.filelist

import android.os.Parcelable
import androidx.lifecycle.LiveData
import androidx.lifecycle.MediatorLiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.distinctUntilChanged
import androidx.lifecycle.map
import androidx.lifecycle.viewModelScope
import java8.nio.file.DirectoryIteratorException
import java8.nio.file.NoSuchFileException
import java8.nio.file.NotDirectoryException
import java8.nio.file.Path
import java8.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.filelist.FileSortOptions.By
import me.zhanghai.android.files.filelist.FileSortOptions.Order
import me.zhanghai.android.files.navigation.RecentLocations
import me.zhanghai.android.files.navigation.findRecentLocationSource
import me.zhanghai.android.files.provider.archive.archiveRefresh
import me.zhanghai.android.files.provider.archive.isArchivePath
import me.zhanghai.android.files.provider.common.readAttributes
import me.zhanghai.android.files.provider.smb.SmbFileAttributeView
import me.zhanghai.android.files.provider.smb.SmbPath
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.util.CloseableLiveData
import me.zhanghai.android.files.util.Failure
import me.zhanghai.android.files.util.Stateful
import me.zhanghai.android.files.util.Success
import me.zhanghai.android.files.util.valueCompat
import java.io.Closeable
import java.io.IOException

// TODO: Use SavedStateHandle to save state.
class FileListViewModel : ViewModel() {
    val screenLiveData = MutableLiveData(FileListScreen.FILES)
    var screen: FileListScreen
        get() = screenLiveData.valueCompat
        set(value) {
            if (screen != value) {
                screenLiveData.value = value
            }
        }

    // Only an explicit Home shortcut establishes a Back-to-Home entry point.
    var homeShortcutPath: Path? = null
    val shouldReturnHomeOnBack: Boolean
        get() = homeShortcutPath != null && currentPath == homeShortcutPath

    private val trailLiveData = TrailLiveData()
    val hasTrail: Boolean
        get() = trailLiveData.value != null
    val pendingState: Parcelable?
        get() = trailLiveData.valueCompat.pendingState

    private var historyOrigin: TrailData? = null
    private var historyScreen = FileListScreen.FILES

    fun navigateTo(lastState: Parcelable, path: Path) {
        val trail = trailLiveData.value
        historyOrigin = trail?.takeIf {
            path in it.trail ||
                Settings.RECENT_LOCATIONS.valueCompat.any { recent -> recent.path == path }
        }?.also { it.rememberState(lastState) }
        historyScreen = screen
        trailLiveData.navigateTo(lastState, path)
        if (trail?.currentPath == path) _fileListLiveData.reload()
    }

    fun resetTo(path: Path) {
        historyOrigin = null
        val samePath = trailLiveData.value?.currentPath == path
        trailLiveData.resetTo(path)
        if (samePath) _fileListLiveData.reload()
    }

    fun navigateUp(): Boolean {
        historyOrigin = null
        return trailLiveData.navigateUp()
    }

    val currentPathLiveData = trailLiveData.map { it.currentPath }.distinctUntilChanged()
    val currentPath: Path
        get() = currentPathLiveData.valueCompat

    private val _searchStateLiveData = MutableLiveData(SearchState(false, ""))
    val searchStateLiveData: LiveData<SearchState> = _searchStateLiveData
    val searchState: SearchState
        get() = _searchStateLiveData.valueCompat

    fun search(query: String) {
        val searchState = _searchStateLiveData.valueCompat
        if (searchState.isSearching && searchState.query == query) {
            return
        }
        _searchStateLiveData.value = SearchState(true, query)
    }

    fun stopSearching() {
        val searchState = _searchStateLiveData.valueCompat
        if (!searchState.isSearching) {
            return
        }
        _searchStateLiveData.value = SearchState(false, "")
    }

    private val _fileListLiveData =
        FileListSwitchMapLiveData(currentPathLiveData, _searchStateLiveData)
    val fileListLiveData: LiveData<Stateful<List<FileItem>>>
        get() = _fileListLiveData
    val fileListStateful: Stateful<List<FileItem>>
        get() = _fileListLiveData.valueCompat

    fun reload() {
        val path = currentPath
        if (path.isArchivePath) {
            path.archiveRefresh()
        }
        _fileListLiveData.reload()
    }

    val searchViewExpandedLiveData = MutableLiveData(false)
    var isSearchViewExpanded: Boolean
        get() = searchViewExpandedLiveData.valueCompat
        set(value) {
            if (searchViewExpandedLiveData.valueCompat == value) {
                return
            }
            searchViewExpandedLiveData.value = value
        }

    private val _searchViewQueryLiveData = MutableLiveData("")
    var searchViewQuery: String
        get() = _searchViewQueryLiveData.valueCompat
        set(value) {
            if (_searchViewQueryLiveData.valueCompat == value) {
                return
            }
            _searchViewQueryLiveData.value = value
        }

    val breadcrumbLiveData: LiveData<BreadcrumbData> = BreadcrumbLiveData(trailLiveData)
    val canNavigateUpBreadcrumb: Boolean
        get() = breadcrumbLiveData.valueCompat.selectedIndex > 0

    private val _viewTypeLiveData = FileViewTypeLiveData(currentPathLiveData)
    val viewTypeLiveData: LiveData<FileViewType> = _viewTypeLiveData
    var viewType: FileViewType
        get() = _viewTypeLiveData.valueCompat
        set(value) {
            _viewTypeLiveData.putValue(value)
        }

    private val _sortOptionsLiveData = FileSortOptionsLiveData(currentPathLiveData)
    val sortOptionsLiveData: LiveData<FileSortOptions> = _sortOptionsLiveData
    val sortOptions: FileSortOptions
        get() = _sortOptionsLiveData.valueCompat

    fun setSortBy(by: By) = _sortOptionsLiveData.putBy(by)

    fun setSortOrder(order: Order) = _sortOptionsLiveData.putOrder(order)

    fun setSortDirectoriesFirst(isDirectoriesFirst: Boolean) =
        _sortOptionsLiveData.putIsDirectoriesFirst(isDirectoriesFirst)

    private val _viewSortPathSpecificLiveData =
        FileViewSortPathSpecificLiveData(currentPathLiveData)
    val viewSortPathSpecificLiveData: LiveData<Boolean>
        get() = _viewSortPathSpecificLiveData
    var isViewSortPathSpecific: Boolean
        get() = _viewSortPathSpecificLiveData.valueCompat
        set(value) {
            _viewSortPathSpecificLiveData.putValue(value)
        }

    private val _pickOptionsLiveData = MutableLiveData<PickOptions?>()
    val pickOptionsLiveData: LiveData<PickOptions?>
        get() = _pickOptionsLiveData
    var pickOptions: PickOptions?
        get() = _pickOptionsLiveData.value
        set(value) {
            _pickOptionsLiveData.value = value
        }

    var isCreateFileNameEditInitialized: Boolean = false

    var pendingRevealPath: Path? = null

    private val _selectedFilesLiveData = MutableLiveData(fileItemSetOf())
    val selectedFilesLiveData: LiveData<FileItemSet>
        get() = _selectedFilesLiveData
    val selectedFiles: FileItemSet
        get() = _selectedFilesLiveData.valueCompat

    fun selectFile(file: FileItem, selected: Boolean) {
        selectFiles(fileItemSetOf(file), selected)
    }

    fun selectFiles(files: FileItemSet, selected: Boolean) {
        val selectedFiles = _selectedFilesLiveData.valueCompat
        if (selectedFiles === files) {
            if (!selected && selectedFiles.isNotEmpty()) {
                selectedFiles.clear()
                _selectedFilesLiveData.value = selectedFiles
            }
            return
        }
        var changed = false
        for (file in files) {
            changed = changed or if (selected) {
                selectedFiles.add(file)
            } else {
                selectedFiles.remove(file)
            }
        }
        if (changed) {
            _selectedFilesLiveData.value = selectedFiles
        }
    }

    fun replaceSelectedFiles(files: FileItemSet) {
        val selectedFiles = _selectedFilesLiveData.valueCompat
        if (selectedFiles == files) {
            return
        }
        selectedFiles.clear()
        selectedFiles.addAll(files)
        _selectedFilesLiveData.value = selectedFiles
    }

    fun clearSelectedFiles() {
        val selectedFiles = _selectedFilesLiveData.valueCompat
        if (selectedFiles.isEmpty()) {
            return
        }
        selectedFiles.clear()
        _selectedFilesLiveData.value = selectedFiles
    }

    val pasteStateLiveData: LiveData<PasteState> = _pasteStateLiveData
    val pasteState: PasteState
        get() = _pasteStateLiveData.valueCompat

    fun addToPasteState(copy: Boolean, files: FileItemSet, sourceRoot: Path) {
        val pasteState = _pasteStateLiveData.valueCompat
        var changed = false
        if (pasteState.copy != copy || pasteState.sourceRoot != sourceRoot) {
            changed = pasteState.files.isNotEmpty() || pasteState.copy != copy ||
                pasteState.sourceRoot != sourceRoot
            pasteState.files.clear()
            pasteState.copy = copy
            pasteState.sourceRoot = sourceRoot
        }
        changed = changed or pasteState.files.addAll(files)
        if (changed) {
            _pasteStateLiveData.value = pasteState
        }
    }

    fun clearPasteState() {
        val pasteState = _pasteStateLiveData.valueCompat
        if (pasteState.files.isEmpty() && pasteState.sourceRoot == null) {
            return
        }
        pasteState.files.clear()
        pasteState.sourceRoot = null
        _pasteStateLiveData.value = pasteState
    }

    private val _isRequestingStorageAccessLiveData = MutableLiveData(false)
    var isStorageAccessRequested: Boolean
        get() = _isRequestingStorageAccessLiveData.valueCompat
        set(value) {
            _isRequestingStorageAccessLiveData.value = value
        }

    private val _isRequestingNotificationPermissionLiveData = MutableLiveData(false)
    var isNotificationPermissionRequested: Boolean
        get() = _isRequestingNotificationPermissionLiveData.valueCompat
        set(value) {
            _isRequestingNotificationPermissionLiveData.value = value
        }

    override fun onCleared() {
        _fileListLiveData.close()
    }

    companion object {
        private val _pasteStateLiveData = MutableLiveData(PasteState())
    }

    private inner class FileListSwitchMapLiveData(
        private val pathLiveData: LiveData<Path>,
        private val searchStateLiveData: LiveData<SearchState>
    ) : MediatorLiveData<Stateful<List<FileItem>>>(), Closeable {
        private var historyCheck: Job? = null
        private var liveData: CloseableLiveData<Stateful<List<FileItem>>>? = null

        init {
            addSource(pathLiveData) { updateSource() }
            addSource(searchStateLiveData) { updateSource() }
        }

        private fun updateSource() {
            historyCheck?.cancel()
            liveData?.let {
                removeSource(it)
                it.close()
            }
            val path = pathLiveData.valueCompat
            val searchState = searchStateLiveData.valueCompat
            val liveData = if (searchState.isSearching) {
                SearchFileListLiveData(path, searchState.query)
            } else {
                FileListLiveData(path)
            }
            this.liveData = liveData
            var recordOnSuccess = !searchState.isSearching
            addSource(liveData) { result ->
                historyCheck?.cancel()
                if (!searchState.isSearching) {
                    val origin = historyOrigin
                    if (result is Failure && origin != null &&
                        (result.throwable is IOException || result.throwable is DirectoryIteratorException)) {
                        recoverHistory(path, origin, result)
                        return@addSource
                    }
                    if (result is Success) {
                        historyOrigin = null
                        if (recordOnSuccess) {
                            RecentLocations.record(path)
                            recordOnSuccess = false
                        }
                        checkForwardDirectory(result.value)
                    }
                }
                value = result
            }
        }

        private fun recoverHistory(path: Path, origin: TrailData, failure: Failure<List<FileItem>>) {
            historyCheck = viewModelScope.launch {
                val missing = confirmMissingDirectory(path)
                if (historyOrigin !== origin || trailLiveData.value?.currentPath != path) return@launch
                val restored = missing?.let { origin.withoutDirectory(it) }
                if (missing == null || restored == null || restored.currentPath == path) {
                    value = failure
                    return@launch
                }
                RecentLocations.removeDirectory(missing)
                historyOrigin = null
                if (historyScreen == FileListScreen.HOME) screen = historyScreen
                trailLiveData.restore(restored)
            }
        }

        private fun checkForwardDirectory(files: List<FileItem>) {
            val trail = trailLiveData.valueCompat
            val next = trail.trail.getOrNull(trail.currentIndex + 1) ?: return
            if (next.parent != trail.currentPath ||
                files.any { it.path == next && it.attributes.isDirectory }) return
            // A listing can omit children whose metadata failed to load. Confirm before pruning.
            historyCheck = viewModelScope.launch {
                if (confirmMissingDirectory(next) == next && trailLiveData.value === trail) {
                    RecentLocations.removeDirectory(next)
                    trail.withoutDirectory(next)?.let(trailLiveData::restore)
                }
            }
        }

        fun reload() {
            when (val liveData = liveData) {
                is FileListLiveData -> liveData.loadValue()
                is SearchFileListLiveData -> liveData.loadValue()
            }
        }

        override fun close() {
            historyCheck?.cancel()
            liveData?.let {
                removeSource(it)
                it.close()
                this.liveData = null
            }
        }
    }

}

enum class FileListScreen {
    HOME,
    FILES
}

// Some providers report a disconnected share as missing. Require a reachable ancestor
// within the same storage before dropping any history, and keep permission failures retryable.
private suspend fun confirmMissingDirectory(path: Path): Path? {
    val root = findRecentLocationSource(path)?.path ?: path.root ?: return null
    return withContext(Dispatchers.IO) { findMissingDirectory(path, root) }
}

private fun findMissingDirectory(path: Path, root: Path): Path? {
    var candidate = path
    var missing: Path? = null
    while (true) {
        try {
            val attributes = if (candidate is SmbPath) {
                SmbFileAttributeView(candidate, noFollowLinks = false).readAttributes(useListingCache = false)
            } else {
                candidate.readAttributes(BasicFileAttributes::class.java)
            }
            return if (attributes.isDirectory) missing else candidate.takeUnless { it == root }
        } catch (e: IOException) {
            if (e !is NoSuchFileException && e !is NotDirectoryException) return null
        } catch (_: SecurityException) {
            return null
        } catch (_: UnsupportedOperationException) {
            return null
        }
        if (candidate == root) return null
        missing = candidate
        candidate = candidate.parent ?: return null
    }
}
