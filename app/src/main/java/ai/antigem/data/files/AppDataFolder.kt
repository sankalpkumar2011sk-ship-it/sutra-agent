package ai.antigem.data.files

import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.data.daemon.ProjectItem
import ai.antigem.data.local.LocalEnvironmentManager
import ai.antigem.data.local.StoragePaths
import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.IOException
import java.io.OutputStream

/**
 * Single user-chosen storage folder for Sutra Agent's user-visible files so they can be browsed in any File Manager:
 *   - Projects/   (default workspace when direct file access is available; Linux runtime stays private/internal)
 *   - Downloads/  (images, videos, artifacts, plugin exports)
 *   - Exports/    (chat exports & shared trajectories)
 *   - Network/    (Network Interceptor saved files)
 *   - Backups/    (developer key backups & default chat/environment backups)
 *
 * When no custom folder is selected, writes fall back to `Download/Sutra Agent/<subfolder>`.
 * When a custom folder on shared storage has direct access (All files access on Android 11+), files and projects
 * are written directly so terminals, agents and File Managers all see the exact same paths. Otherwise SAF writes
 * still succeed via [DocumentsContract] using the persisted tree grant.
 */
object AppDataFolder {
    private const val TAG = "AppDataFolder"
    private const val PREFS = "app_data_folder"
    private const val KEY_TREE_URI = "tree_uri"
    private const val KEY_PATH = "folder_path"

    const val DEFAULT_ROOT_NAME = "Sutra Agent"
    const val SUB_PROJECTS = "Projects"
    const val SUB_DOWNLOADS = "Downloads"
    const val SUB_EXPORTS = "Exports"
    const val SUB_NETWORK = "Network"
    const val SUB_BACKUPS = "Backups"

    private val ALL_SUBFOLDERS = listOf(SUB_PROJECTS, SUB_DOWNLOADS, SUB_EXPORTS, SUB_NETWORK, SUB_BACKUPS)

    data class SavedFile(val uri: Uri?, val displayPath: String, val fileName: String)

    private val _folderPathFlow = MutableStateFlow<String?>(null)
    val folderPathFlow: StateFlow<String?> = _folderPathFlow.asStateFlow()

    @Volatile
    private var cachedBackupDir: String? = null

    fun init(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val path = prefs.getString(KEY_PATH, null)?.takeIf { it.isNotBlank() }
        _folderPathFlow.value = path
        cachedBackupDir = path?.let { "$it/$SUB_BACKUPS" }
        writeShellConfig(context.applicationContext, path)
    }

    fun treeUri(context: Context): Uri? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_TREE_URI, null)
            ?.takeIf { it.isNotBlank() }
            ?.let { runCatching { Uri.parse(it) }.getOrNull() }

    fun folderPath(context: Context): String? {
        val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_PATH, null)
            ?.takeIf { it.isNotBlank() }
        if (saved != null) return saved
        val uri = treeUri(context) ?: return null
        return StoragePaths.treeUriToPath(uri)
    }

    fun hasCustomFolder(context: Context): Boolean = treeUri(context) != null

    fun hasAllFilesAccess(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }

    fun needsAllFilesAccessForProjects(context: Context): Boolean {
        val path = folderPath(context) ?: return false
        return !hasAllFilesAccess(context) && path.startsWith("/")
    }

    fun openAllFilesAccessSettings(context: Context) {
        runCatching {
            val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${context.packageName}"))
            } else {
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
            }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }.onFailure {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching {
                    context.startActivity(
                        Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }
            }
        }
    }

    fun setFolder(context: Context, uri: Uri?): String? {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val oldUri = treeUri(app)
        if (oldUri != null && oldUri != uri) {
            runCatching {
                val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                app.contentResolver.releasePersistableUriPermission(oldUri, flags)
            }
        }
        if (uri == null) {
            prefs.edit().remove(KEY_TREE_URI).remove(KEY_PATH).apply()
            _folderPathFlow.value = null
            cachedBackupDir = null
            writeShellConfig(app, null)
            return null
        }
        runCatching {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            app.contentResolver.takePersistableUriPermission(uri, flags)
        }.onFailure { Log.w(TAG, "Could not persist folder grant: ${it.message}") }

        val path = StoragePaths.treeUriToPath(uri)
        val editor = prefs.edit().putString(KEY_TREE_URI, uri.toString())
        if (path != null) editor.putString(KEY_PATH, path) else editor.remove(KEY_PATH)
        editor.apply()
        _folderPathFlow.value = path
        cachedBackupDir = path?.let { "$it/$SUB_BACKUPS" }
        writeShellConfig(app, path)
        if (path != null && hasAllFilesAccess(app)) {
            runCatching {
                val dir = File(path)
                if ((dir.exists() && dir.isDirectory) || dir.mkdirs()) {
                    IdeDaemonManager.setActiveProject(ProjectItem(dir.name.ifBlank { DEFAULT_ROOT_NAME }, dir.absolutePath))
                }
            }
        }
        Thread { ensureSubfolders(app) }.apply {
            isDaemon = true
            name = "AppDataFolder-mkdir"
            start()
        }
        return path
    }

    /** Human-readable path shown in Settings and toasts. */
    fun displayPath(context: Context, subfolder: String? = null): String {
        val suffix = subfolder?.let { "/$it" } ?: ""
        val path = folderPath(context)
        if (path != null) return StoragePaths.shortPath(path) + suffix
        val uri = treeUri(context)
        if (uri != null) {
            val docId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
            val label = docId?.substringAfter(':', docId)?.trim('/').takeIf { !it.isNullOrBlank() } ?: DEFAULT_ROOT_NAME
            return label + suffix
        }
        return "${Environment.DIRECTORY_DOWNLOADS}/$DEFAULT_ROOT_NAME$suffix"
    }

    fun backupDirPathOrDefault(): String =
        cachedBackupDir ?: "${StoragePaths.primary}/${Environment.DIRECTORY_DOWNLOADS}/$DEFAULT_ROOT_NAME/$SUB_BACKUPS"

    fun directRootDir(context: Context): File? {
        val path = folderPath(context) ?: return null
        if (!hasAllFilesAccess(context)) return null
        val dir = File(path)
        return if ((dir.exists() && dir.isDirectory) || dir.mkdirs()) dir else null
    }

    fun directFilePath(context: Context, subfolder: String, fileName: String): String {
        val root = directRootDir(context)
        if (root != null) return File(File(root, subfolder), fileName).absolutePath
        val base = folderPath(context) ?: "${StoragePaths.primary}/${Environment.DIRECTORY_DOWNLOADS}/$DEFAULT_ROOT_NAME"
        return File(File(base, subfolder), fileName).absolutePath
    }

    /**
     * Returns `<chosenFolder>/Projects` when a custom folder is selected and direct filesystem access is granted;
     * otherwise keeps [fallback] (`filesDir/home/projects`).
     */
    fun projectsDir(context: Context, fallback: File): File {
        initIfNeeded(context)
        val root = directRootDir(context) ?: return fallback
        val dir = File(root, SUB_PROJECTS)
        return if ((dir.exists() && dir.isDirectory) || dir.mkdirs()) dir else fallback
    }

    /**
     * Starting working directory for new Terminal sessions: opens directly inside the user's chosen File Manager
     * folder (just like running a CLI in your own folder) when direct storage access is granted.
     */
    fun terminalStartDir(context: Context, fallback: File): File {
        initIfNeeded(context)
        return directRootDir(context) ?: fallback
    }

    /**
     * Syncs the chosen folder into `~/.config/sutra-agent/folder.sh` so shells and agents pick up
     * `$SUTRA_FOLDER`, `$SUTRA_PROJECTS`, `folder` and `proj` aliases right away.
     */
    fun writeShellConfig(context: Context, path: String?) {
        runCatching {
            val cfgDir = File(LocalEnvironmentManager.getHomeDir(context), ".config/sutra-agent")
            if (!cfgDir.exists() && !cfgDir.mkdirs()) return
            val script = File(cfgDir, "folder.sh")
            if (path.isNullOrBlank()) {
                if (script.exists()) script.delete()
                return
            }
            val escaped = path.replace("'", "'\"'\"'")
            script.writeText(
                """# Generated by Sutra Agent (chosen File Manager folder)
export SUTRA_FOLDER='$escaped'
export SUTRA_PROJECTS='$escaped/$SUB_PROJECTS'
alias folder='cd "${'$'}SUTRA_FOLDER"'
alias proj='cd "${'$'}SUTRA_PROJECTS"'
"""
            )
        }.onFailure { Log.w(TAG, "Could not write folder.sh: ${it.message}") }
    }

    private fun initIfNeeded(context: Context) {
        if (cachedBackupDir == null && _folderPathFlow.value == null && hasCustomFolder(context)) {
            init(context)
        }
    }

    /** Creates the standard subfolders inside the chosen folder (best-effort, never crashes). */
    fun ensureSubfolders(context: Context) {
        runCatching {
            val direct = directRootDir(context)
            if (direct != null) {
                ALL_SUBFOLDERS.forEach { File(direct, it).mkdirs() }
                return
            }
            val tree = treeUri(context) ?: return
            ALL_SUBFOLDERS.forEach { ensureSafChildDir(context, tree, it) }
        }.onFailure { Log.w(TAG, "Could not create subfolders: ${it.message}") }
    }

    fun openInFilesApp(context: Context): Boolean {
        val tree = treeUri(context)
        if (tree != null) {
            val treeId = runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull()
            if (treeId != null) {
                val docUri = DocumentsContract.buildDocumentUriUsingTree(tree, treeId)
                val intent = Intent(Intent.ACTION_VIEW)
                    .setDataAndType(docUri, DocumentsContract.Document.MIME_TYPE_DIR)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (runCatching { context.startActivity(intent) }.isSuccess) return true
            }
        }
        return runCatching {
            context.startActivity(
                Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }.isSuccess
    }

    fun saveBytes(
        context: Context,
        subfolder: String,
        fileName: String,
        mimeType: String,
        bytes: ByteArray,
        avoidOverwrite: Boolean = false
    ): SavedFile = saveStream(context, subfolder, fileName, mimeType, avoidOverwrite) { out ->
        out.write(bytes)
        out.flush()
    }

    fun saveStream(
        context: Context,
        subfolder: String,
        fileName: String,
        mimeType: String,
        avoidOverwrite: Boolean = false,
        write: (OutputStream) -> Unit
    ): SavedFile = runCatching {
        saveStreamOrThrow(context, subfolder, fileName, mimeType, avoidOverwrite, write)
    }.getOrElse {
        Log.e(TAG, "Failed saving $fileName to $subfolder: ${it.message}", it)
        SavedFile(null, displayPath(context, subfolder) + "/$fileName", fileName)
    }

    fun saveStreamOrThrow(
        context: Context,
        subfolder: String,
        fileName: String,
        mimeType: String,
        avoidOverwrite: Boolean = false,
        write: (OutputStream) -> Unit
    ): SavedFile {
        val safeMime = mimeType.ifBlank { "application/octet-stream" }

        // 1. Direct filesystem write inside chosen folder (visible immediately in every File Manager & terminal)
        val directRoot = directRootDir(context)
        if (directRoot != null) {
            val dir = File(directRoot, subfolder).apply { mkdirs() }
            val target = uniqueFile(dir, fileName, avoidOverwrite)
            target.outputStream().use(write)
            runCatching { MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), arrayOf(safeMime), null) }
            val uri = runCatching {
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", target)
            }.getOrElse { Uri.fromFile(target) }
            return SavedFile(uri, StoragePaths.shortPath(target.absolutePath), target.name)
        }

        // 2. SAF write inside chosen folder (works without All files access / on SD cards)
        val tree = treeUri(context)
        if (tree != null) {
            val dirUri = ensureSafChildDir(context, tree, subfolder)
            if (dirUri != null) {
                val created = DocumentsContract.createDocument(context.contentResolver, dirUri, safeMime, fileName)
                    ?: throw IOException("Could not create $fileName in chosen folder")
                context.contentResolver.openOutputStream(created)?.use(write)
                    ?: throw IOException("Could not write $fileName in chosen folder")
                val realName = queryDisplayName(context, created) ?: fileName
                val shown = displayPath(context, subfolder) + "/$realName"
                return SavedFile(created, shown, realName)
            }
        }

        // 3. Default fallback: Download/Sutra Agent/<subfolder>
        val relDir = "${Environment.DIRECTORY_DOWNLOADS}/$DEFAULT_ROOT_NAME/$subfolder"
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, safeMime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relDir)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = resolver.insert(collection, values)
                ?: throw IOException("Android did not let the app create $fileName")
            resolver.openOutputStream(uri)?.use(write) ?: throw IOException("Could not write $fileName")
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            val realName = queryDisplayName(context, uri) ?: fileName
            SavedFile(uri, "$relDir/$realName", realName)
        } else {
            @Suppress("DEPRECATION")
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "$DEFAULT_ROOT_NAME/$subfolder"
            ).apply { mkdirs() }
            val target = uniqueFile(dir, fileName, avoidOverwrite)
            target.outputStream().use(write)
            val uri = runCatching {
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", target)
            }.getOrElse { Uri.fromFile(target) }
            SavedFile(uri, "$relDir/${target.name}", target.name)
        }
    }

    private fun uniqueFile(dir: File, name: String, avoidOverwrite: Boolean): File {
        var f = File(dir, name)
        if (!avoidOverwrite || !f.exists()) return f
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var n = 1
        while (f.exists()) {
            f = File(dir, "$stem ($n)$ext")
            n++
        }
        return f
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    private fun ensureSafChildDir(context: Context, tree: Uri, name: String): Uri? = runCatching {
        val resolver = context.contentResolver
        val treeId = DocumentsContract.getTreeDocumentId(tree)
        val rootDocUri = DocumentsContract.buildDocumentUriUsingTree(tree, treeId)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, treeId)
        resolver.query(
            childrenUri,
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE),
            null, null, null
        )?.use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0)
                val display = c.getString(1)
                val mime = c.getString(2)
                if (display == name && mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    return@runCatching DocumentsContract.buildDocumentUriUsingTree(tree, id)
                }
            }
        }
        DocumentsContract.createDocument(resolver, rootDocUri, DocumentsContract.Document.MIME_TYPE_DIR, name)
    }.onFailure { Log.w(TAG, "SAF mkdir failed for $name: ${it.message}") }.getOrNull()
}
