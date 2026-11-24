package com.smsoft.carnavigationhelper.nav.search

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.smsoft.carnavigationhelper.nav.RoutePoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Where the address databases (*.sqlite) live. Downloading them is handled later by the region catalogue. */
object PlacesStore {
    fun placesDir(context: Context): File {
        val dir = context.getExternalFilesDir("places") ?: File(context.filesDir, "places")
        dir.mkdirs()
        return dir
    }

    fun files(dir: File): List<File> =
        dir.listFiles { f -> f.isFile && f.name.endsWith(".sqlite") }?.sortedBy { it.name } ?: emptyList()
}

/** Searches every database in the places directory, read-only, on the IO dispatcher (see [OfflineSearchEngine]). */
class SqlitePlaceSearch(private val dirProvider: () -> File) : PlaceSearch {
    constructor(context: Context) : this({ PlacesStore.placesDir(context) })

    // The directory listing touches the file system: it runs on the IO dispatcher, never on the main thread
    override suspend fun hasData(): Boolean =
        withContext(Dispatchers.IO) { PlacesStore.files(dirProvider()).isNotEmpty() }

    override suspend fun search(query: String, near: RoutePoint?): List<PlaceResult> {
        if (QueryBuilder.build(query) == null) return emptyList()
        return withContext(Dispatchers.IO) {
            OfflineSearchEngine(FileSource(PlacesStore.files(dirProvider()))).search(query, near)
        }
    }

    private class FileSource(private val files: List<File>) : RowSource {
        override fun strict(match: String, box: SearchArea.Box?) = query(match, box, null, STRICT_LIMIT)
        override fun places(match: String) = query(match, null, "place", PLACE_LIMIT)
        override fun candidates(match: String, box: SearchArea.Box?) = query(match, box, null, CANDIDATE_LIMIT)

        private fun query(match: String, box: SearchArea.Box?, kind: String?, limit: Int): List<PlaceRow> =
            files.flatMap { queryFile(it, match, box, kind, limit) }

        private fun queryFile(file: File, match: String, box: SearchArea.Box?, kind: String?, limit: Int): List<PlaceRow> = try {
            SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                val sql = StringBuilder(SQL)
                val args = arrayListOf(match)
                if (box != null) {
                    sql.append(" AND lat BETWEEN ? AND ? AND lon BETWEEN ? AND ?")
                    args += listOf(box.minLat, box.maxLat, box.minLon, box.maxLon).map { it.toString() }
                }
                if (kind != null) {
                    sql.append(" AND kind = ?")
                    args += kind
                }
                sql.append(" ORDER BY importance DESC LIMIT ?")
                args += limit.toString()
                db.rawQuery(sql.toString(), args.toTypedArray()).use { c ->
                    val rows = ArrayList<PlaceRow>()
                    while (c.moveToNext()) {
                        rows += PlaceRow(
                            id = c.getLong(0), name = c.getString(1) ?: "", kind = c.getString(2) ?: "",
                            street = c.getString(3), housenumber = c.getString(4), postcode = c.getString(5),
                            city = c.getString(6), lat = c.getDouble(7), lon = c.getDouble(8), importance = c.getInt(9),
                        )
                    }
                    rows
                }
            }
        } catch (e: Exception) {
            // A broken or half-written file must not break the search in the other files
            emptyList()
        }
    }

    private companion object {
        const val STRICT_LIMIT = 300
        const val PLACE_LIMIT = 200
        const val CANDIDATE_LIMIT = 2000
        const val SQL = "SELECT id, name, kind, street, housenumber, postcode, city, lat, lon, importance " +
            "FROM places WHERE id IN (SELECT docid FROM places_fts WHERE places_fts MATCH ?)"
    }
}
