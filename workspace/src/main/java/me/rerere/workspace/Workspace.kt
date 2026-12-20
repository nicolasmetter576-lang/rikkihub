package me.rerere.workspace

data class Workspace(
    val id: String,
    val name: String,
    val root: String,
    val shellStatus: WorkspaceShellStatus = WorkspaceShellStatus.DISABLED,
    val createdAt: Long,
    val updatedAt: Long,
    val lastAccessAt: Long? = null,
)

@kotlinx.serialization.Serializable
enum class WorkspaceShellStatus {
    DISABLED,
    INSTALLING,
    READY,
    BROKEN,
}

@kotlinx.serialization.Serializable
enum class WorkspaceStorageArea {
    FILES,
    LINUX,
}

@kotlinx.serialization.Serializable
enum class RootfsInstallStage {
    DOWNLOADING,
    EXTRACTING,
    INSTALLED,
}

@kotlinx.serialization.Serializable
data class RootfsInstallProgress(
    val stage: RootfsInstallStage,
    val bytesRead: Long = 0,
    val totalBytes: Long? = null,
    val entriesExtracted: Int = 0,
    val currentEntry: String? = null,
)

data class WorkspaceConfig(
    // Whole-file reads and snapshots use byte arrays. Streaming search is independent of this limit.
    val maxReadBytes: Long = Int.MAX_VALUE.toLong(),
    val maxWriteBytes: Long = Int.MAX_VALUE.toLong(),
    val maxListEntries: Int = Int.MAX_VALUE,
    val maxSearchResults: Int = Int.MAX_VALUE,
)

@kotlinx.serialization.Serializable
data class WorkspaceFileEntry(
    val path: String,
    val name: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val updatedAt: Long,
    val symbolicLink: Boolean = false,
)

@kotlinx.serialization.Serializable
data class WorkspacePathInfo(
    val path: String,
    val exists: Boolean,
    val isDirectory: Boolean,
    val isFile: Boolean,
    val sizeBytes: Long,
    val updatedAt: Long,
)

@kotlinx.serialization.Serializable
data class WorkspaceSearchMatch(
    val path: String,
    val line: Int,
    val text: String,
)

@kotlinx.serialization.Serializable
data class WorkspaceCommandResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean = false,
    val truncated: Boolean = false,
    val stdoutTruncated: Boolean = false,
    val stderrTruncated: Boolean = false,
)
