package org.fossify.gallery.helpers

import android.content.Context
import org.fossify.commons.extensions.internalStoragePath
import org.fossify.commons.extensions.sdCardPath
import org.fossify.gallery.extensions.config
import org.fossify.gallery.vault.VaultEngine
import org.json.JSONArray
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * Persists the private folders list outside app-private SharedPreferences so that
 * uninstalling / reinstalling the app never loses track of private folders:
 * 1) Mirror JSON manifest under `<vaultRoot>/.private_folders.json` (fast instant recovery)
 * 2) Marker file `.gallery_private` inside each private folder (fallback disk scan recovery)
 */
object PrivateFoldersStore {

    private const val MANIFEST_FILE = ".private_folders.json"
    private const val MARKER_FILE = ".gallery_private"

    private fun manifestFile(context: Context): File =
        File(VaultEngine.vaultsRootDir(context), MANIFEST_FILE)

    fun markPrivate(context: Context, path: String) {
        val clean = path.trimEnd('/')
        if (clean.isEmpty()) return
        context.config.addPrivateFolder(clean)
        runCatching {
            val dir = File(clean)
            if (dir.exists() && dir.isDirectory) {
                val marker = File(dir, MARKER_FILE)
                if (!marker.exists()) marker.createNewFile()
            }
        }
        writeManifest(context, context.config.privateFolders)
    }

    fun unmarkPrivate(context: Context, path: String) {
        val clean = path.trimEnd('/')
        if (clean.isEmpty()) return
        context.config.removePrivateFolder(clean)
        runCatching {
            File(clean, MARKER_FILE).delete()
        }
        writeManifest(context, context.config.privateFolders)
    }

    fun syncAndRecover(context: Context, deepScanIfEmpty: Boolean = false): Set<String> {
        val merged = LinkedHashSet<String>()
        context.config.privateFolders.forEach { merged.add(it.trimEnd('/')) }
        readManifest(context).forEach { path ->
            val f = File(path)
            if (f.exists() && f.isDirectory) {
                merged.add(path.trimEnd('/'))
            }
        }

        if (deepScanIfEmpty && merged.isEmpty()) {
            scanDiskMarkers(context).forEach { merged.add(it.trimEnd('/')) }
        }

        val currentInPrefs = context.config.privateFolders.map { it.trimEnd('/') }.toSet()
        if (merged != currentInPrefs) {
            context.config.privateFolders = merged.toMutableSet()
        }
        if (merged.isNotEmpty()) {
            writeManifest(context, merged)
            merged.forEach { path ->
                runCatching {
                    val dir = File(path)
                    if (dir.exists() && dir.isDirectory) {
                        val marker = File(dir, MARKER_FILE)
                        if (!marker.exists()) marker.createNewFile()
                    }
                }
            }
        }
        return merged
    }

    private fun readManifest(context: Context): List<String> {
        val candidates = ArrayList<File>()
        candidates.add(manifestFile(context))
        // Also check previous default vault folders in case user reinstalled before vault migration ran
        val intRoot = context.internalStoragePath
        if (intRoot.isNotEmpty()) {
            candidates.add(File(intRoot, "DCIM/.arch_store/$MANIFEST_FILE"))
            candidates.add(File(intRoot, "Documents/.arch_store/$MANIFEST_FILE"))
            candidates.add(File(intRoot, ".arch_store/$MANIFEST_FILE"))
            candidates.add(File(intRoot, ".gallery_vaults/$MANIFEST_FILE"))
        }

        val result = LinkedHashSet<String>()
        for (file in candidates) {
            if (!file.isFile) continue
            runCatching {
                val arr = JSONArray(file.readText(StandardCharsets.UTF_8))
                for (i in 0 until arr.length()) {
                    val p = arr.optString(i, "").trim().trimEnd('/')
                    if (p.isNotEmpty()) result.add(p)
                }
            }
        }
        return result.toList()
    }

    private fun writeManifest(context: Context, folders: Set<String>) {
        runCatching {
            val file = manifestFile(context)
            val arr = JSONArray()
            folders.map { it.trimEnd('/') }.filter { it.isNotEmpty() }.sorted().forEach { arr.put(it) }
            file.writeText(arr.toString(), StandardCharsets.UTF_8)
        }
    }

    private fun scanDiskMarkers(context: Context): List<String> {
        val roots = LinkedHashSet<File>()
        if (context.internalStoragePath.isNotEmpty()) roots.add(File(context.internalStoragePath))
        if (context.sdCardPath.isNotEmpty()) roots.add(File(context.sdCardPath))

        val found = ArrayList<String>()
        val skipTop = setOf("Android", ".thumbnails", ".trash", ".Trash")

        fun walk(dir: File, depth: Int) {
            if (depth > 7 || !dir.exists() || !dir.isDirectory) return
            if (File(dir, MARKER_FILE).isFile) {
                found.add(dir.absolutePath.trimEnd('/'))
            }
            val children = dir.listFiles() ?: return
            for (child in children) {
                if (!child.isDirectory) continue
                if (depth == 0 && skipTop.contains(child.name)) continue
                if (child.name == ".thumbnails") continue
                walk(child, depth + 1)
            }
        }

        roots.forEach { walk(it, 0) }
        return found
    }
}
