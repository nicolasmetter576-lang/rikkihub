package me.rerere.rikkihub.data.management.runtime

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkihub.data.ai.tools.WorkspaceSubagentPreset
import me.rerere.rikkihub.data.ai.tools.WorkspaceSubagentPresets
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.files.BuiltinSkillPublisher
import me.rerere.rikkihub.data.files.SkillFrontmatterParser
import me.rerere.rikkihub.data.management.adapters.SettingsDomainAdapter
import me.rerere.rikkihub.data.management.adapters.board.BoardAssetAdapter
import me.rerere.rikkihub.data.management.adapters.board.BoardAssetCommand
import me.rerere.rikkihub.data.management.adapters.conversation.ConversationDomainAdapter
import me.rerere.rikkihub.data.management.adapters.collaborationDiff
import me.rerere.rikkihub.data.management.recovery.SettingsRecoverySnapshots
import me.rerere.rikkihub.data.management.adapters.skills.SkillAdapter
import me.rerere.rikkihub.data.management.adapters.skills.SkillStoreOp
import me.rerere.rikkihub.data.management.adapters.subagent.SubagentPresetAdapter
import me.rerere.rikkihub.data.management.adapters.subagent.SubagentPresetCommand
import me.rerere.rikkihub.data.management.audit.ManagementAuditLog
import me.rerere.rikkihub.data.management.common.ManagementDomain
import me.rerere.rikkihub.data.management.common.ObjectRef
import me.rerere.rikkihub.data.management.common.ReadSetEntry
import me.rerere.rikkihub.data.management.coordinator.DomainLeaseRegistry
import me.rerere.rikkihub.data.management.coordinator.EvidenceBasedWriteGate
import me.rerere.rikkihub.data.management.coordinator.ManagementDomainAdapter
import me.rerere.rikkihub.data.management.coordinator.ManagementMutationCoordinator
import me.rerere.rikkihub.data.management.coordinator.ManagementWriteGate
import me.rerere.rikkihub.data.management.coordinator.ObjectFenceRegistry
import me.rerere.rikkihub.data.management.coordinator.PlanContext
import me.rerere.rikkihub.data.management.coordinator.WriteGateStatus
import me.rerere.rikkihub.data.management.persistence.FileBackedFenceStore
import me.rerere.rikkihub.data.management.persistence.FileBackedManagementStore
import me.rerere.rikkihub.data.management.persistence.JournalEntry
import me.rerere.rikkihub.data.management.persistence.JournalPhase
import me.rerere.rikkihub.data.management.ports.BoardAssetCollections
import me.rerere.rikkihub.data.management.ports.BoardAssetManagementPort
import me.rerere.rikkihub.data.management.ports.BoardAssetStoreOp
import me.rerere.rikkihub.data.management.ports.CompensationResult
import me.rerere.rikkihub.data.management.ports.CompensationStatus
import me.rerere.rikkihub.data.management.ports.CompositeManagementReadPort
import me.rerere.rikkihub.data.management.ports.ConversationCommandOp
import me.rerere.rikkihub.data.management.ports.ConversationRefStripOp
import me.rerere.rikkihub.data.management.ports.RefField
import me.rerere.rikkihub.data.management.ports.RefScope
import me.rerere.rikkihub.data.management.ports.HostIdAllocator
import me.rerere.rikkihub.data.management.ports.ManagementCommand
import me.rerere.rikkihub.data.management.ports.OperationFact
import me.rerere.rikkihub.data.management.ports.OperationFactStatus
import me.rerere.rikkihub.data.management.ports.ParticipationRecord
import me.rerere.rikkihub.data.management.ports.RoomManagementBackend
import me.rerere.rikkihub.data.management.ports.RoomManagementPort
import me.rerere.rikkihub.data.management.ports.SettingsCollaborationOp
import me.rerere.rikkihub.data.management.ports.SettingsManagementPort
import me.rerere.rikkihub.data.management.ports.SettingsRestoreOp
import me.rerere.rikkihub.data.management.ports.SettingsStoreGateway
import me.rerere.rikkihub.data.management.ports.SettingsTransactionOp
import me.rerere.rikkihub.data.management.ports.SkillsBackend
import me.rerere.rikkihub.data.management.ports.SkillsManagementPort
import me.rerere.rikkihub.data.management.ports.StoreGateway
import me.rerere.rikkihub.data.management.ports.StoreKind
import me.rerere.rikkihub.data.management.ports.StoreOperation
import me.rerere.rikkihub.data.management.ports.StoreOperationCodec
import me.rerere.rikkihub.data.management.ports.StoreReceipt
import me.rerere.rikkihub.data.management.ports.TokenRef
import me.rerere.rikkihub.data.management.proposal.CreatorProposalService
import me.rerere.rikkihub.data.management.proposal.NativeApprovalAuthority
import me.rerere.rikkihub.data.management.proposal.NativeProposalReview
import me.rerere.rikkihub.data.management.proposal.Proposal
import me.rerere.rikkihub.data.management.proposal.ProposalErrorCode
import me.rerere.rikkihub.data.management.proposal.ProposalServiceError
import me.rerere.rikkihub.data.management.proposal.ProposalStatus
import me.rerere.rikkihub.data.management.proposal.Provenance
import me.rerere.rikkihub.data.management.recovery.PayloadCipher
import me.rerere.rikkihub.data.mutation.ConversationHostIds
import me.rerere.rikkihub.data.mutation.ConversationMutationCommand
import me.rerere.rikkihub.data.mutation.ConversationVersion
import me.rerere.rikkihub.data.mutation.MutationActor
import me.rerere.rikkihub.data.mutation.MutationDomain
import me.rerere.rikkihub.data.mutation.MutationFencedException
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.promptLibraryIds
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.repository.SubagentPresetRepository
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.service.ChatService
import java.io.File
import kotlin.uuid.Uuid

private const val TAG = "ManagementRuntime"

class ManagementRuntime(
    private val root: File,
    private val settingsStore: SettingsStore,
    private val mutationRuntime: MutationRuntime,
    private val roomBackend: RoomManagementBackend,
    skillsBackend: SkillsBackend,
    private val cipher: PayloadCipher,
    /** Write gate input; see [EvidenceBasedWriteGate]. */
    mutationAccepted: () -> Boolean,
    private val definitionVersion: () -> Int,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    val boardAssetPort: BoardAssetManagementPort? = null,
    sharedFenceStore: FileBackedFenceStore? = null,
    sharedFences: ObjectFenceRegistry? = null,
) {
    private val fenceStore = sharedFenceStore ?: FileBackedFenceStore(root)
    val store = FileBackedManagementStore(root, cipher, nowMillis, fenceStore)
    val fences = sharedFences ?: ObjectFenceRegistry(store, nowMillis)
    private val leases = DomainLeaseRegistry()

    val settingsPort = SettingsManagementPort(
        settingsStore = settingsStore,
        fences = { fences.fencedRefs().map { it.ref } },
    )
    val roomPort = RoomManagementPort(roomBackend, store)
    val skillsPort = SkillsManagementPort(skillsBackend, store)
    val readPort = CompositeManagementReadPort(settingsPort, roomPort, skillsPort, boardAssetPort)

    private val gateways: Map<StoreKind, StoreGateway> = mapOf(
        StoreKind.SETTINGS_DATASTORE to SettingsStoreGateway(settingsPort, store, store),
        StoreKind.MAIN_ROOM to roomPort,
        StoreKind.USER_FILES to CompositeUserFilesGateway(skillsPort, boardAssetPort),
    )

    val gate: ManagementWriteGate = EvidenceBasedWriteGate(mutationAccepted = mutationAccepted)

    /** Composite storage epoch: any restore/import of any store invalidates reviews and approvals. */
    @Volatile private var epochCache: Long = 0
    private suspend fun refreshEpoch(): Long {
        val value = listOf(StoreKind.SETTINGS_DATASTORE, StoreKind.MAIN_ROOM, StoreKind.USER_FILES)
            .fold(17L) { acc, kind -> acc * 31 + gateways.getValue(kind).storageEpoch() }
        epochCache = value
        return value
    }

    val approvals = NativeApprovalAuthority({ epochCache }, definitionVersion, nowMillis)
    val proposals = CreatorProposalService(store, store, store as ManagementAuditLog, fences, approvals, gate,
        definitionVersion, nowMillis)
    private val coordinator = ManagementMutationCoordinator(gateways, store, store, leases, fences, store, gate, nowMillis)

    private val adapters: Map<ManagementDomain, ManagementDomainAdapter> = buildMap {
        listOf(ManagementDomain.QUICK_MESSAGE, ManagementDomain.MODE_INJECTION, ManagementDomain.WORLD_BOOK,
            ManagementDomain.ASSISTANT, ManagementDomain.MODEL_AND_PROMPT_DEFAULTS, ManagementDomain.DICE).forEach { put(it, SettingsDomainAdapter(it)) }
        put(ManagementDomain.SUBAGENT_PRESET, SubagentPresetAdapter())
        put(ManagementDomain.USER_SKILL, SkillAdapter())
        put(ManagementDomain.BOARD_ASSET, BoardAssetAdapter { boardAssetPort })
        put(ManagementDomain.CONVERSATION, ConversationDomainAdapter())
        put(ManagementDomain.CHARACTER, me.rerere.rikkihub.data.management.adapters.character.CharacterDomainAdapter())
    }

    fun adapter(domain: ManagementDomain): ManagementDomainAdapter = adapters.getValue(domain)

    private val hostIds = object : HostIdAllocator {
        override fun newObjectId(): String = Uuid.random().toString()
        override fun newEntryId(scope: String): String = Uuid.random().toString()
    }

    private val startupMutex = Mutex()
    @Volatile private var started = false

    /**
     * Startup barrier: restore durable fences, revoke every unconsumed
     * approval, turn APPLYING into NEEDS_RECOVERY, then reconcile from the owning
     * stores' receipts. Only proposals whose every step is proven applied become
     * APPLIED. Leave unverified writes fenced until the next reconciliation.
     */
    @Volatile private var protectionInstalled = false

    /** Synchronous part of startup: durable fences are live before any ordinary writer runs. */
    suspend fun installStartupProtection() {
        if (protectionInstalled) return
        installOrdinaryWriteAdmission()
        fences.restore()
        protectionInstalled = true
    }

    suspend fun ensureStarted() {
        if (started) return
        startupMutex.withLock {
            if (started) return
            installStartupProtection()
            refreshEpoch()
            proposals.invalidateApprovalsAfterRestart()
            val retired = mutableListOf<Proposal>()
            val fenced = fences.fencedRefs().mapTo(hashSetOf()) { it.proposalId }
            for (proposal in store.listAll()) {
                val legacy = proposal.isLegacyCreatorRecord()
                try {
                    // A full database restore discards the local reply records. Never replay a
                    // pending step against an imported conversation with the same UUID.
                    if (proposal.lostConfigurationOwner()) {
                        if (proposal.proposalId in fenced) fences.release(proposal.proposalId)
                        retired += proposal
                        continue
                    }
                    if (proposal.status == ProposalStatus.NEEDS_RECOVERY) {
                        if (!reconcileRecovered(proposal, legacy)) continue
                    } else if (proposal.proposalId in fenced && (proposal.isTerminal || legacy)) {
                        releaseRecovered(proposal)
                    }
                    if (legacy) retired += proposal
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Log.w(TAG, "reconcile ${proposal.proposalId} failed", failure)
                }
            }
            if (retired.isNotEmpty()) {
                val operationIds = buildSet {
                    for (proposal in retired) for (step in proposal.steps) {
                        val key = "${proposal.proposalId}/${step.stepId}"
                        add(key)
                        add("$key/compensate")
                    }
                }
                val payloads = retired.filter { it.runId?.startsWith("config:undo:") == true }
                    .flatMap { it.steps }.mapNotNull { step ->
                        (StoreOperationCodec.decode(step.opJson) as? SettingsRestoreOp)?.payloadRef
                            ?.takeIf { it.startsWith("skill-undo-") }
                    }
                settingsStore.removeManagementReceipts(operationIds + retired.map { "config:undo:${it.proposalId}" })
                roomBackend.removeManagementReceipts(operationIds)
                store.removeRetiredRecords(retired.mapTo(hashSetOf()) { it.proposalId }, operationIds, payloads)
            }
            // Clean up any legacy empty `fences.json` (`{"entries":[]}`) once reconciliation confirms
            // no fences remain and no APPLYING / NEEDS_RECOVERY proposals exist.
            val remainingProposals = store.listAll()
            val hasUnreconciled = remainingProposals.any {
                it.status == ProposalStatus.APPLYING || it.status == ProposalStatus.NEEDS_RECOVERY
            }
            if (!hasUnreconciled && fences.fencedRefs().isEmpty()) {
                store.deleteFencesFileIfEmpty()
            }
            // A retry from the first tool call must also open the gate after a failed app startup.
            ManagementReadiness.mutationBaseAccepted = true
            started = true
        }
    }

    private fun Proposal.isLegacyCreatorRecord(): Boolean = when {
        runId?.startsWith("config:") == true -> false
        runId?.startsWith("skill:") == true -> true
        sessionId == "c0ae7a11-7a3d-4b2e-9f1a-2c4e5d6b7a91" -> true // 2.7 专属会话
        // 2.8 起固定助手只用会话 UUID 和随机运行 UUID。即使会话早已删除，也能识别原提案。
        else -> definitionVersion in 1..3 && Uuid.parseOrNull(sessionId) != null &&
            runId != null && Uuid.parseOrNull(runId) != null
    }

    private fun Proposal.lostConfigurationOwner(): Boolean {
        val run = runId?.takeIf { it.startsWith("config:") } ?: return false
        val dir = File(root.parentFile, "configuration-results/$sessionId")
        return if (run.startsWith("config:undo:")) dir.listFiles { file -> file.extension == "cfg" }.isNullOrEmpty()
        else !File(dir, "${run.removePrefix("config:")}.cfg").isFile
    }

    private suspend fun reconcileRecovered(proposal: Proposal, legacy: Boolean): Boolean {
        val operations = proposal.steps.map { StoreOperationCodec.decode(it.opJson) }
        val ids = proposal.steps.map { "${proposal.proposalId}/${it.stepId}" }
        val facts = operations.mapIndexed { index, op ->
            val gateway = gateways.getValue(op.store)
            val id = ids[index]
            // No application may start until its participation is durable. In particular a file
            // that happens to match a queued operation must never be moved during recovery.
            val noIntent = proposal.steps[index].receipt == null && gateway.readParticipation(id) == null
            when {
                noIntent && op.store == StoreKind.USER_FILES -> OperationFact(OperationFactStatus.NOT_APPLIED)
                op is SettingsTransactionOp && settingsStore.receiptFor("$id/compensate") != null ->
                    OperationFact(OperationFactStatus.NOT_APPLIED)
                else -> {
                    val fact = gateway.reconcile(op, id)
                    if (noIntent && fact.status == OperationFactStatus.UNKNOWN && op !is ConversationRefStripOp)
                        OperationFact(OperationFactStatus.NOT_APPLIED) else fact
                }
            }
        }.toMutableList()
        val removals = operations.filterIsInstance<ConversationRefStripOp>()
        val finishReferences = proposal.runId?.startsWith("config:") == true && removals.isNotEmpty() &&
            operations.first() is SettingsTransactionOp && facts.first().status == OperationFactStatus.APPLIED
        if (finishReferences) {
            val settings = settingsStore.settingsSnapshot()
            val existingBooks = settings.lorebooks.mapTo(hashSetOf()) { it.id.toString() }
            val existingPrompts = settings.promptLibraryIds().mapTo(hashSetOf()) { it.toString() }
            val missing = removals.filter { op ->
                when (op.field) {
                    RefField.LOREBOOK_IDS -> op.removedId !in existingBooks
                    RefField.MODE_INJECTION_IDS -> op.removedId !in existingPrompts
                }
            }
            val original = proposal.readSet.entries.filterIsInstance<ReadSetEntry.Object>()
                .filter { it.ref.domain == ManagementDomain.CONVERSATION }.associate { it.ref.id to it.expected }
            for ((index, op) in operations.withIndex()) {
                if (op !is ConversationRefStripOp || facts[index].status == OperationFactStatus.APPLIED) continue
                if (op !in missing) return false
                facts[index] = roomPort.finishReferenceRemoval(op, ids[index], original, missing)
            }
        }
        // In old requests each committed row has its own atomic receipt. Partial effects are
        // preserved, but the remaining rows must not be changed by migration.
        val unknown = facts.indices.filter { facts[it].status == OperationFactStatus.UNKNOWN }
        for (index in unknown) {
            val op = operations[index] as? ConversationRefStripOp ?: return false
            if (!legacy || op.scope !is RefScope.ByIds) return false
            val written = roomPort.referenceProgress(op, ids[index]) ?: return false
            if (written.isEmpty() || written.size == op.scope.ids.size) return false
        }
        val applied = facts.all { it.status == OperationFactStatus.APPLIED }
        val reason = when {
            applied -> "RECONCILED_FROM_RECEIPTS"
            facts.all { it.status == OperationFactStatus.NOT_APPLIED } -> "RECONCILED_NO_EFFECT"
            legacy -> "RETIRED_PARTIAL_EFFECT"
            operations.size == 2 && operations[0] is SkillStoreOp.RenameSkillTree &&
                (operations[1] is SkillStoreOp.CascadeEnabledSkillsRename || operations[1] is SettingsRestoreOp) &&
                facts[0].status == OperationFactStatus.APPLIED -> {
                val receipt = checkNotNull(facts[0].receipt)
                val result = skillsPort.compensate(operations[0], "${receipt.operationId}/compensate", receipt.afterTokens)
                if (result.status != CompensationStatus.APPLIED) return false
                "RECONCILED_COMPENSATED"
            }
            else -> return false
        }
        store.updateProposal(proposal.proposalId) { current ->
            checkNotNull(current).copy(
                status = if (applied) ProposalStatus.APPLIED else ProposalStatus.FAILED,
                statusReason = reason,
                completedAtMillis = nowMillis(),
                steps = current.steps.mapIndexed { index, step -> step.copy(receipt = facts[index].receipt ?: step.receipt) },
            )
        }
        val phase = if (applied) JournalPhase.PROPOSAL_APPLIED else JournalPhase.PROPOSAL_FAILED
        store.append(JournalEntry(nowMillis(), nowMillis(), proposal.proposalId, phase, payload = reason))
        releaseRecovered(proposal)
        return true
    }

    private suspend fun releaseRecovered(proposal: Proposal) {
        for (step in proposal.steps) {
            val op = StoreOperationCodec.decode(step.opJson)
            gateways.getValue(op.store).releaseParticipation("${proposal.proposalId}/${step.stepId}")
        }
        fences.release(proposal.proposalId)
    }

    /**
     * Ordinary App/Web Settings writers cannot change an object a pending management
     * operation fenced: they would otherwise consume a half-applied dependency.
     */
    private fun installOrdinaryWriteAdmission() {
        ManagementWriteAdmission.install(mutationRuntime, fences)
    }

    /** Is an ordinary conversation fenced by a pending/recovering management operation? */
    fun isConversationFenced(conversationId: Uuid): Boolean =
        fences.isFencedNow(ObjectRef(ManagementDomain.CONVERSATION, conversationId.toString()))

    // ---------------------------------------------------------------- planning

    /** Plan + freeze a proposal. Pure read on the stores; nothing is written outside the Vault/management store. */
    suspend fun preview(command: ManagementCommand, source: Provenance): Proposal =
        freeze(plan(command, source), source)

    /** A planned, not yet stored proposal: lets a caller plan several commands and store all or none. */
    class PlannedCommand internal constructor(
        val command: ManagementCommand,
        val plan: me.rerere.rikkihub.data.management.coordinator.PlannedMutation,
        internal val privateUndo: ManagementCommand? = null,
    )

    /** Plans [command] on the current state. Pure read; nothing is stored. */
    suspend fun plan(command: ManagementCommand, source: Provenance? = null): PlannedCommand {
        ensureStarted()
        val ctx = PlanContext(readPort, nowMillis(), refreshEpoch(), hostIds, source)
        if (command is SubagentPresetCommand) {
            val (plan, inverse) = (adapter(command.domain) as SubagentPresetAdapter).planWithInverse(ctx, command)
            val retention = plan.retention.copy(recycleDays = 30, recoveryMaterialsIncomplete = !cipher.available)
            return PlannedCommand(command, plan.copy(retention = retention), inverse)
        }
        if (command is me.rerere.rikkihub.data.management.adapters.conversation.ConversationManagementCommand &&
            command.command is me.rerere.rikkihub.data.mutation.ConversationMutationCommand.SetCollaboration
        ) {
            val (plan, inverse) = (adapter(command.domain) as ConversationDomainAdapter).planWithInverse(ctx, command)
            val retention = plan.retention.copy(recycleDays = 30, recoveryMaterialsIncomplete = !cipher.available)
            return PlannedCommand(command, plan.copy(retention = retention), inverse)
        }
        return PlannedCommand(command, adapter(command.domain).plan(ctx, command))
    }

    /** Stores a planned command as a PENDING_APPROVAL proposal. */
    suspend fun freeze(planned: PlannedCommand, source: Provenance): Proposal {
        val proposal = proposals.previewPlan(planned.command.domain, encodeCommand(planned.command), planned.plan, source)
        val inverse = planned.privateUndo
        if (inverse != null && !planned.plan.retention.recoveryMaterialsIncomplete) {
            val image = buildJsonObject {
                put("proposalId", JsonPrimitive(proposal.proposalId))
                put("digest", JsonPrimitive(proposal.canonicalDigest))
                put("inverse", JsonPrimitive(encodeCommand(inverse)))
            }
            try {
                val meta = store.store(proposal.proposalId, image.toString().encodeToByteArray(), containsSecrets = true)
                check(meta.encrypted && !meta.incomplete) { "Encrypted recovery storage is unavailable" }
            } catch (error: Exception) {
                proposals.cancel(proposal.proposalId, source.sessionId)
                throw error
            }
        }
        announce(proposal)
        return proposal
    }

    internal fun encodeCommand(command: ManagementCommand): String {
        val json = kotlinx.serialization.json.Json { encodeDefaults = true }
        return when (command) {
            is me.rerere.rikkihub.data.management.adapters.SettingsBatchCommand ->
                json.encodeToString(me.rerere.rikkihub.data.management.adapters.SettingsBatchCommand.serializer(), command)
            is me.rerere.rikkihub.data.management.adapters.SettingsDomainCommand ->
                json.encodeToString(me.rerere.rikkihub.data.management.adapters.SettingsDomainCommand.serializer(), command)
            is me.rerere.rikkihub.data.management.adapters.conversation.ConversationManagementCommand ->
                json.encodeToString(me.rerere.rikkihub.data.management.adapters.conversation.ConversationManagementCommand.serializer(), command)
            is me.rerere.rikkihub.data.management.adapters.character.CharacterManagementCommand ->
                json.encodeToString(me.rerere.rikkihub.data.management.adapters.character.CharacterManagementCommand.serializer(), command)
            is me.rerere.rikkihub.data.management.adapters.subagent.SubagentPresetCommand ->
                json.encodeToString(me.rerere.rikkihub.data.management.adapters.subagent.SubagentPresetCommand.serializer(), command)
            is me.rerere.rikkihub.data.management.adapters.skills.SkillCommand ->
                json.encodeToString(me.rerere.rikkihub.data.management.adapters.skills.SkillCommand.serializer(), command)
            is BoardAssetCommand ->
                json.encodeToString(BoardAssetCommand.serializer(), command)
            else -> throw IllegalArgumentException("Unregistered management command")
        }
    }

    /**
     * Host-produced Undo as a NEW proposal. Precondition: every after-token recorded in
     * the original receipts is still current (nothing changed the touched objects or
     * collections since); otherwise CONFLICT. Settings steps restore the encrypted
     * before-image captured by the gateway at apply time; other domains use their
     * adapter inverse. The model never supplies the restored content.
     */
    suspend fun previewUndo(applied: Proposal, source: Provenance): Proposal? {
        ensureStarted()
        require(applied.status == ProposalStatus.APPLIED)
        // The recovery image was taken in the object shapes of its own definition: no automatic undo across a definition change.
        if (applied.definitionVersion != definitionVersion()) return null
        val receipts = applied.steps.map { it.receipt ?: return null }
        val collaboration = applied.commandDomain == ManagementDomain.CONVERSATION &&
            applied.steps.singleOrNull()?.let {
                (StoreOperationCodec.decode(it.opJson) as? ConversationCommandOp)
                    ?.command is ConversationMutationCommand.SetCollaboration
            } == true
        val privateUndo = if (applied.commandDomain == ManagementDomain.SUBAGENT_PRESET || collaboration) {
            if (applied.sessionId != source.sessionId || applied.retention.recoveryMaterialsIncomplete ||
                receipts.any { it.afterTokens.isEmpty() }) return null
            val image = store.load(applied.proposalId)?.let { Json.parseToJsonElement(it.decodeToString()).jsonObject }
                ?: return null
            if (image["proposalId"]?.jsonPrimitive?.content != applied.proposalId ||
                image["digest"]?.jsonPrimitive?.content != applied.canonicalDigest) return null
            val encoded = image.getValue("inverse").jsonPrimitive.content
            val inverse = if (collaboration) adapter(applied.commandDomain).decodeCommand(encoded)
                else Json.decodeFromString(SubagentPresetCommand.serializer(), encoded)
            plan(inverse, source)
        } else null
        for (receipt in receipts) for (token in receipt.afterTokens) {
            val gateway = gateways[receipt.store] ?: return null
            val current = if (token.ref.id.startsWith("collection:"))
                gateway.collectionToken(token.ref.id.removePrefix("collection:")) else gateway.currentToken(token.ref)
            if (current != token.token) throw me.rerere.rikkihub.data.management.proposal.ProposalServiceError.DomainError(
                me.rerere.rikkihub.data.management.proposal.ProposalErrorCode.TOKEN_CONFLICT,
                "The changed objects were modified after this proposal was applied")
        }
        if (privateUndo != null) return freeze(privateUndo, source)
        val ctx = PlanContext(readPort, nowMillis(), refreshEpoch(), hostIds, source)
        val settingsSteps = applied.steps.filter { StoreOperationCodec.decode(it.opJson).store == StoreKind.SETTINGS_DATASTORE }
        if (settingsSteps.size == applied.steps.size) {
            val gateway = gateways.getValue(StoreKind.SETTINGS_DATASTORE) as SettingsStoreGateway
            val restoreOps = settingsSteps.map { step ->
                val operationId = "${applied.proposalId}/${step.stepId}"
                SettingsRestoreOp(gateway.beforeImageRef(operationId),
                    StoreOperationCodec.decode(step.opJson).objectRefs, "undo-settings")
            }
            val readSet = me.rerere.rikkihub.data.management.common.ReadSet(receipts.flatMap { r ->
                r.afterTokens.map { t ->
                    if (t.ref.id.startsWith("collection:"))
                        me.rerere.rikkihub.data.management.common.ReadSetEntry.Collection(t.ref.id.removePrefix("collection:"), t.token)
                    else me.rerere.rikkihub.data.management.common.ReadSetEntry.Object(t.ref, t.token)
                }
            }.distinct())
            val diff = if (applied.runId?.startsWith("skill:") == true) {
                applied.diffSummary.asReversed().map { it.copy(before = it.after, after = it.before) }
            } else restoreOps.flatMap { op ->
                val snapshot = gateway.loadSnapshot(op.payloadRef)
                undoDiff(settingsPort.settingsSnapshot(), snapshot)
            }
            val plan = me.rerere.rikkihub.data.management.coordinator.PlannedMutation(readSet, restoreOps, diff,
                me.rerere.rikkihub.data.management.common.RiskLevel.HIGH,
                me.rerere.rikkihub.data.management.common.RetentionNote(recycleDays = 30),
                applied.affectedRefs, true, emptyMap())
            val command = kotlinx.serialization.json.buildJsonObject {
                put("undoOf", kotlinx.serialization.json.JsonPrimitive(applied.proposalId))
            }.toString()
            return proposals.previewPlan(applied.commandDomain, command, plan, source)
        }
        if (applied.commandDomain == ManagementDomain.BOARD_ASSET) {
            val boardOps = applied.steps.map { step ->
                StoreOperationCodec.decode(step.opJson) as? BoardAssetStoreOp ?: return null
            }
            val readSet = me.rerere.rikkihub.data.management.common.ReadSet(receipts.flatMap { r ->
                r.afterTokens.map { t ->
                    if (t.ref.id.startsWith("collection:"))
                        me.rerere.rikkihub.data.management.common.ReadSetEntry.Collection(t.ref.id.removePrefix("collection:"), t.token)
                    else me.rerere.rikkihub.data.management.common.ReadSetEntry.Object(t.ref, t.token)
                }
            }.distinct())
            val boardAdapter = adapter(ManagementDomain.BOARD_ASSET) as BoardAssetAdapter
            val plan = boardAdapter.planUndo(boardOps, readSet)
            val command = kotlinx.serialization.json.buildJsonObject {
                put("undoOf", kotlinx.serialization.json.JsonPrimitive(applied.proposalId))
            }.toString()
            return proposals.previewPlan(applied.commandDomain, command, plan, source)
                .also { announce(it) }
        }
        val adapter = adapter(applied.commandDomain)
        val original = runCatching { adapter.decodeCommand(applied.commandJson) }.getOrNull() ?: return null
        val inverse = adapter.inverse(ctx, original) ?: return null
        return preview(inverse, source)
    }

    private fun undoDiff(current: me.rerere.rikkihub.data.datastore.Settings,
                         snapshot: kotlinx.serialization.json.JsonObject): List<me.rerere.rikkihub.data.management.common.DiffLine> {
        val json = kotlinx.serialization.json.Json { encodeDefaults = true }
        val raw = json.encodeToJsonElement(me.rerere.rikkihub.data.datastore.Settings.serializer(), current)
            as kotlinx.serialization.json.JsonObject
        val keyOf = mapOf("settings.quickMessages" to "quickMessages", "settings.modeInjections" to "promptLibrary",
            "settings.lorebooks" to "lorebooks", "settings.assistants" to "assistants", "settings.assistantTags" to "assistantTags",
            "settings.dice" to "dice")
        return snapshot.flatMap { (target, value) ->
            SettingsRecoverySnapshots.collaborationOwner(target)?.let { owner ->
                val before = current.assistants.firstOrNull { it.id == owner }?.collaboration?.let {
                    json.encodeToJsonElement(me.rerere.rikkihub.data.model.CollaborationConfig.serializer(), it).jsonObject
                }
                return@flatMap collaborationDiff(target, before, value as? kotlinx.serialization.json.JsonObject)
            }
            val key = keyOf[target]
            if (key == null) listOf(me.rerere.rikkihub.data.management.common.DiffLine(target, "current", "restore previous value"))
            else {
                fun label(o: kotlinx.serialization.json.JsonElement) = (o as? kotlinx.serialization.json.JsonObject)?.let { obj ->
                    listOf("name", "title").firstNotNullOfOrNull { (obj[it] as? kotlinx.serialization.json.JsonPrimitive)?.content } ?: ""
                } ?: ""
                fun byId(e: kotlinx.serialization.json.JsonElement?) = (e as? kotlinx.serialization.json.JsonArray).orEmpty()
                    // 提示词库条目的 id 叫 identifier（酒馆字段名），其余集合叫 id
                    .associateBy { obj ->
                        val o = obj as kotlinx.serialization.json.JsonObject
                        ((o["id"] ?: o["identifier"]) as kotlinx.serialization.json.JsonPrimitive).content
                    }
                val now = byId(raw[key]); val then = byId(value)
                val changes = (now.keys + then.keys).mapNotNull { id ->
                    when {
                        id !in then -> me.rerere.rikkihub.data.management.common.DiffLine("$target[$id]", label(now.getValue(id)), null)
                        id !in now -> me.rerere.rikkihub.data.management.common.DiffLine("$target[$id]", null, label(then.getValue(id)))
                        now[id] != then[id] -> me.rerere.rikkihub.data.management.common.DiffLine("$target[$id]", label(now.getValue(id)), label(then.getValue(id)) + " (previous version)")
                        else -> null
                    }
                }
                if (key != "assistants") changes else changes + (then.keys - now.keys)
                    .filterNot { "settings.assistants.$it.collaboration" in snapshot }.flatMap { id ->
                    val config = then.getValue(id).jsonObject["collaboration"] as? kotlinx.serialization.json.JsonObject
                    collaborationDiff("$target[$id].collaboration", null, config)
                }
            }
        }
    }

    // ---------------------------------------------------------------- change notifications

    private val proposalChangeSignals = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 64)

    /** Session ids (a creator conversation id) whose proposals were created, approved, applied, rejected or cancelled. */
    val proposalChanges: kotlinx.coroutines.flow.Flow<String> get() = proposalChangeSignals

    private fun announce(proposal: Proposal) {
        if (proposal.runId?.startsWith("skill:") != true && proposal.runId?.startsWith("config:") != true) proposalChangeSignals.tryEmit(proposal.sessionId)
    }

    // ---------------------------------------------------------------- native approval

    /** Native screen loads the frozen proposal and gets an in-process, single-use review handle. */
    suspend fun review(proposalId: String): Pair<Proposal, NativeProposalReview> {
        ensureStarted()
        refreshEpoch()
        return proposals.nativeReview(proposalId)
    }

    internal suspend fun applyConfiguration(proposal: Proposal): Proposal {
        ensureStarted()
        val claimed = proposals.claimConfiguration(proposal)
        return coordinator.applyClaimed(claimed.proposalId, adapter(claimed.commandDomain))
    }

    suspend fun approveAndApply(review: NativeProposalReview): Proposal {
        ensureStarted()
        refreshEpoch()
        val permit = proposals.approveNative(review)
        val claimed = proposals.claimApprovedForApply(permit)
        try {
            return coordinator.applyClaimed(claimed.proposalId, adapter(claimed.commandDomain))
        } finally {
            announce(claimed)
        }
    }

    /**
     * Native "approve all": every pending proposal of [sessionId], oldest first, each through
     * the same review → approve → claim → apply path. Proposals planned from the same base
     * conflict once a sibling changed their collection; when every object such a proposal
     * read is still unchanged, its command is re-planned on the current state and applied
     * (object-level conflicts stay CONFLICT for manual review). A failure does not stop the rest.
     */
    suspend fun approveAllAndApply(sessionId: String): List<Result<Proposal>> {
        val pending = list()
            .filter { it.sessionId == sessionId && it.runId?.startsWith("skill:") != true && it.status == ProposalStatus.PENDING_APPROVAL }
            .sortedBy { it.createdAtMillis }
        return pending.map { proposal ->
            runCatching {
                if (requiresIndividualCollaborationReview(proposal)) {
                    throw ProposalServiceError.DomainError(ProposalErrorCode.FORBIDDEN_FIELD,
                        "Review collaboration settings, specialist permissions and affected workspaces individually")
                }
                if (requiresIndividualScriptReview(proposal)) {
                    throw me.rerere.rikkihub.data.management.proposal.ProposalServiceError.DomainError(
                        me.rerere.rikkihub.data.management.proposal.ProposalErrorCode.FORBIDDEN_FIELD,
                        "Proposal ${proposal.proposalId} contains custom script and requires individual review",
                    )
                }
                val applied = approveAndApply(review(proposal.proposalId).second)
                if (applied.status == ProposalStatus.CONFLICT && readObjectsUnchanged(proposal)) {
                    rebaseAndApply(proposal) ?: applied
                } else applied
            }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
        }
    }

    /** True when only collection revisions moved since planning: every read object is at its planned version. */
    private suspend fun readObjectsUnchanged(proposal: Proposal): Boolean =
        proposal.readSet.entries
            .filterIsInstance<me.rerere.rikkihub.data.management.common.ReadSetEntry.Object>()
            .all { entry ->
                gateways[me.rerere.rikkihub.data.management.ports.StoreRouting.forObject(entry.ref)]
                    ?.currentToken(entry.ref) == entry.expected
            }

    /** Re-plans [original]'s command against the current state and applies it; null when it cannot be re-planned. */
    private suspend fun rebaseAndApply(original: Proposal): Proposal? {
        if (requiresIndividualScriptReview(original) || requiresIndividualCollaborationReview(original)) return null
        val command = runCatching { adapter(original.commandDomain).decodeCommand(original.commandJson) }
            .getOrNull() ?: return null
        val source = Provenance(original.sessionId, original.runId ?: return null, original.callBindingId ?: return null)
        val rebased = preview(command, source)
        if (requiresIndividualCollaborationReview(rebased)) return null
        // P0-3: never auto-approve a rebased proposal that contains custom script or whose script digest changed.
        if (requiresIndividualScriptReview(rebased) || scriptDigestsOf(rebased) != scriptDigestsOf(original)) {
            throw me.rerere.rikkihub.data.management.proposal.ProposalServiceError.DomainError(
                me.rerere.rikkihub.data.management.proposal.ProposalErrorCode.FORBIDDEN_FIELD,
                "Rebased proposal ${rebased.proposalId} contains custom script and requires individual review",
            )
        }
        return approveAndApply(review(rebased.proposalId).second)
    }

    private suspend fun requiresIndividualCollaborationReview(proposal: Proposal): Boolean {
        if (proposal.commandDomain == ManagementDomain.SUBAGENT_PRESET) return proposal.requiresEnhancedConfirm
        return proposal.steps.any { step ->
            when (val op = StoreOperationCodec.decode(step.opJson)) {
                is ConversationCommandOp -> op.command is ConversationMutationCommand.SetCollaboration
                is SettingsCollaborationOp -> true
                is SettingsTransactionOp -> op.operations.any { StoreOperationCodec.decode(it) is SettingsCollaborationOp }
                is SettingsRestoreOp -> {
                    val gateway = gateways.getValue(StoreKind.SETTINGS_DATASTORE) as SettingsStoreGateway
                    proposal.diffSummary.any { it.path.startsWith("settings.assistants[") && "].collaboration." in it.path } ||
                        gateway.loadSnapshot(op.payloadRef).keys.any { SettingsRecoverySnapshots.collaborationOwner(it) != null }
                }
                else -> false
            }
        }
    }

    /** True when [proposal] carries a Q10 custom-script marker or step requiring explicit individual review. */
    private fun requiresIndividualScriptReview(proposal: Proposal): Boolean {
        if (proposal.diffSummary.any { it.path == BoardAssetAdapter.Q10_SCRIPT_REVIEW_PATH }) return true
        return proposal.steps.any { step ->
            val op = runCatching { StoreOperationCodec.decode(step.opJson) }.getOrNull()
            op is BoardAssetStoreOp.Put && op.containsCustomScript
        }
    }

    private fun scriptDigestsOf(proposal: Proposal): List<Pair<String, String?>> =
        proposal.steps.mapNotNull { step ->
            val op = runCatching { StoreOperationCodec.decode(step.opJson) }.getOrNull() as? BoardAssetStoreOp.Put
            op?.let { "${it.kind.wire}:${it.id}" to it.scriptDigest }
        }.sortedBy { it.first }

    suspend fun reject(proposalId: String): Proposal {
        val proposal = proposals.get(proposalId)
        return proposals.rejectNative(proposalId, proposal.canonicalDigest).also { announce(it) }
    }

    suspend fun cancel(proposalId: String): Proposal {
        val proposal = proposals.get(proposalId)
        return proposals.cancel(proposalId, proposal.sessionId).also { announce(it) }
    }

    suspend fun list(): List<Proposal> {
        ensureStarted()
        return store.listAll().sortedByDescending { it.createdAtMillis }
    }

    fun writeGateStatus(): WriteGateStatus = gate.status()
}

/**
 * Multi-domain `StoreKind.USER_FILES` gateway routing `files.skill.v1` operations to [skills]
 * (unchanged) and `files.board_asset.v1` operations to [boardAssets].
 */
private class CompositeUserFilesGateway(
    private val skills: SkillsManagementPort,
    private val boardAssets: BoardAssetManagementPort?,
) : StoreGateway {
    override val store: StoreKind = StoreKind.USER_FILES

    private fun requireBoardAssets(): BoardAssetManagementPort =
        boardAssets ?: throw IllegalStateException("Board assets store is not configured")

    override suspend fun apply(
        op: StoreOperation,
        operationId: String,
        expected: List<me.rerere.rikkihub.data.management.common.ReadSetEntry>,
    ): StoreReceipt = when (op) {
        is SkillStoreOp -> skills.apply(op, operationId, expected)
        is BoardAssetStoreOp -> requireBoardAssets().apply(op, operationId, expected)
        else -> throw IllegalArgumentException("Unsupported USER_FILES operation: ${op.opKind}")
    }

    override suspend fun currentToken(ref: ObjectRef): me.rerere.rikkihub.data.management.common.VersionToken? =
        when (ref.domain) {
            ManagementDomain.USER_SKILL -> skills.currentToken(ref)
            ManagementDomain.BOARD_ASSET -> requireBoardAssets().currentToken(ref)
            else -> throw IllegalArgumentException("Object does not belong to USER_FILES: $ref")
        }

    override suspend fun storageEpoch(): Long {
        val skillEpoch = skills.storageEpoch()
        val boardPort = boardAssets ?: return skillEpoch
        return skillEpoch * 31L + boardPort.storageEpoch()
    }

    override suspend fun reconcile(op: StoreOperation, operationId: String): OperationFact = when (op) {
        is SkillStoreOp -> skills.reconcile(op, operationId)
        is BoardAssetStoreOp -> boardAssets?.reconcile(op, operationId) ?: OperationFact(OperationFactStatus.UNKNOWN)
        else -> OperationFact(OperationFactStatus.UNKNOWN)
    }

    override suspend fun collectionToken(collectionId: String): me.rerere.rikkihub.data.management.common.VersionToken =
        if (collectionId.startsWith(BoardAssetCollections.PREFIX)) {
            requireBoardAssets().collectionToken(collectionId)
        } else {
            skills.collectionToken(collectionId)
        }

    override suspend fun compensate(
        op: StoreOperation,
        operationId: String,
        afterTokens: List<TokenRef>,
    ): CompensationResult = when (op) {
        is SkillStoreOp -> skills.compensate(op, operationId, afterTokens)
        is BoardAssetStoreOp -> boardAssets?.compensate(op, operationId, afterTokens)
            ?: CompensationResult(CompensationStatus.FAILED, reason = "Board assets store is not configured")
        else -> CompensationResult(CompensationStatus.FAILED, reason = "Unsupported USER_FILES operation")
    }

    override suspend fun writeParticipation(record: ParticipationRecord) = skills.writeParticipation(record)
    override suspend fun readParticipation(operationId: String): ParticipationRecord? = skills.readParticipation(operationId)
    override suspend fun pendingParticipations(): List<ParticipationRecord> = skills.pendingParticipations()
    override suspend fun releaseParticipation(operationId: String) = skills.releaseParticipation(operationId)
}

/** Production Room backend: repositories + ChatService command channel. */
class AppRoomManagementBackend(
    private val chatService: () -> ChatService,
    private val conversations: ConversationRepository,
    private val subagents: SubagentPresetRepository,
    private val workspaces: WorkspaceRepository,
    private val mutationRuntime: MutationRuntime,
    private val characters: me.rerere.rikkihub.data.repository.CharacterRepository? = null,
) : RoomManagementBackend {
    override suspend fun epoch(): Long = mutationRuntime.epochs.epoch(MutationDomain.ROOM_CONVERSATION)
    override suspend fun conversationRow(id: Uuid): Conversation? = conversations.managedRow(id)
    override suspend fun conversationTree(id: Uuid): Conversation? = conversations.managedTree(id)
    override suspend fun isDeleted(id: Uuid): Boolean = conversations.isSoftDeleted(id)
    override fun busyReason(id: Uuid): String? = chatService().managementBusyReason(id)
    override suspend fun referenceRows(): List<RoomManagementBackend.ReferenceRow> =
        conversations.referenceRows().map { RoomManagementBackend.ReferenceRow(it.id, it.modeInjectionIds, it.lorebookIds, it.revision, it.generation) }

    override suspend fun applyConversationCommand(
        id: Uuid, expected: ConversationVersion?, operationId: String,
        command: ConversationMutationCommand, hostIds: ConversationHostIds,
    ): ConversationVersion = chatService().applyConversationCommand(id, expected, operationId, command, hostIds)

    override suspend fun characterIds(): List<String> = characters?.summaries()?.map { it.id.toString() }.orEmpty()
    override suspend fun character(id: Uuid): me.rerere.rikkihub.data.model.CharacterRecord? = characters?.get(id)
    override suspend fun characterCreate(id: Uuid, card: me.rerere.tavern.card.CharacterCard, extraBookIds: List<Uuid>) {
        val repository = characters ?: throw UnsupportedOperationException("Characters are not available")
        repository.create(card, id = id, local = me.rerere.rikkihub.data.model.CharacterLocalSettings(extraBookIds = extraBookIds.distinct()))
    }
    override suspend fun characterPatch(
        id: Uuid, expectedRevision: Long, transform: (me.rerere.rikkihub.data.model.CharacterRecord) -> me.rerere.rikkihub.data.model.CharacterRecord,
    ) {
        val repository = characters ?: throw UnsupportedOperationException("Characters are not available")
        try {
            repository.update(id, expectedRevision, transform)
        } catch (e: me.rerere.rikkihub.data.repository.CharacterConflictException) {
            throw me.rerere.rikkihub.data.mutation.MutationConflictException(e.message ?: "The character was changed elsewhere")
        } catch (e: NoSuchElementException) {
            throw me.rerere.rikkihub.data.mutation.MutationConflictException("The character no longer exists")
        }
    }

    override suspend fun receiptAfter(operationId: String): String? = conversations.operationReceipt(operationId)?.afterToken
    override suspend fun removeManagementReceipts(operationIds: Set<String>) =
        conversations.removeManagementReceipts(operationIds)
    override suspend fun writeReceipt(operationId: String, objectKey: String, after: String) =
        conversations.writeManagementReceipt(operationId, objectKey, after)

    override suspend fun library(): List<WorkspaceSubagentPreset> =
        subagents.list().presets ?: throw IllegalStateException("Preset library is corrupt")
    override suspend fun libraryRevision(): Long = subagents.libraryRevision()
    override suspend fun workspaces(): List<RoomManagementBackend.WorkspaceRow> =
        workspaces.list().map { RoomManagementBackend.WorkspaceRow(it.id, it.name, it.subagentPresets) }
    override suspend fun libraryCreate(preset: WorkspaceSubagentPreset, workspaceIds: Set<String>) {
        subagents.create(preset.copy(libraryPresetId = null), workspaceIds, assignedId = preset.id)
    }
    override suspend fun libraryUpdate(preset: WorkspaceSubagentPreset, expectedVersion: Long, workspaceIds: Set<String>?) {
        subagents.update(preset, expectedVersion, workspaceIds)
    }
    override suspend fun libraryDelete(presetId: String, expectedVersion: Long) { subagents.delete(presetId, expectedVersion) }
    override suspend fun libraryReorder(orderedIds: List<String>) { subagents.reorder(orderedIds) }
    override suspend fun libraryReorder(orderedIds: List<String>, expectedVersions: Map<String, Long>) {
        subagents.reorder(orderedIds, expectedVersions)
    }
    override suspend fun legacyPresetPatch(workspaceId: String?, preset: WorkspaceSubagentPreset, expectedVersion: Long) {
        val edit = { current: WorkspaceSubagentPreset -> WorkspaceSubagentPresets.mergeLegacyEdit(current, preset) }
        if (workspaceId == null) subagents.update(preset.id, expectedVersion, null, edit)
        else workspaces.updateSubagentPreset(workspaceId, preset.id, expectedVersion, edit)
    }
    override suspend fun localCreate(workspaceId: String, preset: WorkspaceSubagentPreset) {
        workspaces.createSubagentPreset(workspaceId, preset.copy(libraryPresetId = null), assignedId = preset.id)
    }
    override suspend fun localUpdate(workspaceId: String, preset: WorkspaceSubagentPreset, expectedVersion: Long) {
        workspaces.updateSubagentPreset(workspaceId, preset, expectedVersion)
    }
    override suspend fun localDelete(workspaceId: String, presetId: String, expectedVersion: Long) {
        workspaces.deleteSubagentPreset(workspaceId, presetId, expectedVersion)
    }
    override suspend fun localReorder(workspaceId: String, orderedIds: List<String>, expectedVersions: Map<String, Long>) {
        workspaces.reorderSubagentPresets(workspaceId, orderedIds, expectedVersions)
    }
}

/** Production Skills backend over the app's user/builtin skill roots. */
class AppSkillsBackend(
    private val filesRoot: File,
    private val receiptsDir: File,
    private val mutationRuntime: MutationRuntime,
) : SkillsBackend {
    private val root = filesRoot.canonicalFile
    override val userRoot: File = File(root, me.rerere.rikkihub.data.files.FileFolders.SKILLS)
    override val builtinRoot: File = File(root, me.rerere.rikkihub.data.files.FileFolders.BUILTIN_SKILLS)
    override suspend fun epoch(): Long = mutationRuntime.epochs.epoch(MutationDomain.SKILLS_FILES)
    override fun <T> locked(block: () -> T): T = BuiltinSkillPublisher.locked(root, block)
    override fun skillName(dir: File): String? {
        val file = File(dir, "SKILL.md")
        if (!file.isFile || java.nio.file.Files.isSymbolicLink(file.toPath())) return null
        return (SkillFrontmatterParser.parse(file.readText())["name"] as? String)?.takeIf { it.isNotBlank() }
    }
    private fun receiptFile(operationId: String): File {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(operationId.toByteArray())
            .joinToString("") { "%02x".format(it) }
        return File(receiptsDir, "$digest.json")
    }
    override suspend fun receipt(operationId: String): String? =
        receiptFile(operationId).takeIf { it.isFile }?.readText()
    override suspend fun writeReceipt(operationId: String, json: String) {
        receiptsDir.mkdirs()
        val target = receiptFile(operationId)
        val temp = File.createTempFile(".receipt-", ".tmp", receiptsDir)
        temp.outputStream().use { it.write(json.toByteArray()); it.fd.sync() }
        java.nio.file.Files.move(temp.toPath(), target.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE,
            java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    }
}

/**
 * Shared ordinary-write fence admission installed before Koin starts and reused by
 * [ManagementRuntime] without any replacement window.
 */
internal object ManagementWriteAdmission {
    private val NESTED_PREFIX =
        Regex("^settings\\.(lorebooks|assistants)\\.([0-9a-fA-F-]{36})\\.(entries|presetEntries|regexScripts)$")

    fun install(mutationRuntime: MutationRuntime, fences: ObjectFenceRegistry) {
        mutationRuntime.installWriteAdmission { domain, keys, operationId, actor ->
            if (actor == MutationActor.MANAGEMENT || actor == MutationActor.MAINTENANCE) return@installWriteAdmission
            if (domain != MutationDomain.SETTINGS) return@installWriteAdmission
            val snapshot = fences.admissionSnapshot()
            if (snapshot.closed) {
                throw MutationFencedException(
                    domain,
                    snapshot.closedReason ?: "management_fences_closed",
                    operationId,
                )
            }
            for (ref in snapshot.entries.keys) {
                val key = runCatching { SettingsManagementPort.objectKey(ref) }.getOrNull()
                val blocked = when {
                    ref.id.startsWith("collection:") -> {
                        val prefix = collectionObjectPrefix(ref.id.removePrefix("collection:"))
                        prefix != null && keys.any { it.startsWith(prefix) }
                    }
                    key != null -> key in keys
                    else -> false
                }
                if (blocked) throw MutationFencedException(domain, key ?: ref.id, operationId)
            }
        }
    }

    private fun collectionObjectPrefix(collection: String): String? = when (collection) {
        "settings.quickMessages" -> "quickMessage:"
        "settings.modeInjections" -> "modeInjection:"
        "settings.lorebooks" -> "lorebook:"
        "settings.dice" -> "dice:"
        "settings.assistants" -> "assistant:"
        "settings.assistantTags" -> "assistantTag:"
        "settings.providers" -> "provider:"
        "settings.tavern" -> "setting:tavern"
        "settings.tavern.regexScripts" -> "globalRegex:"
        else -> NESTED_PREFIX.matchEntire(collection)?.let { m ->
            val parent = m.groupValues[2]
            when (m.groupValues[1] to m.groupValues[3]) {
                "lorebooks" to "entries" -> "lorebookEntry:$parent/"
                "assistants" to "presetEntries" -> "presetEntry:$parent/"
                "assistants" to "regexScripts" -> "assistantRegex:$parent/"
                else -> null
            }
        } ?: if (collection.startsWith("settings.providers.")) "model:" else null
    }
}

/**
 * Cold-start Phase C handle created before `startKoin` so ordinary Settings writes are
 * fail-closed immediately without instantiating [ManagementRuntime] or Room on the main thread.
 */
internal class ManagementStartupFences private constructor(
    val fenceStore: FileBackedFenceStore,
    val fences: ObjectFenceRegistry,
    val usedFastPath: Boolean,
) {
    companion object {
        fun installBeforeKoin(
            mutationRuntime: MutationRuntime,
            managementRoot: File,
            nowMillis: () -> Long = System::currentTimeMillis,
        ): ManagementStartupFences {
            val fenceStore = FileBackedFenceStore(managementRoot)
            val fences = ObjectFenceRegistry(fenceStore, nowMillis = nowMillis, initiallyClosed = true)
            // Fail-closed BEFORE any probe or Koin eager singleton can run.
            ManagementWriteAdmission.install(mutationRuntime, fences)
            val fastPath = when (fenceStore.probeStartupFences()) {
                FileBackedFenceStore.StartupFenceProbe.ABSENT -> {
                    fences.publishStartupVerified(emptyList())
                    true
                }
                FileBackedFenceStore.StartupFenceProbe.PRESENT -> {
                    try {
                        val entries = fenceStore.readStartupFencesSync()
                        fences.publishStartupVerified(entries)
                    } catch (failure: Throwable) {
                        fences.markStartupFailed("STARTUP_FENCE_LOAD_FAILED:${failure::class.java.simpleName}")
                        runCatching { Log.e(TAG, "Management startup fence load failed; keeping writes closed", failure) }
                    }
                    false
                }
                FileBackedFenceStore.StartupFenceProbe.INVALID_OR_ERROR -> {
                    fences.markStartupFailed("STARTUP_FENCE_PROBE_INVALID")
                    runCatching { Log.e(TAG, "Management startup fence probe invalid; keeping writes closed") }
                    false
                }
            }
            return ManagementStartupFences(fenceStore, fences, usedFastPath = fastPath)
        }
    }
}
