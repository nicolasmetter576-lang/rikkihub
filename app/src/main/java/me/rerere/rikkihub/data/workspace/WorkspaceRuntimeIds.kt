package me.rerere.rikkihub.data.workspace

import android.os.Build
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID

object WorkspaceRuntimeIds {
    /** Global shared Linux runtime (`filesDir/workspace_runtimes/shared/`). */
    const val SHARED = "shared"

    /** One-shot DB51 -> DB52 migration sentinel written by Room AutoMigration; resolved once in checkIntegrity(). */
    const val LEGACY_UNMIGRATED = "__legacy_unmigrated__"

    /** Synthetic host ID for zero-workspace standalone shared CLI / shared management terminal (never a DB row). */
    const val SHARED_CLI_HOST_ID = "__shared_runtime__"

    /** Synthetic WorkspaceRuntimeGate key representing pure-chat CLI & shared management terminal sessions. */
    const val SHARED_RUNTIME_GATE_ID = "__shared_runtime_gate__"

    const val RUNTIME_KEY_SHARED = "runtime:shared"

    fun runtimeKeyFor(workspaceId: String, linuxRuntimeId: String?, remoteEnabled: Boolean): String =
        if (!remoteEnabled && linuxRuntimeId == SHARED) RUNTIME_KEY_SHARED else "ws:$workspaceId"
}

sealed class WorkspaceRuntimeTarget {
    abstract val runtimeKey: String

    data object Shared : WorkspaceRuntimeTarget() {
        override val runtimeKey: String = WorkspaceRuntimeIds.RUNTIME_KEY_SHARED
    }

    data class Isolated(
        val workspaceId: String,
        val root: String,
    ) : WorkspaceRuntimeTarget() {
        override val runtimeKey: String = "ws:$workspaceId"
    }
}

sealed class CliHostTarget {
    data object SharedRuntime : CliHostTarget()
    data class Workspace(val workspaceId: String) : CliHostTarget()

    val hostKey: String
        get() = when (this) {
            SharedRuntime -> WorkspaceRuntimeIds.SHARED_CLI_HOST_ID
            is Workspace -> workspaceId
        }

    val gateId: String
        get() = when (this) {
            SharedRuntime -> WorkspaceRuntimeIds.SHARED_RUNTIME_GATE_ID
            is Workspace -> workspaceId
        }
}

@Serializable
data class SharedRuntimeMeta(
    val runtimeGeneration: String = UUID.randomUUID().toString(),
    val sourceUrl: String? = null,
    val mirror: String = WorkspaceEnvMirror.OFFICIAL.name,
    val installedAt: Long = 0L,
    val distro: String? = null,
    val shellCompatibilityMode: Boolean = false,
) {
    companion object {
        const val FILE_NAME = "shared.meta.json"
        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        private fun fallbackGeneration(runtimeBaseDir: File): String {
            val shared = File(runtimeBaseDir, WorkspaceRuntimeIds.SHARED)
            if (!shared.exists()) return "uninitialized"
            val key = runCatching {
                Files.readAttributes(shared.toPath(), BasicFileAttributes::class.java).fileKey()
            }.getOrNull()
            return (key ?: shared.canonicalPath).toString()
        }

        fun read(runtimeBaseDir: File): SharedRuntimeMeta {
            val file = File(runtimeBaseDir, FILE_NAME)
            if (!file.isFile) return SharedRuntimeMeta(runtimeGeneration = fallbackGeneration(runtimeBaseDir))
            return runCatching { json.decodeFromString<SharedRuntimeMeta>(file.readText()) }
                .getOrElse { SharedRuntimeMeta(runtimeGeneration = fallbackGeneration(runtimeBaseDir)) }
        }

        fun writeAtomic(runtimeBaseDir: File, meta: SharedRuntimeMeta) {
            runtimeBaseDir.mkdirs()
            val target = File(runtimeBaseDir, FILE_NAME)
            val temp = File(runtimeBaseDir, ".$FILE_NAME.tmp.${System.nanoTime()}")
            try {
                temp.writeText(json.encodeToString(meta))
                if (!temp.renameTo(target)) {
                    Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            } finally {
                if (temp.exists()) temp.delete()
            }
        }
    }
}

data class BuiltinRootfsSpec(
    val arch: String,
    val cacheKey: String,
    val officialUrl: String,
    val chinaPrimaryUrl: String,
    val sha256: String,
) {
    fun urlsFor(mirror: WorkspaceEnvMirror): Pair<String, List<String>> = when (mirror) {
        WorkspaceEnvMirror.CHINA -> chinaPrimaryUrl to listOf(officialUrl)
        WorkspaceEnvMirror.OFFICIAL -> officialUrl to emptyList()
    }
}

object BuiltinUbuntuBaseRootfs {
    private const val OFFICIAL_TEMPLATE =
        "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.3-base-%s.tar.gz"

    // Empirically verified 2026-12-07: Aliyun returns HTTP 200 with SHA256SUMS matching official cdimage
    // (TUNA / USTC / BFSU returned HTTP 403 on .tar.gz tarballs and are intentionally excluded).
    private const val ALIYUN_TEMPLATE =
        "https://mirrors.aliyun.com/ubuntu-cdimage/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.3-base-%s.tar.gz"

    private const val SHA256_ARM64 = "7b2dced6dd56ad5e4a813fa25c8de307b655fdabc6ea9213175a92c48dabb048"
    private const val SHA256_AMD64 = "6bc2cde3930ad088b3bb46fa45279e96d25bc3810f209850ecbe4722711874f9"

    fun specFor(supportedAbis: List<String> = Build.SUPPORTED_ABIS?.toList().orEmpty()): BuiltinRootfsSpec {
        val arch = when (supportedAbis.firstOrNull { it == "arm64-v8a" || it == "x86_64" }) {
            "x86_64" -> "amd64"
            else -> "arm64"
        }
        return specForArch(arch)
    }

    fun specForArch(arch: String): BuiltinRootfsSpec = BuiltinRootfsSpec(
        arch = arch,
        cacheKey = "builtin-ubuntu-base-24.04.3-$arch.tar.gz",
        officialUrl = OFFICIAL_TEMPLATE.format(arch),
        chinaPrimaryUrl = ALIYUN_TEMPLATE.format(arch),
        sha256 = if (arch == "amd64") SHA256_AMD64 else SHA256_ARM64,
    )

    fun matchBuiltinUrl(url: String): BuiltinRootfsSpec? {
        val clean = url.trim()
        return listOf(specForArch("arm64"), specForArch("amd64")).firstOrNull { spec ->
            clean == spec.officialUrl || clean == spec.chinaPrimaryUrl
        }
    }
}

@Serializable
data class RuntimeStorageStats(
    val sharedSizeBytes: Long = 0L,
    val rootfsCacheBytes: Long = 0L,
    val systemCacheBytes: Long = 0L,
    val isolatedSizes: Map<String, Long> = emptyMap(),
    val orphanIsolatedWorkspaceIds: Set<String> = emptySet(),
    val computedAt: Long = 0L,
)

data class SharedRuntimeSnapshot(
    val ready: Boolean = false,
    val installing: Boolean = false,
    val status: String = "DISABLED",
    val runtimeGeneration: String = "",
    val distro: String? = null,
    val agyInstalled: Boolean = false,
    val curlAvailable: Boolean = false,
    val sharedWorkspaceIds: List<String> = emptyList(),
    val hasSharedCliState: Boolean = false,
    val shellCompatibilityMode: Boolean = false,
    val mirror: WorkspaceEnvMirror = WorkspaceEnvMirror.OFFICIAL,
    val stats: RuntimeStorageStats? = null,
    val revision: Long = 0L,
)
