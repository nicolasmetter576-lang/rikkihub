package me.rerere.rikkihub.desktop.storage

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import org.sqlite.SQLiteConfig
import java.io.Closeable
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.util.Locale

data class SimpleExtensionPaths(
    val libraryPath: Path,
    val dictDir: Path,
)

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
 * Pure JVM SQLite database wrapper for `:desktop`.
 *
 * Guarantees uniform PRAGMAs (`WAL`, `foreign_keys = ON`, `busy_timeout = 5000`, `synchronous = NORMAL`)
 * and consistent FTS5 extension state (`simple` when Linux x86_64 `libsimple.so` + `simple_dict/` pass
 * the `jieba_query('测试')` smoke test, otherwise `trigram`) across every read and write connection.
 */
class DesktopDatabase(
    val dataDir: Path,
    dbFileName: String = DEFAULT_DB_FILE_NAME,
    simpleExtensionOverride: SimpleExtensionPaths? = null,
    env: Map<String, String> = System.getenv(),
) : Closeable {

    companion object {
        const val DEFAULT_DB_FILE_NAME = "desktop.db"
        const val TOKENIZER_SIMPLE = "simple"
        const val TOKENIZER_TRIGRAM = "trigram"
        internal const val FTS_SCHEMA_VERSION = "1"
        internal const val META_KEY_TOKENIZER = "tokenizer"
        internal const val META_KEY_SCHEMA_VERSION = "schema_version"
        internal const val META_KEY_NEEDS_REBUILD = "needs_rebuild"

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

    val dbPath: Path = dataDir.toAbsolutePath().normalize().resolve(dbFileName)
    private val jdbcUrl: String = "jdbc:sqlite:${dbPath.toAbsolutePath()}"

    private val resolvedSimplePaths: SimpleExtensionPaths?
    val simpleEnabled: Boolean
    val ftsTokenizer: String

    private val writeMutex = Mutex()
    private val readMutex = Mutex()

    @Volatile
    private var closed = false

    private val writeConnection: Connection
    private val readConnection: Connection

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
            writeConnection = openConnection()
            logger.info("SQLite FTS5 initialized with trigram tokenizer")
        }

        initializeSchema(writeConnection)
        readConnection = openConnection()
    }

    /**
     * Opens a new SQLite JDBC connection configured identically for reads and writes:
     * WAL mode, foreign keys ON, busy timeout 5000ms, synchronous NORMAL, plus
     * `libsimple.so` + `jieba_dict` when `simpleEnabled` is true.
     */
    fun openConnection(): Connection {
        val simplePaths = resolvedSimplePaths
        val conn = createConfiguredConnection(enableExtension = simpleEnabled && simplePaths != null)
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
            check(!closed) { "DesktopDatabase is closed" }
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

    suspend fun <T> read(block: (Connection) -> T): T = withContext(Dispatchers.IO) {
        readMutex.withLock {
            check(!closed) { "DesktopDatabase is closed" }
            block(readConnection)
        }
    }

    /**
     * Flushes the WAL via `PRAGMA wal_checkpoint(TRUNCATE)` and closes all connections.
     */
    suspend fun walCheckpointAndClose() = withContext(Dispatchers.IO) {
        writeMutex.withLock {
            readMutex.withLock {
                if (closed) return@withLock
                closed = true
                runCatching { readConnection.close() }
                    .onFailure { logger.warn("Error closing read connection", it) }
                runCatching {
                    writeConnection.createStatement().use { stmt ->
                        stmt.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)").use { rs ->
                            if (rs.next()) {
                                logger.debug(
                                    "WAL checkpoint completed: busy={}, log={}, checkpointed={}",
                                    rs.getInt(1),
                                    rs.getInt(2),
                                    rs.getInt(3),
                                )
                            }
                        }
                    }
                }.onFailure { logger.warn("Error running WAL checkpoint before close", it) }
                runCatching { writeConnection.close() }
                    .onFailure { logger.warn("Error closing write connection", it) }
            }
        }
    }

    override fun close() {
        if (!closed) {
            runBlocking { walCheckpointAndClose() }
        }
    }

    private fun createConfiguredConnection(enableExtension: Boolean): Connection {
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

    private fun probeSimpleExtension(candidate: SimpleExtensionPaths?): Connection? {
        if (candidate == null) return null
        var conn: Connection? = null
        return try {
            conn = createConfiguredConnection(enableExtension = true)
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

                // 6. fts_meta + message_fts_rowid + message_fts
                stmt.execute(
                    """
                    CREATE TABLE IF NOT EXISTS fts_meta (
                        key TEXT PRIMARY KEY,
                        value TEXT NOT NULL
                    )
                    """.trimIndent(),
                )
                stmt.execute(
                    """
                    CREATE TABLE IF NOT EXISTS message_fts_rowid (
                        fts_rowid INTEGER PRIMARY KEY,
                        conversation_id TEXT NOT NULL
                    )
                    """.trimIndent(),
                )
                stmt.execute("CREATE INDEX IF NOT EXISTS idx_message_fts_rowid_conv ON message_fts_rowid(conversation_id)")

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
        val ftsExists = conn.createStatement().use { stmt ->
            stmt.executeQuery("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'message_fts'").use { it.next() }
        }
        val storedTokenizer = readFtsMeta(conn, META_KEY_TOKENIZER)
        val storedVersion = readFtsMeta(conn, META_KEY_SCHEMA_VERSION)

        if (!ftsExists) {
            createFtsVirtualTable(conn, ftsTokenizer)
            writeFtsMeta(conn, META_KEY_TOKENIZER, ftsTokenizer)
            writeFtsMeta(conn, META_KEY_SCHEMA_VERSION, FTS_SCHEMA_VERSION)
            val hasConversations = conn.createStatement().use { stmt ->
                stmt.executeQuery("SELECT 1 FROM conversations WHERE deleted_at IS NULL LIMIT 1").use { it.next() }
            }
            writeFtsMeta(conn, META_KEY_NEEDS_REBUILD, if (hasConversations) "1" else "0")
            return
        }

        if (storedTokenizer != ftsTokenizer || storedVersion != FTS_SCHEMA_VERSION) {
            logger.info(
                "FTS metadata mismatch (stored={}/{}, active={}/{}); recreating message_fts for rebuild",
                storedTokenizer,
                storedVersion,
                ftsTokenizer,
                FTS_SCHEMA_VERSION,
            )
            conn.createStatement().use { stmt ->
                stmt.execute("DROP TABLE IF EXISTS message_fts")
                stmt.execute("DELETE FROM message_fts_rowid")
            }
            createFtsVirtualTable(conn, ftsTokenizer)
            writeFtsMeta(conn, META_KEY_TOKENIZER, ftsTokenizer)
            writeFtsMeta(conn, META_KEY_SCHEMA_VERSION, FTS_SCHEMA_VERSION)
            writeFtsMeta(conn, META_KEY_NEEDS_REBUILD, "1")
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
