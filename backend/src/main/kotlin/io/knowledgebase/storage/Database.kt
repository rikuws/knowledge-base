package io.knowledgebase.storage

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import java.sql.Connection
import javax.sql.DataSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.flywaydb.core.Flyway

data class DatabaseSettings(
    val jdbcUrl: String,
    val username: String,
    val password: String,
    val maximumPoolSize: Int = 10,
) {
    init {
        require(jdbcUrl.startsWith("jdbc:postgresql://")) { "A PostgreSQL JDBC URL is required" }
        require(username.isNotBlank()) { "Database username is required" }
        require(maximumPoolSize in 1..100) { "Database pool size must be between 1 and 100" }
    }
}

class Database(
    settings: DatabaseSettings,
) : AutoCloseable {
    val dataSource: HikariDataSource = HikariDataSource(
        HikariConfig().apply {
            jdbcUrl = settings.jdbcUrl
            username = settings.username
            password = settings.password
            maximumPoolSize = settings.maximumPoolSize
            minimumIdle = 1
            poolName = "knowledge-postgres"
            isAutoCommit = true
            validate()
        },
    )

    fun migrate() {
        Flyway.configure()
            .dataSource(dataSource)
            .locations("classpath:db/migration")
            .validateMigrationNaming(true)
            .load()
            .migrate()
    }

    override fun close() = dataSource.close()
}

internal suspend fun <T> DataSource.withConnection(block: (Connection) -> T): T =
    withContext(Dispatchers.IO) {
        connection.use(block)
    }

internal fun <T> Connection.transaction(block: Connection.() -> T): T {
    val previousAutoCommit = autoCommit
    autoCommit = false
    return try {
        val result = block()
        commit()
        result
    } catch (failure: Throwable) {
        rollback()
        throw failure
    } finally {
        autoCommit = previousAutoCommit
    }
}

