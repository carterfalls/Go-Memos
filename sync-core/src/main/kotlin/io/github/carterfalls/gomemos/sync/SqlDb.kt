package io.github.carterfalls.gomemos.sync

/**
 * Minimal SQLite access the replica needs. The JVM tests use JDBC; the Android
 * app supplies an adapter over android.database.sqlite with the same SQL.
 */
interface SqlDb {
    fun exec(sql: String, vararg args: Any?)
    fun <T> query(sql: String, vararg args: Any?, row: (Row) -> T): List<T>
    /** Runs [block] atomically; nested calls join the outer transaction. */
    fun <T> transaction(block: () -> T): T
}

interface Row {
    fun string(column: String): String?
    fun long(column: String): Long?
}

fun Row.str(column: String): String = string(column) ?: ""
fun Row.bool(column: String): Boolean = (long(column) ?: 0L) != 0L
