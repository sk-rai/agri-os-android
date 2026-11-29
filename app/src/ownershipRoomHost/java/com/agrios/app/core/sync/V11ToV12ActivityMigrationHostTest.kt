package com.agrios.app.core.sync

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.database.Cursor
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import com.agrios.app.core.database.AppDatabase
import com.almworks.sqlite4java.SQLiteConnection
import com.almworks.sqlite4java.SQLiteConstants
import com.almworks.sqlite4java.SQLiteStatement
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.Paths
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.SQLiteMode
import org.robolectric.shadows.util.SQLiteLibraryLoader

/** Source only until separately approved. Does not call auth/queue/cache application APIs. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
class V11ToV12ActivityMigrationHostTest {
    @Test fun upgradesExistingV11PreservingEveryHistoricalValueAndReopens() {
        assumeTrue("V11_V12_MIGRATION_NOT_ENABLED", System.getenv("OWNERSHIP_V11_TO_V12_MIGRATION") ==
            "APPROVED_SYNTHETIC_V11_TO_V12_MIGRATION")
        val app: Application = RuntimeEnvironment.getApplication()
        require12(app.javaClass == Application::class.java)
        val cwd = Paths.get("").toRealPath()
        val module = dir12(if (cwd.fileName.toString() == "app") cwd else cwd.resolve("app"))
        val baseline = module.parent.resolve("docs/android-room-schema-baselines")
        val tables = schema12(pinned12(baseline.resolve("v11/com.agrios.app.core.database.AppDatabase/11.json"), V11_SCHEMA))
        val inputs = insertRows12(pinned12(baseline.resolve("v10/synthetic-fixture-recipe.md"), V10_RECIPE),
            pinned12(baseline.resolve("v11/activity-migration-cache-rows.json"), CACHE_RECIPE))
        checkRows12(tables, inputs)
        checkRows12(tables, V11ActivityMigrationExpected.rows)
        // Direct sqlite4java opens require explicit native initialization before case creation.
        try { SQLiteLibraryLoader.load() }
        catch (_: Exception) { error("V11_V12_SQLITE_INIT_FAILED") }
        catch (_: LinkageError) { error("V11_V12_SQLITE_INIT_FAILED") }
        val root = dir12(module.resolve("build")).resolve("ownership-room-db")
        require12(Paths.get(System.getProperty("ownership.room.root", "")).toAbsolutePath().normalize() == root)
        if (!Files.exists(root, NOFOLLOW_LINKS)) Files.createDirectory(root)
        dir12(root)
        val case = Files.createTempDirectory(root, "v11-to-v12-")
        val file = case.resolve(DB12)
        phase12("CONSTRUCT") {
            require12(inventory12(root, case).isEmpty())
            Files.createFile(file) // Atomic fresh claim; the engine cannot create a missing file.
            create11(file, tables, inputs)
        }
        val before = phase12("READONLY_VALIDATE") {
            readonly12(Readonly12.INVENTORY) { require12(file in inventory12(root, case)) }
            val read = SQLiteConnection(file.toFile())
            close12("READONLY_CLOSE", {
                read.dispose()
                require12(read.isDisposed && !read.isOpen)
            }) {
                readonly12(Readonly12.OPEN) { read.openReadonly() }
                readonly12(Readonly12.OPEN_CHECK) { require12(read.isReadOnly() && file.toRealPath() == file) }
                val query: Query12 = { sql -> read.cells12(sql) }
                readonly12(Readonly12.VERSION) { require12(query("PRAGMA user_version") == listOf(listOf(11L))) }
                readonly12(Readonly12.ROOM_IDENTITY) {
                    require12(query("SELECT id,identity_hash FROM room_master_table") == listOf(listOf(42L, V11_IDENTITY)))
                }
                validate11Shape(tables, query)
                readonly12(Readonly12.FOREIGN_KEY_INTEGRITY) { require12(query("PRAGMA foreign_key_check").isEmpty()) }
                val actual = snapshot12(tables, query, readOnlyDiagnostics = true)
                readonly12(Readonly12.SNAPSHOT_VALUES) {
                    val expected = expected12(tables)
                    // The original whole-snapshot assertion remains authoritative. Drill down
                    // only on a mismatch, without reporting either side's retained values.
                    if (actual != expected) diagnoseValues12(tables, actual, expected)
                    require12(actual == expected)
                }
                actual
            }
        }
        val upgradedShape = phase12("UPGRADE_PRESERVE") {
            inspect12(app, file, upgrade = true) { db -> verify12(db, tables, before) }
        }
        phase12("FRESH_PARITY") {
            val fresh = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
            close12("FRESH_CLOSE", { fresh.close(); require12(!fresh.isOpen) }) {
                val db = fresh.openHelper.writableDatabase
                require12(db.version == 12 && shape12(tables.map { it.name }.toSet() + INTENTS12, db::cells12) == upgradedShape)
            }
        }
        phase12("NORMAL_REOPEN") {
            inspect12(app, file, upgrade = false) { db -> require12(verify12(db, tables, before) == upgradedShape) }
        }
        // Success-only cleanup: validate the ENTIRE inventory before deleting its first entry.
        // Any earlier failure leaves the new case intact. Earlier cases are never enumerated.
        val cleanup = phase12("CLEANUP_INVENTORY") { inventory12(root, case) }
        try {
            cleanup.forEach { Files.delete(it) }
            Files.delete(case)
        } catch (_: Exception) { error("V11_V12_CLEANUP_INCOMPLETE") }
        require12(!Files.exists(case, NOFOLLOW_LINKS))
        println("V11_V12_ACTIVITY_MIGRATION_VERIFIED historical_tables=15 rows=17 values=191 empty_intent_tables=1 null_legacy_links=3 reopens=1 retained_case_files=0")
    }
}

private const val V11_SCHEMA = "03FFC003B041992B61E09569364BAFB66006FA63F1EDD5E774BF7CF7D268CC7B"
private const val V10_RECIPE = "A8A8E523CC34BE105B5F82E411A56A375A934CFD2313E51D7E92E1BCF4A6FEAA"
private const val CACHE_RECIPE = "22DBA2BFBB66C404E98307803C2874A701F8EE05565A52CB38DDAA01F61F99D7"
private const val V11_IDENTITY = "677741c8f0e66872bdb863a5ab1dca75"
private const val DB12 = "synthetic-v11.db"
private const val INTENTS12 = "queued_activity_intents"
private const val TABLE_TOKEN12 = "\${TABLE_NAME}"
private const val MASTER12 = "CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)"
private val OLD12 = setOf("auth_state", "geography_states", "geography_districts", "geography_blocks", "geography_villages",
    "crop_categories", "crops", "sync_queue", "farmers_local", "parcels_local", "cache_metadata", "soil_profiles_local")
private val CACHE12 = setOf("self_profile_cache_farmer", "self_profile_cache_parcel", "self_profile_cache_soil")
private typealias Cells12 = List<List<Any?>>
private typealias Query12 = (String) -> Cells12
private typealias Snapshot12 = Map<String, Cells12>
private typealias Rows12 = Map<String, List<Map<String, Any?>>>
private data class Field12(val name: String, val type: String, val required: Boolean, val default: String?)
private data class Index12(val name: String, val unique: Boolean, val columns: List<String>, val sql: String)
private data class Foreign12(val parent: String, val columns: List<String>, val referenced: List<String>)
private data class Table12(val name: String, val fields: List<Field12>, val keys: List<String>,
    val indexes: List<Index12>, val foreign: List<Foreign12>, val sql: String)

private fun require12(value: Boolean) { check(value) { "V11_V12_CHECK_FAILED" } }
private class Failure12(stage: String) : IllegalStateException("V11_V12_${stage}_FAILED_CASE_RETAINED")
private enum class Readonly12 {
    INVENTORY, OPEN, OPEN_CHECK, VERSION, ROOM_IDENTITY, SCHEMA_SHAPE,
    SCHEMA_SQL_READ, SCHEMA_SQL_MATCH, COLUMNS, FOREIGN_KEYS,
    INDEX_LIST_READ, INDEX_LIST_MATCH, INDEX_COLUMNS, FOREIGN_KEY_INTEGRITY,
    SNAPSHOT_READ, SNAPSHOT_VALUES, VALUE_ROWS, VALUE_WIDTH, VALUE_STORAGE_CLASS, VALUE_CONTENT
}
private inline fun <T> readonly12(check: Readonly12, table: String? = null, column: Int? = null, action: () -> T): T {
    // Labels derive only from a closed enum, pinned table names and bounded column
    // ordinals, never SQL results, identifiers read from SQLite, or exception text.
    require12(table == null || table in OLD12 + CACHE12)
    require12(column == null || (table != null && column in 0..154))
    val label = "READONLY_${check.name}" +
        (table?.let { "_${it.uppercase(java.util.Locale.ROOT)}" } ?: "") +
        (column?.let { "_COLUMN_$it" } ?: "")
    return phase12(label, action)
}
private inline fun <T> phase12(stage: String, action: () -> T): T = try { action() }
catch (e: Failure12) { throw e }
catch (e: Exception) {
    val safe = Failure12(stage)
    e.suppressed.filterIsInstance<Failure12>().forEach(safe::addSuppressed)
    throw safe
}
private inline fun <T> close12(stage: String, close: () -> Unit, action: () -> T): T {
    var primary: Throwable? = null
    try { return action() } catch (first: Throwable) { primary = first; throw first }
    finally {
        try { close() } catch (_: Exception) {
            val failure = Failure12(stage)
            val first = primary
            if (first == null) throw failure else first.addSuppressed(failure)
        }
    }
}
private fun dir12(path: Path): Path {
    require12(Files.isDirectory(path, NOFOLLOW_LINKS) && path.toRealPath() == path)
    return path
}
private fun inventory12(root: Path, case: Path): List<Path> {
    require12(dir12(case).parent == dir12(root))
    val names = setOf(DB12, "$DB12-journal", "$DB12-wal", "$DB12-shm", "$DB12.lck")
    return Files.newDirectoryStream(case).use { it.toList() }.onEach {
        require12(it.fileName.toString() in names && Files.isRegularFile(it, NOFOLLOW_LINKS) && it.toRealPath() == it)
    }
}
private fun hex12(value: ByteArray) = value.joinToString("") { "%02X".format(it.toInt() and 255) }
private fun pinned12(path: Path, hash: String): String {
    require12(Files.isRegularFile(path, NOFOLLOW_LINKS) && path.toRealPath() == path && Files.size(path) in 1L..131072L)
    val bytes = Files.newInputStream(path).use { it.readNBytes(131073) }
    require12(bytes.size <= 131072)
    // Only checkout CRLF is normalized; JSON escape sequences/embedded literal data are unchanged.
    val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString().replace("\r\n", "\n")
    require12('\r' !in text && hex12(MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))) == hash)
    return text
}
private fun quote12(name: String): String {
    require12(Regex("[a-z][a-z0-9_]*").matches(name))
    return "`$name`"
}
private fun JSONArray.items12() = (0 until length()).map { get(it) }
private fun JSONArray.strings12() = items12().map { (it as String).also { name -> quote12(name) } }

private fun schema12(text: String): List<Table12> {
    val artifact = JSONObject(text)
    val db = artifact.getJSONObject("database")
    require12(artifact.getInt("formatVersion") == 1 && db.getInt("version") == 11 &&
        db.getString("identityHash") == V11_IDENTITY && db.getJSONArray("views").length() == 0 &&
        db.getJSONArray("setupQueries").items12() == listOf(MASTER12,
            "INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, '$V11_IDENTITY')"))
    val tables = db.getJSONArray("entities").items12().map { raw ->
        val t = raw as JSONObject
        val name = t.getString("tableName").also { quote12(it) }
        require12(name in OLD12 + CACHE12)
        val fields = t.getJSONArray("fields").items12().map { rawField ->
            val f = rawField as JSONObject
            val column = f.getString("columnName").also { quote12(it) }
            val affinity = f.getString("affinity")
            val default = if (f.has("defaultValue")) f.getString("defaultValue") else null
            require12(affinity in setOf("TEXT", "INTEGER", "REAL") && default ==
                if ((name == "auth_state" && column == "reauth_required") ||
                    (name == "sync_queue" && column == "dispatch_reserved")) "0" else null)
            Field12(column, affinity, f.getBoolean("notNull"), default)
        }
        val primary = t.getJSONObject("primaryKey")
        val keys = primary.getJSONArray("columnNames").strings12()
        require12(!primary.getBoolean("autoGenerate") && keys.isNotEmpty() && keys.distinct().size == keys.size &&
            fields.map { it.name }.distinct().size == fields.size && keys.all { k -> fields.any { it.name == k && it.required } })
        val foreign = t.getJSONArray("foreignKeys").items12().map { rawForeign ->
            val f = rawForeign as JSONObject
            val parent = f.getString("table").also { quote12(it) }
            val columns = f.getJSONArray("columns").strings12()
            val referenced = f.getJSONArray("referencedColumns").strings12()
            require12(parent in CACHE12 && columns.isNotEmpty() && columns.size == referenced.size &&
                columns.all { c -> fields.any { it.name == c } } &&
                f.getString("onDelete") == "NO ACTION" && f.getString("onUpdate") == "NO ACTION")
            Foreign12(parent, columns, referenced)
        }
        val columns = fields.joinToString { "${quote12(it.name)} ${it.type}" + (if (it.required) " NOT NULL" else "") +
            (it.default?.let { d -> " DEFAULT $d" } ?: "") }
        val refs = foreign.joinToString("") { f -> ", FOREIGN KEY(${f.columns.joinToString(transform = ::quote12)}) " +
            "REFERENCES ${quote12(f.parent)}(${f.referenced.joinToString(transform = ::quote12)}) ON UPDATE NO ACTION ON DELETE NO ACTION " }
        val ddl = "CREATE TABLE IF NOT EXISTS `$TABLE_TOKEN12` ($columns, PRIMARY KEY(${keys.joinToString(transform = ::quote12)})$refs)"
        require12(ddl == t.getString("createSql"))
        val indexes = t.getJSONArray("indices").items12().map { rawIndex ->
            val ix = rawIndex as JSONObject
            val ixName = ix.getString("name").also { quote12(it) }
            val ixColumns = ix.getJSONArray("columnNames").strings12()
            val unique = ix.getBoolean("unique")
            require12(ixColumns.isNotEmpty() && ixColumns.all { c -> fields.any { it.name == c } } && ix.getJSONArray("orders").length() == 0)
            val sql = "CREATE ${if (unique) "UNIQUE " else ""}INDEX IF NOT EXISTS ${quote12(ixName)} ON `$TABLE_TOKEN12` (${ixColumns.joinToString(transform = ::quote12)})"
            require12(sql == ix.getString("createSql"))
            Index12(ixName, unique, ixColumns, sql.replace(TABLE_TOKEN12, name))
        }
        Table12(name, fields, keys, indexes, foreign, ddl.replace(TABLE_TOKEN12, name))
    }
    require12(tables.size == 15 && tables.map { it.name }.toSet() == OLD12 + CACHE12 &&
        tables.sumOf { it.fields.size } == 155 && tables.sumOf { it.foreign.size } == 2 &&
        tables.flatMap { it.indexes }.let { it.size == 22 && it.map { ix -> ix.name }.distinct().size == 22 })
    return tables
}

private fun literal12(text: String): Any? = when {
    text == "NULL" -> null
    text.startsWith('"') -> JSONTokener(text).nextValue() as String
    Regex("-?[0-9]+").matches(text) -> text.toLong()
    Regex("-?[0-9]+\\.[0-9]+").matches(text) -> text.toDouble()
    else -> error("V11_V12_LITERAL_REJECTED")
}
private fun insertRows12(oldRecipe: String, cacheRecipe: String): Rows12 {
    val result = linkedMapOf<String, List<Map<String, Any?>>>()
    val rows = oldRecipe.lineSequence().filter { it.startsWith("| ") }.map {
        it.trim().removePrefix("|").removeSuffix("|").split('|').map(String::trim)
    }.toList()
    for ((name, source) in rows.filter { it.size == 2 && it.first() in OLD12 }) {
        val pairs = source.removeSuffix(".").split("; ").map { it.split('=', limit = 2) }
        require12(name !in result && pairs.all { it.size == 2 } && pairs.map { it[0] }.distinct().size == pairs.size)
        result[name] = listOf(pairs.associate { it[0] to literal12(it[1]) })
    }
    val headers = rows.single { it.first() == "event_id" }
    val common = Regex("""All three queue rows have entity_type=(.*), entity_id=(.*),\s+operation=(.*), max_retries=([0-9]+) and priority=(.*)\.""")
        .find(oldRecipe)?.groupValues ?: error("V11_V12_QUEUE_COMMON_MISSING")
    result["sync_queue"] = rows.filter { it.first().startsWith("\"fixture-") }.map { values ->
        require12(values.size == headers.size)
        headers.zip(values.map(::literal12)).toMap() + listOf("entity_type", "entity_id", "operation", "max_retries", "priority")
            .zip(common.drop(1).map(::literal12)).toMap()
    }
    val cache = JSONObject(cacheRecipe)
    require12(cache.keys().asSequence().toSet() == CACHE12)
    for (name in CACHE12) result[name] = cache.getJSONArray(name).items12().map { raw ->
        val row = raw as JSONObject
        row.keys().asSequence().associateWith { key ->
            when (val value = row.get(key)) {
                JSONObject.NULL -> null
                is String -> value
                is Number -> value.toDouble().also { require12(it.isFinite()) }
                else -> error("V11_V12_CACHE_LITERAL_REJECTED")
            }
        }
    }
    return result
}
private fun checkRows12(tables: List<Table12>, rows: Rows12) {
    require12(rows.keys == OLD12 + CACHE12 && rows.values.sumOf { it.size } == 17 &&
        tables.sumOf { it.fields.size * rows.getValue(it.name).size } == 191)
    for (t in tables) {
        val records = rows.getValue(t.name)
        require12(records.size == if (t.name == "sync_queue") 3 else 1)
        require12(records.map { r -> t.keys.map { r.getValue(it) } }.distinct().size == records.size)
        for (r in records) {
            require12(r.keys.all { k -> t.fields.any { it.name == k } })
            for (f in t.fields) require12(when (val value = r[f.name]) {
                null -> !f.required
                is String -> f.type == "TEXT"
                is Long -> f.type == "INTEGER"
                is Double -> f.type == "REAL" && value.isFinite()
                else -> false
            })
        }
    }
}
private fun <T> SQLiteConnection.statement12(sql: String, read: (SQLiteStatement) -> T): T {
    val q = prepare(sql)
    return close12("STATEMENT_CLOSE", { q.dispose() }) { read(q) }
}
private fun create11(file: Path, tables: List<Table12>, rows: Rows12) {
    require12(file in inventory12(file.parent.parent, file.parent))
    val db = SQLiteConnection(file.toFile())
    close12("CREATE_CLOSE", { db.dispose(); require12(db.isDisposed && !db.isOpen) }) {
        db.open(false)
        require12(db.isOpen && !db.isReadOnly())
        db.exec("PRAGMA foreign_keys=ON")
        db.exec("BEGIN IMMEDIATE")
        for (t in tables) {
            db.exec(t.sql)
            t.indexes.forEach { db.exec(it.sql) }
        }
        for (t in tables) for (row in rows.getValue(t.name)) {
            val columns = t.fields.joinToString { quote12(it.name) }
            val placeholders = t.fields.joinToString { if (it.type == "TEXT") "CAST(? AS TEXT)" else "?" }
            db.statement12("INSERT INTO ${quote12(t.name)} ($columns) VALUES ($placeholders)") { q ->
                t.fields.forEachIndexed { j, f -> when (val value = row[f.name]) {
                    null -> q.bindNull(j + 1)
                    is String -> q.bind(j + 1, value.toByteArray(Charsets.UTF_8))
                    is Long -> q.bind(j + 1, value)
                    is Double -> q.bind(j + 1, value)
                    else -> error("V11_V12_BIND_REJECTED")
                } }
                require12(!q.step())
            }
        }
        db.exec(MASTER12)
        db.statement12("INSERT INTO room_master_table(id,identity_hash) VALUES (?,?)") { q ->
            q.bind(1, 42L); q.bind(2, V11_IDENTITY); require12(!q.step())
        }
        db.exec("PRAGMA user_version=11")
        db.exec("COMMIT")
    }
}
private fun SQLiteConnection.cells12(sql: String): Cells12 = statement12(sql) { q ->
    buildList {
        while (q.step()) add(List(q.columnCount()) { j -> when (q.columnType(j)) {
            SQLiteConstants.SQLITE_NULL -> null
            SQLiteConstants.SQLITE_INTEGER -> q.columnLong(j)
            SQLiteConstants.SQLITE_FLOAT -> q.columnDouble(j).toRawBits()
            SQLiteConstants.SQLITE_TEXT -> q.columnString(j)
            else -> error("V11_V12_UNEXPECTED_STORAGE")
        } })
    }
}
private fun SupportSQLiteDatabase.cells12(sql: String): Cells12 = query(sql).use { q ->
    buildList {
        while (q.moveToNext()) add(List(q.columnCount) { j -> when (q.getType(j)) {
            Cursor.FIELD_TYPE_NULL -> null
            Cursor.FIELD_TYPE_INTEGER -> q.getLong(j)
            Cursor.FIELD_TYPE_FLOAT -> q.getDouble(j).toRawBits()
            Cursor.FIELD_TYPE_STRING -> q.getString(j)
            else -> error("V11_V12_UNEXPECTED_STORAGE")
        } })
    }
}
private fun snapshot12(tables: List<Table12>, query: Query12, readOnlyDiagnostics: Boolean = false): Snapshot12 = tables.associate { t ->
    val columns = t.fields.joinToString { f ->
        val c = quote12(f.name)
        "typeof($c),CASE WHEN typeof($c)='text' THEN hex(CAST($c AS BLOB)) ELSE $c END"
    }
    val sql = "SELECT $columns FROM ${quote12(t.name)} ORDER BY ${t.keys.joinToString { quote12(it) + " COLLATE BINARY" }}"
    t.name to if (readOnlyDiagnostics) readonly12(Readonly12.SNAPSHOT_READ, t.name) { query(sql) } else query(sql)
}
private fun expected12(tables: List<Table12>): Snapshot12 = tables.associate { t ->
    val rows = V11ActivityMigrationExpected.rows.getValue(t.name).sortedBy { row -> t.keys.joinToString("|") { row.getValue(it).toString() } }
    t.name to rows.map { row -> t.fields.flatMap { f -> when (val v = row[f.name]) {
        null -> listOf("null", null)
        is String -> listOf("text", hex12(v.toByteArray(Charsets.UTF_8)))
        is Long -> listOf("integer", v)
        is Double -> listOf("real", v.toRawBits())
        else -> error("V11_V12_EXPECTATION_TYPE")
    } } }
}

private fun diagnoseValues12(tables: List<Table12>, actual: Snapshot12, expected: Snapshot12) {
    for (t in tables) {
        val a = actual[t.name]
        val e = expected[t.name]
        readonly12(Readonly12.VALUE_ROWS, t.name) { require12(a != null && e != null && a.size == e.size) }
        val expectedRows = checkNotNull(e)
        val actualRows = checkNotNull(a)
        for (row in expectedRows.indices) {
            val values = actualRows[row]
            val retained = expectedRows[row]
            readonly12(Readonly12.VALUE_WIDTH, t.name) {
                require12(values.size == retained.size && values.size == t.fields.size * 2)
            }
            for (column in t.fields.indices) {
                readonly12(Readonly12.VALUE_STORAGE_CLASS, t.name, column) {
                    require12(values[column * 2] == retained[column * 2])
                }
                readonly12(Readonly12.VALUE_CONTENT, t.name, column) {
                    require12(values[column * 2 + 1] == retained[column * 2 + 1])
                }
            }
        }
    }
}

private fun validate11Shape(tables: List<Table12>, query: Query12) {
    val names = tables.map { it.name }.toSet()
    readonly12(Readonly12.SCHEMA_SHAPE) { shape12(names, query) } // Complete inventory; no triggers or views.
    val expectedObjects = mutableMapOf<String, Pair<String, String?>>("room_master_table" to ("table" to MASTER12.replaceFirst(" IF NOT EXISTS", "")))
    for (t in tables) {
        expectedObjects[t.name] = "table" to t.sql.replaceFirst(" IF NOT EXISTS", "")
        t.indexes.forEach { expectedObjects[it.name] = "index" to it.sql.replaceFirst(" IF NOT EXISTS", "") }
        if (t.keys.size != 1 || t.fields.single { it.name == t.keys.single() }.type != "INTEGER") {
            expectedObjects["sqlite_autoindex_${t.name}_1"] = "index" to null
        }
    }
    val actualObjects = readonly12(Readonly12.SCHEMA_SQL_READ) { query("SELECT name,type,sql FROM sqlite_master") }.filterNot { row ->
        if (row[0] == "android_metadata") {
            readonly12(Readonly12.SCHEMA_SQL_MATCH) {
                require12(row == listOf("android_metadata", "table", "CREATE TABLE android_metadata (locale TEXT)"))
            }
            true
        } else false
    }
    readonly12(Readonly12.SCHEMA_SQL_MATCH) {
        val byName = actualObjects.associate { row ->
            (row[0] as String) to ((row[1] as String) to (row[2] as String?))
        }
        if (actualObjects.size != expectedObjects.size || byName != expectedObjects) {
            for (t in tables) readonly12(Readonly12.SCHEMA_SQL_MATCH, t.name) {
                val objectNames = listOf(t.name) + t.indexes.map { it.name } +
                    listOf("sqlite_autoindex_${t.name}_1").filter { it in expectedObjects }
                require12(objectNames.all { byName[it] == expectedObjects[it] })
            }
        }
        require12(actualObjects.size == expectedObjects.size && byName == expectedObjects)
    }
    for (t in tables) {
        readonly12(Readonly12.COLUMNS, t.name) {
            val columns = query("PRAGMA table_info(${quote12(t.name)})")
            require12(columns == t.fields.mapIndexed { j, f -> listOf(j.toLong(), f.name, f.type,
                if (f.required) 1L else 0L, f.default, (t.keys.indexOf(f.name) + 1).toLong()) })
        }
        readonly12(Readonly12.FOREIGN_KEYS, t.name) {
            val foreign = query("PRAGMA foreign_key_list(${quote12(t.name)})")
            require12(foreign == t.foreign.flatMapIndexed { j, f -> f.columns.mapIndexed { k, c ->
                listOf(j.toLong(), k.toLong(), f.parent, c, f.referenced[k], "NO ACTION", "NO ACTION", "NONE")
            } })
        }
        val indexes = readonly12(Readonly12.INDEX_LIST_READ, t.name) {
            legacyIndexList12(t.name, query)
        }
        val expected = t.indexes.map { listOf(it.name, if (it.unique) 1L else 0L) } +
            if (t.keys.size == 1 && t.fields.single { it.name == t.keys.single() }.type == "INTEGER") emptyList()
            else listOf(listOf("sqlite_autoindex_${t.name}_1", 1L))
        readonly12(Readonly12.INDEX_LIST_MATCH, t.name) {
            require12(indexes == expected.sortedBy { it[0] as String })
        }
        for ((ixName, keys) in t.indexes.map { it.name to it.columns } +
            (if (expected.any { it[0] == "sqlite_autoindex_${t.name}_1" }) listOf("sqlite_autoindex_${t.name}_1" to t.keys) else emptyList())) {
            readonly12(Readonly12.INDEX_COLUMNS, t.name) {
                require12(query("PRAGMA index_info(${quote12(ixName)})") == keys.mapIndexed { j, c ->
                    listOf(j.toLong(), t.fields.indexOfFirst { it.name == c }.toLong(), c)
                })
            }
        }
    }
}
/**
 * Closed compatibility profile for the cached Robolectric Windows SQLite 3.8.7.
 * Do not silently truncate modern/unknown PRAGMA layouts or invent absent fields.
 */
private fun legacyIndexList12(table: String, query: Query12): Cells12 {
    quote12(table)
    require12(query("SELECT sqlite_version()") == listOf(listOf("3.8.7")))
    val rows = query("PRAGMA index_list(${quote12(table)})")
    require12(rows.all { row ->
        row.size == 3 && row[0] is Long && (row[0] as Long) >= 0L &&
            row[1] is String && row[2] in listOf(0L, 1L)
    })
    require12(rows.map { it[0] }.distinct().size == rows.size &&
        rows.map { it[1] }.distinct().size == rows.size)
    for (row in rows) {
        val name = row[1] as String
        quote12(name)
        val columns = query("PRAGMA index_info(${quote12(name)})")
        require12(columns.isNotEmpty() && columns.withIndex().all { (j, c) ->
            c.size == 3 && c[0] == j.toLong() && c[1] is Long &&
                (c[1] as Long) >= 0L && c[2] is String
        })
        val names = columns.map { (it[2] as String).also { column -> quote12(column) } }
        val ddl = query("SELECT sql FROM sqlite_master WHERE type='index' AND name='$name' AND tbl_name='$table'")
        require12(ddl.size == 1 && ddl[0].size == 1)
        val sql = ddl.single().single()
        if (sql == null) {
            require12(name == "sqlite_autoindex_${table}_1" && row[2] == 1L)
        } else {
            require12(sql is String && !name.startsWith("sqlite_"))
            val normalized = (sql as String).replace("`", "")
                .replaceFirst(" IF NOT EXISTS", "").replace(Regex("\\s+"), "")
            val expected = "CREATE ${if (row[2] == 1L) "UNIQUE " else ""}INDEX $name ON $table (${names.joinToString()})"
                .replace(Regex("\\s+"), "")
            // Exact closed DDL rejects partial indexes, expressions, collations,
            // extra clauses and unexpected ordering rather than hiding them.
            require12(normalized == expected)
        }
    }
    return rows.map { it.drop(1) }.sortedBy { it[0] as String }
}
private fun shape12(names: Set<String>, query: Query12): Snapshot12 {
    val objects = query("SELECT type,name,tbl_name FROM sqlite_master ORDER BY type,name")
        .filterNot { it == listOf("table", "android_metadata", "android_metadata") }
    require12(objects.filter { it[0] == "table" }.map { it[1] }.toSet() == names + "room_master_table" &&
        objects.all { it[0] == "table" || it[0] == "index" })
    return buildMap {
        put("objects", objects)
        put("identity", query("SELECT id,identity_hash FROM room_master_table"))
        for (name in names) {
            put("columns:$name", query("PRAGMA table_info(${quote12(name)})"))
            put("foreign:$name", query("PRAGMA foreign_key_list(${quote12(name)})"))
            val indexes = legacyIndexList12(name, query)
            put("indexes:$name", indexes)
            for (ix in indexes) {
                put("index:${ix[0]}", query("PRAGMA index_xinfo(${quote12(ix[0] as String)})"))
                put("index_info:${ix[0]}", query("PRAGMA index_info(${quote12(ix[0] as String)})"))
            }
        }
    }
}
private fun verify12(db: SupportSQLiteDatabase, tables: List<Table12>, before: Snapshot12): Snapshot12 {
    require12(db.version == 12 && snapshot12(tables, db::cells12) == before && before == expected12(tables))
    require12(db.cells12("PRAGMA foreign_key_check").isEmpty())
    require12(db.cells12("SELECT COUNT(*) FROM queued_activity_intents") == listOf(listOf(0L)))
    require12(db.cells12("SELECT COUNT(*),COUNT(activity_intent_id) FROM sync_queue") == listOf(listOf(3L, 0L)))
    val identity = db.cells12("SELECT id,identity_hash FROM room_master_table")
    require12(identity.size == 1 && identity[0][0] == 42L && identity[0][1] is String && identity[0][1] != V11_IDENTITY)
    return shape12(tables.map { it.name }.toSet() + INTENTS12, db::cells12)
}
private fun <T> inspect12(app: Application, file: Path, upgrade: Boolean, inspect: (SupportSQLiteDatabase) -> T): T {
    fun existing() = require12(file in inventory12(file.parent.parent, file.parent))
    existing()
    val context = object : ContextWrapper(app) {
        override fun getApplicationContext(): Context = this
        override fun getCacheDir() = dir12(file.parent).toFile()
        override fun getDatabasePath(name: String): java.io.File { require12(name == DB12); existing(); return file.toFile() }
        override fun deleteDatabase(name: String): Boolean = error("V11_V12_DELETE_FORBIDDEN")
    }
    var failed = false
    var migrated = false
    fun callback(action: () -> Unit) {
        require12(!failed)
        try { action() } catch (e: Exception) { failed = true; throw e }
    }
    val room = Room.databaseBuilder(context, AppDatabase::class.java, DB12)
        .addMigrations(AppDatabase.MIGRATION_11_12)
        .openHelperFactory { config ->
            val delegate = config.callback
            require12(config.name == DB12 && delegate.version == 12)
            val guard = object : SupportSQLiteOpenHelper.Callback(12) {
                override fun onConfigure(db: SupportSQLiteDatabase) = callback {
                    val expectedVersion = if (upgrade && !migrated) 11 else 12
                    require12(Paths.get(checkNotNull(db.path)).toRealPath() == file && db.version == expectedVersion)
                    delegate.onConfigure(db)
                }
                override fun onCreate(db: SupportSQLiteDatabase) = callback { error("V11_V12_CREATE_FORBIDDEN") }
                override fun onCorruption(db: SupportSQLiteDatabase) = callback { error("V11_V12_CORRUPTION_FORBIDDEN") }
                override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = callback { error("V11_V12_DOWNGRADE_FORBIDDEN") }
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = callback {
                    require12(upgrade && !migrated && oldVersion == 11 && newVersion == 12 && db.inTransaction())
                    delegate.onUpgrade(db, oldVersion, newVersion) // Generated Room validation must complete.
                    migrated = true
                }
                override fun onOpen(db: SupportSQLiteDatabase) = callback { require12(migrated == upgrade); delegate.onOpen(db) }
            }
            FrameworkSQLiteOpenHelperFactory().create(SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(DB12).callback(guard).noBackupDirectory(false).allowDataLossOnRecovery(false).build())
        }.build()
    return close12("ROOM_CLOSE", { room.close(); require12(!room.isOpen) }) {
        val db = room.openHelper.writableDatabase
        require12(!failed && migrated == upgrade && db.version == 12)
        inspect(db)
    }
}
