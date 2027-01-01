package me.rerere.rikkihub.desktop.storage

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import org.sqlite.SQLiteConfig
import java.io.Closeable
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.Statement
import java.util.Locale

data class SimpleExtensionPaths(
    val libraryPath: Path,
    val dictDir: Path,
)

/**
 * Thrown fail-closed when an existing `:desktop` database contains an FTS5 table using the
 * `simple` tokenizer, yet no matching `libsimple.so` + `simple_dict` could be loaded on startup.
 * Dropping `message_fts` without the tokenizer registered would fail with `no such tokenizer: simple`.
 */
class MissingSimpleTokenizerException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

fun resolveDesktopDataDir(
    cliDataDir: String? = null,
    env: Map<String, String> = System.getenv(),
    userHome: String = System.getProperty("user.home").orEmpty(),
): Path {
    val cli = cliDataDir?.trim()?.takeIf { it.isNotEmpty() }
    if (cli != null) return Path.of(cli).toAbsolutePath().normalize()

    val envDir = env["RIKKIHUB_DATA_DIR"]?.trim()?.takeIf { it.isNotEmpty() }
    if (envDir != null) return Path.of(envDir).toAbsolutePath().normalize()

    val xdg = env["XDG_DATA_HOME"]?.trim()?.takeIf { it.isNotEmpty() }
    if (xdg != null) return Path.of(xdg, "rikkihub").toAbsolutePath().normalize()

    return Path.of(userHome, ".local", "share", "rikkihub").toAbsolutePath().normalize()
}

/**
 * Pure JVM SQLite database wrapper for `:desktop` with 1W + 4R WAL concurrency.
 *
 * - Unique writer connection guarded by [writeMutex] owns WAL initialization and all writes.
 * - Fixed 4-reader pool guarded by [readSemaphore] (with [slowReadSemaphore] capping slow
 *   scans to 2 permits so interactive reads always have headroom).
 * - Reader connections never issue `PRAGMA journal_mode = WAL`; they verify `journal_mode == wal`
 *   read-only and enable `PRAGMA query_only = ON`.
 * - Every [read] runs inside a deferred read transaction (`autoCommit = false` + `rollback()`)
 *   so multi-statement reads see a consistent snapshot and never share a connection concurrently.
 * - [walCheckpointAndClose] cancels in-flight reader statements and drains within a bounded timeout
 *   so shutdown can never hang indefinitely behind a slow query.
 */
class DesktopDatabase(
    val dataDir: Path,
    dbFileName: String = DEFAULT_DB_FILE_NAME,
    simpleExtensionOverride: SimpleExtensionPaths? = null,
    env: Map<String, String> = System.getenv(),
    private val readerDrainTimeoutMs: Long = DEFAULT_READER_DRAIN_TIMEOUT_MS,
) : Closeable {

    companion object {
        const val DEFAULT_DB_FILE_NAME = "desktop.db"
        const val TOKENIZER_SIMPLE = "simple"
        const val TOKENIZER_TRIGRAM = "trigram"
        const val READ_POOL_SIZE = 4
        const val SLOW_READ_PERMITS = 2
        const val DEFAULT_READER_DRAIN_TIMEOUT_MS = 3_000L

        internal const val FTS_SCHEMA_VERSION = "2"
        internal const val META_KEY_TOKENIZER = "tokenizer"
        internal const val META_KEY_SCHEMA_VERSION = "schema_version"
        internal const val META_KEY_NEEDS_REBUILD = "needs_rebuild"

        private val SIMPLE_TOKENIZE_REGEX = Regex("""tokenize\s*=\s*['"]?simple\b""", RegexOption.IGNORE_CASE)
        private val logger = LoggerFactory.getLogger(DesktopDatabase::class.java)

        internal fun isLinuxX8664(
            osName: String = System.getProperty("os.name").orEmpty(),
            osArch: String = System.getProperty("os.arch").orEmpty(),
        ): Boolean {
            val normalizedOs = osName.lowercase(Locale.ROOT)
            val normalizedArch = osArch.lowercase(Locale.ROOT)
            return "linux" in normalizedOs && normalizedArch in setOf("amd64", "x86_64")
        }

        internal fun discoverSimpleExtension(
            dataDir: Path,
            override: SimpleExtensionPaths? = null,
            env: Map<String, String> = System.getenv(),
        ): SimpleExtensionPaths? {
            if (!isLinuxX8664()) return null
            val candidates = buildList {
                if (override != null) add(override)
                val envLib = env["RIKKIHUB_SIMPLE_LIB"]?.trim()?.takeIf { it.isNotEmpty() }
                val envDict = env["RIKKIHUB_SIMPLE_DICT"]?.trim()?.takeIf { it.isNotEmpty() }
                if (envLib != null && envDict != null) {
                    add(SimpleExtensionPaths(Path.of(envLib), Path.of(envDict)))
                }
                add(SimpleExtensionPaths(dataDir.resolve("libsimple.so"), dataDir.resolve("simple_dict")))
                add(SimpleExtensionPaths(dataDir.resolve("native").resolve("libsimple.so"), dataDir.resolve("simple_dict")))
            }
            return candidates.firstOrNull { candidate ->
                Files.isRegularFile(candidate.libraryPath) && Files.isDirectory(candidate.dictDir)
            }
        }
    }

    private enum class PoolState {
        OPEN,
        CLOSING,
        CLOSED,
    }

    private class ReaderLease(val rawConnection: Connection) {
        private val stmtLock = Any()
        private val activeStatements = ArrayList<Statement>(4)

        val trackedConnection: Connection = StatementTrackingConnection(rawConnection, this)

        fun <T : Statement> track(statement: T): T {
            synchronized(stmtLock) {
                if (activeStatements.size >= 32) {
                    activeStatements.removeIf { stmt -> runCatching { stmt.isClosed }.getOrDefault(true) }
                }
                activeStatements.add(statement)
            }
            return statement
        }

        fun cancelActiveStatements() {
            val snapshot = synchronized(stmtLock) { activeStatements.toList() }
            for (stmt in snapshot) {
                runCatching { stmt.cancel() }
            }
        }

        fun clearStatements() {
            synchronized(stmtLock) { activeStatements.clear() }
        }
    }

    private class StatementTrackingConnection(
        private val delegate: Connection,
        private val lease: ReaderLease,
    ) : Connection by delegate {
        override fun createStatement(): Statement =
            lease.track(delegate.createStatement())

        override fun createStatement(resultSetType: Int, resultSetConcurrency: Int): Statement =
            lease.track(delegate.createStatement(resultSetType, resultSetConcurrency))

        override fun createStatement(
            resultSetType: Int,
            resultSetConcurrency: Int,
            resultSetHoldability: Int,
        ): Statement = lease.track(delegate.createStatement(resultSetType, resultSetConcurrency, resultSetHoldability))

        override fun prepareStatement(sql: String?): PreparedStatement =
            lease.track(delegate.prepareStatement(sql))

        override fun prepareStatement(sql: String?, resultSetType: Int, resultSetConcurrency: Int): PreparedStatement =
            lease.track(delegate.prepareStatement(sql, resultSetType, resultSetConcurrency))

        override fun prepareStatement(
            sql: String?,
            resultSetType: Int,
            resultSetConcurrency: Int,
            resultSetHoldability: Int,
        ): PreparedStatement =
            lease.track(delegate.prepareStatement(sql, resultSetType, resultSetConcurrency, resultSetHoldability))

        override fun prepareStatement(sql: String?, autoGeneratedKeys: Int): PreparedStatement =
            lease.track(delegate.prepareStatement(sql, autoGeneratedKeys))
    }

    val dbPath: Path = dataDir.toAbsolutePath().normalize().resolve(dbFileName)
    private val jdbcUrl: String = "jdbc:sqlite:${dbPath.toAbsolutePath()}"

    private val resolvedSimplePaths: SimpleExtensionPaths?
    val simpleEnabled: Boolean
    val ftsTokenizer: String

    private val writeMutex = Mutex()
    private val readSemaphore = Semaphore(READ_POOL_SIZE)
    private val slowReadSemaphore = Semaphore(SLOW_READ_PERMITS)

    private val poolLock = Any()
    @Volatile
    private var poolState: PoolState = PoolState.OPEN
    private val idleReaders = ArrayDeque<ReaderLease>(READ_POOL_SIZE)
    private val activeReaders = LinkedHashSet<ReaderLease>()
    private val readersDrained = CompletableDeferred<Unit>()
    private val closeComplete = CompletableDeferred<Unit>()

    private val writeConnection: Connection

    init {
        Files.createDirectories(dbPath.parent)

        val candidate = discoverSimpleExtension(dataDir, simpleExtensionOverride, env)
        val probe = probeSimpleExtension(candidate)
        if (probe != null) {
            resolvedSimplePaths = candidate
            simpleEnabled = true
            ftsTokenizer = TOKENIZER_SIMPLE
            writeConnection = probe
            logger.info("SQLite FTS5 initialized with simple tokenizer")
        } else {
            resolvedSimplePaths = null
            simpleEnabled = false
            ftsTokenizer = TOKENIZER_TRIGRAM
            writeConnection = createWriterConnection(enableExtension = false)
            logger.info("SQLite FTS5 initialized with trigram tokenizer")
        }

        try {
            initializeSchema(writeConnection)
            repeat(READ_POOL_SIZE) {
                idleReaders.addLast(ReaderLease(createReaderConnection()))
            }
        } catch (t: Throwable) {
            while (idleReaders.isNotEmpty()) {
                runCatching { idleReaders.removeFirst().rawConnection.close() }
            }
            runCatching { writeConnection.close() }
            poolState = PoolState.CLOSED
            readersDrained.complete(Unit)
            closeComplete.complete(Unit)
            throw t
        }
    }

    /**
     * Opens a standalone SQLite JDBC connection configured with the database's WAL PRAGMAs
     * (and `libsimple.so` + `jieba_dict` when [simpleEnabled] is true). Callers own closing it.
     */
    fun openConnection(): Connection {
        val simplePaths = resolvedSimplePaths
        val conn = createWriterConnection(enableExtension = simpleEnabled && simplePaths != null)
        if (simpleEnabled && simplePaths != null) {
            try {
                loadSimpleOnConnection(conn, simplePaths)
            } catch (t: Throwable) {
                runCatching { conn.close() }
                throw t
            }
        }
        return conn
    }

    suspend fun <T> writeTransaction(block: (Connection) -> T): T = withContext(Dispatchers.IO) {
        writeMutex.withLock {
            check(poolState == PoolState.OPEN) { "DesktopDatabase is closed" }
            val conn = writeConnection
            val prevAutoCommit = conn.autoCommit
            conn.autoCommit = false
            try {
                val result = block(conn)
                conn.commit()
                result
            } catch (t: Throwable) {
                runCatching { conn.rollback() }
                throw t
            } finally {
                runCatching { conn.autoCommit = prevAutoCommit }
            }
        }
    }

    /**
     * Executes [block] on one pooled read-only connection inside a deferred read transaction
     * (`autoCommit = false` + `rollback()` in `finally`), guaranteeing snapshot consistency
     * across multiple SQL statements without sharing a connection concurrently.
     */
    suspend fun <T> read(block: (Connection) -> T): T = withContext(Dispatchers.IO) {
        val lease = borrowReader()
        val rawConn = lease.rawConnection
        var broken = false
        var prevAutoCommit = true
        var txStarted = false
        try {
            prevAutoCommit = rawConn.autoCommit
            rawConn.autoCommit = false
            txStarted = true
            block(lease.trackedConnection)
        } catch (t: Throwable) {
            if (runCatching { rawConn.isClosed }.getOrDefault(true)) {
                broken = true
            }
            throw t
        } finally {
            withContext(NonCancellable) {
                lease.clearStatements()
                if (txStarted) {
                    val resetOk = runCatching {
                        if (!rawConn.isClosed) {
                            rawConn.rollback()
                            rawConn.autoCommit = prevAutoCommit
                        } else {
                            broken = true
                        }
                    }.isSuccess
                    if (!resetOk) broken = true
                } else if (runCatching { rawConn.isClosed }.getOrDefault(true)) {
                    broken = true
                }
                releaseReader(lease, broken)
            }
        }
    }

    /**
     * Rate-limited read pool entry for expensive scans (e.g. short-term `instr()` search).
     * Acquires one of [SLOW_READ_PERMITS] permits BEFORE borrowing a reader so at least
     * `READ_POOL_SIZE - SLOW_READ_PERMITS` readers remain available for interactive queries.
     */
    internal suspend fun <T> slowRead(block: (Connection) -> T): T {
        check(poolState == PoolState.OPEN) { "DesktopDatabase is closed" }
        slowReadSemaphore.acquire()
        return try {
            read(block)
        } finally {
            slowReadSemaphore.release()
        }
    }

    private suspend fun borrowReader(): ReaderLease {
        check(poolState == PoolState.OPEN) { "DesktopDatabase is closed" }
        readSemaphore.acquire()
        try {
            synchronized(poolLock) {
                if (poolState != PoolState.OPEN) {
                    throw IllegalStateException("DesktopDatabase is closed")
                }
                val idle = idleReaders.removeFirstOrNull()
                if (idle != null) {
                    activeReaders.add(idle)
                    return idle
                }
            }
            // A previous reader broke and was evicted; recreate outside poolLock.
            val replacement = ReaderLease(createReaderConnection())
            synchronized(poolLock) {
                if (poolState != PoolState.OPEN) {
                    runCatching { replacement.rawConnection.close() }
                    throw IllegalStateException("DesktopDatabase is closed")
                }
                activeReaders.add(replacement)
                return replacement
            }
        } catch (t: Throwable) {
            readSemaphore.release()
            throw t
        }
    }

    private fun releaseReader(lease: ReaderLease, broken: Boolean) {
        var toClose: Connection? = null
        var signalDrained = false
        synchronized(poolLock) {
            activeReaders.remove(lease)
            if (poolState != PoolState.OPEN || broken) {
                toClose = lease.rawConnection
            } else {
                idleReaders.addLast(lease)
            }
            if (poolState != PoolState.OPEN && activeReaders.isEmpty()) {
                signalDrained = true
            }
        }
        toClose?.let { conn ->
            runCatching { conn.close() }.onFailure { logger.warn("Error closing reader connection", it) }
        }
        if (signalDrained) {
            readersDrained.complete(Unit)
        }
        readSemaphore.release()
    }

    /**
     * Cancels in-flight reader statements, waits up to [readerDrainTimeoutMs] for readers to drain
     * (force-closing stragglers on timeout), runs `PRAGMA wal_checkpoint(TRUNCATE)` when cleanly
     * drained, and closes all connections. Safe to invoke concurrently or repeatedly.
     */
    suspend fun walCheckpointAndClose() = withContext(Dispatchers.IO) {
        val idleToClose: List<ReaderLease>
        val inFlightToCancel: List<ReaderLease>
        var alreadyClosing = false

        synchronized(poolLock) {
            when (poolState) {
                PoolState.CLOSED -> return@withContext
                PoolState.CLOSING -> {
                    alreadyClosing = true
                    idleToClose = emptyList()
                    inFlightToCancel = emptyList()
                }
                PoolState.OPEN -> {
                    poolState = PoolState.CLOSING
                    idleToClose = idleReaders.toList()
                    idleReaders.clear()
                    inFlightToCancel = activeReaders.toList()
                    if (inFlightToCancel.isEmpty()) {
                        readersDrained.complete(Unit)
                    }
                }
            }
        }

        if (alreadyClosing) {
            closeComplete.await()
            return@withContext
        }

        try {
            for (lease in idleToClose) {
                runCatching { lease.rawConnection.close() }
                    .onFailure { logger.warn("Error closing idle reader connection", it) }
            }

            if (inFlightToCancel.isNotEmpty()) {
                for (lease in inFlightToCancel) {
                    lease.cancelActiveStatements()
                }
            }

            val drained = withTimeoutOrNull(readerDrainTimeoutMs) {
                readersDrained.await()
            } != null

            if (!drained) {
                val stragglers = synchronized(poolLock) { activeReaders.toList() }
                logger.warn(
                    "Timed out after {}ms waiting for {} in-flight reader(s) during shutdown; force-closing remaining connections",
                    readerDrainTimeoutMs,
                    stragglers.size,
                )
                for (lease in stragglers) {
                    lease.cancelActiveStatements()
                    runCatching { lease.rawConnection.close() }
                        .onFailure { logger.warn("Error force-closing straggler reader connection", it) }
                }
            }

            writeMutex.withLock {
                val checkpointMode = if (drained) "TRUNCATE" else "PASSIVE"
                if (!drained) {
                    logger.warn("Downgrading WAL checkpoint to PASSIVE due to reader drain timeout")
                }
                runCatching {
                    writeConnection.createStatement().use { stmt ->
                        stmt.executeQuery("PRAGMA wal_checkpoint($checkpointMode)").use { rs ->
                            if (rs.next()) {
                                val busy = rs.getInt(1)
                                val log = rs.getInt(2)
                                val checkpointed = rs.getInt(3)
                                if (busy != 0) {
                                    logger.warn(
                                        "WAL checkpoint({}) finished with busy={}, log={}, checkpointed={}",
                                        checkpointMode,
                                        busy,
                                        log,
                                        checkpointed,
                                    )
                                } else {
                                    logger.debug(
                                        "WAL checkpoint({}) completed: busy={}, log={}, checkpointed={}",
                                        checkpointMode,
                                        busy,
                                        log,
                                        checkpointed,
                                    )
                                }
                            }
                        }
                    }
                }.onFailure { logger.warn("Error running WAL checkpoint before close", it) }

                runCatching { writeConnection.close() }
                    .onFailure { logger.warn("Error closing write connection", it) }
            }
        } finally {
            synchronized(poolLock) {
                poolState = PoolState.CLOSED
            }
            readersDrained.complete(Unit)
            closeComplete.complete(Unit)
        }
    }

    override fun close() {
        if (poolState != PoolState.CLOSED) {
            runBlocking { walCheckpointAndClose() }
        }
    }

    internal fun activeReaderCountForTest(): Int = synchronized(poolLock) { activeReaders.size }

    internal fun idleReaderCountForTest(): Int = synchronized(poolLock) { idleReaders.size }

    private fun createWriterConnection(enableExtension: Boolean): Connection {
        val config = SQLiteConfig().apply {
            setBusyTimeout(5000)
            enforceForeignKeys(true)
            setJournalMode(SQLiteConfig.JournalMode.WAL)
            setSynchronous(SQLiteConfig.SynchronousMode.NORMAL)
            if (enableExtension) {
                enableLoadExtension(true)
            }
        }
        val conn = DriverManager.getConnection(jdbcUrl, config.toProperties())
        try {
            conn.createStatement().use { stmt ->
                stmt.execute("PRAGMA journal_mode = WAL")
                stmt.execute("PRAGMA foreign_keys = ON")
                stmt.execute("PRAGMA busy_timeout = 5000")
                stmt.execute("PRAGMA synchronous = NORMAL")
            }
            return conn
        } catch (t: Throwable) {
            runCatching { conn.close() }
            throw t
        }
    }

    /**
     * Opens a reader connection WITHOUT issuing `PRAGMA journal_mode = WAL` (neither via
     * `SQLiteConfig.setJournalMode` nor via SQL) so runtime reader creation never contends with
     * an active writer lock. Asserts read-only `PRAGMA journal_mode == wal`, loads `libsimple`
     * when enabled (never downgrading a single reader), and enforces `PRAGMA query_only = ON`.
     */
    private fun createReaderConnection(): Connection {
        val simplePaths = resolvedSimplePaths
        val loadSimple = simpleEnabled && simplePaths != null
        val config = SQLiteConfig().apply {
            setBusyTimeout(5000)
            enforceForeignKeys(true)
            setSynchronous(SQLiteConfig.SynchronousMode.NORMAL)
            if (loadSimple) {
                enableLoadExtension(true)
            }
        }
        val conn = DriverManager.getConnection(jdbcUrl, config.toProperties())
        try {
            conn.createStatement().use { stmt ->
                stmt.execute("PRAGMA foreign_keys = ON")
                stmt.execute("PRAGMA busy_timeout = 5000")
                stmt.execute("PRAGMA synchronous = NORMAL")
                val mode = stmt.executeQuery("PRAGMA journal_mode").use { rs ->
                    if (rs.next()) rs.getString(1).orEmpty().lowercase(Locale.ROOT) else ""
                }
                check(mode == "wal") {
                    "Expected SQLite WAL mode on reader connection, but got '$mode'"
                }
            }
            if (loadSimple) {
                loadSimpleOnConnection(conn, simplePaths)
                val smokeOk = conn.createStatement().use { stmt ->
                    stmt.executeQuery("SELECT jieba_query('测试')").use { rs ->
                        rs.next() && !rs.getString(1).isNullOrBlank()
                    }
                }
                check(smokeOk) { "libsimple smoke test failed on reader connection" }
            }
            conn.createStatement().use { stmt ->
                stmt.execute("PRAGMA query_only = ON")
                val queryOnly = stmt.executeQuery("PRAGMA query_only").use { rs ->
                    rs.next() && rs.getInt(1) == 1
                }
                check(queryOnly) { "Failed to enable PRAGMA query_only = ON on reader connection" }
            }
            return conn
        } catch (t: Throwable) {
            runCatching { conn.close() }
            throw t
        }
    }

    private fun probeSimpleExtension(candidate: SimpleExtensionPaths?): Connection? {
        if (candidate == null) return null
        var conn: Connection? = null
        return try {
            conn = createWriterConnection(enableExtension = true)
            loadSimpleOnConnection(conn, candidate)
            val smokeOk = conn.createStatement().use { stmt ->
                stmt.executeQuery("SELECT jieba_query('测试')").use { rs ->
                    rs.next() && !rs.getString(1).isNullOrBlank()
                }
            }
            if (smokeOk) {
                conn
            } else {
                logger.warn("libsimple smoke test returned empty query; falling back to trigram")
                runCatching { conn.close() }
                null
            }
        } catch (t: Throwable) {
            logger.warn("Failed to load or verify libsimple extension; falling back to trigram: {}", t.message)
            runCatching { conn?.close() }
            null
        }
    }

    private fun loadSimpleOnConnection(conn: Connection, paths: SimpleExtensionPaths) {
        conn.prepareStatement("SELECT load_extension(?, 'sqlite3_simple_init')").use { ps ->
            ps.setString(1, paths.libraryPath.toAbsolutePath().toString())
            ps.execute()
        }
        conn.prepareStatement("SELECT jieba_dict(?)").use { ps ->
            ps.setString(1, paths.dictDir.toAbsolutePath().toString())
            ps.execute()
        }
    }

    private fun initializeSchema(conn: Connection) {
        val prevAutoCommit = conn.autoCommit
        conn.autoCommit = false
        try {
            conn.createStatement().use { stmt ->
                // 1. conversations
                stmt.execute(
                    """
                    CREATE TABLE IF NOT EXISTS conversations (
                        id TEXT PRIMARY KEY,
                        assistant_id TEXT NOT NULL,
                        title TEXT NOT NULL DEFAULT '',
                        create_at INTEGER NOT NULL,
                        update_at INTEGER NOT NULL,
                        is_pinned INTEGER NOT NULL DEFAULT 0,
                        custom_system_prompt TEXT NOT NULL DEFAULT '',
                        folder_id TEXT NOT NULL DEFAULT '',
                        revision INTEGER NOT NULL DEFAULT 0,
                        generation INTEGER NOT NULL DEFAULT 0,
                        deleted_at INTEGER,
                        reply_epoch INTEGER NOT NULL DEFAULT 0,
                        head_change_id TEXT,
                        sync_scope TEXT NOT NULL DEFAULT 'normal',
                        extra_json TEXT NOT NULL DEFAULT '{}'
                    )
                    """.trimIndent(),
                )
                stmt.execute("CREATE INDEX IF NOT EXISTS idx_conversations_assistant ON conversations(assistant_id)")
                stmt.execute("CREATE INDEX IF NOT EXISTS idx_conversations_folder ON conversations(folder_id)")
                stmt.execute(
                    "CREATE INDEX IF NOT EXISTS idx_conversations_active_sort " +
                        "ON conversations(assistant_id, deleted_at, is_pinned DESC, update_at DESC)",
                )

                // 2. message_node
                stmt.execute(
                    """
                    CREATE TABLE IF NOT EXISTS message_node (
                        id TEXT PRIMARY KEY,
                        conversation_id TEXT NOT NULL REFERENCES conversations(id) ON DELETE CASCADE,
                        node_index INTEGER NOT NULL,
                        messages TEXT NOT NULL,
                        select_index INTEGER NOT NULL DEFAULT 0
                    )
                    """.trimIndent(),
                )
                stmt.execute("CREATE INDEX IF NOT EXISTS idx_message_node_conv_idx ON message_node(conversation_id, node_index)")

                // 3. conversation_folder
                stmt.execute(
                    """
                    CREATE TABLE IF NOT EXISTS conversation_folder (
                        id TEXT PRIMARY KEY,
                        assistant_id TEXT NOT NULL,
                        name TEXT NOT NULL,
                        sort_index INTEGER NOT NULL DEFAULT 0,
                        create_at INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )
                stmt.execute("CREATE INDEX IF NOT EXISTS idx_folder_assistant ON conversation_folder(assistant_id)")

                // 4. managed_files + attachment_retention
                stmt.execute(
                    """
                    CREATE TABLE IF NOT EXISTS managed_files (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        folder TEXT NOT NULL,
                        relative_path TEXT NOT NULL UNIQUE,
                        display_name TEXT NOT NULL,
                        mime_type TEXT NOT NULL,
                        size_bytes INTEGER NOT NULL,
                        sha256 TEXT NOT NULL DEFAULT '',
                        created_at INTEGER NOT NULL,
                        updated_at INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )
                stmt.execute("CREATE INDEX IF NOT EXISTS idx_managed_files_folder ON managed_files(folder)")
                stmt.execute(
                    """
                    CREATE TABLE IF NOT EXISTS attachment_retention (
                        relative_path TEXT PRIMARY KEY,
                        delete_after INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )

                // 5. desktop_settings
                stmt.execute(
                    """
                    CREATE TABLE IF NOT EXISTS desktop_settings (
                        key TEXT PRIMARY KEY,
                        value_json TEXT NOT NULL,
                        updated_at INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )

                // 6. fts_meta (message_fts and message_fts_rowid are managed atomically in ensureFtsTable)
                stmt.execute(
                    """
                    CREATE TABLE IF NOT EXISTS fts_meta (
                        key TEXT PRIMARY KEY,
                        value TEXT NOT NULL
                    )
                    """.trimIndent(),
                )

                // 7. desktop_drafts
                stmt.execute(
                    """
                    CREATE TABLE IF NOT EXISTS desktop_drafts (
                        scope TEXT NOT NULL,
                        draft_key TEXT NOT NULL,
                        payload_json TEXT NOT NULL,
                        updated_at INTEGER NOT NULL,
                        PRIMARY KEY (scope, draft_key)
                    )
                    """.trimIndent(),
                )
                stmt.execute("CREATE INDEX IF NOT EXISTS idx_desktop_drafts_updated ON desktop_drafts(updated_at DESC)")

                // 8. conversation_sync_changes
                stmt.execute(
                    """
                    CREATE TABLE IF NOT EXISTS conversation_sync_changes (
                        seq INTEGER PRIMARY KEY AUTOINCREMENT,
                        change_id TEXT NOT NULL UNIQUE,
                        conversation_id TEXT NOT NULL,
                        parent_change_id TEXT,
                        origin_device_id TEXT NOT NULL,
                        change_kind TEXT NOT NULL,
                        selected_path_json TEXT NOT NULL,
                        changed_node_ids_json TEXT NOT NULL,
                        local_revision INTEGER NOT NULL,
                        local_generation INTEGER NOT NULL,
                        created_at INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )
                stmt.execute("CREATE INDEX IF NOT EXISTS idx_sync_changes_conv ON conversation_sync_changes(conversation_id, seq)")
            }

            ensureFtsTable(conn)
            conn.commit()
        } catch (t: Throwable) {
            runCatching { conn.rollback() }
            throw t
        } finally {
            runCatching { conn.autoCommit = prevAutoCommit }
        }
    }

    private fun ensureFtsTable(conn: Connection) {
        val ftsSql = conn.createStatement().use { stmt ->
            stmt.executeQuery("SELECT sql FROM sqlite_master WHERE type = 'table' AND name = 'message_fts'").use { rs ->
                if (rs.next()) rs.getString(1) else null
            }
        }
        val ftsExists = ftsSql != null
        val storedTokenizer = readFtsMeta(conn, META_KEY_TOKENIZER)
        val storedVersion = readFtsMeta(conn, META_KEY_SCHEMA_VERSION)
        val existingNeedsRebuild = readFtsMeta(conn, META_KEY_NEEDS_REBUILD)

        // Fail-closed BEFORE any DROP TABLE: SQLite FTS5 requires the original tokenizer to be
        // registered even to DROP a virtual table. If the DB was created with `simple` and we
        // do not have `libsimple.so` loaded, refuse to touch the DB with an actionable error.
        val existingUsesSimple = ftsSql != null && (
            storedTokenizer == TOKENIZER_SIMPLE ||
                SIMPLE_TOKENIZE_REGEX.containsMatchIn(ftsSql)
            )
        if (existingUsesSimple && ftsTokenizer != TOKENIZER_SIMPLE) {
            throw MissingSimpleTokenizerException(
                "Existing desktop database '$dbPath' uses FTS5 tokenizer 'simple', but libsimple.so / " +
                    "simple_dict was not loaded (active tokenizer='$ftsTokenizer'). Provide " +
                    "RIKKIHUB_SIMPLE_LIB and RIKKIHUB_SIMPLE_DICT or install libsimple.so and simple_dict " +
                    "under '$dataDir'.",
            )
        }

        val rowIdColumns = readTableColumns(conn, "message_fts_rowid")
        val rowIdSchemaMatches = rowIdColumns.containsAll(setOf("fts_rowid", "conversation_id", "node_id"))

        if (!ftsExists) {
            if (!rowIdSchemaMatches) {
                conn.createStatement().use { stmt ->
                    stmt.execute("DROP TABLE IF EXISTS message_fts_rowid")
                }
            }
            createFtsRowIdTable(conn)
            createFtsVirtualTable(conn, ftsTokenizer)
            writeFtsMeta(conn, META_KEY_TOKENIZER, ftsTokenizer)
            writeFtsMeta(conn, META_KEY_SCHEMA_VERSION, FTS_SCHEMA_VERSION)
            val hasConversations = conn.createStatement().use { stmt ->
                stmt.executeQuery("SELECT 1 FROM conversations WHERE deleted_at IS NULL LIMIT 1").use { it.next() }
            }
            val needsRebuild = hasConversations || existingNeedsRebuild == "1"
            writeFtsMeta(conn, META_KEY_NEEDS_REBUILD, if (needsRebuild) "1" else "0")
            return
        }

        if (storedTokenizer != ftsTokenizer || storedVersion != FTS_SCHEMA_VERSION || !rowIdSchemaMatches) {
            logger.info(
                "FTS schema/metadata mismatch (stored={}/{}, rowIdCols={}, active={}/{}); recreating FTS tables for rebuild",
                storedTokenizer,
                storedVersion,
                rowIdColumns,
                ftsTokenizer,
                FTS_SCHEMA_VERSION,
            )
            conn.createStatement().use { stmt ->
                stmt.execute("DROP TABLE IF EXISTS message_fts")
                stmt.execute("DROP TABLE IF EXISTS message_fts_rowid")
            }
            createFtsRowIdTable(conn)
            createFtsVirtualTable(conn, ftsTokenizer)
            writeFtsMeta(conn, META_KEY_TOKENIZER, ftsTokenizer)
            writeFtsMeta(conn, META_KEY_SCHEMA_VERSION, FTS_SCHEMA_VERSION)
            writeFtsMeta(conn, META_KEY_NEEDS_REBUILD, "1")
            return
        }

        // Schema already matches v2 and active tokenizer; ensure index exists and preserve needs_rebuild flag.
        createFtsRowIdTable(conn)
    }

    private fun readTableColumns(conn: Connection, tableName: String): Set<String> = buildSet {
        conn.createStatement().use { stmt ->
            stmt.executeQuery("PRAGMA table_info($tableName)").use { rs ->
                while (rs.next()) {
                    add(rs.getString(2))
                }
            }
        }
    }

    private fun createFtsRowIdTable(conn: Connection) {
        conn.createStatement().use { stmt ->
            stmt.execute(
                """
                CREATE TABLE IF NOT EXISTS message_fts_rowid (
                    fts_rowid INTEGER PRIMARY KEY,
                    conversation_id TEXT NOT NULL,
                    node_id TEXT NOT NULL
                )
                """.trimIndent(),
            )
            stmt.execute(
                "CREATE INDEX IF NOT EXISTS idx_message_fts_rowid_conv_node " +
                    "ON message_fts_rowid(conversation_id, node_id)",
            )
        }
    }

    private fun createFtsVirtualTable(conn: Connection, tokenizer: String) {
        val safeTokenizer = when (tokenizer) {
            TOKENIZER_SIMPLE -> TOKENIZER_SIMPLE
            TOKENIZER_TRIGRAM -> TOKENIZER_TRIGRAM
            else -> throw IllegalArgumentException("Unsupported FTS tokenizer: $tokenizer")
        }
        conn.createStatement().use { stmt ->
            stmt.execute(
                """
                CREATE VIRTUAL TABLE IF NOT EXISTS message_fts USING fts5(
                    text,
                    conversation_id UNINDEXED,
                    node_id UNINDEXED,
                    message_id UNINDEXED,
                    title UNINDEXED,
                    update_at UNINDEXED,
                    seg_offset UNINDEXED,
                    tokenize = '$safeTokenizer'
                )
                """.trimIndent(),
            )
        }
    }

    internal fun readFtsMeta(conn: Connection, key: String): String? =
        conn.prepareStatement("SELECT value FROM fts_meta WHERE key = ?").use { ps ->
            ps.setString(1, key)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }

    internal fun writeFtsMeta(conn: Connection, key: String, value: String) {
        conn.prepareStatement(
            "INSERT INTO fts_meta(key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value",
        ).use { ps ->
            ps.setString(1, key)
            ps.setString(2, value)
            ps.executeUpdate()
        }
    }
}
