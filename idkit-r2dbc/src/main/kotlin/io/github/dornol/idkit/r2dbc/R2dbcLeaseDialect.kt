package io.github.dornol.idkit.r2dbc

import io.r2dbc.spi.R2dbcException

/**
 * SQL that differs between the databases [R2dbcWorkerIdLeaseStore] supports.
 *
 * The lease table has the same columns as the one `idkit-jdbc` uses, so an application can move
 * between the JDBC and R2DBC stores without a migration.
 *
 * @since 4.0.0
 */
enum class R2dbcLeaseDialect {
    /** PostgreSQL with `org.postgresql:r2dbc-postgresql` (`$1` bind markers). */
    POSTGRESQL {
        override fun createTableSql(table: String) = """
            CREATE TABLE IF NOT EXISTS $table (
              datacenter_id INTEGER NOT NULL,
              worker_id INTEGER NOT NULL,
              owner_token VARCHAR(512),
              lease_until BIGINT,
              fencing_token BIGINT NOT NULL DEFAULT 0,
              PRIMARY KEY (datacenter_id, worker_id)
            )
        """.trimIndent()

        override fun addFencingTokenSql(table: String) =
            "ALTER TABLE $table ADD COLUMN IF NOT EXISTS fencing_token BIGINT NOT NULL DEFAULT 0"

        override fun insertIfAbsentSql(table: String) =
            "INSERT INTO $table (datacenter_id, worker_id) VALUES (?, ?) ON CONFLICT DO NOTHING"

        override fun bindMarker(index: Int) = "$${index + 1}"

        override val addFencingTokenIsIdempotent get() = true
    },

    /** MySQL with `io.asyncer:r2dbc-mysql` (`?` bind markers). */
    MYSQL {
        override fun createTableSql(table: String) = mySqlCreateTableSql(table)
        override fun addFencingTokenSql(table: String) = mySqlAddFencingTokenSql(table)
        override fun isDuplicateFencingColumn(failure: R2dbcException) = failure.errorCode == MYSQL_DUPLICATE_COLUMN
        override fun insertIfAbsentSql(table: String) = mySqlInsertIfAbsentSql(table)
        override fun bindMarker(index: Int) = "?"
    },

    /** MariaDB with `org.mariadb:r2dbc-mariadb` (`?` bind markers). */
    MARIADB {
        override fun createTableSql(table: String) = mySqlCreateTableSql(table)
        override fun addFencingTokenSql(table: String) = mySqlAddFencingTokenSql(table)
        override fun isDuplicateFencingColumn(failure: R2dbcException) = failure.errorCode == MYSQL_DUPLICATE_COLUMN
        override fun insertIfAbsentSql(table: String) = mySqlInsertIfAbsentSql(table)
        override fun bindMarker(index: Int) = "?"
    },
    ;

    internal abstract fun createTableSql(table: String): String

    /** DDL that adds the fencing column to a table created by an older idkit version. */
    internal abstract fun addFencingTokenSql(table: String): String

    /**
     * `true` when [addFencingTokenSql] succeeds on a table that already has the column, so a
     * migration script may include it. MySQL and MariaDB have no `ADD COLUMN IF NOT EXISTS`.
     */
    internal open val addFencingTokenIsIdempotent: Boolean get() = false

    internal open fun isDuplicateFencingColumn(failure: R2dbcException): Boolean = false

    /** Inserts one worker row when absent; binds `datacenter_id`, `worker_id` (as `?`). */
    internal abstract fun insertIfAbsentSql(table: String): String

    /** Driver bind marker for the zero-based parameter [index]. */
    internal abstract fun bindMarker(index: Int): String

    internal val lockSuffix: String get() = "FOR UPDATE"

    /** Replaces each `?` in [sql] with this driver's bind marker, in order. */
    internal fun render(sql: String): String {
        if (bindMarker(0) == "?") return sql
        var index = 0
        return buildString(sql.length + 8) {
            for (char in sql) if (char == '?') append(bindMarker(index++)) else append(char)
        }
    }
}

private const val MYSQL_DUPLICATE_COLUMN = 1060

private fun mySqlCreateTableSql(table: String) = """
    CREATE TABLE IF NOT EXISTS $table (
      datacenter_id INT NOT NULL,
      worker_id INT NOT NULL,
      owner_token VARCHAR(512) NULL,
      lease_until BIGINT NULL,
      fencing_token BIGINT NOT NULL DEFAULT 0,
      PRIMARY KEY (datacenter_id, worker_id)
    ) ENGINE=InnoDB
""".trimIndent()

private fun mySqlAddFencingTokenSql(table: String) =
    "ALTER TABLE $table ADD COLUMN fencing_token BIGINT NOT NULL DEFAULT 0"

private fun mySqlInsertIfAbsentSql(table: String) =
    "INSERT IGNORE INTO $table (datacenter_id, worker_id) VALUES (?, ?)"
