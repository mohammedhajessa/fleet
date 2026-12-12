package com.fleet.dpc.feature.filemanagement

import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Pre-move characterization of the existing read-only roots/access slice; no Android service runs. */
class FileRootsCharacterizationTest {
    private fun originalRoots(roots: List<File>): JSONObject {
        val items = JSONArray()
        roots.forEachIndexed { index, root ->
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

    @Test fun emptySingleAndMultipleRootsKeepExactShapeOrderAndRawLongUnits() {
        val empty = originalRoots(emptyList()).getJSONArray("roots")
        assertEquals(0, empty.length())
        val first = File(System.getProperty("java.io.tmpdir"))
        val second = File(first, "no-such-fleet-root")
        val results = originalRoots(listOf(first, second, first)).getJSONArray("roots")
        assertEquals(3, results.length())
        for (i in 0 until results.length()) {
            val root = results.getJSONObject(i)
            val expected = listOf(first, second, first)[i]
            assertEquals(if (i == 0) "Shared storage" else "Fleet files", root.getString("name"))
            assertEquals(expected.path, root.getString("path"))
            assertEquals(expected.canRead(), root.getBoolean("readable"))
            assertEquals(expected.canWrite(), root.getBoolean("writable"))
            assertEquals(expected.totalSpace, root.getLong("total_bytes"))
            assertEquals(expected.freeSpace, root.getLong("free_bytes"))
            assertEquals(setOf("name", "path", "readable", "writable", "total_bytes", "free_bytes"),
                root.keys().asSequence().toSet())
        }
        assertEquals(setOf("roots"), originalRoots(listOf(first)).keys().asSequence().toSet())
    }

    @Test fun accessHasThreeKeysAndChecksPermissionBeforeTwoRootsReads() {
        val calls = mutableListOf<String>()
        val roots: () -> List<File> = { calls += "roots"; emptyList() }
        val permission: () -> Boolean = { calls += "permission"; false }
        val json = JSONObject().put("all_files_access", permission())
            .put("readable", !roots().isEmpty()).put("roots", roots().map { it.path })
        assertEquals(listOf("permission", "roots", "roots"), calls)
        assertEquals(setOf("all_files_access", "readable", "roots"), json.keys().asSequence().toSet())
        assertFalse(json.getBoolean("all_files_access"))
        assertFalse(json.getBoolean("readable"))
        assertEquals(0, JSONObject(json.toString()).getJSONArray("roots").length())
        val denied: () -> Boolean = { throw SecurityException("permission read failed") }
        assertThrows(SecurityException::class.java) { JSONObject().put("all_files_access", denied()) }
    }

    @Test fun sourcePinsLiveAndQueuedOperationsAndRootAuthorizationBoundary() {
        val src = listOf(File("src/main/java/com/fleet/dpc/feature/filemanagement/FileSessionManager.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/filemanagement/FileSessionManager.kt")).first { it.isFile }.readText()
        assertTrue(src.contains("private val roots: List<File> by lazy {"))
        assertTrue(src.contains("Environment.getExternalStorageDirectory()"))
        assertTrue(src.contains("appContext.getExternalFilesDir(null)?.canonicalFile"))
        assertTrue(src.contains("if (shared.exists() && shared.canRead()) add(shared.canonicalFile)"))
        assertTrue(src.contains(""""files.roots" -> submit(requestId) { reply(requestId, "files.roots.result", buildRoots()) }"""))
        assertTrue(src.contains(""""files.access" -> submit(requestId) { reply(requestId, "files.access.result", buildAccess()) }"""))
        assertTrue(src.contains(""""files.access" -> buildAccess()"""))
        assertTrue(src.contains(""""files.roots" -> buildRoots()"""))
        assertTrue(src.contains("private fun isAllowed(file: File): Boolean = roots.any { root ->"))
        assertTrue(src.contains("if (roots.any { it == file }) throw SecurityException(\"a storage root cannot be deleted\")"))
        assertTrue(src.contains("private val rootReporter = fileRootsReporter(appContext) { roots }"))
        assertTrue(src.contains("fun buildRoots(): JSONObject = rootReporter.buildRoots()"))
        assertTrue(src.contains("fun buildAccess(): JSONObject = rootReporter.buildAccess()"))
        val reporter = listOf(File("src/main/java/com/fleet/dpc/feature/filemanagement/FileRootsReporter.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/filemanagement/FileRootsReporter.kt"))
            .first { it.isFile }.readText()
        val mapping = reporter.substringAfter("internal class FileRootsReporter(")
        var previous = -1
        for (marker in listOf("val items = JSONArray()", "source.roots().forEachIndexed { index, root ->",
            "put(\"name\", if (index == 0) \"Shared storage\" else \"Fleet files\")",
            "put(\"path\", root.path)", "put(\"readable\", root.canRead())",
            "put(\"writable\", root.canWrite())", "put(\"total_bytes\", root.totalSpace)",
            "put(\"free_bytes\", root.freeSpace)", "return JSONObject().put(\"roots\", items)",
            "put(\"all_files_access\", source.hasAllFilesAccess())", "put(\"readable\", !source.roots().isEmpty())",
            "put(\"roots\", source.roots().map { it.path })")) {
            val position = mapping.indexOf(marker)
            assertTrue("missing/reordered: $marker", position > previous)
            previous = position
        }
        assertTrue(reporter.contains("if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)"))
        assertTrue(reporter.contains("Environment.isExternalStorageManager()"))
        assertTrue(reporter.contains("context.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) =="))
        assertFalse(mapping.contains("catch ("))
    }

    @Test fun largeDirectoryIndexAndSessionOwnershipRemainSeparateFromRootsResponse() {
        val src = listOf(File("src/main/java/com/fleet/dpc/feature/filemanagement/FileSessionManager.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/filemanagement/FileSessionManager.kt")).first { it.isFile }.readText()
        val index = listOf(File("src/main/java/com/fleet/dpc/feature/filemanagement/DirectoryIndex.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/filemanagement/DirectoryIndex.kt")).first { it.isFile }.readText()
        assertTrue(src.contains("Files.newDirectoryStream(directory.toPath()).use { stream ->"))
        assertTrue(src.contains("if (Thread.interrupted()) throw InterruptedException()"))
        assertTrue(src.contains("val limit = request.optInt(\"limit\", DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)"))
        assertTrue(src.contains("private const val MAX_LIMIT = 250"))
        assertTrue(src.contains("directoryIndex.ensure(directory, snapshot) { accept ->"))
        assertTrue(src.contains("directoryIndex.page("))
        assertTrue(src.contains("latestBrowse?.cancel(true)"))
        assertTrue(src.contains("directoryIndex.close()"))
        assertTrue(index.contains("SQLiteOpenHelper(context, \"fleet-file-index.db\", null, 1)"))
        assertTrue(index.contains("const val MAX_DIRECTORY_ENTRIES = 250_000"))
        assertTrue(index.contains("val result = ArrayList<Record>(limit + 1)"))
        assertTrue(index.contains("db.setTransactionSuccessful()"))
        assertTrue(index.contains("db.endTransaction()"))
    }
}
