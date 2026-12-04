package io.github.dornol.idkit.r2dbc

import io.r2dbc.spi.R2dbcException

/**
 * SQL that differs between the databases the R2DBC lease store and fencing components support.
 *
 * The lease and fencing tables have the same columns as the ones `idkit-jdbc` uses, so an
 * application can move between the JDBC and R2DBC implementations without a migration.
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

        override val addFencingTokenIsIdempotent get() = true

        override fun insertIfAbsentSql(table: String) =
            "INSERT INTO $table (datacenter_id, worker_id) VALUES (?, ?) ON CONFLICT DO NOTHING"

        override fun createFencingTableSql(table: String) =
            "CREATE TABLE IF NOT EXISTS $table (resource_key VARCHAR(512) PRIMARY KEY, fencing_token BIGINT NOT NULL)"

        override fun advanceFencingTokenSql(table: String) =
            "INSERT INTO $table (resource_key, fencing_token) VALUES (?, ?) " +
                "ON CONFLICT (resource_key) DO UPDATE SET fencing_token = EXCLUDED.fencing_token " +
                "WHERE $table.fencing_token < EXCLUDED.fencing_token"

        override fun bindMarker(index: Int) = "$${index + 1}"
    },

    /** MySQL with `io.asyncer:r2dbc-mysql` (`?` bind markers). */
    MYSQL {
        override fun createTableSql(table: String) = mySqlCreateTableSql(table)
        override fun addFencingTokenSql(table: String) = mySqlAddFencingTokenSql(table)
        override fun isDuplicateFencingColumn(failure: R2dbcException) = failure.errorCode == MYSQL_DUPLICATE_COLUMN
        override fun insertIfAbsentSql(table: String) = mySqlInsertIfAbsentSql(table)
        override fun createFencingTableSql(table: String) = mySqlCreateFencingTableSql(table)
        override fun advanceFencingTokenSql(table: String) = null
        override fun bindMarker(index: Int) = "?"
    },

    /** MariaDB with `org.mariadb:r2dbc-mariadb` (`?` bind markers). */
    MARIADB {
        override fun createTableSql(table: String) = mySqlCreateTableSql(table)
        override fun addFencingTokenSql(table: String) = mySqlAddFencingTokenSql(table)
        override fun isDuplicateFencingColumn(failure: R2dbcException) = failure.errorCode == MYSQL_DUPLICATE_COLUMN
        override fun insertIfAbsentSql(table: String) = mySqlInsertIfAbsentSql(table)
        override fun createFencingTableSql(table: String) = mySqlCreateFencingTableSql(table)
        override fun advanceFencingTokenSql(table: String) = null
        override fun bindMarker(index: Int) = "?"
    },

    /** Microsoft SQL Server with `io.r2dbc:r2dbc-mssql` (`@P0` bind markers). */
    MSSQL {
        override fun createTableSql(table: String) = """
            IF OBJECT_ID(N'$table', N'U') IS NULL
            BEGIN
              CREATE TABLE $table (
                datacenter_id INT NOT NULL,
                worker_id INT NOT NULL,
                owner_token VARCHAR(512) NULL,
                lease_until BIGINT NULL,
                fencing_token BIGINT NOT NULL DEFAULT 0,
                CONSTRAINT PK_$table PRIMARY KEY (datacenter_id, worker_id)
              )
            END
        """.trimIndent()

        override fun addFencingTokenSql(table: String) = """
            IF COL_LENGTH(N'$table', N'fencing_token') IS NULL
            BEGIN
              ALTER TABLE $table ADD fencing_token BIGINT NOT NULL CONSTRAINT DF_${table}_fencing DEFAULT 0
            END
        """.trimIndent()

        override val addFencingTokenIsIdempotent get() = true

        override fun insertIfAbsentSql(table: String) =
            "MERGE $table AS target USING (VALUES (?, ?)) AS source(datacenter_id, worker_id) " +
                "ON target.datacenter_id = source.datacenter_id AND target.worker_id = source.worker_id " +
                "WHEN NOT MATCHED THEN INSERT (datacenter_id, worker_id) VALUES (source.datacenter_id, source.worker_id);"

        override fun fromTableSql(table: String) = "$table WITH (UPDLOCK, ROWLOCK, HOLDLOCK)"

        override val lockSuffix get() = ""

        override fun createFencingTableSql(table: String) =
            "IF OBJECT_ID(N'$table', N'U') IS NULL " +
                "CREATE TABLE $table (resource_key VARCHAR(512) NOT NULL PRIMARY KEY, fencing_token BIGINT NOT NULL)"

        override fun advanceFencingTokenSql(table: String) =
            "MERGE $table AS target USING (VALUES (?, ?)) AS source(resource_key, fencing_token) " +
                "ON target.resource_key = source.resource_key " +
                "WHEN MATCHED AND target.fencing_token < source.fencing_token THEN UPDATE SET fencing_token = source.fencing_token " +
                "WHEN NOT MATCHED THEN INSERT (resource_key, fencing_token) VALUES (source.resource_key, source.fencing_token);"

        override fun bindMarker(index: Int) = "@P$index"
    },

    /** Oracle Database with `com.oracle.database.r2dbc:oracle-r2dbc` (`?` bind markers). */
    ORACLE {
        override fun createTableSql(table: String) = """
            BEGIN
              EXECUTE IMMEDIATE 'CREATE TABLE $table (
                datacenter_id NUMBER(10) NOT NULL,
                worker_id NUMBER(10) NOT NULL,
                owner_token VARCHAR2(512),
                lease_until NUMBER(19),
                fencing_token NUMBER(19) DEFAULT 0 NOT NULL,
                CONSTRAINT PK_$table PRIMARY KEY (datacenter_id, worker_id)
              )';
            EXCEPTION
              WHEN OTHERS THEN
                IF SQLCODE != -955 THEN RAISE; END IF;
            END;
        """.trimIndent()

        override fun addFencingTokenSql(table: String) = """
            BEGIN
              EXECUTE IMMEDIATE 'ALTER TABLE $table ADD (fencing_token NUMBER(19) DEFAULT 0 NOT NULL)';
            EXCEPTION
              WHEN OTHERS THEN
                IF SQLCODE != -1430 THEN RAISE; END IF;
            END;
        """.trimIndent()

        override val addFencingTokenIsIdempotent get() = true

        override fun insertIfAbsentSql(table: String) =
            "MERGE INTO $table target USING (SELECT ? datacenter_id, ? worker_id FROM dual) source " +
                "ON (target.datacenter_id = source.datacenter_id AND target.worker_id = source.worker_id) " +
                "WHEN NOT MATCHED THEN INSERT (datacenter_id, worker_id) VALUES (source.datacenter_id, source.worker_id)"

        override fun createFencingTableSql(table: String) =
            "BEGIN EXECUTE IMMEDIATE 'CREATE TABLE $table (resource_key VARCHAR2(512) PRIMARY KEY, " +
                "fencing_token NUMBER(19) NOT NULL)'; EXCEPTION WHEN OTHERS THEN IF SQLCODE != -955 THEN RAISE; END IF; END;"

        override fun advanceFencingTokenSql(table: String) =
            "MERGE INTO $table target USING (SELECT ? resource_key, ? fencing_token FROM dual) source " +
                "ON (target.resource_key = source.resource_key) " +
                "WHEN MATCHED THEN UPDATE SET target.fencing_token = source.fencing_token " +
                "WHERE target.fencing_token < source.fencing_token " +
                "WHEN NOT MATCHED THEN INSERT (resource_key, fencing_token) VALUES (source.resource_key, source.fencing_token)"

        override fun bindMarker(index: Int) = "?"
    },
    ;

    internal abstract fun createTableSql(table: String): String

    /** DDL that adds the fencing column to a lease table created by an older idkit version. */
    internal abstract fun addFencingTokenSql(table: String): String

    /**
     * `true` when [addFencingTokenSql] succeeds on a table that already has the column, so a
     * migration script may include it. MySQL and MariaDB have no `ADD COLUMN IF NOT EXISTS`.
     */
    internal open val addFencingTokenIsIdempotent: Boolean get() = false

    internal open fun isDuplicateFencingColumn(failure: R2dbcException): Boolean = false

    /** Inserts one worker row when absent; binds `datacenter_id`, `worker_id` (as `?`). */
    internal abstract fun insertIfAbsentSql(table: String): String

    /** The `FROM` target of the locking lease read (SQL Server puts its lock hints here). */
    internal open fun fromTableSql(table: String): String = table

    /** Clause appended to the locking lease read. */
    internal open val lockSuffix: String get() = "FOR UPDATE"

    /** Creates the fencing-token table: `resource_key` (primary key) and `fencing_token`. */
    internal abstract fun createFencingTableSql(table: String): String

    /**
     * Atomic compare-and-set upsert that stores `fencing_token` (binds `resource_key`,
     * `fencing_token`) only when it is newer, reporting zero rows otherwise. `null` for MySQL and
     * MariaDB, whose drivers disagree on the row count of a no-op duplicate-key update; they use
     * insert-ignore plus a locked conditional update instead.
     */
    internal abstract fun advanceFencingTokenSql(table: String): String?

    internal val isMySqlFamily: Boolean get() = this == MYSQL || this == MARIADB

    /** Driver bind marker for the zero-based parameter [index]. */
    internal abstract fun bindMarker(index: Int): String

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

private fun mySqlCreateFencingTableSql(table: String) =
    "CREATE TABLE IF NOT EXISTS $table (resource_key VARCHAR(512) PRIMARY KEY, fencing_token BIGINT NOT NULL) ENGINE=InnoDB"
