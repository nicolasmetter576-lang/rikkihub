package me.rerere.rikkihub.web.routes

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable
import me.rerere.rikkihub.data.book.history.BranchMergeRequest
import me.rerere.rikkihub.data.book.history.BranchRefusedException
import me.rerere.rikkihub.data.book.history.BranchTableBrokenException
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.CodedApiException

@Serializable
private data class CreateBranchRequest(val path: String, val name: String, val versionSha: String? = null)

@Serializable
private data class RenameBranchRequest(val name: String)

@Serializable
private data class PromoteBranchRequest(val name: String? = null)

@Serializable
private data class ReplaceMainRequest(val chapterRevision: String, val branchRevision: String)

@Serializable
private data class ApplyBranchReplaceRequest(
    val replaceId: String? = null,
    val starts: Set<Int>? = null,
    val branchRevision: String,
    val all: Boolean? = null,
)

@Serializable
private data class DismissBranchReplacesRequest(val replaceIds: Set<String>)

@Serializable
private data class UndoBranchWriteRequest(val beforeSha: String, val writtenRevision: String)

private val ApplicationCall.branchId: String
    get() = parameters["branchId"] ?: throw BadRequestException("Missing 'branchId'")

private suspend fun <T> branchApi(block: suspend () -> T): T = workspaceFileApiOperation {
    try {
        bookApi(block)
    } catch (_: BranchTableBrokenException) {
        throw CodedApiException(HttpStatusCode.ServiceUnavailable, "BRANCH_TABLE_BROKEN", "The branch table cannot be read")
    } catch (refused: BranchRefusedException) {
        val status = when (refused.reason) {
            BranchRefusedException.Reason.DUPLICATE_NAME -> HttpStatusCode.Conflict
            BranchRefusedException.Reason.NOT_FOUND -> HttpStatusCode.NotFound
            BranchRefusedException.Reason.VERSION_MISSING -> HttpStatusCode.Gone
            else -> HttpStatusCode.BadRequest
        }
        throw CodedApiException(status, "BRANCH_${refused.reason.name}", "Cannot perform this branch operation")
    }
}

internal fun Route.bookBranchRoutes(repository: WorkspaceRepository, services: WebBookServices) {
    val actions = services.branchActions
    route("/branches") {
        get {
            val id = bookWorkspaceId(call, repository)
            val chapterKey = call.request.queryParameters["chapterKey"]
            val list = branchApi { actions.list(id) }
            call.respond(if (chapterKey == null) list else list.copy(
                branches = list.branches.filter { it.chapterKey == chapterKey },
                orphaned = list.orphaned.filter { it.chapterKey == chapterKey },
            ))
        }
        post("/reload") {
            val id = bookWorkspaceId(call, repository)
            call.respond(branchApi {
                services.history.reloadBranches(id)
                actions.list(id)
            })
        }
        post {
            val id = bookWorkspaceId(call, repository)
            val request = call.receive<CreateBranchRequest>()
            val branch = branchApi {
                if (!request.versionSha.isNullOrEmpty()) {
                    actions.createFromVersion(id, request.path, request.versionSha, request.name)
                } else {
                    actions.createFromCurrent(id, request.path, request.name)
                }
            }
            call.respond(HttpStatusCode.Created, branch)
        }
        route("/{branchId}") {
            post("/rename") {
                val id = bookWorkspaceId(call, repository)
                val request = call.receive<RenameBranchRequest>()
                call.respond(branchApi { actions.rename(id, call.branchId, request.name) })
            }
            post("/delete") {
                val id = bookWorkspaceId(call, repository)
                branchApi { actions.delete(id, call.branchId) }
                call.respond(HttpStatusCode.NoContent)
            }
            post("/promote") {
                val id = bookWorkspaceId(call, repository)
                val request = call.receive<PromoteBranchRequest>()
                val path = branchApi { actions.promoteOrphan(id, call.branchId, request.name) }
                call.respond(mapOf("path" to path))
            }
            get("/replace-preview") {
                val id = bookWorkspaceId(call, repository)
                call.respond(branchApi { actions.previewReplace(id, call.branchId) })
            }
            post("/replace-main") {
                val id = bookWorkspaceId(call, repository)
                val request = call.receive<ReplaceMainRequest>()
                call.respond(branchApi {
                    actions.replaceMain(id, call.branchId, request.chapterRevision, request.branchRevision)
                })
            }
            get("/merge") {
                val id = bookWorkspaceId(call, repository)
                call.respond(branchApi { actions.loadMerge(id, call.branchId) })
            }
            post("/apply-replace") {
                val id = bookWorkspaceId(call, repository)
                val request = call.receive<ApplyBranchReplaceRequest>()
                call.respond(branchApi {
                    if (request.all == true) {
                        actions.applyAllPendingReplaces(id, call.branchId, request.branchRevision)
                    } else {
                        val replaceId = request.replaceId?.takeIf { it.isNotBlank() }
                            ?: throw BadRequestException("Missing 'replaceId'")
                        actions.applyPendingReplace(id, call.branchId, replaceId, request.starts, request.branchRevision)
                    }
                })
            }
            post("/dismiss-replace") {
                val id = bookWorkspaceId(call, repository)
                val request = call.receive<DismissBranchReplacesRequest>()
                call.respond(branchApi { actions.dismissReplaces(id, call.branchId, request.replaceIds) })
            }
            post("/merge") {
                val id = bookWorkspaceId(call, repository)
                val request = call.receive<BranchMergeRequest>()
                call.respond(branchApi { actions.applyMerge(id, call.branchId, request) })
            }
            post("/undo") {
                val id = bookWorkspaceId(call, repository)
                val request = call.receive<UndoBranchWriteRequest>()
                call.respond(branchApi {
                    actions.undoMainWrite(id, call.branchId, request.beforeSha, request.writtenRevision)
                })
            }
        }
    }
}
