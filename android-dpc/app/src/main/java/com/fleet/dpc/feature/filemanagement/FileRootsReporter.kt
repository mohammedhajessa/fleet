package com.fleet.dpc.feature.filemanagement

import android.content.Context
import android.os.Build
import android.os.Environment
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** Read-only roots/access responses shared by queued requests and the live file channel. */
internal interface FileRootsSource {
    fun roots(): List<File>
    fun hasAllFilesAccess(): Boolean
}

private class AndroidFileRootsSource(
    private val context: Context,
    private val allowedRoots: () -> List<File>,
) : FileRootsSource {
    override fun roots(): List<File> = allowedRoots()

    /** Device Owner does not confer this special permission; preserve the pre-R runtime check. */
    override fun hasAllFilesAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            context.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        }
}

internal fun fileRootsReporter(context: Context, roots: () -> List<File>): FileRootsReporter =
    FileRootsReporter(AndroidFileRootsSource(context, roots))

internal class FileRootsReporter(private val source: FileRootsSource) {
    fun buildRoots(): JSONObject {
        val items = JSONArray()
        source.roots().forEachIndexed { index, root ->
            items.put(JSONObject()
                .put("name", if (index == 0) "Shared storage" else "Fleet files")
                .put("path", root.path)
                .put("readable", root.canRead())
                .put("writable", root.canWrite())
                .put("total_bytes", root.totalSpace)
                .put("free_bytes", root.freeSpace))
        }
        return JSONObject().put("roots", items)
    }

    fun buildAccess(): JSONObject = JSONObject()
        .put("all_files_access", source.hasAllFilesAccess())
        .put("readable", !source.roots().isEmpty())
        .put("roots", source.roots().map { it.path })
}
