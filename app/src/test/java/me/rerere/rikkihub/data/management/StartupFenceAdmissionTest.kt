package me.rerere.rikkihub.data.management

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.management.common.DiffLine
import me.rerere.rikkihub.data.management.common.ManagementDomain
import me.rerere.rikkihub.data.management.common.ObjectRef
import me.rerere.rikkihub.data.management.common.ReadSet
import me.rerere.rikkihub.data.management.common.ReadSetEntry
import me.rerere.rikkihub.data.management.common.RetentionNote
import me.rerere.rikkihub.data.management.common.RiskLevel
import me.rerere.rikkihub.data.management.common.VersionToken
import me.rerere.rikkihub.data.management.coordinator.ManagementWriteGate
import me.rerere.rikkihub.data.management.coordinator.ObjectFenceRegistry
import me.rerere.rikkihub.data.management.coordinator.PlannedMutation
import me.rerere.rikkihub.data.management.coordinator.WriteGateStatus
import me.rerere.rikkihub.data.management.persistence.FileBackedFenceStore
import me.rerere.rikkihub.data.management.persistence.FileBackedManagementStore
import me.rerere.rikkihub.data.management.persistence.ManagementProposalStore
import me.rerere.rikkihub.data.management.ports.CollectionPatch
import me.rerere.rikkihub.data.management.ports.SettingsCollectionOp
import me.rerere.rikkihub.data.management.proposal.CreatorProposalService
import me.rerere.rikkihub.data.management.proposal.NativeApprovalAuthority
import me.rerere.rikkihub.data.management.proposal.Proposal
import me.rerere.rikkihub.data.management.proposal.ProposalStatus
import me.rerere.rikkihub.data.management.proposal.Provenance
import me.rerere.rikkihub.data.management.recovery.AesGcmPayloadCipher
import me.rerere.rikkihub.data.management.runtime.ManagementReadiness
import me.rerere.rikkihub.data.management.runtime.ManagementStartupFences
import me.rerere.rikkihub.data.model.QuickMessage
import me.rerere.rikkihub.data.mutation.MutationActor
import me.rerere.rikkihub.data.mutation.MutationDomain
import me.rerere.rikkihub.data.mutation.MutationFencedException
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.rikkihub.data.sync.PendingRestore
import me.rerere.workspace.WorkspaceRootfsCloneRecovery
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.KeyGenerator
import kotlin.concurrent.thread
import kotlin.uuid.Uuid

/**
 * Regression suite for S1 cold-start Phase A / B / C and Blocker-5 fence admission guarantees:
 * 1. `claimConfiguration` persists `fences.json` BEFORE writing `APPLYING`.
 * 2. `release()` and `ManagementRuntime.ensureStarted()` atomically delete empty `fences.json`.
 * 3. `ObjectFenceRegistry.restore()` swaps an immutable `@Volatile` snapshot with zero empty window.
 * 4. Corrupt or symlink `fences.json` fails closed and rejects ordinary Settings writes.
 * 5. Absent `fences.json` takes the O(1) NOFOLLOW fast path without opening `ManagementReadiness`.
 * 6. Phase A (`PendingRestore`) and Phase B (`WorkspaceRootfsCloneRecovery`) NOFOLLOW probes.
 */
class StartupFenceAdmissionTest {

    @Test(timeout = 15_000)
    fun claimConfigurationPersistsFencesJsonBeforeWritingApplyingStatus() = runBlocking<Unit> {
        val root = Files.createTempDirectory("claim-config-fence-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val managementRoot = File(root, "management")
            val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            val fenceStore = FileBackedFenceStore(managementRoot)
            val realStore = FileBackedManagementStore(
                rootDir = managementRoot,
                cipher = AesGcmPayloadCipher { key },
                fenceStore = fenceStore,
            )
            val fences = ObjectFenceRegistry(realStore)
            val refId = Uuid.random().toString()
            val ref = ObjectRef(ManagementDomain.QUICK_MESSAGE, refId)

            var fencesFileExistedBeforeApplying = false
            var fencesContainedRefBeforeApplying = false
            val spyingProposalStore = object : ManagementProposalStore by realStore {
                override suspend fun updateProposal(
                    proposalId: String,
                    block: (Proposal?) -> Proposal,
                ): Proposal = realStore.updateProposal(proposalId) { current ->
                    val next = block(current)
                    if (next.status == ProposalStatus.APPLYING) {
                        fencesFileExistedBeforeApplying = fenceStore.fencesFile.isFile
                        fencesContainedRefBeforeApplying = fenceStore.readStartupFencesSync().any {
                            it.proposalId == proposalId && it.ref == ref
                        }
                    }
                    next
                }
            }

            val authority = NativeApprovalAuthority({ 1L }, { 1 })
            val service = CreatorProposalService(
                store = spyingProposalStore,
                journal = realStore,
                audit = realStore,
                fences = fences,
                approvalAuthority = authority,
                gate = object : ManagementWriteGate {
                    override fun status() = WriteGateStatus.Enabled
                },
                definitionVersion = { 1 },
            )
            val plan = PlannedMutation(
                readSet = ReadSet(listOf(ReadSetEntry.Collection("settings.quickMessages", VersionToken(1L, 0, 0)))),
                steps = listOf(
                    SettingsCollectionOp(
                        "settings.quickMessages",
                        CollectionPatch.Create(refId, mapOf("title" to JsonPrimitive("cfg"), "content" to JsonPrimitive("body"))),
                        listOf(ref),
                        "config-create",
                    ),
                ),
                diffSummary = listOf(DiffLine("quickMessages", null, "cfg")),
                risk = RiskLevel.LOW,
                retention = RetentionNote(),
                cascadeTargets = listOf(ref),
                requiresEnhancedConfirm = false,
                hostAssignedIds = mapOf("new0" to refId),
            )
            val planned = service.previewPlan(
                domain = ManagementDomain.QUICK_MESSAGE,
                commandJson = "{\"command\":\"Create\"}",
                plan = plan,
                source = Provenance("session-cfg", "config:run-1", "call-1"),
            )

            assertFalse("preview must not create fences.json", fenceStore.fencesFile.exists())
            val claimed = service.claimConfiguration(planned)
            assertEquals(ProposalStatus.APPLYING, claimed.status)
            assertTrue("fences.json MUST exist on disk before APPLYING is written", fencesFileExistedBeforeApplying)
            assertTrue("fences.json MUST already contain affectedRefs before APPLYING is written", fencesContainedRefBeforeApplying)

            // Simulate a crash right after claimConfiguration (before coordinator.drive) and cold-start Phase C.
            val mutation = MutationRuntime(File(root, "mutation"), File(root, "restore.marker"))
            val startup = ManagementStartupFences.installBeforeKoin(mutation, managementRoot)
            assertFalse("existing fences.json must take verified load path", startup.usedFastPath)
            assertFalse(startup.fences.isClosedNow())
            assertTrue(startup.fences.isFencedNow(ref))
            assertThrows(MutationFencedException::class.java) {
                mutation.checkWriteAdmission(
                    MutationDomain.SETTINGS,
                    setOf("quickMessage:$refId"),
                    "ordinary-op",
                    MutationActor.APP,
                )
            }
        } finally {
            scope.cancel()
            root.deleteRecursively()
        }
    }

    @Test(timeout = 15_000)
    fun releaseDeletesEmptyFencesJsonAtomicallyAndLeavesNonEmptyFencesIntact() = runBlocking<Unit> {
        val root = Files.createTempDirectory("fence-release-delete-").toFile()
        try {
            val fenceStore = FileBackedFenceStore(root)
            val fences = ObjectFenceRegistry(fenceStore)
            val ref1 = ObjectRef(ManagementDomain.QUICK_MESSAGE, Uuid.random().toString())
            val ref2 = ObjectRef(ManagementDomain.QUICK_MESSAGE, Uuid.random().toString())

            fences.install("prop-1", listOf(ref1))
            fences.install("prop-2", listOf(ref2))
            assertTrue(fenceStore.fencesFile.isFile)

            fences.release("prop-1")
            assertTrue("non-empty fences.json must stay on disk", fenceStore.fencesFile.isFile)
            assertEquals(listOf(ref2), fenceStore.allFences().map { it.ref })

            fences.release("prop-2")
            assertFalse("releasing last fence must atomically delete fences.json", fenceStore.fencesFile.exists())
            assertEquals(FileBackedFenceStore.StartupFenceProbe.ABSENT, fenceStore.probeStartupFences())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test(timeout = 30_000)
    fun ensureStartedDeletesLegacyEmptyFencesJsonWhenNoUnreconciledProposalsRemain() = managementFixture { f ->
        val fencesFile = File(f.root, "management/fences/fences.json")
        fencesFile.parentFile!!.mkdirs()
        fencesFile.writeText("""{"entries":[]}""")
        assertTrue(fencesFile.isFile)

        f.runtime.ensureStarted()

        assertFalse("ensureStarted must delete legacy empty fences.json", fencesFile.exists())
        assertEquals(
            FileBackedFenceStore.StartupFenceProbe.ABSENT,
            FileBackedFenceStore(File(f.root, "management")).probeStartupFences(),
        )
    }

    @Test(timeout = 15_000)
    fun objectFenceRegistryRestoreReplacesImmutableSnapshotAtomicallyWithoutClearWindow() = runBlocking<Unit> {
        val root = Files.createTempDirectory("fence-atomic-snapshot-").toFile()
        try {
            val store = FileBackedFenceStore(root)
            val fences = ObjectFenceRegistry(store)
            val refA = ObjectRef(ManagementDomain.QUICK_MESSAGE, Uuid.random().toString())
            val refB = ObjectRef(ManagementDomain.ASSISTANT, Uuid.random().toString())
            fences.install("prop-keep", listOf(refA, refB))

            val stop = AtomicBoolean(false)
            val sawEmptyWindow = AtomicBoolean(false)
            val started = CountDownLatch(1)
            val reader = thread(isDaemon = true, name = "fence-reader-test") {
                started.countDown()
                while (!stop.get()) {
                    if (!fences.isFencedNow(refA) || !fences.isFencedNow(refB)) {
                        sawEmptyWindow.set(true)
                        break
                    }
                    val refs = fences.liveRefs()
                    if (refA !in refs || refB !in refs) {
                        sawEmptyWindow.set(true)
                        break
                    }
                }
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            try {
                repeat(400) {
                    fences.restore()
                }
            } finally {
                stop.set(true)
                reader.join(5_000)
            }
            assertFalse("concurrent reader must NEVER observe an empty clear() window during restore()", sawEmptyWindow.get())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test(timeout = 30_000)
    fun corruptAndSymlinkFencesJsonFailClosedAndBlockOrdinarySettingsWrites() = runBlocking<Unit> {
        val root = Files.createTempDirectory("fence-fail-closed-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            // Case 1: Corrupt JSON
            val corruptMgmt = File(root, "corrupt-mgmt")
            val corruptFile = File(corruptMgmt, "fences/fences.json").apply {
                parentFile!!.mkdirs()
                writeText("{corrupt-json")
            }
            assertTrue(corruptFile.isFile)
            val mutation1 = MutationRuntime(File(root, "mut1"), File(root, "res1"))
            val ds1 = PreferenceDataStoreFactory.create(scope = scope, produceFile = { File(root, "s1.preferences_pb") })
            val settings1 = SettingsStore.forTesting(ds1, mutation1, scope)
            val startup1 = ManagementStartupFences.installBeforeKoin(mutation1, corruptMgmt)

            assertFalse(startup1.usedFastPath)
            assertTrue("corrupt fences.json must remain fail-closed", startup1.fences.isClosedNow())
            assertThrows(MutationFencedException::class.java) {
                runBlocking { settings1.update { it.copy(titlePrompt = "blocked") } }
            }
            // Maintenance / management actors remain exempted for recovery.
            mutation1.checkWriteAdmission(MutationDomain.SETTINGS, setOf("setting:titlePrompt"), "maint", MutationActor.MAINTENANCE)
            mutation1.checkWriteAdmission(MutationDomain.SETTINGS, setOf("setting:titlePrompt"), "mgmt", MutationActor.MANAGEMENT)

            // Case 2: Symlink fences.json
            val symlinkMgmt = File(root, "symlink-mgmt")
            val target = File(root, "external.json").apply { writeText("""{"entries":[]}""") }
            val link = File(symlinkMgmt, "fences/fences.json").apply { parentFile!!.mkdirs() }
            Files.createSymbolicLink(link.toPath(), target.toPath())

            val mutation2 = MutationRuntime(File(root, "mut2"), File(root, "res2"))
            val startup2 = ManagementStartupFences.installBeforeKoin(mutation2, symlinkMgmt)
            assertFalse(startup2.usedFastPath)
            assertTrue("symlink fences.json must fail-closed", startup2.fences.isClosedNow())
            assertThrows(MutationFencedException::class.java) {
                mutation2.checkWriteAdmission(MutationDomain.SETTINGS, setOf("setting:titlePrompt"), "op", MutationActor.APP)
            }
        } finally {
            scope.cancel()
            root.deleteRecursively()
        }
    }

    @Test(timeout = 30_000)
    fun absentFencesJsonUsesConstantTimeFastPathWithoutOpeningManagementReadiness() = runBlocking<Unit> {
        val root = Files.createTempDirectory("fence-fast-path-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val previousReadiness = ManagementReadiness.mutationBaseAccepted
        try {
            ManagementReadiness.mutationBaseAccepted = false
            val managementRoot = File(root, "management")
            val mutation = MutationRuntime(File(root, "mut"), File(root, "res"))
            val ds = PreferenceDataStoreFactory.create(scope = scope, produceFile = { File(root, "s.preferences_pb") })
            val settings = SettingsStore.forTesting(ds, mutation, scope)

            val startup = ManagementStartupFences.installBeforeKoin(mutation, managementRoot)
            assertTrue("absent fences.json must take O(1) fast path", startup.usedFastPath)
            assertFalse(startup.fences.isClosedNow())
            assertTrue(startup.fences.liveRefs().isEmpty())
            assertFalse(
                "installing empty startup fences must NOT prematurely open ManagementReadiness",
                ManagementReadiness.mutationBaseAccepted,
            )

            // Ordinary Settings writes succeed when no fences exist.
            settings.update { it.copy(quickMessages = listOf(QuickMessage(title = "ok"))) }
            assertEquals(listOf("ok"), settings.settingsSnapshot().quickMessages.map { it.title })
        } finally {
            ManagementReadiness.mutationBaseAccepted = previousReadiness
            scope.cancel()
            root.deleteRecursively()
        }
    }

    @Test(timeout = 15_000)
    fun pendingRestoreProbeAndStaleCleanupProtectActiveStagingAndSymlinks() {
        val noBackup = Files.createTempDirectory("phase-a-probe-").toFile()
        val filesDir = Files.createTempDirectory("phase-a-files-").toFile()
        val db = File(noBackup, "db/rikka_hub")
        try {
            assertEquals(PendingRestore.PendingProbeResult.ROOT_ABSENT, PendingRestore.probePending(noBackup))

            val backupRoot = File(noBackup, "backup-restore").apply { mkdirs() }
            assertEquals(PendingRestore.PendingProbeResult.PENDING_ABSENT, PendingRestore.probePending(noBackup))

            val oldCompleted = File(backupRoot, "completed-old").apply { mkdirs() }
            val oldPreparing = File(backupRoot, "preparing-old").apply { mkdirs() }
            val startupCutoff = System.currentTimeMillis() + 5_000L

            // Create an active staging dir in THIS process via PendingRestore.createStagingDirectory()
            val restore = PendingRestore(backupRoot, db, filesDir)
            val activeStaging = restore.createStagingDirectory()
            assertTrue(activeStaging.isDirectory)

            // When backup is busy (canDelete = false), nothing is touched.
            PendingRestore.cleanupStaleDirectories(noBackup, createdBeforeMillis = startupCutoff, canDelete = { false })
            assertTrue(oldCompleted.exists())
            assertTrue(oldPreparing.exists())
            assertTrue(activeStaging.exists())

            // When idle, stale completed/preparing are deleted, while active this-process staging is preserved.
            PendingRestore.cleanupStaleDirectories(noBackup, createdBeforeMillis = startupCutoff, canDelete = { true })
            assertFalse(oldCompleted.exists())
            assertFalse(oldPreparing.exists())
            assertTrue("active staging from this process must never be deleted", activeStaging.isDirectory)

            // Pending directory WITHOUT journal.json must still report PRESENT (never check journal.json alone).
            restore.publish(activeStaging)
            assertEquals(PendingRestore.PendingProbeResult.PRESENT, PendingRestore.probePending(noBackup))

            // Symlink at `pending` must report UNCERTAIN_OR_INVALID.
            val symNoBackup = Files.createTempDirectory("phase-a-sym-").toFile()
            try {
                val target = File(symNoBackup, "real-pending").apply { mkdirs() }
                val link = File(symNoBackup, "backup-restore/pending").apply { parentFile!!.mkdirs() }
                Files.createSymbolicLink(link.toPath(), target.toPath())
                assertEquals(PendingRestore.PendingProbeResult.UNCERTAIN_OR_INVALID, PendingRestore.probePending(symNoBackup))
            } finally {
                symNoBackup.deleteRecursively()
            }
        } finally {
            noBackup.deleteRecursively()
            filesDir.deleteRecursively()
        }
    }

    @Test(timeout = 15_000)
    fun rootfsCloneProbeFastPathsAbsentAndQuarantinesSymlink() {
        val filesRoot = Files.createTempDirectory("phase-b-probe-").toFile()
        try {
            assertEquals(
                WorkspaceRootfsCloneRecovery.ClonePermissionProbe.ABSENT,
                WorkspaceRootfsCloneRecovery.probePending(filesRoot),
            )
            val rtDir = File(filesRoot, "workspace_runtimes").apply { mkdirs() }
            assertEquals(
                WorkspaceRootfsCloneRecovery.ClonePermissionProbe.ABSENT,
                WorkspaceRootfsCloneRecovery.probePending(filesRoot),
            )

            // Symlink `.clone-permissions` -> INVALID_OR_ERROR -> recoverIfNeeded quarantines shared runtime.
            val target = File(filesRoot, "elsewhere").apply { mkdirs() }
            val symJournal = File(rtDir, ".clone-permissions")
            Files.createSymbolicLink(symJournal.toPath(), target.toPath())
            assertEquals(
                WorkspaceRootfsCloneRecovery.ClonePermissionProbe.INVALID_OR_ERROR,
                WorkspaceRootfsCloneRecovery.probePending(filesRoot),
            )
            val report = WorkspaceRootfsCloneRecovery.recoverIfNeeded(filesRoot)
            assertTrue(report.hadPendingRecords)
            assertTrue("invalid symlink journal must quarantine shared runtime", report.quarantineShared)
            assertTrue(WorkspaceRootfsCloneRecovery.lastStartupQuarantineShared)

            // Fast-path reset clears diagnostics cleanly.
            WorkspaceRootfsCloneRecovery.resetStartupDiagnosticsForFastPath()
            assertFalse(WorkspaceRootfsCloneRecovery.lastStartupQuarantineShared)
        } finally {
            WorkspaceRootfsCloneRecovery.resetStartupDiagnosticsForFastPath()
            filesRoot.deleteRecursively()
        }
    }
}
