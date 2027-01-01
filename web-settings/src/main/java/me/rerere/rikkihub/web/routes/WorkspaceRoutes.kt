package me.rerere.rikkihub.web.routes

import kotlinx.coroutines.withContext
import io.ktor.http.ContentDisposition
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.PartData
import io.ktor.server.application.ApplicationCall
import io.ktor.server.http.content.LocalFileContent
import io.ktor.server.request.receive
import io.ktor.server.request.receiveMultipart
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondOutputStream
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.webSocket
import io.ktor.utils.io.jvm.javaio.toInputStream
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readBytes
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelType
import me.rerere.rikkihub.data.db.entity.CodemodeApprovalPolicy
import me.rerere.rikkihub.data.db.entity.CodemodeMode
import me.rerere.rikkihub.data.db.entity.SandboxServicePreset
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import me.rerere.rikkihub.data.ai.tools.WorkspaceToolEnablement
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.WORKSPACE_FILE_SNAPSHOT_MAX_DEPTH
import me.rerere.rikkihub.data.workspace.RootfsInstallAlreadyRunningException
import me.rerere.rikkihub.data.workspace.RootfsInstallState
import me.rerere.rikkihub.data.workspace.defaultRootfsUrl
import me.rerere.rikkihub.web.CodedApiException
import io.ktor.server.request.receiveText
import kotlin.uuid.Uuid
import me.rerere.rikkihub.web.ApiException
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.NotFoundException
import me.rerere.rikkihub.web.TooManyRequestsException
import me.rerere.rikkihub.web.dto.CreateWorkspaceRequest
import me.rerere.rikkihub.web.dto.MoveWorkspaceFileRequest
import me.rerere.rikkihub.web.dto.MoveWorkspaceFileResponse
import me.rerere.rikkihub.web.dto.TransferWorkspaceFilesRequest
import me.rerere.rikkihub.web.dto.TransferWorkspaceFilesResponse
import me.rerere.rikkihub.web.dto.WorkspaceTransferItemDto
import me.rerere.rikkihub.data.repository.WorkspaceTransferWorkspaceNotFoundException
import me.rerere.workspace.WorkspaceFileOperationException
import me.rerere.workspace.WorkspaceFileSystem
import me.rerere.workspace.WorkspaceTransferMode
import me.rerere.rikkihub.web.dto.WorkspaceBatchDeleteFailureDto
import me.rerere.rikkihub.web.dto.WorkspaceBatchDeleteResponse
import me.rerere.rikkihub.web.dto.ErrorResponse
import me.rerere.rikkihub.web.dto.WorkspaceFileContentDto
import me.rerere.rikkihub.web.dto.WorkspaceFileListResponse
import me.rerere.rikkihub.web.dto.WorkspaceTerminalSessionDto
import me.rerere.rikkihub.web.dto.WorkspaceModeChangeConflictDto
import me.rerere.rikkihub.web.dto.WorkspaceModeChangePreflightRequest
import me.rerere.rikkihub.web.dto.WorkspaceModeChangePreflightResponse
import me.rerere.rikkihub.web.dto.WorkspaceRemoteDirectoryDto
import me.rerere.rikkihub.web.dto.WorkspaceRemoteHostKeyConflictDto
import me.rerere.rikkihub.web.dto.WorkspaceRemoteProbeRequest
import me.rerere.rikkihub.web.dto.WorkspaceRemoteProbeResponse
import me.rerere.rikkihub.web.dto.WorkspaceRemoteStatusResponse
import me.rerere.rikkihub.web.dto.WorkspaceRemoteUpsertRequest
import me.rerere.rikkihub.web.dto.WorkspaceSandboxResetRequest
import me.rerere.rikkihub.web.dto.WorkspaceSandboxTestResponse
import me.rerere.rikkihub.web.dto.WorkspaceSandboxUpsertRequest
import me.rerere.rikkihub.web.dto.toDto
import me.rerere.rikkihub.web.dto.toRemoteDto
import me.rerere.rikkihub.web.dto.toSandboxDto
import me.rerere.rikkihub.data.workspace.SandboxApiKeyRequiredForEndpointChangeException
import me.rerere.rikkihub.data.workspace.SandboxCreationConfigLockedException
import me.rerere.rikkihub.data.workspace.WorkspaceRemoteDraft
import me.rerere.rikkihub.data.workspace.WorkspaceRemoteService
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeGate
import me.rerere.rikkihub.data.workspace.WorkspaceSandboxDraft
import me.rerere.rikkihub.data.workspace.WorkspaceSandboxService
import me.rerere.workspace.sandbox.SandboxAddressException
import me.rerere.workspace.sandbox.SandboxAuthException
import me.rerere.workspace.sandbox.SandboxBusyException
import me.rerere.workspace.sandbox.SandboxConfigMissingException
import me.rerere.workspace.sandbox.SandboxConnectionConfig
import me.rerere.workspace.sandbox.SandboxLostException
import me.rerere.workspace.sandbox.SandboxNotCreatedException
import me.rerere.workspace.sandbox.SandboxPausedException
import me.rerere.workspace.sandbox.SandboxRedirectException
import me.rerere.workspace.sandbox.SandboxRequestException
import me.rerere.workspace.sandbox.SandboxStatus
import me.rerere.workspace.sandbox.SandboxUncertainCreateException
import me.rerere.workspace.ssh.SshAuthType
import me.rerere.workspace.ssh.SshAuthenticationException
import me.rerere.workspace.ssh.SshHostKeyChangedException
import me.rerere.workspace.ssh.SshHostKeyUntrustedException
import me.rerere.workspace.ssh.SshOperationException
import me.rerere.workspace.ssh.SshSecret
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.workspace.WorkspaceStorageArea
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.PushbackInputStream
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

private const val MAX_UPLOAD_FILE_SIZE_BYTES = 32 * 1024 * 1024
private val CONTROL_CHARS_REGEX = Regex("[\\u0000-\\u001F\\u007F]")
private val TEXT_EXTENSIONS = setOf(
    "txt", "md", "markdown", "json", "json5", "xml", "yaml", "yml", "toml", "ini", "conf", "cfg",
    "properties", "env", "csv", "tsv", "log", "html", "htm", "css", "scss", "sass", "less",
    "js", "mjs", "cjs", "ts", "tsx", "jsx", "kt", "kts", "java", "py", "rb", "go", "rs", "c", "h",
    "cpp", "hpp", "cc", "cs", "swift", "sh", "bash", "zsh", "gradle", "sql", "gitignore",
    "dockerfile", "lua", "php", "pl", "r", "dart", "vue", "svelte", "gql", "graphql", "proto",
    "diff", "patch", "srt", "vtt",
)
private val IMAGE_EXTENSIONS = setOf(
    "png", "jpg", "jpeg", "gif", "webp", "bmp", "svg", "heic", "heif", "avif", "ico",
)

fun Route.workspaceRoutes(
    workspaceRepository: WorkspaceRepository,
    terminalManager: WebWorkspaceTerminalManager,
    settingsStore: SettingsStore,
    // 归档临时文件目录, 默认 JVM java.io.tmpdir (Android 上 = 应用 cacheDir)
    archiveTempDir: java.io.File = defaultWorkspaceArchiveTempDir(),
    // 设备目录直连 (可选, 默认 null 不挂 device 路由 -> 404): 由调用方注入,
    // 本路由层不做全局单例回查
    deviceService: me.rerere.rikkihub.data.workspace.WorkspaceDeviceDirectoryService? = null,
    deviceStorage: me.rerere.rikkihub.data.workspace.WorkspaceDeviceStorage? = null,
    // Web 安装 Rootfs（App/Web 共用的服务级任务）；null 时不挂 rootfs 路由
    rootfsInstallService: me.rerere.rikkihub.data.workspace.WorkspaceRootfsInstallService? = null,
    remoteService: WorkspaceRemoteService? = null,
    envSetupService: me.rerere.rikkihub.data.workspace.WorkspaceEnvSetupService? = null,
    // 转为本地 / 同步回电脑 / 重新连接（App/Web 共用的服务级任务）；null 时不挂这些路由
    localConversion: me.rerere.rikkihub.data.workspace.WorkspaceLocalConversion? = null,
    // 云沙箱工作区服务（E2B / 千问 / 自定义）；null 时不挂云沙箱路由
    sandboxService: WorkspaceSandboxService? = null,
) {
    // (workspaceId / runtimeKey, area) 粒度互斥: 序列化单删/批删/归档（共享 LINUX 区按 runtimeKey 串行）
    val fileOpLocks = WorkspaceFileOperationLocks()
    // 归档是重 IO, 全局并发许可, 超额立即 429 不排队
    val archivePermits = WorkspaceArchivePermits()

    fun sharedRuntimeManager() = workspaceRepository.sharedRuntimeManager()

    fun buildSharedRuntimeDto(): me.rerere.rikkihub.web.dto.SharedRuntimeDto {
        val rt = sharedRuntimeManager()
        val snap = rt?.sharedRuntimeState?.value
        val stats = rt?.storageStats?.value ?: snap?.stats
        val spec = me.rerere.rikkihub.data.workspace.BuiltinUbuntuBaseRootfs.specFor()
        val mirror = snap?.mirror ?: me.rerere.rikkihub.data.workspace.WorkspaceEnvMirror.OFFICIAL
        return me.rerere.rikkihub.web.dto.SharedRuntimeDto(
            status = snap?.status ?: "DISABLED",
            ready = snap?.ready == true,
            installing = snap?.installing == true,
            runtimeGeneration = snap?.runtimeGeneration.orEmpty(),
            distro = snap?.distro,
            agyInstalled = snap?.agyInstalled == true,
            curlAvailable = snap?.curlAvailable == true,
            sharedWorkspaceIds = snap?.sharedWorkspaceIds.orEmpty(),
            hasSharedCliState = snap?.hasSharedCliState == true,
            shellCompatibilityMode = snap?.shellCompatibilityMode == true,
            mirror = mirror.name,
            sharedSizeBytes = stats?.sharedSizeBytes,
            rootfsCacheBytes = stats?.rootfsCacheBytes,
            systemCacheBytes = stats?.systemCacheBytes,
            orphanIsolatedWorkspaceIds = stats?.orphanIsolatedWorkspaceIds?.toList().orEmpty(),
            installState = rootfsInstallService?.sharedState(),
            defaultRootfsUrl = defaultRootfsUrl(mirror = mirror),
            builtinChinaUrl = spec.chinaPrimaryUrl,
            builtinOfficialUrl = spec.officialUrl,
            revision = snap?.revision ?: 0L,
        )
    }

    fun buildEnvSetupDto(key: String, statusOverride: me.rerere.rikkihub.data.workspace.WorkspaceEnvStatus? = null): me.rerere.rikkihub.web.dto.EnvSetupStatusDto {
        val runState = envSetupService?.states?.value?.get(key)
        val envStatus = statusOverride ?: envSetupService?.envStatuses?.value?.get(key)
        return me.rerere.rikkihub.web.dto.EnvSetupStatusDto(
            active = runState?.active == true,
            running = runState?.status == me.rerere.rikkihub.data.workspace.WorkspaceEnvSetupState.Status.RUNNING,
            stage = runState?.step ?: runState?.status?.name?.lowercase(),
            error = runState?.error,
            log = runState?.log?.joinToString("\n").orEmpty(),
            selectedComponents = runState?.items?.map { it.id }.orEmpty(),
            components = me.rerere.rikkihub.data.workspace.WorkspaceEnvItem.entries.map { item ->
                me.rerere.rikkihub.web.dto.EnvComponentStatusDto(
                    id = item.id,
                    installed = envStatus?.installed?.contains(item) == true,
                    version = null,
                )
            },
        )
    }

    suspend fun WorkspaceEntity.toFullDto() =
        toDto(
            remoteStatus = if (isSsh) remoteService?.getStatus(id) else null,
            storageStats = sharedRuntimeManager()?.storageStats?.value,
            sandboxStatus = if (isSandbox) sandboxService?.getStatus(id, refreshRemote = false) else null,
        )

    fun parseMirrorOrNull(raw: String?): me.rerere.rikkihub.data.workspace.WorkspaceEnvMirror? {
        val clean = raw?.trim()?.uppercase()?.takeIf { it.isNotEmpty() } ?: return null
        return me.rerere.rikkihub.data.workspace.WorkspaceEnvMirror.entries.firstOrNull { it.name == clean }
            ?: throw BadRequestException("Unsupported mirror: $raw")
    }

    // ---- 全局共享 Linux 运行时路由 (/api/workspace-runtimes/shared/*) ----
    route("/workspace-runtimes/shared") {
        get {
            val rt = sharedRuntimeManager()
            if (rt != null) {
                rt.refreshSharedSnapshot()
                if (rt.storageStats.value == null) rt.refreshStorageStatsAsync()
            }
            call.respond(buildSharedRuntimeDto())
        }

        post("/install") {
            val svc = rootfsInstallService ?: throw BadRequestException("Rootfs install service is unavailable")
            val rt = sharedRuntimeManager() ?: throw BadRequestException("Shared runtime manager is unavailable")
            val bodyText = call.receiveText()
            val req = if (bodyText.isBlank()) {
                me.rerere.rikkihub.web.dto.SharedRuntimeInstallRequest()
            } else {
                try {
                    JsonInstant.decodeFromString<me.rerere.rikkihub.web.dto.SharedRuntimeInstallRequest>(bodyText)
                } catch (_: Exception) {
                    throw BadRequestException("Invalid shared install payload")
                }
            }
            val snap = rt.sharedRuntimeState.value
            if (rt.isSharedReady() && !req.confirmReplace) {
                call.respond(
                    HttpStatusCode.Conflict,
                    me.rerere.rikkihub.web.dto.SharedRuntimeReplaceConflictDto(
                        error = "Replacing the global shared Linux runtime requires confirmation",
                        sharedWorkspaceIds = snap.sharedWorkspaceIds,
                        hasSharedCliState = snap.hasSharedCliState,
                    ),
                )
                return@post
            }
            val mirror = parseMirrorOrNull(req.mirror) ?: snap.mirror
            val url = req.url?.trim()?.takeIf { it.isNotEmpty() } ?: defaultRootfsUrl(mirror = mirror)
            svc.dismissShared()
            try {
                svc.startShared(url = url, mirror = mirror)
            } catch (_: RootfsInstallAlreadyRunningException) {
                throw CodedApiException(HttpStatusCode.Conflict, "ROOTFS_INSTALLING", "Shared rootfs install already running")
            } catch (e: IllegalStateException) {
                throw BadRequestException(e.message ?: "Unable to start shared rootfs installation")
            }
            call.respond(HttpStatusCode.Accepted, buildSharedRuntimeDto())
        }

        delete("/install") {
            val svc = rootfsInstallService ?: throw BadRequestException("Rootfs install service is unavailable")
            svc.cancelShared()
            svc.dismissShared()
            call.respond(HttpStatusCode.OK, buildSharedRuntimeDto())
        }

        delete {
            val rt = sharedRuntimeManager() ?: throw BadRequestException("Shared runtime manager is unavailable")
            rootfsInstallService?.cancelShared()
            try {
                rt.uninstallShared()
            } catch (e: IllegalStateException) {
                throw BadRequestException(e.message ?: "Unable to uninstall shared runtime")
            }
            call.respond(HttpStatusCode.OK, buildSharedRuntimeDto())
        }

        post("/promote") {
            val rt = sharedRuntimeManager() ?: throw BadRequestException("Shared runtime manager is unavailable")
            val req = call.receive<me.rerere.rikkihub.web.dto.SharedRuntimePromoteRequest>()
            try {
                rt.promoteWorkspaceToShared(req.workspaceId)
            } catch (e: NoSuchElementException) {
                throw NotFoundException(e.message ?: "Workspace not found")
            } catch (e: IllegalArgumentException) {
                throw BadRequestException(e.message ?: "Unable to promote workspace")
            } catch (e: IllegalStateException) {
                throw BadRequestException(e.message ?: "Unable to promote workspace")
            }
            call.respond(HttpStatusCode.OK, buildSharedRuntimeDto())
        }

        put("/settings") {
            val rt = sharedRuntimeManager() ?: throw BadRequestException("Shared runtime manager is unavailable")
            val req = call.receive<me.rerere.rikkihub.web.dto.SharedRuntimeSettingsRequest>()
            val mirror = parseMirrorOrNull(req.mirror)
            rt.updateSharedSettings(
                shellCompatibilityMode = req.shellCompatibilityMode,
                mirror = mirror,
            )
            rt.refreshSharedSnapshot()
            call.respond(HttpStatusCode.OK, buildSharedRuntimeDto())
        }

        post("/clean-cache") {
            val rt = sharedRuntimeManager() ?: throw BadRequestException("Shared runtime manager is unavailable")
            val req = runCatching { call.receive<me.rerere.rikkihub.web.dto.SharedRuntimeCleanCacheRequest>() }
                .getOrDefault(me.rerere.rikkihub.web.dto.SharedRuntimeCleanCacheRequest())
            val scope = when (req.scope.trim().lowercase()) {
                "download_cache", "download" -> me.rerere.rikkihub.data.workspace.CacheCleanScope.DOWNLOAD_CACHE
                "all", "system", "download_and_system_cache" -> me.rerere.rikkihub.data.workspace.CacheCleanScope.ALL
                else -> throw BadRequestException("Invalid cache clean scope: ${req.scope}")
            }
            val freed = try {
                rt.cleanCache(scope)
            } catch (e: IllegalStateException) {
                throw BadRequestException(e.message ?: "Unable to clean cache")
            }
            call.respond(HttpStatusCode.OK, mapOf("freedBytes" to freed))
        }

        get("/env-setup") {
            val svc = envSetupService ?: throw BadRequestException("Env setup service is unavailable")
            val runCheck = call.request.queryParameters["check"]?.toBooleanStrictOrNull() == true
            val checked = if (runCheck && sharedRuntimeManager()?.isSharedReady() == true) {
                runCatching { svc.checkShared() }.getOrNull()
            } else null
            call.respond(buildEnvSetupDto(me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.RUNTIME_KEY_SHARED, checked))
        }

        post("/env-setup") {
            val svc = envSetupService ?: throw BadRequestException("Env setup service is unavailable")
            val req = call.receive<me.rerere.rikkihub.web.dto.EnvSetupStartRequest>()
            val items = req.components.mapNotNull { id ->
                me.rerere.rikkihub.data.workspace.WorkspaceEnvItem.entries.firstOrNull { it.id == id || it.name.equals(id, ignoreCase = true) }
            }.toSet()
            if (items.isEmpty()) throw BadRequestException("No valid environment components selected")
            val mirror = parseMirrorOrNull(req.mirror) ?: svc.lastMirror
            try {
                if (req.installSharedIfNeeded && sharedRuntimeManager()?.isSharedReady() != true) {
                    svc.installSharedThenSetup(items = items, mirror = mirror)
                } else {
                    svc.startShared(items, mirror)
                }
            } catch (_: me.rerere.rikkihub.data.workspace.WorkspaceEnvSetupAlreadyRunningException) {
                throw CodedApiException(HttpStatusCode.Conflict, "ENV_SETUP_RUNNING", "Environment setup already running")
            } catch (e: IllegalStateException) {
                throw BadRequestException(e.message ?: "Unable to start environment setup")
            }
            call.respond(HttpStatusCode.Accepted, buildEnvSetupDto(me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.RUNTIME_KEY_SHARED))
        }

        delete("/env-setup") {
            val svc = envSetupService ?: throw BadRequestException("Env setup service is unavailable")
            svc.cancel(me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.RUNTIME_KEY_SHARED)
            svc.dismissShared()
            call.respond(HttpStatusCode.OK, buildEnvSetupDto(me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.RUNTIME_KEY_SHARED))
        }

        post("/terminal/sessions") {
            val cols = call.request.queryParameters["cols"]?.toIntOrNull() ?: 80
            val rows = call.request.queryParameters["rows"]?.toIntOrNull() ?: 24
            val session = try {
                terminalManager.createSession(me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED_CLI_HOST_ID, cols, rows)
            } catch (error: IllegalArgumentException) {
                throw BadRequestException(error.message ?: "Unable to start shared terminal")
            } catch (error: IllegalStateException) {
                throw BadRequestException(error.message ?: "Unable to start shared terminal")
            }
            call.respond(
                HttpStatusCode.Created,
                WorkspaceTerminalSessionDto(
                    id = session.id,
                    workspaceId = session.workspaceId,
                    createdAt = session.createdAt,
                    cols = session.cols,
                    rows = session.rows,
                ),
            )
        }

        webSocket("/terminal/sessions/{sessionId}") {
            val sessionId = call.parameters["sessionId"] ?: run {
                close(CloseReason(CloseReason.Codes.CANNOT_ACCEPT, "Missing session id"))
                return@webSocket
            }
            val live = try {
                terminalManager.get(sessionId)
            } catch (_: NotFoundException) {
                close(CloseReason(CloseReason.Codes.CANNOT_ACCEPT, "Terminal session not found"))
                return@webSocket
            }
            if (live.workspaceId != me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED_CLI_HOST_ID) {
                close(CloseReason(CloseReason.Codes.CANNOT_ACCEPT, "Workspace mismatch"))
                return@webSocket
            }
            relayTerminal(terminalManager, live)
        }
    }

    route("/workspaces") {
        get {
            call.respond(workspaceRepository.list().map { it.toFullDto() })
        }

        post {
            val request = call.receive<CreateWorkspaceRequest>()
            val mode = resolveCreateWorkspaceMode(request)
            val codemodeMode = request.codemodeMode?.let { parseCodemodeModeStrict(it) } ?: CodemodeMode.OFF
            val codemodeApproval = request.codemodeApproval?.let { parseCodemodeApprovalStrict(it) }
                ?: CodemodeApprovalPolicy.FOLLOW_TOOLS
            val workspace = try {
                val remoteReq = request.remote
                val sandboxReq = request.sandbox
                if (remoteReq != null && sandboxReq != null) {
                    throw BadRequestException("Cannot configure both SSH remote and cloud sandbox at the same time")
                }
                if (sandboxReq != null) {
                    if (mode == WorkspaceMode.FREEHAND) {
                        throw BadRequestException("Freehand mode is not supported for cloud sandbox workspaces")
                    }
                    val svc = sandboxService ?: throw BadRequestException("Cloud sandbox workspaces are not enabled")
                    val draft = parseSandboxDraft(sandboxReq)
                    val apiKey = sandboxReq.apiKey?.trim()?.takeIf { it.isNotEmpty() }
                        ?: throw BadRequestException("Cloud sandbox API key is required")
                    mapSandboxApiErrors {
                        svc.createSandboxWorkspace(
                            name = request.name.orEmpty(),
                            draft = draft,
                            apiKey = apiKey,
                            codemodeMode = codemodeMode,
                            codemodeApproval = codemodeApproval,
                        )
                    }
                } else if (remoteReq != null) {
                    val svc = remoteService ?: throw BadRequestException("Remote SSH workspaces are not enabled")
                    val (draft, secret) = parseRemoteUpsert(remoteReq)
                    val requiredSecret = secret ?: throw BadRequestException("SSH credentials are required")
                    svc.createRemoteWorkspace(
                        name = request.name.orEmpty(),
                        mode = mode,
                        draft = draft,
                        secret = requiredSecret,
                        codemodeMode = codemodeMode,
                        codemodeApproval = codemodeApproval,
                    )
                } else {
                    workspaceRepository.create(
                        name = request.name.orEmpty(),
                        mode = mode,
                        codemodeMode = codemodeMode,
                        codemodeApproval = codemodeApproval,
                    )
                }
            } catch (error: IllegalArgumentException) {
                throw BadRequestException(error.message ?: "Invalid workspace name")
            }
            if (request.setupSharedEnv && !workspace.remoteEnabled && workspace.isSharedRuntime) {
                val rt = sharedRuntimeManager()
                if (rt != null && !rt.isSharedReady() && rootfsInstallService != null) {
                    val mirror = parseMirrorOrNull(request.mirror) ?: rt.sharedRuntimeState.value.mirror
                    runCatching { rootfsInstallService.startShared(defaultRootfsUrl(mirror = mirror), mirror) }
                }
            }
            call.respond(HttpStatusCode.Created, workspace.toFullDto())
        }

        get("/{id}") {
            val workspace = requireWorkspace(workspaceRepository, call.parameters["id"])
            call.respond(workspace.toFullDto())
        }

        get("/{id}/installed") {
            val workspace = requireWorkspace(workspaceRepository, call.parameters["id"])
            val installed = workspaceRepository.rootfsReady(workspace.id)
            call.respond(mapOf("installed" to installed))
        }

        post("/{id}/mode-change-preflight") {
            val workspace = requireWorkspace(workspaceRepository, call.parameters["id"])
            val request = call.receive<WorkspaceModeChangePreflightRequest>()
            val parsedMode = request.mode?.let { parseWorkspaceModeStrict(it) }
            val nextMode = resolveTargetWorkspaceMode(
                current = workspace,
                mode = parsedMode,
                bookMode = request.bookMode,
                harnessMinimal = request.harnessMinimal,
                freehand = request.freehand,
            )
            val nextCodemode = request.codemodeMode?.let { parseCodemodeModeStrict(it) }
                ?: workspace.resolvedCodemodeMode
            val preflight = evaluateModeChangePreflight(
                workspaceId = workspace.id,
                current = workspace,
                targetMode = nextMode,
                targetCodemodeMode = nextCodemode,
                runtimeGate = workspaceRepository.runtimeGate,
            )
            call.respond(preflight)
        }

        put("/{id}") {
            val id = call.parameters["id"] ?: throw BadRequestException("Missing workspace id")
            val body = call.receive<JsonObject>()
            val patch = parseWorkspaceUpdate(body)
            if (patch.hasSubagentModelId && patch.subagentModelId != null) {
                requireToolCapableChatModelId(settingsStore.settingsFlow.value, patch.subagentModelId)
            }
            // 单次原子写入: 普通字段 + expose + compatibility + mode + codemode + toolApprovals/enablement
            // 增量 JSON 全部在一个 latest.copy transform 内, 由 applyConfigPatch 统一
            // 走 Room 事务 + gate 发布 (取消受影响在途工具/关闭相关 session)。
            // 只在 gate prepare 持准入锁时核对一次。Room 再次调用 transform 时，本次发布已推进代次。
            var preflightChecked = false
            val updated = (try {
                workspaceRepository.applyConfigPatch(id) { workspace ->
                    val nextMode = resolveTargetWorkspaceMode(
                        current = workspace,
                        mode = patch.mode,
                        bookMode = patch.bookMode,
                        harnessMinimal = patch.harnessMinimal,
                        freehand = patch.freehand,
                    )
                    if (workspace.isSandbox && nextMode == WorkspaceMode.FREEHAND) {
                        throw IllegalArgumentException("Freehand mode is not supported for cloud sandbox workspaces")
                    }
                    val nextCodemodeMode = patch.codemodeMode ?: workspace.resolvedCodemodeMode
                    val nextCodemodeApproval = patch.codemodeApproval ?: workspace.resolvedCodemodeApproval
                    val leavingFreehand = workspace.mode == WorkspaceMode.FREEHAND && nextMode != workspace.mode
                    val enteringFreehand = nextMode == WorkspaceMode.FREEHAND && nextMode != workspace.mode
                    val checkImpact = leavingFreehand || enteringFreehand || patch.confirmModeChange == false
                    val hasExpectation = patch.expectedMode != null || patch.expectedUpdatedAt != null ||
                        patch.expectedPolicyEpoch != null
                    if (!preflightChecked && (checkImpact || hasExpectation)) {
                        preflightChecked = true
                        val preflight = evaluateModeChangePreflight(
                            workspaceId = id,
                            current = workspace,
                            targetMode = nextMode,
                            targetCodemodeMode = nextCodemodeMode,
                            runtimeGate = workspaceRepository.runtimeGate,
                        )
                        if (leavingFreehand && (patch.expectedMode == null || patch.expectedUpdatedAt == null) ||
                            patch.expectedMode != null && patch.expectedMode != workspace.mode ||
                            patch.expectedUpdatedAt != null && patch.expectedUpdatedAt != workspace.updatedAt ||
                            patch.expectedPolicyEpoch != null && patch.expectedPolicyEpoch != preflight.currentPolicyEpoch
                        ) {
                            throw ModeChangeConfirmationRequiredException(preflight, stale = true)
                        }
                        if (checkImpact && preflight.requiresConfirmation && patch.confirmModeChange != true) {
                            throw ModeChangeConfirmationRequiredException(preflight)
                        }
                    }
                    fun mergeTools(field: String, saved: String, edits: Map<String, Boolean>, approval: Boolean): String {
                        val submitted = body[field] as? JsonObject ?: return saved
                        if ("str_replace_editor" !in submitted) return WorkspaceToolEnablement.mergedJson(saved, edits)
                        val current = WorkspaceToolEnablement.parse(saved, invalidValue = approval)
                        val inherited = if (workspace.previousMode == "HARNESS_MINIMAL") {
                            val old = JsonInstant.parseToJsonElement(checkNotNull(workspace.previousWorkspaceConfig)).jsonObject
                            val raw = old[if (approval) "approvals" else "enablement"]?.jsonPrimitive?.contentOrNull
                            runCatching { JsonInstant.parseToJsonElement(requireNotNull(raw)).jsonObject }.getOrNull()
                        } else null
                        val patch = edits.filter { (id, setting) ->
                            val fromEditor = id !in submitted && id in setOf("workspace_read_file", "workspace_write_file", "workspace_edit_file")
                            val fromOriginalSwitch = inherited != null &&
                                (id !in inherited || inherited[id] == JsonPrimitive(!approval)) &&
                                inherited["str_replace_editor"] == JsonPrimitive(approval)
                            !fromEditor || setting == approval || current[id] != approval || fromOriginalSwitch
                        }
                        return WorkspaceToolEnablement.mergedJson(saved, patch)
                    }
                    workspace.withMode(nextMode).copy(
                        name = if (patch.hasName) {
                            patch.name?.trim()?.ifBlank { workspace.name } ?: workspace.name
                        } else {
                            workspace.name
                        },
                        subagentModelId = if (patch.hasSubagentModelId) {
                            patch.subagentModelId
                        } else {
                            workspace.subagentModelId
                        },
                        subagentAllowContext = if (patch.hasSubagentAllowContext) {
                            patch.subagentAllowContext ?: workspace.subagentAllowContext
                        } else {
                            workspace.subagentAllowContext
                        },
                        shellCompatibilityMode = if (patch.hasShellCompatibilityMode) {
                            patch.shellCompatibilityMode ?: workspace.shellCompatibilityMode
                        } else {
                            workspace.shellCompatibilityMode
                        },
                        firstMessageFileSnapshot = patch.firstMessageFileSnapshot ?: workspace.firstMessageFileSnapshot,
                        firstMessageFileSnapshotDepth = patch.firstMessageFileSnapshotDepth ?: workspace.firstMessageFileSnapshotDepth,
                        exposeUpload = patch.exposedMounts["/upload"] ?: workspace.exposeUpload,
                        exposeSkills = patch.exposedMounts["/skills"] ?: workspace.exposeSkills,
                        exposeToolOutputs = patch.exposedMounts["/tool_outputs"]
                            ?: workspace.exposeToolOutputs,
                        toolApprovals = if (patch.toolApprovals.isEmpty()) workspace.toolApprovals
                            else mergeTools("toolApprovals", workspace.toolApprovals, patch.toolApprovals, approval = true),
                        toolEnablement = when {
                            patch.resetToolEnablement -> WorkspaceToolEnablement.validatedJson(emptyMap(), workspace.toolEnablement)
                            patch.hasToolEnablement -> mergeTools(
                                "toolEnablement", workspace.toolEnablement, patch.toolEnablement, approval = false,
                            )
                            else -> workspace.toolEnablement
                        },
                        codemodeMode = nextCodemodeMode.id,
                        codemodeApproval = nextCodemodeApproval.id,
                    ).also { next ->
                        if (patch.hasName && next.name != workspace.name &&
                            workspaceRepository.isNameTaken(next.name, excludeId = id)
                        ) {
                            throw IllegalArgumentException("Workspace name already exists: ${next.name}")
                        }
                    }
                }
            } catch (conflict: ModeChangeConfirmationRequiredException) {
                call.respond(
                    HttpStatusCode.Conflict,
                    WorkspaceModeChangeConflictDto(
                        error = if (conflict.stale) "Refresh the workspace and confirm its current mode"
                            else "Mode change requires user confirmation",
                        errorCode = if (conflict.stale) "WORKSPACE_MODE_STALE_OR_UNCONFIRMED"
                            else "MODE_CHANGE_CONFIRMATION_REQUIRED",
                        preflight = conflict.preflight,
                    )
                )
                return@put
            } catch (error: IllegalArgumentException) {
                // 含 tool_enablement 存储损坏时 mergedJson 的 fail-closed 拒绝
                throw BadRequestException(error.message ?: "Invalid workspace update")
            }) ?: throw NotFoundException("Workspace not found")
            call.respond(updated.toFullDto())
        }

        delete("/{id}") {
            val id = call.parameters["id"] ?: throw BadRequestException("Missing workspace id")
            val skipRemoteKill = when (val raw = call.request.queryParameters["skipRemoteKill"]) {
                null -> false
                "true" -> true
                "false" -> false
                else -> throw BadRequestException("Invalid skipRemoteKill parameter: $raw")
            }
            val targetWorkspace = workspaceRepository.getById(id)
            terminalManager.closeWorkspace(id)
            val deleted = try {
                workspaceRepository.delete(id, skipRemoteSandboxKill = skipRemoteKill)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                if (targetWorkspace?.isSandbox == true && isSandboxDeleteKillFailure(error)) {
                    throw CodedApiException(
                        HttpStatusCode.BadGateway,
                        "SANDBOX_DELETE_KILL_FAILED",
                        error.message ?: "Failed to terminate the remote cloud sandbox instance",
                    )
                }
                throw error
            }
            if (!deleted) throw NotFoundException("Workspace not found")
            call.respond(HttpStatusCode.NoContent)
        }

        // ---- 云沙箱控制面路由（只读探测 / 状态 / 方案 A 保存 / 暂停 / 重置） ----

        post("/sandbox/test") {
            val svc = sandboxService ?: throw BadRequestException("Cloud sandbox workspaces are not enabled")
            val request = call.receive<WorkspaceSandboxUpsertRequest>()
            mapSandboxApiErrors {
                val draft = parseSandboxDraft(request)
                svc.testConnection(workspaceId = null, draft = draft, apiKeyInput = request.apiKey)
            }
            call.respond(WorkspaceSandboxTestResponse(ok = true))
        }

        post("/{id}/sandbox/test") {
            val id = call.parameters["id"] ?: throw BadRequestException("Missing workspace id")
            val workspace = requireWorkspace(workspaceRepository, id)
            if (!workspace.isSandbox) {
                throw BadRequestException("Workspace is not a cloud sandbox workspace")
            }
            val svc = sandboxService ?: throw BadRequestException("Cloud sandbox workspaces are not enabled")
            val request = call.receive<WorkspaceSandboxUpsertRequest>()
            mapSandboxApiErrors {
                val draft = parseSandboxDraft(request)
                svc.testConnection(workspaceId = id, draft = draft, apiKeyInput = request.apiKey)
            }
            call.respond(WorkspaceSandboxTestResponse(ok = true))
        }

        get("/{id}/sandbox") {
            val id = call.parameters["id"] ?: throw BadRequestException("Missing workspace id")
            val workspace = requireWorkspace(workspaceRepository, id)
            if (!workspace.isSandbox) {
                throw BadRequestException("Workspace is not a cloud sandbox workspace")
            }
            val svc = sandboxService ?: throw BadRequestException("Cloud sandbox workspaces are not enabled")
            val refresh = call.request.queryParameters["refresh"]?.toBooleanStrictOrNull() == true
            val snapshot = mapSandboxApiErrors {
                svc.getStatus(id, refreshRemote = refresh)
            } ?: throw NotFoundException("Cloud sandbox configuration not found")
            call.respond(snapshot.toSandboxDto())
        }

        put("/{id}/sandbox") {
            val id = call.parameters["id"] ?: throw BadRequestException("Missing workspace id")
            val workspace = requireWorkspace(workspaceRepository, id)
            if (!workspace.isSandbox) {
                throw BadRequestException("Workspace is not a cloud sandbox workspace")
            }
            val svc = sandboxService ?: throw BadRequestException("Cloud sandbox workspaces are not enabled")
            val request = call.receive<WorkspaceSandboxUpsertRequest>()
            mapSandboxApiErrors {
                val draft = parseSandboxDraft(request)
                svc.saveConfig(
                    workspaceId = id,
                    draft = draft,
                    apiKeyInput = request.apiKey,
                    resetActiveSandbox = request.resetActiveSandbox,
                    forceClearLocalWithoutKill = request.forceClearLocalWithoutKill,
                )
            }
            val refreshed = requireWorkspace(workspaceRepository, id)
            call.respond(refreshed.toFullDto())
        }

        post("/{id}/sandbox/pause") {
            val id = call.parameters["id"] ?: throw BadRequestException("Missing workspace id")
            val workspace = requireWorkspace(workspaceRepository, id)
            if (!workspace.isSandbox) {
                throw BadRequestException("Workspace is not a cloud sandbox workspace")
            }
            val svc = sandboxService ?: throw BadRequestException("Cloud sandbox workspaces are not enabled")
            mapSandboxApiErrors {
                svc.pause(id)
            }
            val snapshot = svc.getStatus(id, refreshRemote = false)
                ?: throw NotFoundException("Cloud sandbox configuration not found")
            call.respond(snapshot.toSandboxDto())
        }

        post("/{id}/sandbox/reset") {
            val id = call.parameters["id"] ?: throw BadRequestException("Missing workspace id")
            val workspace = requireWorkspace(workspaceRepository, id)
            if (!workspace.isSandbox) {
                throw BadRequestException("Workspace is not a cloud sandbox workspace")
            }
            val svc = sandboxService ?: throw BadRequestException("Cloud sandbox workspaces are not enabled")
            val rawBody = call.receiveText()
            val bodyReq = if (rawBody.isBlank()) {
                WorkspaceSandboxResetRequest()
            } else {
                try {
                    JsonInstant.decodeFromString<WorkspaceSandboxResetRequest>(rawBody)
                } catch (_: Exception) {
                    throw BadRequestException("Invalid sandbox reset payload")
                }
            }
            val forceClearLocal = bodyReq.forceClearLocalWithoutKill ||
                call.request.queryParameters["forceClearLocalWithoutKill"]?.toBooleanStrictOrNull() == true
            mapSandboxApiErrors {
                svc.reset(id, forceClearLocalWithoutKill = forceClearLocal)
            }
            val snapshot = svc.getStatus(id, refreshRemote = false)
                ?: throw NotFoundException("Cloud sandbox configuration not found")
            call.respond(snapshot.toSandboxDto())
        }

        post("/{id}/sandbox/clear-uncertain") {
            val id = call.parameters["id"] ?: throw BadRequestException("Missing workspace id")
            val workspace = requireWorkspace(workspaceRepository, id)
            if (!workspace.isSandbox) {
                throw BadRequestException("Workspace is not a cloud sandbox workspace")
            }
            val svc = sandboxService ?: throw BadRequestException("Cloud sandbox workspaces are not enabled")
            svc.clearUncertainCreate(id)
            val snapshot = svc.getStatus(id, refreshRemote = false)
                ?: throw NotFoundException("Cloud sandbox configuration not found")
            call.respond(snapshot.toSandboxDto())
        }

        post("/remote/test") {
            val svc = remoteService ?: throw BadRequestException("Remote SSH workspaces are not enabled")
            val request = call.receive<WorkspaceRemoteProbeRequest>()
            respondRemoteProbe(call, svc, workspaceId = null, request = request)
        }

        post("/remote/browse") {
            val svc = remoteService ?: throw BadRequestException("Remote SSH workspaces are not enabled")
            val request = call.receive<WorkspaceRemoteProbeRequest>()
            val target = request.browsePath?.trim()?.takeIf { it.isNotEmpty() }
                ?: request.remotePath.trim().ifEmpty { "~" }
            respondRemoteProbe(call, svc, workspaceId = null, request = request.copy(browsePath = target))
        }

        get("/{id}/remote") {
            val id = call.parameters["id"] ?: throw BadRequestException("Missing workspace id")
            val workspace = requireWorkspace(workspaceRepository, id)
            if (workspace.isSandbox) {
                call.respond(WorkspaceRemoteStatusResponse(enabled = false))
                return@get
            }
            call.respond(
                WorkspaceRemoteStatusResponse(
                    enabled = workspace.isSsh,
                    remote = remoteService?.getStatus(id)?.toRemoteDto(),
                    converted = localConversion?.hasBaseline(workspace) == true,
                    localFiles = withContext(Dispatchers.IO) { localConversion?.hasUnboundLocalFiles(workspace) == true },
                )
            )
        }

        put("/{id}/remote") {
            val id = call.parameters["id"] ?: throw BadRequestException("Missing workspace id")
            val workspace = requireWorkspace(workspaceRepository, id)
            if (workspace.isSandbox) {
                throw BadRequestException("Remote SSH settings are not supported for cloud sandbox workspaces")
            }
            val svc = remoteService ?: throw BadRequestException("Remote SSH workspaces are not enabled")
            val request = call.receive<WorkspaceRemoteUpsertRequest>()
            try {
                val (draft, secret) = parseRemoteUpsert(request)
                svc.saveAndEnable(id, draft, secret)
            } catch (error: IllegalArgumentException) {
                throw BadRequestException(error.message ?: "Invalid SSH settings")
            } catch (error: NoSuchElementException) {
                throw NotFoundException(error.message ?: "Workspace not found")
            }
            call.respond(
                WorkspaceRemoteStatusResponse(
                    enabled = true,
                    remote = svc.getStatus(id)?.toRemoteDto(),
                )
            )
        }

        delete("/{id}/remote") {
            val id = call.parameters["id"] ?: throw BadRequestException("Missing workspace id")
            val workspace = requireWorkspace(workspaceRepository, id)
            if (workspace.isSandbox) {
                throw BadRequestException("Remote SSH settings are not supported for cloud sandbox workspaces")
            }
            val svc = remoteService ?: throw BadRequestException("Remote SSH workspaces are not enabled")
            val rawClear = call.request.queryParameters["clear"]
            val clearCredentials = when (rawClear) {
                null -> true
                "true" -> true
                "false" -> false
                else -> throw BadRequestException("Invalid clear parameter: $rawClear")
            }
            val disabled = svc.disableRemote(id, clearCredentials = clearCredentials)
            if (!disabled) throw NotFoundException("Workspace not found")
            call.respond(
                WorkspaceRemoteStatusResponse(
                    enabled = false,
                    remote = svc.getStatus(id)?.toRemoteDto(),
                )
            )
        }

        post("/{id}/remote/test") {
            val id = call.parameters["id"] ?: throw BadRequestException("Missing workspace id")
            val workspace = requireWorkspace(workspaceRepository, id)
            if (workspace.isSandbox) {
                throw BadRequestException("Remote SSH settings are not supported for cloud sandbox workspaces")
            }
            val svc = remoteService ?: throw BadRequestException("Remote SSH workspaces are not enabled")
            val request = call.receive<WorkspaceRemoteProbeRequest>()
            respondRemoteProbe(call, svc, workspaceId = id, request = request)
        }

        post("/{id}/remote/browse") {
            val id = call.parameters["id"] ?: throw BadRequestException("Missing workspace id")
            val workspace = requireWorkspace(workspaceRepository, id)
            if (workspace.isSandbox) {
                throw BadRequestException("Remote SSH settings are not supported for cloud sandbox workspaces")
            }
            val svc = remoteService ?: throw BadRequestException("Remote SSH workspaces are not enabled")
            val request = call.receive<WorkspaceRemoteProbeRequest>()
            val target = request.browsePath?.trim()?.takeIf { it.isNotEmpty() }
                ?: request.remotePath.trim().ifEmpty { "~" }
            respondRemoteProbe(call, svc, workspaceId = id, request = request.copy(browsePath = target))
        }

        if (localConversion != null) workspaceLocalTransferRoutes(workspaceRepository, localConversion)

        post("/{id}/runtime-mode-preflight") {
            val id = call.parameters["id"] ?: throw BadRequestException("Missing workspace id")
            val ws = requireWorkspace(workspaceRepository, id)
            if (ws.isSandbox) throw BadRequestException("Local Linux runtime mode is not supported for cloud sandbox workspaces")
            val rt = sharedRuntimeManager() ?: throw BadRequestException("Shared runtime manager is unavailable")
            val req = call.receive<me.rerere.rikkihub.web.dto.RuntimeModePreflightRequest>()
            val res = rt.preflightRuntimeModeSwitch(id, req.mode)
            call.respond(
                me.rerere.rikkihub.web.dto.RuntimeModePreflightDto(
                    allowed = res.allowed,
                    activeModelExecution = res.activeModelExecution,
                    activeCliGeneration = res.activeCliGeneration,
                    requiredFreeBytes = res.requiredFreeBytes,
                    availableFreeBytes = res.availableFreeBytes,
                    insufficientStorage = res.insufficientStorage,
                ),
            )
        }

        post("/{id}/runtime-mode") {
            val id = call.parameters["id"] ?: throw BadRequestException("Missing workspace id")
            val ws = requireWorkspace(workspaceRepository, id)
            if (ws.isSandbox) throw BadRequestException("Local Linux runtime mode is not supported for cloud sandbox workspaces")
            val rt = sharedRuntimeManager() ?: throw BadRequestException("Shared runtime manager is unavailable")
            val req = call.receive<me.rerere.rikkihub.web.dto.RuntimeModeSwitchRequest>()
            try {
                when (req.mode.trim().lowercase()) {
                    "isolated_clone" -> rt.detachSharedToIsolatedClone(id)
                    "isolated_fresh" -> rt.detachSharedToFreshIsolated(id)
                    "merge_to_shared", "shared" -> rt.mergeIsolatedToShared(id)
                    "promote_to_shared" -> rt.promoteWorkspaceToShared(id)
                    "clean_orphan" -> rt.cleanOrphanIsolatedDir(id)
                    else -> throw BadRequestException("Unsupported runtime mode action: ${req.mode}")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: me.rerere.workspace.OrphanIsolatedDirConflictException) {
                throw CodedApiException(
                    HttpStatusCode.Conflict,
                    "ORPHAN_ISOLATED_DIR_EXISTS",
                    e.message ?: "已有独立环境残留，已保留。请先备份，确认不再需要后再清理残留。",
                )
            } catch (e: me.rerere.rikkihub.data.workspace.WorkspaceRuntimeBusyException) {
                throw CodedApiException(
                    HttpStatusCode.Conflict,
                    "WORKSPACE_RUNTIME_BUSY",
                    e.message ?: "Workspace runtime is busy",
                )
            } catch (e: me.rerere.workspace.RootfsCloneException) {
                val code = if (e.sourcePermissionsUnclean) "CLONE_PERMISSIONS_UNCLEAN" else "CLONE_IO_FAILED"
                val safeMsg = e.message?.takeUnless { it.contains("/data/") || it.contains("/storage/") }
                throw CodedApiException(
                    HttpStatusCode.InternalServerError,
                    code,
                    safeMsg ?: "克隆失败",
                )
            } catch (e: java.io.IOException) {
                val safeMsg = e.message?.takeUnless { it.contains("/data/") || it.contains("/storage/") }
                throw CodedApiException(
                    HttpStatusCode.InternalServerError,
                    "RUNTIME_MODE_IO_FAILED",
                    safeMsg ?: "操作失败：底层文件 I/O 错误",
                )
            } catch (e: NoSuchElementException) {
                throw NotFoundException(e.message ?: "Workspace not found")
            } catch (e: IllegalArgumentException) {
                throw BadRequestException(e.message ?: "Unable to switch runtime mode")
            } catch (e: IllegalStateException) {
                throw BadRequestException(e.message ?: "Unable to switch runtime mode")
            }
            val refreshed = requireWorkspace(workspaceRepository, id)
            call.respond(HttpStatusCode.OK, refreshed.toFullDto())
        }

        if (envSetupService != null) {
            get("/{id}/env-setup") {
                val id = call.parameters["id"] ?: throw BadRequestException("Missing workspace id")
                val ws = requireWorkspace(workspaceRepository, id)
                val key = if (ws.isSharedRuntime) me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.RUNTIME_KEY_SHARED else id
                val runCheck = call.request.queryParameters["check"]?.toBooleanStrictOrNull() == true
                val checked = if (runCheck && !ws.remoteEnabled && ws.shellReady) {
                    runCatching { envSetupService.check(id) }.getOrNull()
                } else null
                call.respond(buildEnvSetupDto(key, checked))
            }
            post("/{id}/env-setup") {
                val id = call.parameters["id"] ?: throw BadRequestException("Missing workspace id")
                val ws = requireWorkspace(workspaceRepository, id)
                if (ws.remoteEnabled) throw BadRequestException("Local environment setup is not supported for remote SSH workspaces")
                val req = call.receive<me.rerere.rikkihub.web.dto.EnvSetupStartRequest>()
                val items = req.components.mapNotNull { cid ->
                    me.rerere.rikkihub.data.workspace.WorkspaceEnvItem.entries.firstOrNull { it.id == cid || it.name.equals(cid, ignoreCase = true) }
                }.toSet()
                if (items.isEmpty()) throw BadRequestException("No valid environment components selected")
                val mirror = parseMirrorOrNull(req.mirror) ?: envSetupService.lastMirror
                val key = if (ws.isSharedRuntime) me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.RUNTIME_KEY_SHARED else id
                try {
                    if (ws.isSharedRuntime && req.installSharedIfNeeded && sharedRuntimeManager()?.isSharedReady() != true) {
                        envSetupService.installSharedThenSetup(items = items, mirror = mirror)
                    } else {
                        envSetupService.start(id, items, mirror)
                    }
                } catch (_: me.rerere.rikkihub.data.workspace.WorkspaceEnvSetupAlreadyRunningException) {
                    throw CodedApiException(HttpStatusCode.Conflict, "ENV_SETUP_RUNNING", "Environment setup already running")
                } catch (e: IllegalStateException) {
                    throw BadRequestException(e.message ?: "Unable to start environment setup")
                }
                call.respond(HttpStatusCode.Accepted, buildEnvSetupDto(key))
            }
            delete("/{id}/env-setup") {
                val id = call.parameters["id"] ?: throw BadRequestException("Missing workspace id")
                val ws = requireWorkspace(workspaceRepository, id)
                val key = if (ws.isSharedRuntime) me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.RUNTIME_KEY_SHARED else id
                envSetupService.cancel(key)
                envSetupService.dismiss(key)
                call.respond(HttpStatusCode.OK, buildEnvSetupDto(key))
            }
        }

        if (rootfsInstallService != null) {
            // Web 也能装/重装 rootfs。状态与 App 工作区页共用同一个服务级任务（共享工作区自动映射至全局共享任务并要求替换确认）。
            get("/{id}/rootfs") {
                val id = call.parameters["id"] ?: throw BadRequestException("Missing workspace id")
                val ws = requireWorkspace(workspaceRepository, id)
                call.respond(RootfsInstallStatusDto(rootfsInstallService.stateForWorkspace(id, ws.isSharedRuntime), defaultRootfsUrl()))
            }
            post("/{id}/rootfs") {
                val id = call.parameters["id"] ?: throw BadRequestException("Missing workspace id")
                val workspace = requireWorkspace(workspaceRepository, id)
                if (workspace.remoteEnabled) {
                    throw BadRequestException("Rootfs installation is not supported for remote SSH workspaces")
                }
                val rawBody = call.receiveText()
                val confirmReplace = runCatching {
                    val obj = JsonInstant.parseToJsonElement(rawBody).jsonObject
                    obj["confirmReplace"]?.jsonPrimitive?.booleanOrNull == true
                }.getOrDefault(false)
                val rt = sharedRuntimeManager()
                if (workspace.isSharedRuntime && rt?.isSharedReady() == true && !confirmReplace) {
                    val snap = rt.refreshSharedSnapshot()
                    call.respond(
                        HttpStatusCode.Conflict,
                        me.rerere.rikkihub.web.dto.SharedRuntimeReplaceConflictDto(
                            error = "Replacing the global shared Linux runtime requires confirmation",
                            sharedWorkspaceIds = snap.sharedWorkspaceIds,
                            hasSharedCliState = snap.hasSharedCliState,
                        ),
                    )
                    return@post
                }
                val url = parseRootfsInstallUrl(rawBody) ?: defaultRootfsUrl()
                if (workspace.isSharedRuntime) rootfsInstallService.dismissShared() else rootfsInstallService.dismiss(id)
                val state = try {
                    rootfsInstallService.start(id, url)
                } catch (_: RootfsInstallAlreadyRunningException) {
                    throw CodedApiException(HttpStatusCode.Conflict, "ROOTFS_INSTALLING", "Rootfs install already running")
                } catch (e: IllegalStateException) {
                    throw BadRequestException(e.message ?: "Rootfs installation is not allowed")
                }
                call.respond(HttpStatusCode.Accepted, RootfsInstallStatusDto(state.copy(workspaceId = id), defaultRootfsUrl()))
            }
            delete("/{id}/rootfs") {
                val id = call.parameters["id"] ?: throw BadRequestException("Missing workspace id")
                val ws = requireWorkspace(workspaceRepository, id)
                if (ws.isSharedRuntime) {
                    rootfsInstallService.cancelShared()
                    rootfsInstallService.dismissShared()
                } else {
                    rootfsInstallService.cancel(id)
                    rootfsInstallService.dismiss(id)
                }
                call.respond(RootfsInstallStatusDto(rootfsInstallService.stateForWorkspace(id, ws.isSharedRuntime), defaultRootfsUrl()))
            }
        }

        get("/{id}/files") {
            val id = call.parameters["id"] ?: throw BadRequestException("Missing workspace id")
            requireWorkspace(workspaceRepository, id)
            val area = parseArea(call.request.queryParameters["area"])
            val path = call.request.queryParameters["path"].orEmpty()
            val noWake = call.request.queryParameters["noWake"]?.toBooleanStrictOrNull() == true
            val entries = workspaceFileApiOperation {
                if (noWake) {
                    try {
                        workspaceRepository.listFilesWithoutWake(id, area, path)
                    } catch (_: SandboxNotCreatedException) {
                        emptyList()
                    }
                } else {
                    workspaceRepository.listFiles(id, area, path)
                }
            }
            call.respond(
                WorkspaceFileListResponse(
                    area = area.name,
                    path = path,
                    entries = entries.map { it.toDto() },
                )
            )
        }

        post("/{id}/files/mkdir") {
            val id = call.parameters["id"] ?: throw BadRequestException("Missing workspace id")
            val workspace = requireWorkspace(workspaceRepository, id)
            val area = parseArea(call.request.queryParameters["area"])
            if (area == WorkspaceStorageArea.LINUX && !workspace.shellReady) {
                throw BadRequestException("Linux environment is not installed")
            }
            val request = readWorkspaceDirectoryRequest(call)
            if (request.exclusive && area != WorkspaceStorageArea.FILES) {
                throw BadRequestException("Exclusive directory creation requires the files area")
            }
            val entry = workspaceFileApiOperation {
                if (request.exclusive) workspaceRepository.createDirectory(id, request.path)
                else workspaceRepository.mkdir(id, area, request.path)
            }
            call.respond(HttpStatusCode.Created, entry.toDto())
        }

        get("/{id}/files/content") {
            val id = call.parameters["id"] ?: throw BadRequestException("Missing workspace id")
            val workspace = requireWorkspace(workspaceRepository, id)
            val area = parseArea(call.request.queryParameters["area"])
            val path = call.request.queryParameters["path"].orEmpty()
            if (path.isBlank()) throw BadRequestException("Missing file path")
            val snapshot = workspaceFileApiOperation {
                workspaceRepository.readTextSnapshotForPreview(id, area, path)
            }
            call.respond(
                WorkspaceFileContentDto(
                    path = path,
                    area = area.name,
                    content = snapshot.content,
                    editable = true,
                    revision = snapshot.revision,
                    runtimeKey = if (area == WorkspaceStorageArea.LINUX) workspaceRepository.runtimeKeyOf(workspace) else null,
                )
            )
        }

        put("/{id}/files/content") {
            val id = call.parameters["id"] ?: throw BadRequestException("Missing workspace id")
            requireWorkspace(workspaceRepository, id)
            val area = parseArea(call.request.queryParameters["area"])
            // Do not silently rewrite a requested creation name (including whitespace).
            val path = call.request.queryParameters["path"].orEmpty()
            if (path.isBlank()) throw BadRequestException("Missing file path")
            val request = readWorkspaceFileWriteRequest(call)
            val entry = workspaceFileApiOperation {
                if (request.expectedRevision != null) {
                    val saved = workspaceRepository.writeTextWithRevision(
                        id, path, request.content, request.expectedRevision, area, call.request.queryParameters["runtimeKey"],
                    )
                    saved.entry.toDto().copy(revision = saved.revision)
                } else {
                    if (area == WorkspaceStorageArea.LINUX) throw BadRequestException("Missing file revision")
                    // Legacy clients/tools retain the explicit old overwrite contract.
                    workspaceRepository.writeText(id, path, request.content, request.overwrite).toDto()
                }
            }
            call.respond(entry)
        }

        get("/{id}/files/download") {
            val id = call.parameters["id"] ?: throw BadRequestException("Missing workspace id")
            val workspace = requireWorkspace(workspaceRepository, id)
            val area = parseArea(call.request.queryParameters["area"])
            val path = call.request.queryParameters["path"].orEmpty()
            if (path.isBlank()) throw BadRequestException("Missing file path")
            val fileName = path.substringAfterLast('/').ifBlank { "file" }
            val encodedName = URLEncoder.encode(fileName, StandardCharsets.UTF_8).replace("+", "%20")
            val disposition = "attachment; filename*=UTF-8''$encodedName"
            if (
                area == WorkspaceStorageArea.FILES && !workspace.remoteEnabled &&
                call.request.queryParameters["withRevision"]?.toBooleanStrictOrNull() == true
            ) {
                workspaceFileApiOperation {
                    withContext(Dispatchers.IO) {
                        val root = checkNotNull(workspaceRepository.localFilesDir(id))
                        archiveTempDir.mkdirs()
                        val snapshot = File.createTempFile("workspace-download-", ".tmp", archiveTempDir)
                        try {
                            val revision = snapshot.outputStream().use { output ->
                                WorkspaceFileSystem().copyWithRevision(root, path, output)
                            }
                            call.response.header(HttpHeaders.ContentDisposition, disposition)
                            call.response.header(HttpHeaders.CacheControl, "no-store")
                            call.response.header("X-File-Revision", revision)
                            call.respond(LocalFileContent(snapshot, ContentType.parse(guessContentType(fileName))))
                        } finally {
                            snapshot.delete()
                        }
                    }
                }
                return@get
            }
            // 先校验存在且为文件再写响应头, 否则错误只会在 body 输出流里才暴露
            workspaceFileApiOperation {
                workspaceRepository.fileSize(id, area, path)
            }
            call.response.header("Content-Disposition", disposition)
            call.response.header("Content-Type", guessContentType(fileName))
            call.respondOutputStream {
                // Streamed from the backend; it closes its stream, not Ktor's.
                val sink = object : java.io.FilterOutputStream(this) {
                    override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
                    override fun close() = flush()
                }
                workspaceRepository.exportFile(id = id, area = area, path = path, outputStream = sink)
            }
        }

        // 聊天里模型写的 Markdown 图片（/workspace/out.png、/tmp/plot.png）：按模型看到的路径与「仅此目录」取图；全程持共享运行时租约
        get("/{id}/rootfs-file") {
            val id = call.parameters["id"] ?: throw BadRequestException("Missing workspace id")
            val workspace = requireWorkspace(workspaceRepository, id)
            val request = parseRootfsImageRequest(
                path = call.request.queryParameters["path"],
                scope = call.request.queryParameters["scope"],
            )
            val lease = if (!workspace.remoteEnabled) {
                sharedRuntimeManager()?.coordinator?.acquireLease(workspaceRepository.runtimeKeyOf(workspace))
            } else null
            try {
                // 范围外、越界、未装 Linux、云沙箱未运行或不存在一律同一个 404，绝不唤醒暂停沙箱计费
                val info = try {
                    workspaceRepository.statRootfsWithoutWake(id, request.path, request.filesScope)
                } catch (_: IllegalArgumentException) {
                    throw NotFoundException("File not found")
                } catch (_: IllegalStateException) {
                    throw NotFoundException("File not found")
                } catch (_: SandboxNotCreatedException) {
                    throw NotFoundException("File not found")
                } catch (_: SandboxPausedException) {
                    throw NotFoundException("File not found")
                } catch (_: SandboxLostException) {
                    throw NotFoundException("File not found")
                } catch (_: SandboxConfigMissingException) {
                    throw NotFoundException("File not found")
                }
                if (!info.isFile) throw NotFoundException("File not found")
                if (info.sizeBytes > MAX_ROOTFS_IMAGE_BYTES) throw BadRequestException("Image is too large to show")

                val etag = rootfsImageEtag(info.sizeBytes, info.updatedAt)
                call.response.header(HttpHeaders.ETag, etag)
                call.response.header(HttpHeaders.CacheControl, "private, no-cache")
                // 仅供 <img> 使用：即使直接打开也不执行任何内容
                call.response.header("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; sandbox")
                if (request.forceAttachment) {
                    call.response.header(HttpHeaders.ContentDisposition, ContentDisposition.Attachment.toString())
                }
                if (rootfsImageEtagMatches(call.request.headers[HttpHeaders.IfNoneMatch], etag)) {
                    call.respond(HttpStatusCode.NotModified)
                    return@get
                }
                call.respondOutputStream(ContentType.parse(request.contentType)) {
                    val sink = object : java.io.FilterOutputStream(this) {
                        override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
                        override fun close() = flush()
                    }
                    workspaceRepository.exportRootfsFileWithoutWake(
                        id = id,
                        path = request.path,
                        outputStream = sink,
                        filesScope = request.filesScope,
                    )
                }
            } finally {
                lease?.close()
            }
        }

        // 聊天里模型写的工作区文件链接（file:///workspace/...、/workspace/...）：支持只读文本/图片/二进制识别与安全附件下载
        get("/{id}/rootfs-preview") {
            val id = call.parameters["id"] ?: throw BadRequestException("Missing workspace id")
            val workspace = requireWorkspace(workspaceRepository, id)
            val request = parseRootfsPreviewRequest(
                path = call.request.queryParameters["path"],
                fallbackPath = call.request.queryParameters["fallbackPath"],
                scope = call.request.queryParameters["scope"],
                raw = call.request.queryParameters["raw"],
            )

            fun sanitizePreviewFileName(guestPath: String): String {
                val rawName = guestPath.substringAfterLast('/').trim()
                val cleaned = rawName.replace('/', '_').replace('\\', '_').replace("\u0000", "")
                return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") "file" else cleaned
            }

            fun mapRootfsPreviewError(error: Throwable): ApiException {
                if (error is ApiException) return error
                when (error) {
                    is SandboxPausedException -> return CodedApiException(
                        HttpStatusCode.Conflict,
                        "SANDBOX_PAUSED",
                        error.message ?: "Cloud sandbox is paused",
                    )
                    is SandboxLostException -> return CodedApiException(
                        HttpStatusCode.Conflict,
                        "SANDBOX_LOST",
                        error.message ?: "Cloud sandbox expired or was lost; reset it first",
                    )
                    is SandboxConfigMissingException -> return CodedApiException(
                        HttpStatusCode.Conflict,
                        "SANDBOX_CONFIG_MISSING",
                        error.message ?: "Cloud sandbox is not configured",
                    )
                    is SandboxNotCreatedException -> return NotFoundException("File not found")
                }
                val msg = error.message.orEmpty()
                val outOfScope = (request.filesScope != null && msg.contains(me.rerere.workspace.WorkspaceFilesScope.outsideMessage(request.filesScope))) ||
                    (msg.contains("outside", ignoreCase = true) && (msg.contains("scope", ignoreCase = true) || msg.contains("directory", ignoreCase = true))) ||
                    msg.contains("not available in this", ignoreCase = true) ||
                    msg.contains("reserved", ignoreCase = true) ||
                    (error is SshOperationException && error.reason == SshOperationException.Reason.PERMISSION_DENIED)
                if (outOfScope) {
                    return CodedApiException(
                        HttpStatusCode.Forbidden,
                        "WORKSPACE_OUT_OF_SCOPE",
                        "File is outside the allowed workspace directory",
                    )
                }
                val notFound = error is java.io.FileNotFoundException ||
                    error is java.nio.file.NoSuchFileException ||
                    (error is SshOperationException && error.reason == SshOperationException.Reason.PATH_NOT_FOUND) ||
                    msg.contains("not found", ignoreCase = true) ||
                    msg.contains("does not exist", ignoreCase = true) ||
                    msg.contains("No such file", ignoreCase = true) ||
                    msg.contains("Linux environment is not installed", ignoreCase = true)
                if (notFound) {
                    return NotFoundException("File not found")
                }
                if (error is IllegalArgumentException) {
                    return BadRequestException("Invalid workspace file path")
                }
                return CodedApiException(
                    HttpStatusCode.BadGateway,
                    "WORKSPACE_PREVIEW_IO_ERROR",
                    "Unable to read workspace file",
                )
            }

            try {
                if (request.raw) {
                    val lease = if (!workspace.remoteEnabled) {
                        sharedRuntimeManager()?.coordinator?.acquireLease(workspaceRepository.runtimeKeyOf(workspace))
                    } else null
                    try {
                        val primaryStat = runCatching { workspaceRepository.statRootfsWithoutWake(id, request.path, request.filesScope) }
                        val (targetPath, info) = if (
                            request.fallbackPath != null &&
                            (primaryStat.isFailure || primaryStat.getOrNull()?.let { !it.exists || !it.isFile } == true)
                        ) {
                            val altStat = runCatching { workspaceRepository.statRootfsWithoutWake(id, request.fallbackPath, request.filesScope) }
                            if (altStat.getOrNull()?.let { it.exists && it.isFile } == true) {
                                request.fallbackPath to altStat.getOrThrow()
                            } else {
                                request.path to primaryStat.getOrThrow()
                            }
                        } else {
                            request.path to primaryStat.getOrThrow()
                        }
                        if (!info.exists || !info.isFile) throw NotFoundException("File not found")
                        val fileName = sanitizePreviewFileName(targetPath)
                        val asciiFallback = fileName.map { ch ->
                            if (ch.code in 0x20..0x7E && ch != '"' && ch != '\\') ch else '_'
                        }.joinToString("").ifBlank { "file" }
                        val encodedName = URLEncoder.encode(fileName, StandardCharsets.UTF_8).replace("+", "%20")
                        call.response.header(
                            HttpHeaders.ContentDisposition,
                            "attachment; filename=\"$asciiFallback\"; filename*=UTF-8''$encodedName",
                        )
                        call.response.header(HttpHeaders.CacheControl, "private, no-cache")
                        call.response.header("Content-Security-Policy", "default-src 'none'; sandbox")
                        call.response.header("X-Content-Type-Options", "nosniff")
                        call.respondOutputStream(ContentType.Application.OctetStream) {
                            val sink = object : java.io.FilterOutputStream(this) {
                                override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
                                override fun close() = flush()
                            }
                            workspaceRepository.exportRootfsFileWithoutWake(
                                id = id,
                                path = targetPath,
                                outputStream = sink,
                                filesScope = request.filesScope,
                            )
                        }
                    } finally {
                        lease?.close()
                    }
                    return@get
                }

                // Image extensions do not need their payload fetched into JSON; statRootfsWithoutWake validates existence & scope without waking cloud sandboxes.
                val primaryExt = request.path.substringAfterLast('/').substringAfterLast('.', "").lowercase()
                if (isRootfsImageExtension(primaryExt)) {
                    val lease = if (!workspace.remoteEnabled) {
                        sharedRuntimeManager()?.coordinator?.acquireLease(workspaceRepository.runtimeKeyOf(workspace))
                    } else null
                    val (targetPath, info) = try {
                        val primaryStat = runCatching { workspaceRepository.statRootfsWithoutWake(id, request.path, request.filesScope) }
                        if (
                            request.fallbackPath != null &&
                            (primaryStat.isFailure || primaryStat.getOrNull()?.let { !it.exists || !it.isFile } == true)
                        ) {
                            val altStat = runCatching { workspaceRepository.statRootfsWithoutWake(id, request.fallbackPath, request.filesScope) }
                            if (altStat.getOrNull()?.let { it.exists && it.isFile } == true) {
                                request.fallbackPath to altStat.getOrThrow()
                            } else {
                                request.path to primaryStat.getOrThrow()
                            }
                        } else {
                            request.path to primaryStat.getOrThrow()
                        }
                    } finally {
                        lease?.close()
                    }
                    if (!info.exists || !info.isFile) throw NotFoundException("File not found")
                    val resolvedExt = targetPath.substringAfterLast('/').substringAfterLast('.', "").lowercase()
                    if (isRootfsImageExtension(resolvedExt)) {
                        call.response.header(HttpHeaders.CacheControl, "private, no-cache")
                        call.respond(
                            WorkspaceRootfsPreviewDto(
                                kind = "image",
                                fileName = sanitizePreviewFileName(targetPath),
                                guestPath = targetPath,
                                sizeBytes = info.sizeBytes,
                            )
                        )
                        return@get
                    }
                }

                val result = workspaceRepository.readRootfsPreview(
                    id = id,
                    path = request.path,
                    maxBytes = MAX_ROOTFS_TEXT_PREVIEW_BYTES,
                    filesScope = request.filesScope,
                    fallbackPath = request.fallbackPath,
                )
                val fileName = sanitizePreviewFileName(result.resolvedPath)
                val resolvedExt = result.resolvedPath.substringAfterLast('/').substringAfterLast('.', "").lowercase()
                val dto = when {
                    isRootfsImageExtension(resolvedExt) -> WorkspaceRootfsPreviewDto(
                        kind = "image",
                        fileName = fileName,
                        guestPath = result.resolvedPath,
                        sizeBytes = result.sizeBytes,
                    )
                    result.tooLarge || result.bytes == null -> WorkspaceRootfsPreviewDto(
                        kind = "too_large",
                        fileName = fileName,
                        guestPath = result.resolvedPath,
                        sizeBytes = result.sizeBytes,
                    )
                    else -> {
                        val decodedText = runCatching {
                            result.bytes.decodeToString(throwOnInvalidSequence = true)
                        }.getOrNull()?.removePrefix("\uFEFF")?.takeUnless { '\u0000' in it }
                        if (decodedText != null) {
                            WorkspaceRootfsPreviewDto(
                                kind = "text",
                                fileName = fileName,
                                guestPath = result.resolvedPath,
                                sizeBytes = result.sizeBytes,
                                text = decodedText,
                            )
                        } else {
                            WorkspaceRootfsPreviewDto(
                                kind = "binary",
                                fileName = fileName,
                                guestPath = result.resolvedPath,
                                sizeBytes = result.sizeBytes,
                            )
                        }
                    }
                }
                call.response.header(HttpHeaders.CacheControl, "private, no-cache")
                call.respond(dto)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                throw mapRootfsPreviewError(error)
            }
        }

        post("/{id}/files/upload") {
            val id = call.parameters["id"] ?: throw BadRequestException("Missing workspace id")
            val workspace = requireWorkspace(workspaceRepository, id)
            val area = parseArea(call.request.queryParameters["area"])
            if (area == WorkspaceStorageArea.LINUX && !workspace.shellReady) {
                throw BadRequestException("Linux environment is not installed")
            }
            val destination = call.request.queryParameters["path"].orEmpty()
            val multipart = call.receiveMultipart()
            var uploaded: me.rerere.workspace.WorkspaceFileEntry? = null
            while (true) {
                val part = multipart.readPart() ?: break
                try {
                    if (part is PartData.FileItem) {
                        val originalFileName = part.originalFileName?.takeIf { it.isNotBlank() } ?: "file"
                        val fileName = sanitizeDisplayName(originalFileName)
                        // 直传 InputStream, 不整段进内存; 首读与导入均在 Dispatchers.IO 下沉避免阻塞 Ktor call 线程
                        uploaded = withContext(Dispatchers.IO) {
                            PushbackInputStream(part.provider().toInputStream(), 1).use { rawInput ->
                                val first = rawInput.read()
                                if (first < 0) throw BadRequestException("Uploaded file is empty")
                                rawInput.unread(first)
                                workspaceFileApiOperation {
                                    workspaceRepository.importFile(
                                        id = id,
                                        area = area,
                                        destinationPath = destination,
                                        fileName = fileName,
                                        inputStream = SizeLimitedInputStream(rawInput, MAX_UPLOAD_FILE_SIZE_BYTES),
                                    )
                                }
                            }
                        }
                    }
                } finally {
                    part.release()
                }
            }
            val entry = uploaded ?: throw BadRequestException("No files uploaded")
            call.respond(HttpStatusCode.Created, entry.toDto())
        }

        post("/{id}/files/move") {
            val id = call.parameters["id"] ?: throw BadRequestException("Missing workspace id")
            requireWorkspace(workspaceRepository, id)
            val area = parseArea(call.request.queryParameters["area"])
            if (area != WorkspaceStorageArea.FILES) {
                throw BadRequestException("Moving files requires the files area")
            }
            val request = call.receive<MoveWorkspaceFileRequest>()
            val source = request.source.trim()
            val target = request.target.trim()
            if (source.isBlank() || target.isBlank()) throw BadRequestException("Missing source or target path")
            try {
                workspaceRepository.moveFile(id, source, target, request.overwrite)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                sshApiErrorOrNull(error)?.let { throw it }
                if (error is UnsupportedOperationException) {
                    throw BadRequestException("Operation is not supported for this workspace area")
                }
                if (error is IllegalArgumentException) {
                    throw BadRequestException(error.message ?: "Unable to move file")
                }
                throw error
            }
            call.respond(MoveWorkspaceFileResponse(source = source, target = target))
        }

        // 移动/复制到某个工作区（可为本工作区）的 FILES 文件夹：保留原名、重名自动改名、逐项结果。
        // 整次请求的错误（目标工作区/文件夹不存在等）走 HTTP 状态码；单项失败放在 items 里。
        post("/{id}/files/transfer") {
            val id = call.parameters["id"] ?: throw BadRequestException("Missing workspace id")
            val workspace = requireWorkspace(workspaceRepository, id)
            val request = call.receive<TransferWorkspaceFilesRequest>()
            val mode = when (request.mode) {
                "move" -> WorkspaceTransferMode.MOVE
                "copy" -> WorkspaceTransferMode.COPY
                else -> throw BadRequestException("mode must be \"move\" or \"copy\"")
            }
            val paths = validateTransferPaths(request.paths)
            val targetId = request.targetWorkspaceId?.trim()?.takeIf { it.isNotEmpty() } ?: id
            val target = if (targetId == id) workspace else requireWorkspace(workspaceRepository, targetId)
            val targetDir = request.targetDir.trim()
            val sanitize = { message: String? ->
                sanitizeWorkspaceHostPaths(sanitizeWorkspaceHostPaths(message, workspace.root), target.root)
            }
            val result = try {
                workspaceRepository.transferFiles(id, paths, targetId, targetDir, mode)
            } catch (error: CancellationException) {
                throw error
            } catch (error: WorkspaceTransferWorkspaceNotFoundException) {
                throw NotFoundException("Workspace not found")
            } catch (error: WorkspaceFileOperationException) {
                throw when (error.code) {
                    WorkspaceFileOperationException.PARENT_NOT_FOUND ->
                        CodedApiException(HttpStatusCode.NotFound, "TRANSFER_TARGET_NOT_FOUND", "Destination folder not found")
                    WorkspaceFileOperationException.PARENT_NOT_DIRECTORY ->
                        CodedApiException(HttpStatusCode.BadRequest, "TRANSFER_TARGET_NOT_DIRECTORY", "Destination is not a folder")
                    else -> BadRequestException(sanitize(error.message).ifBlank { "Unable to transfer files" })
                }
            } catch (error: IllegalArgumentException) {
                throw BadRequestException(sanitize(error.message).ifBlank { "Unable to transfer files" })
            } catch (error: Throwable) {
                if (error is ApiException) throw error
                sshApiErrorOrNull(error)?.let { throw it }
                if (error is UnsupportedOperationException) {
                    throw BadRequestException("Operation is not supported for this workspace area")
                }
                throw RuntimeException("Workspace transfer failed")
            }
            call.respond(
                TransferWorkspaceFilesResponse(
                    targetWorkspaceId = targetId,
                    targetDir = targetDir.trim('/'),
                    items = result.items.map { item ->
                        WorkspaceTransferItemDto(
                            source = item.source,
                            ok = item.ok,
                            target = item.target,
                            isDirectory = item.isDirectory,
                            renamed = item.renamed,
                            skippedLinks = item.skippedLinks,
                            errorCode = item.errorCode,
                            error = item.error?.let { sanitize(it) },
                        )
                    },
                ),
            )
        }

        // 解压 FILES 区的压缩包到它所在目录；密码/编码可选，错误码见 workspaceFileApiError。
        post("/{id}/files/extract") {
            val id = call.parameters["id"] ?: throw BadRequestException("Missing workspace id")
            requireWorkspace(workspaceRepository, id)
            val request = call.receive<ExtractWorkspaceArchiveRequest>()
            val path = request.path
            if (path.isBlank()) throw BadRequestException("Missing path")
            val result = workspaceFileApiOperation {
                workspaceRepository.extractArchive(
                    id = id,
                    path = path,
                    password = request.password?.takeIf { it.isNotEmpty() }?.toCharArray(),
                    nameEncoding = request.nameEncoding,
                )
            }
            call.respond(result)
        }

        delete("/{id}/files") {
            val id = call.parameters["id"] ?: throw BadRequestException("Missing workspace id")
            val workspace = requireWorkspace(workspaceRepository, id)
            val area = parseArea(call.request.queryParameters["area"])
            if (area == WorkspaceStorageArea.LINUX && !workspace.shellReady) {
                throw BadRequestException("Linux environment is not installed")
            }
            val path = call.request.queryParameters["path"].orEmpty()
            if (path.isBlank()) throw BadRequestException("Missing file path")
            val recursive = call.request.queryParameters["recursive"]?.toBooleanStrictOrNull() ?: false
            val lockKey = if (area == WorkspaceStorageArea.LINUX) workspaceRepository.runtimeKeyOf(workspace) else id
            val deleted = fileOpLocks.withLock(lockKey, area.name) {
                try {
                    workspaceRepository.deleteFile(id, area, path, recursive)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    sshApiErrorOrNull(error)?.let { throw it }
                    if (error is UnsupportedOperationException) {
                        throw BadRequestException("Operation is not supported for this workspace area")
                    }
                    if (error is IllegalArgumentException) {
                        throw BadRequestException(
                            sanitizeWorkspaceHostPaths(error.message, workspace.root)
                                .ifBlank { "Unable to delete file" }
                        )
                    }
                    throw error
                }
            }
            if (!deleted) throw NotFoundException("File not found")
            call.respond(HttpStatusCode.NoContent)
        }

        post("/{id}/files/batch-delete") {
            val id = call.parameters["id"] ?: throw BadRequestException("Missing workspace id")
            val workspace = requireWorkspace(workspaceRepository, id)
            val area = parseArea(call.request.queryParameters["area"])
            if (area == WorkspaceStorageArea.LINUX && !workspace.shellReady) {
                throw BadRequestException("Linux environment is not installed")
            }
            val paths = parseWorkspaceSelectionOrRespond(call) ?: return@post
            val lockKey = if (area == WorkspaceStorageArea.LINUX) workspaceRepository.runtimeKeyOf(workspace) else id
            val result = fileOpLocks.withLock(lockKey, area.name) {
                try {
                    // 模块层先把全部选中项验完 (存在/越界/根/符号链接) 再动手,
                    // 任一无效则一项都不删, 直接 400
                    workspaceRepository.deleteFiles(id, area, paths)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: IllegalArgumentException) {
                    throw BadRequestException(
                        sanitizeWorkspaceHostPaths(error.message, workspace.root)
                            .ifBlank { "Unable to delete selection" }
                    )
                } catch (error: IllegalStateException) {
                    sshApiErrorOrNull(error)?.let { throw it }
                    if (error.message?.contains("not found", ignoreCase = true) == true) {
                        throw NotFoundException("Workspace not found")
                    }
                    // 未知 IO 错误消息可能含宿主绝对路径, 不落全局 cause.message 兜底
                    throw RuntimeException("Workspace batch delete failed")
                } catch (error: Throwable) {
                    if (error is ApiException) throw error
                    sshApiErrorOrNull(error)?.let { throw it }
                    if (error is UnsupportedOperationException) {
                        throw BadRequestException("Operation is not supported for this workspace area")
                    }
                    throw RuntimeException("Workspace batch delete failed")
                }
            }
            call.respond(
                WorkspaceBatchDeleteResponse(
                    deletedPaths = result.deletedPaths,
                    failures = result.failures.map {
                        WorkspaceBatchDeleteFailureDto(
                            path = it.path,
                            error = sanitizeWorkspaceHostPaths(it.error, workspace.root),
                        )
                    },
                )
            )
        }

        post("/{id}/files/archive") {
            val id = call.parameters["id"] ?: throw BadRequestException("Missing workspace id")
            val workspace = requireWorkspace(workspaceRepository, id)
            val area = parseArea(call.request.queryParameters["area"])
            val paths = parseWorkspaceSelectionOrRespond(call) ?: return@post
            // 并发许可在锁前拿, 等锁排队不占归档名额
            if (!archivePermits.tryAcquire()) {
                throw TooManyRequestsException("Too many concurrent archive exports")
            }
            try {
                val lockKey = if (area == WorkspaceStorageArea.LINUX) workspaceRepository.runtimeKeyOf(workspace) else id
                fileOpLocks.withLock(lockKey, area.name) {
                    // 预检: 选中项存在性/条目数/源总大小, 在动盘前先拒绝
                    measureWorkspaceSelection(
                        relPaths = paths,
                        listDir = { rel ->
                            workspaceRepository.listFiles(id, area, rel)
                        },
                        fileSize = { rel ->
                            workspaceRepository.fileSize(id, area, rel)
                        },
                    )
                    // 先在临时文件里完整生成 ZIP, 成功后才响应;
                    // 绝不 respondOutputStream 先发 200 再跑可能失败的归档
                    val tmp = writeArchiveToTempFile(archiveTempDir) { out ->
                        workspaceRepository.exportArchive(id, area, paths, out)
                    }
                    try {
                        val zipName = sanitizeDisplayName(workspace.name)
                            .ifBlank { "workspace" } + ".zip"
                        val encoded = URLEncoder.encode(zipName, StandardCharsets.UTF_8)
                            .replace("+", "%20")
                        call.response.header(
                            "Content-Disposition",
                            "attachment; filename*=UTF-8''$encoded"
                        )
                        // LocalFileContent 的写出在 respond 管线内完成;
                        // finally 才回收临时文件, 失败/取消也一样走这里
                        call.respond(LocalFileContent(tmp, ContentType.Application.Zip))
                    } finally {
                        withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                            tmp.delete()
                        }
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                // 未知 IO/500 绝不能落 StatusPages 的 cause.message 兜底
                // (可能含宿主绝对路径) —— 统一走映射函数, 400/413 保具体提示,
                // 其余一律脱敏后的通用文案; ApiException 保留原状态码重抛
                val mapped = workspaceBatchError(error, workspace.root)
                if (error is ApiException) throw error
                call.respond(mapped.status, ErrorResponse(mapped.message, mapped.status.value))
            } finally {
                archivePermits.release()
            }
        }

        post("/{id}/terminal/sessions") {
            val id = call.parameters["id"] ?: throw BadRequestException("Missing workspace id")
            val cols = call.request.queryParameters["cols"]?.toIntOrNull() ?: 80
            val rows = call.request.queryParameters["rows"]?.toIntOrNull() ?: 24
            val session = try {
                // createSession 内部已校验 workspace 存在/shell ready, 不再重复 getById
                terminalManager.createSession(id, cols, rows)
            } catch (error: IllegalArgumentException) {
                throw BadRequestException(error.message ?: "Unable to start terminal")
            } catch (error: IllegalStateException) {
                throw BadRequestException(error.message ?: "Unable to start terminal")
            }
            call.respond(
                HttpStatusCode.Created,
                WorkspaceTerminalSessionDto(
                    id = session.id,
                    workspaceId = session.workspaceId,
                    createdAt = session.createdAt,
                    cols = session.cols,
                    rows = session.rows,
                )
            )
        }

        webSocket("/{id}/terminal/sessions/{sessionId}") {
            val workspaceId = call.parameters["id"] ?: run {
                close(CloseReason(CloseReason.Codes.CANNOT_ACCEPT, "Missing workspace id"))
                return@webSocket
            }
            val sessionId = call.parameters["sessionId"] ?: run {
                close(CloseReason(CloseReason.Codes.CANNOT_ACCEPT, "Missing session id"))
                return@webSocket
            }
            val live = try {
                terminalManager.get(sessionId)
            } catch (_: NotFoundException) {
                close(CloseReason(CloseReason.Codes.CANNOT_ACCEPT, "Terminal session not found"))
                return@webSocket
            }
            if (live.workspaceId != workspaceId) {
                close(CloseReason(CloseReason.Codes.CANNOT_ACCEPT, "Workspace mismatch"))
                return@webSocket
            }
            relayTerminal(terminalManager, live)
        }
    }

    // 设备目录直连: /workspaces/{id}/device/* —— 顶层挂载, 嵌在 /workspaces
    // 里会叠加出 /workspaces/workspaces 前缀。默认 null 时完全不挂, 走全局 404。
    if (deviceService != null && deviceStorage != null) {
        workspaceDeviceRoutes(workspaceRepository, deviceService, deviceStorage)
    }
}

/**
 * 批量选中请求的统一入口: 有界读 body → 严格 schema → 词法归一化去重.
 * 413 限额直接在这里回包返回 null; 400 schema/路径错走 BadRequestException → StatusPages.
 */
private suspend fun parseWorkspaceSelectionOrRespond(call: ApplicationCall): List<String>? {
    return try {
        val body = readWorkspaceSelectionBody(call)
        normalizeWorkspaceSelectionPaths(extractWorkspaceSelectionPaths(body))
    } catch (error: WorkspaceSelectionLimitException) {
        call.respond(
            HttpStatusCode.PayloadTooLarge,
            ErrorResponse(error.message ?: "Request too large", 413)
        )
        null
    }
}

private suspend fun requireWorkspace(
    workspaceRepository: WorkspaceRepository,
    id: String?,
): me.rerere.rikkihub.data.db.entity.WorkspaceEntity {
    if (id.isNullOrBlank()) throw BadRequestException("Missing workspace id")
    return workspaceRepository.getById(id) ?: throw NotFoundException("Workspace not found")
}

private fun parseArea(raw: String?): WorkspaceStorageArea {
    if (raw.isNullOrBlank()) return WorkspaceStorageArea.FILES
    return runCatching { WorkspaceStorageArea.valueOf(raw.uppercase()) }
        .getOrElse { throw BadRequestException("Invalid storage area") }
}

private fun sanitizeDisplayName(fileName: String): String {
    val normalized = fileName.substringAfterLast('/').substringAfterLast('\\')
    return normalized
        .replace(CONTROL_CHARS_REGEX, "")
        .ifBlank { "file" }
}

private class SizeLimitedInputStream(
    private val input: InputStream,
    private val maxBytes: Int,
) : InputStream() {
    private var totalBytes = 0

    override fun read(): Int {
        val value = input.read()
        if (value >= 0) add(1)
        return value
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val read = input.read(b, off, len)
        if (read > 0) add(read)
        return read
    }

    private fun add(bytes: Int) {
        totalBytes += bytes
        if (totalBytes > maxBytes) {
            throw BadRequestException("File too large: max ${maxBytes / (1024 * 1024)} MB")
        }
    }

    override fun close() = input.close()
}

private fun guessContentType(fileName: String): String {
    val ext = fileName.substringAfterLast('.', "").lowercase()
    return when {
        ext in IMAGE_EXTENSIONS -> when (ext) {
            "png" -> ContentType.Image.PNG.toString()
            "jpg", "jpeg" -> ContentType.Image.JPEG.toString()
            "gif" -> ContentType.Image.GIF.toString()
            "svg" -> ContentType.Image.SVG.toString()
            "webp" -> ContentType("image", "webp").toString()
            else -> ContentType.Image.Any.toString()
        }
        ext in TEXT_EXTENSIONS -> ContentType.Text.Plain.toString()
        else -> ContentType.Application.OctetStream.toString()
    }
}

/** Relays one attached terminal over the socket until either side ends, then closes the session. */
private suspend fun DefaultWebSocketServerSession.relayTerminal(
    terminalManager: WebWorkspaceTerminalManager,
    live: WebWorkspaceTerminalManager.LiveSession,
) {
    terminalManager.markAttached(live.id)
    try {
        coroutineScope {
            val writer = launch {
                for (frame in incoming) {
                    when (frame) {
                        is Frame.Binary -> live.pty.write(frame.readBytes())
                        is Frame.Text -> handleControlFrame(live, frame.readText())
                        is Frame.Close -> break
                        else -> Unit
                    }
                }
            }
            val reader = launch(Dispatchers.IO) {
                val buffer = ByteArray(4096)
                while (isActive) {
                    val read = live.pty.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    send(Frame.Binary(true, buffer.copyOf(read)))
                }
                // PTY EOF: 主动正常关闭 WS, 并停掉 incoming 消费循环,
                // 否则客户端不关连接的话这条 WS 会一直挂着
                runCatching { close(CloseReason(CloseReason.Codes.NORMAL, "Shell exited")) }
                writer.cancel()
            }
            // 独立监听 WS 关闭: 即使 writer 卡在阻塞的 pty.write() 中, 也立刻幂等关闭 PTY
            // 双向解除 read/write, 绝不卡死在 writer.join() 之后才 close.
            val closeWatcher = launch {
                runCatching { closeReason.await() }
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                    runCatching { live.pty.close() }
                }
                writer.cancel()
                reader.cancel()
            }
            try {
                writer.join()
            } finally {
                // 先在 IO 幂等关 PTY 解除 reader/writer 的阻塞句柄, 再 cancel, 否则 coroutineScope 永不返回
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                    runCatching { live.pty.close() }
                }
                closeWatcher.cancel()
                writer.cancel()
                reader.cancel()
            }
        }
    } catch (error: CancellationException) {
        throw error
    } catch (error: Throwable) {
        close(CloseReason(CloseReason.Codes.INTERNAL_ERROR, error.message ?: "Terminal error"))
    } finally {
        terminalManager.close(live.id)
    }
}

private suspend fun handleControlFrame(
    live: WebWorkspaceTerminalManager.LiveSession,
    text: String,
) {
    val parsed = runCatching {
        val json = Json.parseToJsonElement(text).jsonObject
        if (json["type"]?.jsonPrimitive?.content != "resize") return
        val cols = json["cols"]?.jsonPrimitive?.intOrNull ?: return
        val rows = json["rows"]?.jsonPrimitive?.intOrNull ?: return
        rows.coerceIn(8, 120) to cols.coerceIn(20, 300)
    }.getOrNull() ?: return
    withContext(Dispatchers.IO) {
        runCatching { live.pty.resize(parsed.first, parsed.second) }
    }
}

internal fun isWorkspaceTextFile(name: String): Boolean {
    val ext = name.substringAfterLast('.', "").lowercase()
    return ext in TEXT_EXTENSIONS
}

internal fun isWorkspaceImageFile(name: String): Boolean {
    val ext = name.substringAfterLast('.', "").lowercase()
    return ext in IMAGE_EXTENSIONS
}

private class ModeChangeConfirmationRequiredException(
    val preflight: WorkspaceModeChangePreflightResponse,
    val stale: Boolean = false,
) : RuntimeException("Mode change requires confirmation")

internal fun parseWorkspaceModeStrict(raw: String): WorkspaceMode = when (raw) {
    "normal", "book", "harness_minimal", "minimal" -> WorkspaceMode.NORMAL
    "freehand" -> WorkspaceMode.FREEHAND
    else -> throw BadRequestException("mode must be normal or freehand")
}

internal fun parseCodemodeModeStrict(raw: String): CodemodeMode =
    CodemodeMode.entries.firstOrNull { it.id == raw }
        ?: throw BadRequestException("codemodeMode must be off, hybrid, or only")

internal fun parseCodemodeApprovalStrict(raw: String): CodemodeApprovalPolicy =
    CodemodeApprovalPolicy.entries.firstOrNull { it.id == raw }
        ?: throw BadRequestException("codemodeApproval must be follow_tools, always, or never")

private fun resolveCreateWorkspaceMode(request: CreateWorkspaceRequest): WorkspaceMode =
    explicitWorkspaceMode(
        mode = request.mode?.let(::parseWorkspaceModeStrict),
        bookMode = request.bookMode.takeIf { it },
        harnessMinimal = request.harnessMinimal.takeIf { it },
        freehand = request.freehand.takeIf { it },
    ) ?: WorkspaceMode.NORMAL

private fun explicitWorkspaceMode(
    mode: WorkspaceMode?,
    bookMode: Boolean?,
    harnessMinimal: Boolean?,
    freehand: Boolean?,
): WorkspaceMode? {
    val retired = bookMode == true || harnessMinimal == true
    if (freehand == true && retired || mode != null && (
        freehand != null && freehand != (mode == WorkspaceMode.FREEHAND) ||
            retired && mode == WorkspaceMode.FREEHAND
        )
    ) throw BadRequestException("Conflicting workspace mode fields")
    return when {
        mode != null -> mode
        freehand == true -> WorkspaceMode.FREEHAND
        retired -> WorkspaceMode.NORMAL
        else -> null
    }
}

internal fun resolveTargetWorkspaceMode(
    current: WorkspaceEntity,
    mode: WorkspaceMode?,
    bookMode: Boolean?,
    harnessMinimal: Boolean?,
    freehand: Boolean? = null,
): WorkspaceMode {
    explicitWorkspaceMode(mode, bookMode, harnessMinimal, freehand)?.let { return it }
    return if (freehand == false) WorkspaceMode.NORMAL else current.mode
}

internal suspend fun evaluateModeChangePreflight(
    workspaceId: String,
    current: WorkspaceEntity,
    targetMode: WorkspaceMode,
    targetCodemodeMode: CodemodeMode,
    runtimeGate: WorkspaceRuntimeGate,
): WorkspaceModeChangePreflightResponse {
    val isStructuralModeChange = targetMode != current.mode
    val isCodemodeDisabling = current.effectiveCodemodeMode != CodemodeMode.OFF && targetCodemodeMode == CodemodeMode.OFF
    val hasActiveModel = (isStructuralModeChange || isCodemodeDisabling) &&
        runtimeGate.hasActiveModelExecution(workspaceId)
    val hasActiveCli = isStructuralModeChange && runtimeGate.hasActiveCliGeneration(workspaceId)
    val reasons = buildList {
        if (hasActiveModel) add("active_model_execution")
        if (hasActiveCli) add("active_cli_generation")
    }
    return WorkspaceModeChangePreflightResponse(
        hasActiveModelExecution = hasActiveModel,
        hasActiveCliGeneration = hasActiveCli,
        requiresConfirmation = reasons.isNotEmpty(),
        reasons = reasons,
        currentMode = current.mode.id,
        currentUpdatedAt = current.updatedAt,
        currentPolicyEpoch = runtimeGate.currentEpoch(workspaceId),
    )
}

internal data class WorkspaceUpdatePatch(
    val hasName: Boolean,
    val name: String?,
    val hasSubagentModelId: Boolean,
    val subagentModelId: String?,
    val hasSubagentAllowContext: Boolean,
    val subagentAllowContext: Boolean?,
    val hasShellCompatibilityMode: Boolean,
    val shellCompatibilityMode: Boolean?,
    // null = 不变
    val firstMessageFileSnapshot: Boolean? = null,
    // null = 不变；1..WORKSPACE_FILE_SNAPSHOT_MAX_DEPTH
    val firstMessageFileSnapshotDepth: Int? = null,
    // 暴露挂载点开关: key 是 rootfs 内挂载目标 ("/upload" 等)
    val exposedMounts: Map<String, Boolean>,
    // 工具审批覆盖: 增量 merge 进现有 overrides, 未带的键保持原值
    val toolApprovals: Map<String, Boolean>,
    // 工具启用覆盖 (稳定内建 ID -> enabled): 增量 merge, 缺键保留; 损坏配置修复走 reset 标记
    val hasToolEnablement: Boolean,
    val toolEnablement: Map<String, Boolean>,
    // 显式目标模式
    val mode: WorkspaceMode? = null,
    // null = 不变（兼容旧调用方）
    val bookMode: Boolean? = null,
    // null = 不变（已解锁创建后切换）
    val harnessMinimal: Boolean? = null,
    val freehand: Boolean? = null,
    val expectedMode: WorkspaceMode? = null,
    val expectedUpdatedAt: Long? = null,
    val expectedPolicyEpoch: Long? = null,
    // null = 不变
    // null = 不变
    val codemodeMode: CodemodeMode? = null,
    // null = 不变
    val codemodeApproval: CodemodeApprovalPolicy? = null,
    // 旧三态省略时沿用原有行为，进出 Freehand 仅 true 代表已确认。
    val confirmModeChange: Boolean? = null,
    // true = 显式重置 tool_enablement 为 "{}" (全部启用); 与 toolEnablement 互斥
    val resetToolEnablement: Boolean,
)

private val EXPOSED_MOUNT_FIELD_TARGETS = mapOf(
    "exposeUpload" to "/upload",
    "exposeSkills" to "/skills",
    "exposeToolOutputs" to "/tool_outputs",
)

private fun parseRequiredBoolean(body: JsonObject, field: String): Boolean? {
    if (field !in body) return null
    return when (val raw = body[field]) {
        is JsonPrimitive -> raw.booleanOrNull
            ?: throw BadRequestException("$field must be a boolean")
        else -> throw BadRequestException("$field must be a boolean")
    }
}

internal fun parseWorkspaceUpdate(body: JsonObject): WorkspaceUpdatePatch {
    // Collection writes must go through the per-preset repository CAS API, never workspace PUT.
    if ("subagentPresets" in body || "subagent_presets" in body) {
        throw BadRequestException("Use the subagent-presets API to edit preset configuration")
    }
    if ("linuxRuntimeId" in body || "linux_runtime_id" in body) {
        throw BadRequestException("Use /runtime-mode to change workspace Linux runtime mode")
    }
    if ("name" !in body && "subagentModelId" !in body && "subagentAllowContext" !in body &&
        "shellCompatibilityMode" !in body && "firstMessageFileSnapshot" !in body && "firstMessageFileSnapshotDepth" !in body && "toolApprovals" !in body &&
        "toolEnablement" !in body && "resetToolEnablement" !in body &&
        "mode" !in body && "bookMode" !in body && "harnessMinimal" !in body && "freehand" !in body && "bookPromptLanguage" !in body &&
        "codemodeMode" !in body && "codemodeApproval" !in body &&
        EXPOSED_MOUNT_FIELD_TARGETS.keys.none { it in body }
    ) {
        throw BadRequestException("No workspace fields to update")
    }
    val hasName = "name" in body
    val name = if (hasName) {
        when (val raw = body["name"]) {
            is JsonPrimitive -> raw.contentOrNull
                ?: throw BadRequestException("name must be a string")
            else -> throw BadRequestException("name must be a string")
        }
    } else {
        null
    }
    val hasSubagentModelId = "subagentModelId" in body
    val subagentModelId = if (hasSubagentModelId) {
        when (val raw = body["subagentModelId"]) {
            JsonNull -> null
            is JsonPrimitive -> raw.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            else -> throw BadRequestException("subagentModelId must be a string or null")
        }
    } else {
        null
    }
    val hasSubagentAllowContext = "subagentAllowContext" in body
    val subagentAllowContext = if (hasSubagentAllowContext) {
        when (val raw = body["subagentAllowContext"]) {
            is JsonPrimitive -> raw.booleanOrNull
                ?: throw BadRequestException("subagentAllowContext must be a boolean")
            else -> throw BadRequestException("subagentAllowContext must be a boolean")
        }
    } else {
        null
    }
    val hasShellCompatibilityMode = "shellCompatibilityMode" in body
    val shellCompatibilityMode = if (hasShellCompatibilityMode) {
        parseRequiredBoolean(body, "shellCompatibilityMode")
    } else {
        null
    }
    val firstMessageFileSnapshot = parseRequiredBoolean(body, "firstMessageFileSnapshot")
    val firstMessageFileSnapshotDepth = if ("firstMessageFileSnapshotDepth" in body) {
        val raw = body["firstMessageFileSnapshotDepth"] as? JsonPrimitive
        val depth = raw?.takeUnless { it.isString }?.intOrNull
        if (depth == null || depth !in 1..WORKSPACE_FILE_SNAPSHOT_MAX_DEPTH) {
            throw BadRequestException("firstMessageFileSnapshotDepth must be an integer from 1 to $WORKSPACE_FILE_SNAPSHOT_MAX_DEPTH")
        }
        depth
    } else {
        null
    }
    val exposedMounts = EXPOSED_MOUNT_FIELD_TARGETS.mapNotNull { (field, target) ->
        parseRequiredBoolean(body, field)?.let { target to it }
    }.toMap()
    val commandMode = (body["mode"] ?: body["expectedMode"]) as? JsonPrimitive
    val legacyCommand = commandMode?.content in setOf("minimal", "harness_minimal") ||
        body["harnessMinimal"] == JsonPrimitive(true)
    fun toolPatch(field: String): Map<String, Boolean> {
        val input = body[field] ?: return emptyMap()
        val raw = input as? JsonObject ?: throw BadRequestException("$field must be an object")
        val supported = raw.filterKeys { it in WorkspaceToolEnablement.configurableIds || it == "str_replace_editor" }
        if (raw.isNotEmpty() && supported.isEmpty() && raw.keys.none { it in setOf("book_read", "book_update", "book_contents", "book_search") }) {
            throw BadRequestException("Unknown workspace tool")
        }
        val result = supported.mapValuesTo(mutableMapOf()) { (key, value) ->
            (value as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
                ?: throw BadRequestException("$field.$key must be a boolean")
        }
        // A legacy editor switch fills missing actions. The caller's specific choices take precedence.
        result.remove("str_replace_editor")?.let { editor ->
            for (id in listOf("workspace_read_file", "workspace_write_file", "workspace_edit_file")) {
                result.putIfAbsent(id, editor)
            }
        }
        if (legacyCommand) result.remove("bash")?.let { result.putIfAbsent("workspace_shell", it) }
        return result
    }
    val toolApprovals = toolPatch("toolApprovals")
    val hasToolEnablement = "toolEnablement" in body
    val toolEnablement = toolPatch("toolEnablement")
    val resetToolEnablement = parseRequiredBoolean(body, "resetToolEnablement") ?: false
    if (resetToolEnablement && hasToolEnablement) {
        throw BadRequestException("resetToolEnablement cannot be combined with toolEnablement")
    }
    val mode = if ("mode" in body) {
        val raw = (body["mode"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            ?: throw BadRequestException("mode must be normal or freehand")
        parseWorkspaceModeStrict(raw)
    } else {
        null
    }
    val bookMode = parseRequiredBoolean(body, "bookMode")
    val harnessMinimal = parseRequiredBoolean(body, "harnessMinimal")
    val freehand = body["freehand"]?.let { element ->
        (element as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
            ?: throw BadRequestException("freehand must be a boolean")
    }
    explicitWorkspaceMode(mode, bookMode, harnessMinimal, freehand)
    val expectedMode = body["expectedMode"]?.let { element ->
        val value = (element as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw BadRequestException("expectedMode must be a workspace mode")
        parseWorkspaceModeStrict(value)
    }
    fun expectedLong(field: String): Long? = body[field]?.let { element ->
        (element as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
            ?: throw BadRequestException("$field must be an integer")
    }
    val codemodeMode = if ("codemodeMode" in body) {
        val raw = (body["codemodeMode"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            ?: throw BadRequestException("codemodeMode must be off, hybrid, or only")
        parseCodemodeModeStrict(raw)
    } else {
        null
    }
    val codemodeApproval = if ("codemodeApproval" in body) {
        val raw = (body["codemodeApproval"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            ?: throw BadRequestException("codemodeApproval must be follow_tools, always, or never")
        parseCodemodeApprovalStrict(raw)
    } else {
        null
    }
    val confirmModeChange = parseRequiredBoolean(body, "confirmModeChange")
    return WorkspaceUpdatePatch(
        hasName = hasName,
        name = name,
        hasSubagentModelId = hasSubagentModelId,
        subagentModelId = subagentModelId,
        hasSubagentAllowContext = hasSubagentAllowContext,
        subagentAllowContext = subagentAllowContext,
        hasShellCompatibilityMode = hasShellCompatibilityMode,
        shellCompatibilityMode = shellCompatibilityMode,
        firstMessageFileSnapshot = firstMessageFileSnapshot,
        firstMessageFileSnapshotDepth = firstMessageFileSnapshotDepth,
        exposedMounts = exposedMounts,
        toolApprovals = toolApprovals,
        hasToolEnablement = hasToolEnablement,
        toolEnablement = toolEnablement,
        resetToolEnablement = resetToolEnablement,
        mode = mode,
        bookMode = bookMode,
        harnessMinimal = harnessMinimal,
        freehand = freehand,
        expectedMode = expectedMode,
        expectedUpdatedAt = expectedLong("expectedUpdatedAt"),
        expectedPolicyEpoch = expectedLong("expectedPolicyEpoch"),
        codemodeMode = codemodeMode,
        codemodeApproval = codemodeApproval,
        confirmModeChange = confirmModeChange,
    )
}

internal fun requireToolCapableChatModelId(settings: Settings, modelId: String) {
    val uuid = runCatching { Uuid.parse(modelId) }.getOrNull()
        ?: throw BadRequestException("Invalid subagentModelId")
    val model = settings.findModelById(uuid)
    if (model == null || model.type != ModelType.CHAT || ModelAbility.TOOL !in model.abilities) {
        throw BadRequestException("subagentModelId must be a chat model with tool ability")
    }
}

@kotlinx.serialization.Serializable
internal data class ExtractWorkspaceArchiveRequest(
    val path: String,
    val password: String? = null,
    val nameEncoding: String? = null,
)

@kotlinx.serialization.Serializable
internal data class RootfsInstallStatusDto(
    /** null = no install running and no failure to show */
    val state: RootfsInstallState?,
    val defaultUrl: String,
)

/** Body `{"url": "https://…"}` (optional; empty body or blank url → default image). */
internal fun parseRootfsInstallUrl(body: String): String? {
    if (body.isBlank()) return null
    val json = try {
        Json.parseToJsonElement(body) as? JsonObject
    } catch (_: Exception) {
        null
    } ?: throw BadRequestException("Invalid payload")
    val raw = json["url"] ?: return null
    if (raw is JsonNull) return null
    val url = (raw as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
        ?: throw BadRequestException("url must be a string")
    if (url.isEmpty()) return null
    if (!(url.startsWith("https://") || url.startsWith("http://"))) throw BadRequestException("url must be http(s)")
    return url
}

/** 与批量删除同一套上限；顺序保留，去重交给模块层 */
internal fun validateTransferPaths(paths: List<String>): List<String> {
    if (paths.isEmpty()) throw BadRequestException("paths must not be empty")
    if (paths.size > MAX_BATCH_PATH_COUNT) throw BadRequestException("Too many paths: ${paths.size}, max $MAX_BATCH_PATH_COUNT")
    var total = 0
    for (path in paths) {
        if (path.contains('\u0000')) throw BadRequestException("Path contains invalid character")
        if (path.length > MAX_BATCH_PATH_LENGTH) throw BadRequestException("Path too long: ${path.length} chars, max $MAX_BATCH_PATH_LENGTH")
        total += path.length
        if (total > MAX_BATCH_TOTAL_PATH_CHARS) throw BadRequestException("Request too large")
        if (path.isBlank()) throw BadRequestException("Empty path")
    }
    return paths
}

/** 网页端的删除：锁定的章节连锁进回收站，并留一条“网页端删除了锁定的章节”提醒。 */

private fun parseRemoteUpsert(request: WorkspaceRemoteUpsertRequest): Pair<WorkspaceRemoteDraft, SshSecret?> {
    val authType = SshAuthType.parse(request.authType)
    val secret = when (authType) {
        SshAuthType.PASSWORD -> request.password?.takeIf { it.isNotEmpty() }?.let { SshSecret.Password(it) }
        SshAuthType.PRIVATE_KEY -> request.privateKey?.takeIf { it.isNotBlank() }?.let {
            SshSecret.PrivateKey(it, request.passphrase?.takeIf { pass -> pass.isNotEmpty() })
        }
    }
    return WorkspaceRemoteDraft(
        host = request.host.trim(),
        port = request.port,
        username = request.username.trim(),
        authType = authType,
        remotePath = request.remotePath.trim(),
        trustedFingerprint = request.trustedFingerprint?.trim()?.takeIf { it.isNotEmpty() },
        trustedKeyType = request.trustedKeyType?.trim()?.takeIf { it.isNotEmpty() },
    ) to secret
}

private suspend fun respondRemoteProbe(
    call: io.ktor.server.application.ApplicationCall,
    remoteService: WorkspaceRemoteService,
    workspaceId: String?,
    request: WorkspaceRemoteProbeRequest,
) {
    try {
        val authType = SshAuthType.parse(request.authType)
        val secret = when (authType) {
            SshAuthType.PASSWORD -> request.password?.takeIf { it.isNotEmpty() }?.let { SshSecret.Password(it) }
            SshAuthType.PRIVATE_KEY -> request.privateKey?.takeIf { it.isNotBlank() }?.let {
                SshSecret.PrivateKey(it, request.passphrase?.takeIf { pass -> pass.isNotEmpty() })
            }
        }
        val draft = WorkspaceRemoteDraft(
            host = request.host.trim(),
            port = request.port,
            username = request.username.trim(),
            authType = authType,
            remotePath = request.remotePath.trim().ifEmpty { "~" },
            trustedFingerprint = request.trustedFingerprint?.trim()?.takeIf { it.isNotEmpty() },
            trustedKeyType = request.trustedKeyType?.trim()?.takeIf { it.isNotEmpty() },
        )
        val result = remoteService.testAndBrowse(
            workspaceId = workspaceId,
            draft = draft,
            secretInput = secret,
            browsePath = request.browsePath?.trim()?.takeIf { it.isNotEmpty() },
            acceptNewHostKey = request.acceptNewHostKey,
            acceptChangedFingerprint = request.acceptChangedFingerprint?.trim()?.takeIf { it.isNotEmpty() },
        )
        call.respond(
            WorkspaceRemoteProbeResponse(
                fingerprint = result.fingerprint,
                keyType = result.keyType,
                resolvedPath = result.resolvedPath,
                parentPath = computeRemoteParentPath(result.resolvedPath),
                directories = result.directories.map { WorkspaceRemoteDirectoryDto(it.name, it.path) },
            )
        )
    } catch (error: CancellationException) {
        throw error
    } catch (error: SshHostKeyUntrustedException) {
        call.respond(
            HttpStatusCode.Conflict,
            WorkspaceRemoteHostKeyConflictDto(
                error = error.message ?: "Host key not yet trusted",
                errorCode = "SSH_HOST_KEY_UNTRUSTED",
                fingerprint = error.fingerprint,
                keyType = error.keyType,
            )
        )
    } catch (error: SshHostKeyChangedException) {
        call.respond(
            HttpStatusCode.Conflict,
            WorkspaceRemoteHostKeyConflictDto(
                error = error.message ?: "Host key changed",
                errorCode = "SSH_HOST_KEY_CHANGED",
                fingerprint = error.actualFingerprint,
                keyType = error.keyType,
                expectedFingerprint = error.expectedFingerprint,
            )
        )
    } catch (error: SshAuthenticationException) {
        throw CodedApiException(HttpStatusCode.BadRequest, "SSH_AUTH_FAILED", error.message ?: "SSH authentication failed")
    } catch (error: SshOperationException) {
        throw when (error.reason) {
            SshOperationException.Reason.INVALID_PRIVATE_KEY ->
                CodedApiException(HttpStatusCode.BadRequest, "SSH_INVALID_KEY", error.message ?: "Invalid SSH private key or passphrase")
            SshOperationException.Reason.PATH_NOT_FOUND ->
                CodedApiException(HttpStatusCode.NotFound, "SSH_PATH_NOT_FOUND", error.message ?: "Remote path not found")
            SshOperationException.Reason.NOT_A_DIRECTORY ->
                CodedApiException(HttpStatusCode.BadRequest, "SSH_NOT_A_DIRECTORY", error.message ?: "Remote path is not a directory")
            SshOperationException.Reason.PERMISSION_DENIED ->
                CodedApiException(HttpStatusCode.Forbidden, "SSH_PERMISSION_DENIED", error.message ?: "Permission denied for remote path")
            SshOperationException.Reason.SFTP_ERROR ->
                CodedApiException(HttpStatusCode.BadRequest, "SSH_SFTP_ERROR", error.message ?: "Remote SFTP operation failed")
            SshOperationException.Reason.CONNECTION_FAILED,
            SshOperationException.Reason.CONFIGURATION_CHANGED,
            -> CodedApiException(HttpStatusCode.BadGateway, "SSH_CONNECTION_FAILED", error.message ?: "SSH connection failed")
        }
    } catch (error: IOException) {
        throw CodedApiException(HttpStatusCode.BadGateway, "SSH_CONNECTION_FAILED", "SSH connection failed")
    } catch (error: IllegalArgumentException) {
        throw BadRequestException(error.message ?: "Invalid SSH settings")
    } catch (error: IllegalStateException) {
        throw CodedApiException(HttpStatusCode.BadGateway, "SSH_CONNECTION_FAILED", error.message ?: "SSH connection failed")
    }
}

private fun computeRemoteParentPath(current: String): String? =
    me.rerere.workspace.ssh.SshRemotePaths.parentRemotePath(current)

private fun parseSandboxDraft(request: WorkspaceSandboxUpsertRequest): WorkspaceSandboxDraft {
    val preset = SandboxServicePreset.parseStrict(request.service)
    return WorkspaceSandboxDraft(
        service = preset,
        apiUrl = request.apiUrl?.trim().takeUnless { it.isNullOrEmpty() } ?: preset.defaultApiUrl,
        domain = request.domain?.trim().takeUnless { it.isNullOrEmpty() }
            ?: if (preset == SandboxServicePreset.E2B) preset.defaultDomain else "",
        template = request.template?.trim().takeUnless { it.isNullOrEmpty() } ?: preset.defaultTemplate,
        workspaceDir = request.workspaceDir?.trim().takeUnless { it.isNullOrEmpty() }
            ?: SandboxConnectionConfig.DEFAULT_WORKSPACE_DIR,
        idleMinutes = request.idleMinutes ?: preset.defaultIdleMinutes,
        autoPause = request.autoPause,
        publicAccess = request.publicAccess,
    )
}

private fun isSandboxDeleteKillFailure(error: Throwable): Boolean = when (error) {
    is SandboxAuthException,
    is SandboxRequestException,
    is SandboxRedirectException,
    is SandboxConfigMissingException,
    is SandboxBusyException,
    is SandboxUncertainCreateException,
    is SandboxAddressException,
    is IOException,
    -> true
    else -> false
}

private suspend fun <T> mapSandboxApiErrors(block: suspend () -> T): T = try {
    block()
} catch (error: CancellationException) {
    throw error
} catch (error: ApiException) {
    throw error
} catch (error: SandboxCreationConfigLockedException) {
    throw CodedApiException(
        HttpStatusCode.Conflict,
        "SANDBOX_CREATION_CONFIG_LOCKED",
        error.message ?: "Active cloud sandbox must be reset before changing creation-time settings",
    )
} catch (error: SandboxApiKeyRequiredForEndpointChangeException) {
    throw CodedApiException(
        HttpStatusCode.BadRequest,
        "SANDBOX_API_KEY_REQUIRED_FOR_ENDPOINT_CHANGE",
        error.message ?: "API key is required when changing the cloud sandbox endpoint",
    )
} catch (error: SandboxConfigMissingException) {
    throw CodedApiException(
        HttpStatusCode.BadRequest,
        "SANDBOX_CONFIG_MISSING",
        error.message ?: "Cloud sandbox configuration or API key is missing",
    )
} catch (error: SandboxAddressException) {
    throw CodedApiException(
        HttpStatusCode.BadRequest,
        "SANDBOX_INVALID_CONFIG",
        error.message ?: "Invalid cloud sandbox URL or domain",
    )
} catch (error: SandboxAuthException) {
    throw CodedApiException(
        HttpStatusCode.Unauthorized,
        "SANDBOX_AUTH_FAILED",
        error.message ?: "Cloud sandbox authentication failed",
    )
} catch (error: SandboxBusyException) {
    throw CodedApiException(
        HttpStatusCode.Conflict,
        "SANDBOX_BUSY",
        error.message ?: "Cloud sandbox is currently busy",
    )
} catch (error: SandboxLostException) {
    throw CodedApiException(
        HttpStatusCode.Conflict,
        "SANDBOX_LOST",
        error.message ?: "Cloud sandbox expired or was lost; reset it first",
    )
} catch (error: SandboxPausedException) {
    throw CodedApiException(
        HttpStatusCode.Conflict,
        "SANDBOX_PAUSED",
        error.message ?: "Cloud sandbox is paused",
    )
} catch (error: SandboxUncertainCreateException) {
    throw CodedApiException(
        HttpStatusCode.Conflict,
        "SANDBOX_UNCERTAIN_CREATE",
        error.message ?: "Cloud sandbox creation state is uncertain",
    )
} catch (error: SandboxRedirectException) {
    throw CodedApiException(
        HttpStatusCode.BadGateway,
        "SANDBOX_REDIRECT_BLOCKED",
        error.message ?: "Cloud sandbox redirect was blocked",
    )
} catch (error: SandboxRequestException) {
    throw CodedApiException(
        HttpStatusCode.BadGateway,
        "SANDBOX_REQUEST_FAILED",
        error.message ?: "Cloud sandbox request failed",
    )
} catch (error: NoSuchElementException) {
    throw NotFoundException(error.message ?: "Workspace not found")
} catch (error: IllegalArgumentException) {
    throw CodedApiException(
        HttpStatusCode.BadRequest,
        "SANDBOX_INVALID_CONFIG",
        error.message ?: "Invalid cloud sandbox settings",
    )
} catch (error: IOException) {
    throw CodedApiException(
        HttpStatusCode.BadGateway,
        "SANDBOX_REQUEST_FAILED",
        "Cloud sandbox connection failed",
    )
}
