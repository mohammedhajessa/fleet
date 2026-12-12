package com.fleet.dpc.feature.filemanagement

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File

/** Disk-backed bounded metadata index for stable pagination of large folders. */
internal class DirectoryIndex(context: Context) :
    SQLiteOpenHelper(context, "fleet-file-index.db", null, 1) {
    companion object {
        const val MAX_DIRECTORY_ENTRIES = 250_000
        private const val MAX_SNAPSHOTS = 16
        private const val MAX_TOTAL_ENTRIES = 500_000
    }

    data class Record(
        val name: String,
        val path: String,
        val directory: Boolean,
        val size: Long,
        val modified: Long,
        val mime: String,
        val readable: Boolean,
        val writable: Boolean,
    )

    data class Page(val entries: List<Record>, val hasMore: Boolean)

    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(false)
        db.enableWriteAheadLogging()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE directory_meta (
                directory TEXT PRIMARY KEY,
                snapshot INTEGER NOT NULL,
                entry_count INTEGER NOT NULL,
                last_used INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE file_entry (
                directory TEXT NOT NULL,
                snapshot INTEGER NOT NULL,
                name TEXT NOT NULL,
                path TEXT NOT NULL,
                is_directory INTEGER NOT NULL,
                size INTEGER NOT NULL,
                modified INTEGER NOT NULL,
                mime TEXT NOT NULL,
                readable INTEGER NOT NULL,
                writable INTEGER NOT NULL,
                name_key TEXT NOT NULL,
                date_key TEXT NOT NULL,
                size_key TEXT NOT NULL,
                type_key TEXT NOT NULL,
                PRIMARY KEY (directory, snapshot, path)
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX file_entry_name ON file_entry(directory, snapshot, name_key, name)")
        db.execSQL("CREATE INDEX file_entry_date ON file_entry(directory, snapshot, date_key, name)")
        db.execSQL("CREATE INDEX file_entry_size ON file_entry(directory, snapshot, size_key, name)")
        db.execSQL("CREATE INDEX file_entry_type ON file_entry(directory, snapshot, type_key, name)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS file_entry")
        db.execSQL("DROP TABLE IF EXISTS directory_meta")
        onCreate(db)
    }

    fun ensure(
        directory: File,
        snapshot: Long,
        enumerate: ((Record) -> Unit) -> Unit,
    ) {
        val db = writableDatabase
        db.rawQuery(
            "SELECT snapshot FROM directory_meta WHERE directory = ?",
            arrayOf(directory.path),
        ).use { cursor ->
            if (cursor.moveToFirst() && cursor.getLong(0) == snapshot) {
                touch(db, directory.path)
                return
            }
        }

        db.beginTransaction()
        try {
            db.delete("file_entry", "directory = ?", arrayOf(directory.path))
            db.delete("directory_meta", "directory = ?", arrayOf(directory.path))
            var count = 0
            enumerate { record ->
                if (Thread.interrupted()) throw InterruptedException()
                if (count >= MAX_DIRECTORY_ENTRIES) {
                    throw IllegalStateException(
                        "directory exceeds the " + MAX_DIRECTORY_ENTRIES + " item index limit",
                    )
                }
                db.insertOrThrow("file_entry", null, values(directory.path, snapshot, record))
                count += 1
            }
            db.insertOrThrow(
                "directory_meta",
                null,
                ContentValues().apply {
                    put("directory", directory.path)
                    put("snapshot", snapshot)
                    put("entry_count", count)
                    put("last_used", System.currentTimeMillis())
                },
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        evict(db)
    }

    fun page(
        directory: String,
        snapshot: Long,
        limit: Int,
        sort: String,
        descending: Boolean,
        query: String,
        filter: String,
        cursorKey: String?,
        cursorName: String?,
    ): Page {
        val db = readableDatabase
        val keyColumn = when (sort) {
            "date" -> "date_key"
            "size" -> "size_key"
            "type" -> "type_key"
            else -> "name_key"
        }
        val where = StringBuilder("directory = ? AND snapshot = ?")
        val args = mutableListOf(directory, snapshot.toString())
        if (!cursorKey.isNullOrEmpty() && cursorName != null) {
            val comparison = if (descending) "<" else ">"
            where.append(
                " AND ($keyColumn $comparison ? OR ($keyColumn = ? AND name $comparison ?))",
            )
            args.add(cursorKey)
            args.add(cursorKey)
            args.add(cursorName)
        }
        if (query.isNotEmpty()) {
            where.append(" AND name_key LIKE ? ESCAPE '\\'")
            args.add("%" + escapeLike(query.lowercase()) + "%")
        }
        when (filter) {
            "image" -> where.append(" AND (is_directory = 1 OR mime LIKE 'image/%')")
            "video" -> where.append(" AND (is_directory = 1 OR mime LIKE 'video/%')")
            "audio" -> where.append(" AND (is_directory = 1 OR mime LIKE 'audio/%')")
            "document" -> where.append(
                " AND (is_directory = 1 OR mime LIKE 'text/%' OR mime LIKE '%pdf%' OR mime LIKE '%document%')",
            )
        }
        val order = if (descending) "DESC" else "ASC"
        val result = ArrayList<Record>(limit + 1)
        db.query(
            "file_entry",
            arrayOf(
                "name", "path", "is_directory", "size", "modified", "mime",
                "readable", "writable",
            ),
            where.toString(),
            args.toTypedArray(),
            null,
            null,
            "$keyColumn $order, name COLLATE BINARY $order",
            (limit + 1).toString(),
        ).use { rows ->
            while (rows.moveToNext()) {
                result.add(
                    Record(
                        name = rows.getString(0),
                        path = rows.getString(1),
                        directory = rows.getInt(2) != 0,
                        size = rows.getLong(3),
                        modified = rows.getLong(4),
                        mime = rows.getString(5),
                        readable = rows.getInt(6) != 0,
                        writable = rows.getInt(7) != 0,
                    ),
                )
            }
        }
        touch(db, directory)
        return Page(result.take(limit), result.size > limit)
    }

    fun invalidate() {
        writableDatabase.apply {
            delete("file_entry", null, null)
            delete("directory_meta", null, null)
        }
    }

    private fun values(directory: String, snapshot: Long, record: Record) =
        ContentValues().apply {
            put("directory", directory)
            put("snapshot", snapshot)
            put("name", record.name)
            put("path", record.path)
            put("is_directory", if (record.directory) 1 else 0)
            put("size", record.size)
            put("modified", record.modified)
            put("mime", record.mime)
            put("readable", if (record.readable) 1 else 0)
            put("writable", if (record.writable) 1 else 0)
            put("name_key", record.name.lowercase())
            put("date_key", record.modified.toString().padStart(20, '0'))
            put("size_key", record.size.toString().padStart(20, '0'))
            put("type_key", record.mime.lowercase())
        }

    private fun touch(db: SQLiteDatabase, directory: String) {
        db.update(
            "directory_meta",
            ContentValues().apply { put("last_used", System.currentTimeMillis()) },
            "directory = ?",
            arrayOf(directory),
        )
    }

    private fun evict(db: SQLiteDatabase) {
        db.execSQL(
            """
            DELETE FROM file_entry WHERE directory IN (
                SELECT directory FROM directory_meta
                ORDER BY last_used DESC LIMIT -1 OFFSET $MAX_SNAPSHOTS
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            DELETE FROM directory_meta WHERE directory IN (
                SELECT directory FROM directory_meta
                ORDER BY last_used DESC LIMIT -1 OFFSET $MAX_SNAPSHOTS
            )
            """.trimIndent(),
        )
        if (countEntries(db) > MAX_TOTAL_ENTRIES) {
            db.rawQuery(
                "SELECT directory FROM directory_meta ORDER BY last_used ASC",
                null,
            ).use { oldest ->
                while (oldest.moveToNext()) {
                    val directory = oldest.getString(0)
                    db.delete("file_entry", "directory = ?", arrayOf(directory))
                    db.delete("directory_meta", "directory = ?", arrayOf(directory))
                    if (countEntries(db) <= MAX_TOTAL_ENTRIES) break
                }
            }
        }
    }

    private fun countEntries(db: SQLiteDatabase): Long =
        db.rawQuery("SELECT COUNT(*) FROM file_entry", null).use { cursor ->
            if (cursor.moveToFirst()) cursor.getLong(0) else 0
        }

    private fun escapeLike(value: String): String =
        value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
}
