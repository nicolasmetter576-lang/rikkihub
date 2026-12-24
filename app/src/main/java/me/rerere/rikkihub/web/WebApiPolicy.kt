@file:JvmName("AppWebApiPolicyKt")

package me.rerere.rikkihub.web

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.auth.principal
import io.ktor.server.response.respond
import me.rerere.rikkihub.web.dto.ErrorResponse

// A personal subscription can be used by the owner's browser, never by anonymous LAN guests.
internal fun ApplicationCall.canUseSiwc(): Boolean =
    principal<WebJwt>() != null || request.local.remoteAddress in setOf("127.0.0.1", "::1", "0:0:0:0:0:0:0:1")

fun Application.installWebApiStatusPages() {
    installWebApiStatusPages {
        exception<me.rerere.rikkihub.service.ChatService.HistorySaveException> { call, cause ->
            val status = if (cause.outOfSpace) HttpStatusCode(507, "Insufficient Storage") else HttpStatusCode.InternalServerError
            call.respond(status, ErrorResponse(
                if (cause.outOfSpace) "Storage is full" else "Message could not be saved",
                status.value,
                if (cause.outOfSpace) "STORAGE_FULL" else "HISTORY_SAVE_FAILED",
            ))
        }
        // Versioned writes: a stale base or a management fence is a typed, retryable
        // client condition. The message is fixed; internal keys/IDs are not echoed.
        exception<me.rerere.rikkihub.data.mutation.MutationConflictException> { call, _ ->
            call.respond(HttpStatusCode.Conflict,
                ErrorResponse("Data changed; reload and retry", HttpStatusCode.Conflict.value, "VERSION_CONFLICT"))
        }
        // Generation, approval, queue or a compression owns the conversation.
        exception<me.rerere.rikkihub.data.mutation.ConversationBusyException> { call, cause ->
            call.respond(HttpStatusCode.Conflict, ErrorResponse(
                "Conversation is busy: ${cause.reasons.joinToString()}",
                HttpStatusCode.Conflict.value, "CONVERSATION_BUSY",
            ))
        }
        exception<me.rerere.rikkihub.data.mutation.ConversationDirtyException> { call, _ ->
            call.respond(HttpStatusCode.Conflict, ErrorResponse(
                "Conversation is only partially loaded; reload and retry",
                HttpStatusCode.Conflict.value, "CONVERSATION_PARTIALLY_LOADED",
            ))
        }
        // 定稿锁拦下的写、删、移：423，前端按 FILE_LOCKED 显示说明（不回显路径以外的内部信息）
        exception<me.rerere.workspace.WorkspaceLockedException> { call, _ ->
            call.respond(HttpStatusCode.Locked, ErrorResponse(
                "This file holds content locked as final; change or unlock it in the app",
                HttpStatusCode.Locked.value, me.rerere.workspace.WorkspaceFileOperationException.FILE_LOCKED,
            ))
        }
        exception<me.rerere.rikkihub.data.mutation.MutationFencedException> { call, _ ->
            call.respond(HttpStatusCode.Locked,
                ErrorResponse("Target is busy with a pending change", HttpStatusCode.Locked.value, "TARGET_BUSY"))
        }
    }
}
