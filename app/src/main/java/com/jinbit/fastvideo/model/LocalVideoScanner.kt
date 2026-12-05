package com.jinbit.fastvideo.model

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import com.jinbit.fastvideo.download.DownloadRepository
import com.jinbit.fastvideo.ui.tr
import java.io.File
import java.util.Locale

data class StorageVolumeRoot(
    val rootDir: File,
    val canonicalRoot: String,
    val label: String,
    val isRemovable: Boolean
)

data class VideoFolderBucket(
    val folderFile: File,
    val canonicalPath: String,
    val folderName: String,
    val displayPath: String,
    val isRemovable: Boolean,
    val videos: List<LocalVideoItem>,
    val totalBytes: Long,
    val latestModified: Long,
    val coverVideo: LocalVideoItem
)

object LocalVideoScanner {

    val VIDEO_EXTS = setOf(
        "mp4", "mkv", "ts", "webm", "mov", "avi", "m4v",
        "flv", "3gp", "wmv", "rmvb", "mpg", "mpeg"
    )

    private const val MIN_EXTERNAL_VIDEO_BYTES = 1_048_576L // 1 MB filter against chat/UI animation fragments
    private const val MAX_WALK_DEPTH = 12

    private val JUNK_DIR_NAMES = setOf(
        ".thumbnails", "thumbnails", ".trash", ".trashes", "trash",
        "\$recycle.bin", "system volume information", "lost.dir",
        ".cache", "cache", "code_cache", "webview", ".git",
        ".android_secure", "temp", "tmp", "adcache", "splash",
        "emoji", "stickers", "avatarcache", "imagecache"
    )

    private data class MediaStoreHint(
        val durationMs: Long,
        val resolution: String
    )

    fun hasAllFilesAccess(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun discoverStorageRoots(context: Context): List<StorageVolumeRoot> {
        val roots = ArrayList<StorageVolumeRoot>()
        val seenCanonical = HashSet<String>()

        fun tryAddRoot(dir: File?, label: String, removable: Boolean) {
            if (dir == null || !dir.exists() || !dir.isDirectory) return
            val canon = try { dir.canonicalPath } catch (_: Exception) { dir.absolutePath }
            if (seenCanonical.add(canon)) {
                roots.add(StorageVolumeRoot(dir, canon, label, removable))
            }
        }

        // 1. Primary shared storage (/storage/emulated/0)
        tryAddRoot(Environment.getExternalStorageDirectory(), tr("内部存储", "Internal Storage"), removable = false)

        // 2. StorageManager volumes (catches Type-C USB OTG drives & SD cards on Android 10-15+)
        try {
            val sm = context.getSystemService(Context.STORAGE_SERVICE) as? StorageManager
            if (sm != null) {
                for (sv in sm.storageVolumes) {
                    if (sv.state != Environment.MEDIA_MOUNTED && sv.state != Environment.MEDIA_MOUNTED_READ_ONLY) {
                        continue
                    }
                    val volDir: File? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        sv.directory
                    } else {
                        runCatching {
                            val m = sv.javaClass.getMethod("getPathFile")
                            m.invoke(sv) as? File
                        }.getOrNull()
                    }
                    val desc = sv.getDescription(context)?.takeIf { it.isNotBlank() }
                        ?: if (sv.isRemovable) tr("外接存储", "USB / SD") else tr("内部存储", "Internal Storage")
                    tryAddRoot(volDir, desc, removable = sv.isRemovable)
                }
            }
        } catch (_: Exception) {
        }

        // 3. Fallback via getExternalFilesDirs (/storage/<XXXX-XXXX>/Android/data/<pkg>/files)
        try {
            for (extAppDir in ContextCompat.getExternalFilesDirs(context, null)) {
                if (extAppDir == null) continue
                val path = extAppDir.absolutePath
                val markerIdx = path.indexOf("/Android/data/")
                if (markerIdx > 0) {
                    val rootFile = File(path.substring(0, markerIdx))
                    val isPrimary = rootFile.absolutePath.contains("/emulated/")
                    tryAddRoot(rootFile, if (isPrimary) tr("内部存储", "Internal Storage") else tr("外接存储 (${rootFile.name})", "USB (${rootFile.name})"), removable = !isPrimary)
                }
            }
        } catch (_: Exception) {
        }

        // 4. Direct /storage scan when full file access allows seeing mounted OTG volumes
        try {
            val storageParent = File("/storage")
            val children = storageParent.listFiles()
            if (children != null) {
                for (child in children) {
                    val n = child.name
                    if (n == "emulated" || n == "self" || n.startsWith("enc_") || n.startsWith("knox")) continue
                    if (child.isDirectory && child.canRead()) {
                        tryAddRoot(child, tr("外接存储 ($n)", "USB ($n)"), removable = true)
                    }
                }
            }
        } catch (_: Exception) {
        }

        return roots
    }

    /**
     * Scans only FastVideo's dedicated download directories (clean default tab).
     */
    fun scanDownloadedVideos(
        durationFallback: Map<String, Long>? = null
    ): List<LocalVideoItem> {
        val seenPaths = HashSet<String>()
        val out = ArrayList<LocalVideoItem>()
        for (dir in StoragePaths.allScanDirs()) {
            if (!dir.exists() || !dir.isDirectory) continue
            val files = dir.listFiles() ?: continue
            for (f in files) {
                if (!isValidVideoFilename(f, minBytes = 1L)) continue
                val canon = safeCanonical(f)
                if (seenPaths.add(canon)) {
                    out.add(buildVideoItem(f, folderLabel = "Download/${dir.name}", hint = null, durationFallback = durationFallback))
                }
            }
        }
        return out
    }

    /**
     * Scans a single specific directory (used when PlayerActivity locks playlist to the current video's folder).
     */
    fun scanSingleFolder(
        folder: File,
        context: Context? = null,
        durationFallback: Map<String, Long>? = null
    ): List<LocalVideoItem> {
        if (!folder.exists() || !folder.isDirectory) return emptyList()
        val roots = if (context != null) discoverStorageRoots(context) else emptyList()
        val folderDisplay = formatFolderDisplayPath(folder, roots)
        val seenPaths = HashSet<String>()
        val out = ArrayList<LocalVideoItem>()
        val files = folder.listFiles() ?: return emptyList()
        for (f in files) {
            if (!isValidVideoFilename(f, minBytes = 1L)) continue
            val canon = safeCanonical(f)
            if (seenPaths.add(canon)) {
                out.add(buildVideoItem(f, folderLabel = folderDisplay, hint = null, durationFallback = durationFallback))
            }
        }
        return out
    }

    /**
     * Fast hybrid scan across MediaStore + all mounted internal & USB/SD storage volumes.
     */
    fun scanAllDeviceVideos(
        context: Context,
        includeHiddenAndNomedia: Boolean = DownloadRepository.isScanHiddenDirsEnabled(),
        durationFallback: Map<String, Long>? = null
    ): List<LocalVideoItem> {
        val roots = discoverStorageRoots(context)
        val fastVideoCanonDirs = StoragePaths.allScanDirs().mapTo(HashSet()) { safeCanonical(it) }
        val hints = HashMap<String, MediaStoreHint>(256)
        val mediaStoreFiles = ArrayList<File>(256)

        queryMediaStoreHintsAndFiles(context, hints, mediaStoreFiles)

        val seenPaths = HashSet<String>(512)
        val results = ArrayList<LocalVideoItem>(256)

        // 1. Always include FastVideo's own download directories first (even < 1MB test clips)
        for (dir in StoragePaths.allScanDirs()) {
            if (!dir.exists() || !dir.isDirectory) continue
            val label = formatFolderDisplayPath(dir, roots)
            val files = dir.listFiles() ?: continue
            for (f in files) {
                if (!isValidVideoFilename(f, minBytes = 1L)) continue
                val canon = safeCanonical(f)
                if (seenPaths.add(canon)) {
                    results.add(buildVideoItem(f, label, hints[canon] ?: hints[f.absolutePath], durationFallback))
                }
            }
        }

        // 2. Recursive filesystem walk across all storage roots (catches .mkv/.ts, USB OTG, and .nomedia dirs)
        if (hasAllFilesAccess(context)) {
            val visitedDirs = HashSet<String>(512)
            for (vol in roots) {
                walkDirectoryRecursive(
                    dir = vol.rootDir,
                    vol = vol,
                    allRoots = roots,
                    fastVideoCanonDirs = fastVideoCanonDirs,
                    includeHiddenAndNomedia = includeHiddenAndNomedia,
                    depth = 0,
                    visitedDirs = visitedDirs,
                    seenFiles = seenPaths,
                    hints = hints,
                    durationFallback = durationFallback,
                    out = results
                )
            }
        }

        // 3. Supplement with MediaStore entries (essential when MANAGE_EXTERNAL_STORAGE is not granted)
        for (f in mediaStoreFiles) {
            if (!f.exists() || !f.isFile) continue
            val parent = f.parentFile ?: continue
            if (isPathInsideJunk(f.absolutePath)) continue
            if (!includeHiddenAndNomedia && isHiddenOrNomediaPath(parent)) continue
            val parentCanon = safeCanonical(parent)
            val minB = if (parentCanon in fastVideoCanonDirs) 1L else MIN_EXTERNAL_VIDEO_BYTES
            if (!isValidVideoFilename(f, minBytes = minB)) continue
            val canon = safeCanonical(f)
            if (seenPaths.add(canon)) {
                val folderLabel = formatFolderDisplayPath(parent, roots)
                results.add(buildVideoItem(f, folderLabel, hints[canon] ?: hints[f.absolutePath], durationFallback))
            }
        }

        return results
    }

    fun groupVideosByFolder(
        videos: List<LocalVideoItem>,
        roots: List<StorageVolumeRoot>
    ): List<VideoFolderBucket> {
        if (videos.isEmpty()) return emptyList()
        val grouped = LinkedHashMap<String, MutableList<LocalVideoItem>>()
        val folderFiles = HashMap<String, File>()
        for (v in videos) {
            val parent = v.file.parentFile ?: continue
            val canonParent = safeCanonical(parent)
            folderFiles[canonParent] = parent
            grouped.getOrPut(canonParent) { ArrayList() }.add(v)
        }

        val buckets = ArrayList<VideoFolderBucket>(grouped.size)
        for ((canonParent, list) in grouped) {
            val dir = folderFiles[canonParent] ?: continue
            val sortedVideos = list.sortedByDescending { it.lastModified }
            val matchedVol = roots.firstOrNull { canonParent.startsWith(it.canonicalRoot) }
            val isRemovable = matchedVol?.isRemovable == true
            val dispPath = formatFolderDisplayPath(dir, roots)
            val folderTitle = when {
                canonParent == matchedVol?.canonicalRoot -> matchedVol.label
                isRemovable -> tr("[外接] ${dir.name}", "[USB] ${dir.name}")
                else -> dir.name
            }
            buckets.add(
                VideoFolderBucket(
                    folderFile = dir,
                    canonicalPath = canonParent,
                    folderName = folderTitle,
                    displayPath = dispPath,
                    isRemovable = isRemovable,
                    videos = sortedVideos,
                    totalBytes = sortedVideos.sumOf { it.sizeBytes },
                    latestModified = sortedVideos.maxOf { it.lastModified },
                    coverVideo = sortedVideos.first()
                )
            )
        }
        return buckets
    }

    /**
     * Resolves file://, raw path, MediaStore content://, or ExternalStorageProvider document URIs
     * to a physical File when possible so PlayerActivity can locate sibling videos in the same folder.
     */
    fun resolveRealFileFromUri(context: Context, uriStr: String): File? {
        if (uriStr.isBlank()) return null
        if (uriStr.startsWith("/")) {
            return File(uriStr).takeIf { it.exists() }
        }
        val uri = runCatching { Uri.parse(uriStr) }.getOrNull() ?: return null
        when (uri.scheme?.lowercase(Locale.US)) {
            "file" -> {
                val p = uri.path ?: return null
                return File(p).takeIf { it.exists() }
            }
            "content" -> {
                // 1. Try ExternalStorageProvider document ID (e.g. primary:Movies/a.mp4 or 1234-5678:Movies/a.mp4)
                try {
                    if (DocumentsContract.isDocumentUri(context, uri) &&
                        uri.authority == "com.android.externalstorage.documents"
                    ) {
                        val docId = DocumentsContract.getDocumentId(uri)
                        val parts = docId.split(":", limit = 2)
                        if (parts.size == 2) {
                            val volId = parts[0]
                            val rel = parts[1]
                            val baseDir = if (volId.equals("primary", ignoreCase = true)) {
                                Environment.getExternalStorageDirectory()
                            } else {
                                File("/storage/$volId")
                            }
                            val candidate = File(baseDir, rel)
                            if (candidate.exists()) return candidate
                        }
                    }
                } catch (_: Exception) {
                }

                // 2. Try MediaStore DATA column
                try {
                    context.contentResolver.query(
                        uri,
                        arrayOf(MediaStore.MediaColumns.DATA),
                        null,
                        null,
                        null
                    )?.use { c ->
                        if (c.moveToFirst()) {
                            val dataPath = c.getString(0)
                            if (!dataPath.isNullOrBlank()) {
                                val f = File(dataPath)
                                if (f.exists()) return f
                            }
                        }
                    }
                } catch (_: Exception) {
                }
            }
        }
        return null
    }

    private fun walkDirectoryRecursive(
        dir: File,
        vol: StorageVolumeRoot,
        allRoots: List<StorageVolumeRoot>,
        fastVideoCanonDirs: Set<String>,
        includeHiddenAndNomedia: Boolean,
        depth: Int,
        visitedDirs: MutableSet<String>,
        seenFiles: MutableSet<String>,
        hints: Map<String, MediaStoreHint>,
        durationFallback: Map<String, Long>?,
        out: MutableList<LocalVideoItem>
    ) {
        if (depth > MAX_WALK_DEPTH) return
        val dirCanon = safeCanonical(dir)
        if (!visitedDirs.add(dirCanon)) return

        if (depth > 0) {
            val nameLower = dir.name.lowercase(Locale.US)
            if (nameLower in JUNK_DIR_NAMES) return
            if (!includeHiddenAndNomedia && dir.name.startsWith(".")) return
            if (isAndroidAppPrivateDir(dirCanon, vol.canonicalRoot)) return
            if (!includeHiddenAndNomedia && File(dir, ".nomedia").exists()) return
        }

        val children = dir.listFiles() ?: return
        val isFastVideoDir = dirCanon in fastVideoCanonDirs
        val minBytes = if (isFastVideoDir) 1L else MIN_EXTERNAL_VIDEO_BYTES
        var folderLabelCache: String? = null

        for (child in children) {
            if (child.isDirectory) {
                walkDirectoryRecursive(
                    dir = child,
                    vol = vol,
                    allRoots = allRoots,
                    fastVideoCanonDirs = fastVideoCanonDirs,
                    includeHiddenAndNomedia = includeHiddenAndNomedia,
                    depth = depth + 1,
                    visitedDirs = visitedDirs,
                    seenFiles = seenFiles,
                    hints = hints,
                    durationFallback = durationFallback,
                    out = out
                )
            } else if (child.isFile) {
                if (!isValidVideoFilename(child, minBytes = minBytes)) continue
                val fCanon = safeCanonical(child)
                if (seenFiles.add(fCanon)) {
                    val label = folderLabelCache ?: formatFolderDisplayPath(dir, allRoots).also { folderLabelCache = it }
                    out.add(buildVideoItem(child, label, hints[fCanon] ?: hints[child.absolutePath], durationFallback))
                }
            }
        }
    }

    private fun queryMediaStoreHintsAndFiles(
        context: Context,
        hintsOut: MutableMap<String, MediaStoreHint>,
        filesOut: MutableList<File>
    ) {
        val uris = ArrayList<Uri>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                for (volName in MediaStore.getExternalVolumeNames(context)) {
                    uris.add(MediaStore.Video.Media.getContentUri(volName))
                }
            } catch (_: Exception) {
            }
        }
        if (uris.isEmpty()) {
            uris.add(MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
        }

        val projection = arrayOf(
            MediaStore.Video.Media.DATA,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.WIDTH,
            MediaStore.Video.Media.HEIGHT
        )

        for (uri in uris) {
            try {
                context.contentResolver.query(uri, projection, null, null, null)?.use { c ->
                    val idxData = c.getColumnIndex(MediaStore.Video.Media.DATA)
                    val idxDur = c.getColumnIndex(MediaStore.Video.Media.DURATION)
                    val idxW = c.getColumnIndex(MediaStore.Video.Media.WIDTH)
                    val idxH = c.getColumnIndex(MediaStore.Video.Media.HEIGHT)
                    while (c.moveToNext()) {
                        val path = if (idxData >= 0) c.getString(idxData) else null
                        if (path.isNullOrBlank()) continue
                        val dur = if (idxDur >= 0) c.getLong(idxDur) else 0L
                        val w = if (idxW >= 0) c.getInt(idxW) else 0
                        val h = if (idxH >= 0) c.getInt(idxH) else 0
                        val res = StoragePaths.resolutionLabelOf(w, h)
                        val f = File(path)
                        filesOut.add(f)
                        if (dur > 0L || res.isNotBlank()) {
                            val hint = MediaStoreHint(dur, res)
                            hintsOut[path] = hint
                            runCatching { hintsOut[f.canonicalPath] = hint }
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun buildVideoItem(
        f: File,
        folderLabel: String,
        hint: MediaStoreHint?,
        durationFallback: Map<String, Long>?
    ): LocalVideoItem {
        val len = f.length()
        val cachedMeta = DownloadRepository.getCachedVideoMeta(f.absolutePath, len)
        val dur = when {
            cachedMeta != null && cachedMeta.durationMs > 0L -> cachedMeta.durationMs
            hint != null && hint.durationMs > 0L -> hint.durationMs
            else -> durationFallback?.get(f.absolutePath) ?: -1L
        }
        val res = cachedMeta?.resolution?.takeIf { it.isNotBlank() }
            ?: hint?.resolution?.takeIf { it.isNotBlank() }
            ?: StoragePaths.guessResolutionFromName(f.nameWithoutExtension)

        if (cachedMeta == null && dur > 0L && res.isNotBlank()) {
            DownloadRepository.putCachedVideoMeta(f.absolutePath, len, dur, res)
        }

        return LocalVideoItem(
            file = f,
            name = f.nameWithoutExtension,
            sizeBytes = len,
            lastModified = f.lastModified(),
            durationMs = dur,
            resolution = res,
            folderLabel = folderLabel
        )
    }

    private fun isValidVideoFilename(f: File, minBytes: Long): Boolean {
        if (!f.isFile) return false
        val name = f.name
        if (name.startsWith(".")) return false // Also blocks macOS ._ AppleDouble files on USB drives!
        val lower = name.lowercase(Locale.US)
        if (lower.endsWith(".part") || lower.endsWith(".temp") || lower.endsWith(".tmp") ||
            lower.endsWith(".crdownload") || lower.endsWith(".download")
        ) {
            return false
        }
        val dot = lower.lastIndexOf('.')
        if (dot <= 0 || dot == lower.length - 1) return false
        val ext = lower.substring(dot + 1)
        if (ext !in VIDEO_EXTS) return false
        return f.length() >= minBytes
    }

    private fun isAndroidAppPrivateDir(dirCanon: String, rootCanon: String): Boolean {
        if (!dirCanon.startsWith(rootCanon)) return false
        val rel = dirCanon.removePrefix(rootCanon).trimStart('/').lowercase(Locale.US)
        return rel == "android/data" || rel.startsWith("android/data/") ||
            rel == "android/obb" || rel.startsWith("android/obb/") ||
            rel == "android/sandbox" || rel.startsWith("android/sandbox/")
    }

    private fun isPathInsideJunk(absPath: String): Boolean {
        val norm = absPath.replace('\\', '/').lowercase(Locale.US)
        if (norm.contains("/android/data/") || norm.contains("/android/obb/")) return true
        val segments = norm.split('/')
        for (i in 0 until (segments.size - 1)) {
            if (segments[i] in JUNK_DIR_NAMES) return true
        }
        return false
    }

    private fun isHiddenOrNomediaPath(folder: File): Boolean {
        var cur: File? = folder
        var guard = 0
        while (cur != null && guard++ < 16) {
            val n = cur.name
            if (n.startsWith(".") && n.length > 1) return true
            if (File(cur, ".nomedia").exists()) return true
            if (cur.absolutePath == "/storage" || cur.parentFile == null) break
            cur = cur.parentFile
        }
        return false
    }

    fun formatFolderDisplayPath(dir: File, roots: List<StorageVolumeRoot>): String {
        val canon = safeCanonical(dir)
        val matched = roots.firstOrNull { canon == it.canonicalRoot || canon.startsWith("${it.canonicalRoot}/") }
        if (matched != null) {
            val rel = canon.removePrefix(matched.canonicalRoot).trimStart('/')
            return if (matched.isRemovable) {
                if (rel.isBlank()) matched.label else "${matched.label}/$rel"
            } else {
                rel.ifBlank { tr("根目录", "Root") }
            }
        }
        return dir.name.ifBlank { canon }
    }

    private fun safeCanonical(f: File): String {
        return try { f.canonicalPath } catch (_: Exception) { f.absolutePath }
    }
}
