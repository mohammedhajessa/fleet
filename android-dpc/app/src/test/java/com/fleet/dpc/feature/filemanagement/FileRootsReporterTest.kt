package com.fleet.dpc.feature.filemanagement

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** Exercises the actual response builder with fake roots/permission, without Android services. */
class FileRootsReporterTest {
    private class Source : FileRootsSource {
        val reads = mutableListOf<String>()
        var entries: List<File> = emptyList()
        var granted = false
        var denyPermission = false
        override fun roots(): List<File> {
            reads += "roots"
            return entries
        }
        override fun hasAllFilesAccess(): Boolean {
            reads += "permission"
            if (denyPermission) throw SecurityException("permission read failed")
            return granted
        }
    }

    @Test fun emptyRootsAndNoAccessMatchCurrentResponses() {
        val source = Source()
        val reporter = FileRootsReporter(source)
        assertTrue(source.reads.isEmpty())
        val roots = reporter.buildRoots()
        assertEquals(setOf("roots"), roots.keys().asSequence().toSet())
        assertEquals(0, roots.getJSONArray("roots").length())
        assertEquals(listOf("roots"), source.reads)
        source.reads.clear()
        val access = reporter.buildAccess()
        assertEquals(setOf("all_files_access", "readable", "roots"), access.keys().asSequence().toSet())
        assertFalse(access.getBoolean("all_files_access"))
        assertFalse(access.getBoolean("readable"))
        assertEquals(0, org.json.JSONObject(access.toString()).getJSONArray("roots").length())
        assertEquals(listOf("permission", "roots", "roots"), source.reads)
    }

    @Test fun preservesRootNamesArrayOrderAndFileMetadataIncludingAbsentRoot() {
        // Other tests and Docker builds can write to java.io.tmpdir between
        // building the response and checking it. Use deterministic filesystem
        // metadata for the present root instead of reading live free space twice.
        val base = object : File("/synthetic/shared") {
            override fun canRead() = true
            override fun canWrite() = false
            override fun getTotalSpace() = 4096L
            override fun getFreeSpace() = 2048L
        }
        val missing = object : File(base, "no-such-root") {
            override fun canRead() = false
            override fun canWrite() = false
            override fun getTotalSpace() = 0L
            override fun getFreeSpace() = 0L
        }
        val source = Source().apply { entries = listOf(base, missing, base); granted = true }
        val reporter = FileRootsReporter(source)
        val roots = reporter.buildRoots().getJSONArray("roots")
        assertEquals(3, roots.length())
        for (i in 0 until 3) {
            val actual = roots.getJSONObject(i)
            val file = source.entries[i]
            assertEquals(if (i == 0) "Shared storage" else "Fleet files", actual.getString("name"))
            assertEquals(file.path, actual.getString("path"))
            assertEquals(file.canRead(), actual.getBoolean("readable"))
            assertEquals(file.canWrite(), actual.getBoolean("writable"))
            assertEquals(file.totalSpace, actual.getLong("total_bytes"))
            assertEquals(file.freeSpace, actual.getLong("free_bytes"))
            assertEquals(setOf("name", "path", "readable", "writable", "total_bytes", "free_bytes"),
                actual.keys().asSequence().toSet())
        }
        val access = reporter.buildAccess()
        assertTrue(access.getBoolean("all_files_access"))
        assertTrue(access.getBoolean("readable"))
        val paths = org.json.JSONObject(access.toString()).getJSONArray("roots")
        assertEquals(listOf(base.path, missing.path, base.path), (0 until paths.length()).map { paths.getString(it) })
    }

    @Test fun repeatedCallsRecheckPermissionButRetainTwoSeparateRootReads() {
        val source = Source()
        val reporter = FileRootsReporter(source)
        val first = reporter.buildAccess()
        assertFalse(first.getBoolean("all_files_access"))
        source.reads.clear()
        source.entries = listOf(File(System.getProperty("java.io.tmpdir")))
        source.granted = true
        val second = reporter.buildAccess()
        assertTrue(second.getBoolean("all_files_access"))
        assertTrue(second.getBoolean("readable"))
        assertEquals(listOf("permission", "roots", "roots"), source.reads)
    }

    @Test fun permissionFailurePropagatesBeforeAccessingRoots() {
        val source = Source().apply { denyPermission = true }
        assertThrows(SecurityException::class.java) { FileRootsReporter(source).buildAccess() }
        assertEquals(listOf("permission"), source.reads)
    }
}
