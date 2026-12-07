package me.rerere.workspace

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Crash-recovery transaction journal persisted at `workspace_runtimes/.txn.json` across critical
 * directory swaps (`swap` / `promote` / `uninstall`). Startup `checkIntegrity()` MUST recover any
 * pending transaction BEFORE cleaning residual `.staging.*` / `.old.*` / `.trash.*` directories.
 */
@Serializable
data class WorkspaceRuntimeTxn(
    val op: String,
    val targetName: String = "shared",
    val stagingName: String? = null,
    val oldName: String? = null,
    val trashName: String? = null,
    val workspaceId: String? = null,
    val workspaceRoot: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
) {
    companion object {
        const val OP_SWAP = "swap"
        const val OP_PROMOTE = "promote"
        const val OP_UNINSTALL = "uninstall"
        const val FILE_NAME = ".txn.json"
        const val COMPLETE_MARKER = ".rikkihub_rootfs_complete"

        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        fun txnFile(runtimeBaseDir: File): File = File(runtimeBaseDir, FILE_NAME)

        fun read(runtimeBaseDir: File): WorkspaceRuntimeTxn? {
            val file = txnFile(runtimeBaseDir)
            if (!file.isFile) return null
            return runCatching { json.decodeFromString<WorkspaceRuntimeTxn>(file.readText()) }.getOrNull()
        }

        fun writeAtomic(runtimeBaseDir: File, txn: WorkspaceRuntimeTxn) {
            runtimeBaseDir.mkdirs()
            val target = txnFile(runtimeBaseDir)
            val temp = File(runtimeBaseDir, ".$FILE_NAME.tmp.${System.nanoTime()}")
            try {
                temp.writeText(json.encodeToString(txn))
                if (!temp.renameTo(target)) {
                    Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            } finally {
                if (temp.exists()) temp.delete()
            }
        }

        fun delete(runtimeBaseDir: File) {
            runCatching { Files.deleteIfExists(txnFile(runtimeBaseDir).toPath()) }
        }

        fun markComplete(rootfsDir: File) {
            File(rootfsDir, COMPLETE_MARKER).writeText("ok\n")
        }

        fun isMarkedComplete(rootfsDir: File): Boolean =
            WorkspaceManager.isUsableRootfs(rootfsDir) && File(rootfsDir, COMPLETE_MARKER).isFile
    }
}
