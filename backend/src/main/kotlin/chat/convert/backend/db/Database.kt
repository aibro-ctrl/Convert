package chat.convert.backend.db

import chat.convert.backend.AppConfig
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.flywaydb.core.Flyway
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Timestamp
import java.sql.Types
import java.time.Instant
import java.util.UUID

val appJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}

/**
 * Thin JDBC facade. All multi-statement operations run inside [tx]; PostgreSQL is the
 * single source of truth and transaction boundaries are explicit in repositories.
 */
class Db(private val dataSource: HikariDataSource) : AutoCloseable {
    fun <T> tx(block: (Connection) -> T): T = dataSource.connection.use { connection ->
        val previous = connection.autoCommit
        connection.autoCommit = false
        try {
            val result = block(connection)
            connection.commit()
            result
        } catch (error: Throwable) {
            runCatching { connection.rollback() }
            throw error
        } finally {
            connection.autoCommit = previous
        }
    }

    fun <T> readOnly(block: (Connection) -> T): T = dataSource.connection.use(block)

    /** Opens a pooled connection that the caller keeps until closing it (used for LISTEN). */
    fun openConnection(): Connection = dataSource.connection

    override fun close() = dataSource.close()

    companion object {
        fun connect(config: AppConfig, migrate: Boolean = config.migrateOnStart): Db {
            val hikari = HikariConfig().apply {
                jdbcUrl = config.databaseUrl
                username = config.databaseUser
                password = config.databasePassword
                maximumPoolSize = 16
                minimumIdle = 2
                connectionTimeout = 10_000
                validationTimeout = 3_000
                poolName = "convert-db"
            }
            val ds = HikariDataSource(hikari)
            if (migrate) {
                Flyway.configure()
                    .dataSource(ds)
                    .locations("classpath:")
                    .table("convert_schema_history")
                    .baselineOnMigrate(false)
                    .validateOnMigrate(true)
                    .load()
                    .migrate()
            }
            return Db(ds)
        }
    }
}

private fun PreparedStatement.bindValues(args: Array<out Any?>) {
    args.forEachIndexed { index, value ->
        val i = index + 1
        when (value) {
            null -> setNull(i, Types.NULL)
            is UUID -> setObject(i, value)
            is Instant -> setTimestamp(i, Timestamp.from(value))
            is Boolean -> setBoolean(i, value)
            is Int -> setInt(i, value)
            is Long -> setLong(i, value)
            is JsonElement -> setObject(i, value.toString(), Types.OTHER)
            is String -> setString(i, value)
            else -> setObject(i, value)
        }
    }
}

fun Connection.exec(sql: String, vararg args: Any?): Int =
    prepareStatement(sql).use { statement ->
        statement.bindValues(args)
        statement.executeUpdate()
    }

fun <T> Connection.query(sql: String, vararg args: Any?, map: (ResultSet) -> T): List<T> =
    prepareStatement(sql).use { statement ->
        statement.bindValues(args)
        statement.executeQuery().use { rs ->
            val result = ArrayList<T>()
            while (rs.next()) result.add(map(rs))
            result
        }
    }

fun <T> Connection.queryOne(sql: String, vararg args: Any?, map: (ResultSet) -> T): T? =
    query(sql, *args, map = map).firstOrNull()

fun ResultSet.uuid(column: String): UUID = getObject(column) as UUID
fun ResultSet.uuidOrNull(column: String): UUID? = getObject(column) as? UUID
fun ResultSet.instant(column: String): Instant = getTimestamp(column).toInstant()
fun ResultSet.instantOrNull(column: String): Instant? = getTimestamp(column)?.toInstant()
fun ResultSet.strOrNull(column: String): String? = getString(column)
