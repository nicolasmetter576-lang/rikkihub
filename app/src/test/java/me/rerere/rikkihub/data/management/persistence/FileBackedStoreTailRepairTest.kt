package me.rerere.rikkihub.data.management.persistence

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import me.rerere.rikkihub.data.db.StorageMaintenanceCoordinator
import me.rerere.rikkihub.data.management.audit.AuditEvent
import me.rerere.rikkihub.data.management.audit.AuditKind
import me.rerere.rikkihub.data.management.common.ManagementDomain
import me.rerere.rikkihub.data.management.common.ObjectRef
import me.rerere.rikkihub.data.management.common.ReadSet
import me.rerere.rikkihub.data.management.common.RetentionNote
import me.rerere.rikkihub.data.management.common.RiskLevel
import me.rerere.rikkihub.data.management.ports.ParticipationPhase
import me.rerere.rikkihub.data.management.ports.ParticipationRecord
import me.rerere.rikkihub.data.management.ports.StoreKind
import me.rerere.rikkihub.data.management.proposal.Proposal
import me.rerere.rikkihub.data.management.proposal.ProposalStatus
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.charset.StandardCharsets

class FileBackedStoreTailRepairTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Serializable
    private data class SampleRow(val id: Int, val text: String)

    @Test
    fun `repairTruncatedTail leaves newline-terminated files untouched and truncates partial tails across 4KB boundaries`() {
        val io = AtomicFileIO()

        // 1. Complete newline-terminated file stays untouched
        val clean = temp.newFile("clean.log")
        val cleanBytes = "{\"id\":1}\n{\"id\":2}\n".toByteArray(StandardCharsets.UTF_8)
        clean.writeBytes(cleanBytes)
        io.repairTruncatedTail(clean)
        assertArrayEquals(cleanBytes, clean.readBytes())

        // 2. Single partial line without any newline truncates to 0 bytes
        val singlePartial = temp.newFile("single-partial.log")
        singlePartial.writeText("{\"id\":1,\"broken\":", StandardCharsets.UTF_8)
        io.repairTruncatedTail(singlePartial)
        assertEquals(0L, singlePartial.length())

        // 3. Multi-chunk (>10KB) truncated tail after valid lines truncates back to exact last newline
        val largePartial = temp.newFile("large-partial.log")
        val prefix = "{\"id\":1,\"text\":\"ok\"}\n{\"id\":2,\"text\":\"still-ok\"}\n"
        val brokenTail = "{\"id\":3,\"text\":\"" + "x".repeat(10_500)
        largePartial.writeText(prefix + brokenTail, StandardCharsets.UTF_8)
        io.repairTruncatedTail(largePartial)
        assertEquals(prefix, largePartial.readText(StandardCharsets.UTF_8))
    }

    @Test
    fun `countNonBlankLines matches readAll across blank lines and truncated fragments`() = runBlocking {
        val file = temp.newFile("ledger.log")
        val io = AtomicFileIO()
        val ledger = NdjsonLedger(file, SampleRow.serializer(), io)
        assertEquals(0, ledger.countNonBlankLines())

        ledger.appendEntry(SampleRow(1, "alpha"))
        ledger.appendEntry(SampleRow(2, "beta"))
        assertEquals(2, ledger.countNonBlankLines())

        // Inject blank lines + non-newline truncated tail
        file.appendText("\n   \r\n{\"id\":3,\"text\":\"trunc", StandardCharsets.UTF_8)
        assertEquals(2, ledger.countNonBlankLines())
        assertEquals(2, ledger.readAll().size)

        // Next append repairs truncated tail and appends cleanly
        ledger.appendEntry(SampleRow(3, "gamma"))
        assertEquals(3, ledger.countNonBlankLines())
        assertEquals(listOf(1, 2, 3), ledger.readAll().map { it.id })
    }

    @Test
    fun `audit log caches entry count across appends and pruneBefore while protecting recovery proposals`() = runBlocking {
        val root = temp.newFolder("mgmt-audit")
        var clock = 1_000L
        val store = FileBackedManagementStore(root, nowMillis = { clock })

        fun event(id: String, proposalId: String, at: Long) = AuditEvent(
            auditEventId = id,
            atMillis = at,
            proposalId = proposalId,
            sessionId = null,
            runId = null,
            approvalDigest = null,
            kind = AuditKind.PROPOSAL_CREATED,
        )

        store.append(event("e1", "p-expired-drop", 100L))
        store.append(event("e2", "p-expired-protected", 100L))
        store.append(event("e3", "p-fresh", 900L))

        val removed = store.pruneBefore(cutoffMillis = 500L, protectedProposalIds = setOf("p-expired-protected"))
        assertEquals(1, removed)
        assertEquals(listOf("e2", "e3"), store.allAuditEntries().map { it.auditEventId })

        // Re-open store from disk to verify cold lazy initialization of cachedAuditCount via countNonBlankLines
        val reopened = FileBackedManagementStore(root, nowMillis = { clock })
        reopened.append(event("e4", "p-fresh-2", 950L))
        assertEquals(listOf("e2", "e3", "e4"), reopened.allAuditEntries().map { it.auditEventId })
    }

    @Test
    fun `pruneExpiredRecyclePayloads removes expired unprotected pairs and stale orphans while keeping protected and valid payloads`() = runBlocking {
        val root = temp.newFolder("mgmt-recycle")
        var clock = 1_000L
        val store = FileBackedManagementStore(root, nowMillis = { clock })

        // Created at t=1_000L -> expires at 1_000L + 30d
        store.store("p-drop", "drop-secret".toByteArray(), containsSecrets = false)
        store.store("p-protect", "keep-secret".toByteArray(), containsSecrets = false)

        val dayMs = 86_400_000L
        clock = 1_000L + 20L * dayMs
        store.store("p-valid", "valid-20d".toByteArray(), containsSecrets = false)

        // Advance past 31 days from initial creation: p-drop and p-protect are expired, p-valid has 19d left (even though >24h old on disk!)
        val now = 1_000L + 31L * dayMs
        val recycleDir = File(root, "recycle")
        File(recycleDir, "p-valid.bin").setLastModified(now - 5L * dayMs)

        // Create a >24h orphan .bin and a fresh <24h .tmp
        val staleOrphan = File(recycleDir, "orphan-old.bin").apply {
            writeText("stale")
            setLastModified(now - 2L * dayMs)
        }
        val freshTmp = File(recycleDir, "in-flight.bin.tmp-123").apply {
            writeText("writing")
            setLastModified(now - 60_000L)
        }

        val pruned = store.pruneExpiredRecyclePayloads(
            nowMillis = now,
            protectedProposalIds = setOf("p-protect"),
        )
        assertEquals(2, pruned) // p-drop pair + staleOrphan
        assertNull(store.meta("p-drop"))
        assertFalse(File(recycleDir, "p-drop.bin").exists())
        assertNotNull(store.meta("p-protect"))
        assertTrue(File(recycleDir, "p-protect.bin").exists())
        assertNotNull(store.meta("p-valid"))
        assertTrue(File(recycleDir, "p-valid.bin").exists())
        assertFalse(staleOrphan.exists())
        assertTrue(freshTmp.exists())
    }

    @Test
    fun `collectProtectedProposalIds unions active proposals fences and pending participation records`() = runBlocking {
        val root = temp.newFolder("mgmt-protected")
        val store = FileBackedManagementStore(root)

        fun proposal(id: String, status: ProposalStatus) = Proposal(
            proposalId = id,
            sessionId = "s",
            runId = null,
            callBindingId = null,
            definitionVersion = 1,
            commandJson = "{}",
            commandDomain = ManagementDomain.QUICK_MESSAGE,
            hostAssignedIds = emptyMap(),
            readSet = ReadSet(emptyList()),
            readSetFingerprint = "fp",
            steps = emptyList(),
            diffSummary = emptyList(),
            risk = RiskLevel.LOW,
            retention = RetentionNote(),
            canonicalDigest = "d".repeat(64),
            status = status,
            requiresEnhancedConfirm = false,
            createdAtMillis = 1L,
            expiresAtMillis = 2L,
        )

        store.put(proposal("p-applied", ProposalStatus.APPLIED))
        store.put(proposal("p-recovery", ProposalStatus.NEEDS_RECOVERY))
        store.put(proposal("p-applying", ProposalStatus.APPLYING))
        store.install(listOf(FenceEntry(ObjectRef(ManagementDomain.QUICK_MESSAGE, "qm:1"), "p-fenced", 1L)))
        store.write(
            StoreKind.MAIN_ROOM,
            ParticipationRecord(
                operationId = "p-intent/step-0",
                store = StoreKind.MAIN_ROOM,
                targets = emptyList(),
                phase = ParticipationPhase.INTENT,
                storageEpoch = 0L,
                fenceHeld = false,
                receiptOperationId = null,
                updatedAtMillis = 1L,
            )
        )

        val protectedIds = StorageMaintenanceCoordinator.collectProtectedProposalIds(store)
        assertFalse("p-applied" in protectedIds)
        assertTrue(protectedIds.containsAll(listOf("p-recovery", "p-applying", "p-fenced", "p-intent", "p-intent/step-0")))
    }
}
