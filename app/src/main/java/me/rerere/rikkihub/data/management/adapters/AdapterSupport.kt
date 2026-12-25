package me.rerere.rikkihub.data.management.adapters

import me.rerere.rikkihub.data.management.common.ManagementDomain
import me.rerere.rikkihub.data.management.common.ObjectRef
import me.rerere.rikkihub.data.management.proposal.ProposalErrorCode
import me.rerere.rikkihub.data.management.proposal.ProposalServiceError

/**
 * adapters/{subagent,skills,conversation} 共享支撑类型。
 *
 * 公共 DTO 一律复用 management 核心的冻结契约：
 * `management.common.*`（ManagementDomain/ObjectRef/VersionToken/ReadSet(ReadSetEntry)/
 * DiffLine/RetentionNote/RiskLevel）、`management.ports.*`（ManagementCommand/
 * StoreOperation/StoreGateway/ManagementReadPort/HostIdAllocator/…）、
 * `management.coordinator.ManagementDomainAdapter`/`PlanContext`/`PlannedMutation`、
 * `management.proposal.*`（ProposalServiceError 等）。**本包不重复定义公共类型。**
 */

/** dry-run 校验失败的统一出口（提案层映射成结构化 errorCode）。 */
fun reject(code: ProposalErrorCode, detail: String): Nothing =
    throw ProposalServiceError.DomainError(code, detail)

fun rejectNotFound(detail: String): Nothing = reject(ProposalErrorCode.NOT_FOUND, detail)
fun rejectInvalid(detail: String): Nothing = reject(ProposalErrorCode.INVALID_VALUE, detail)
fun rejectConflict(detail: String): Nothing = reject(ProposalErrorCode.TOKEN_CONFLICT, detail)
fun rejectBusy(detail: String): Nothing = reject(ProposalErrorCode.LEASE_BUSY, detail)
fun rejectReserved(detail: String): Nothing = reject(ProposalErrorCode.RESERVED_ID, detail)
fun rejectForbidden(detail: String): Nothing = reject(ProposalErrorCode.FORBIDDEN_FIELD, detail)
