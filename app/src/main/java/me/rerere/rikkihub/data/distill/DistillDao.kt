package me.rerere.rikkihub.data.distill

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkihub.utils.JsonInstant

@Dao
interface DistillDao {
    // ---- Backup, live-data & cover references (used by E & BackupManager) ----

    @Query(
        "SELECT EXISTS(SELECT 1 FROM distill_style WHERE deleted_at IS NULL) " +
            "OR EXISTS(SELECT 1 FROM distill_source WHERE char_length > 0) " +
            "OR EXISTS(SELECT 1 FROM distill_template WHERE deleted_at IS NULL)"
    )
    suspend fun hasLiveData(): Boolean

    @Query("SELECT COUNT(*) FROM distill_style WHERE deleted_at IS NULL")
    suspend fun countActiveStyles(): Int

    @Query("SELECT COUNT(*) FROM distill_template WHERE deleted_at IS NULL")
    suspend fun countUserTemplates(): Int

    /**
     * All cover IDs referenced by live styles, soft-deleted undoable styles, and immutable versions.
     * Queried on both live DB (before orphan sweep) and staged backup copy (before closing copy).
     */
    @Query(
        "SELECT cover_id FROM distill_style WHERE cover_id IS NOT NULL AND cover_id != '' " +
            "UNION " +
            "SELECT cover_id FROM distill_version WHERE cover_id IS NOT NULL AND cover_id != ''"
    )
    suspend fun allReferencedCoverIds(): List<String>

    // ---- Chunked text storage ----

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertChunks(chunks: List<DistillTextChunkEntity>)

    @Query(
        "SELECT * FROM distill_text_chunk WHERE blob_id = :blobId " +
            "AND chunk_index >= :fromIndex AND chunk_index < :toIndex ORDER BY chunk_index ASC"
    )
    suspend fun readChunkPage(blobId: String, fromIndex: Int, toIndex: Int): List<DistillTextChunkEntity>

    @Query(
        "SELECT * FROM distill_text_chunk WHERE blob_id = :blobId " +
            "AND (start_offset + char_length) > :startOffset AND start_offset < :endOffset " +
            "ORDER BY chunk_index ASC"
    )
    suspend fun readChunksInRange(blobId: String, startOffset: Int, endOffset: Int): List<DistillTextChunkEntity>

    @Query("SELECT COUNT(*) FROM distill_text_chunk WHERE blob_id = :blobId")
    suspend fun countChunks(blobId: String): Int

    @Query("DELETE FROM distill_text_chunk WHERE blob_id = :blobId")
    suspend fun deleteBlob(blobId: String)

    @Query(
        "SELECT EXISTS(SELECT 1 FROM distill_style WHERE template_snapshot_blob_id = :blobId OR supplement_blob_id = :blobId) " +
            "OR EXISTS(SELECT 1 FROM distill_block WHERE content_blob_id = :blobId) " +
            "OR EXISTS(SELECT 1 FROM distill_source WHERE content_blob_id = :blobId) " +
            "OR EXISTS(SELECT 1 FROM distill_version WHERE payload_blob_id = :blobId) " +
            "OR EXISTS(SELECT 1 FROM distill_template WHERE payload_blob_id = :blobId) " +
            "OR EXISTS(SELECT 1 FROM distill_job WHERE source_blob_id = :blobId OR template_snapshot_blob_id = :blobId OR streaming_preview_blob_id = :blobId OR output_blob_id = :blobId) " +
            "OR EXISTS(SELECT 1 FROM distill_batch WHERE output_blob_id = :blobId) " +
            "OR EXISTS(SELECT 1 FROM distill_candidate WHERE raw_text_blob_id = :blobId OR payload_blob_id = :blobId) " +
            "OR EXISTS(SELECT 1 FROM distill_operation WHERE payload_blob_id = :blobId) " +
            "OR EXISTS(SELECT 1 FROM distill_draft_recovery WHERE payload_blob_id = :blobId) " +
            "OR EXISTS(SELECT 1 FROM distill_material WHERE pre_refine_blob_id = :blobId) " +
            "OR EXISTS(SELECT 1 FROM distill_job_source WHERE sections_blob_id = :blobId) " +
            "OR EXISTS(SELECT 1 FROM distill_work WHERE payload_blob_id = :blobId)"
    )
    suspend fun isBlobReferenced(blobId: String): Boolean

    // ---- Styles ----

    @Query("SELECT * FROM distill_style WHERE deleted_at IS NULL ORDER BY updated_at DESC")
    fun observeActiveStyles(): Flow<List<DistillStyleEntity>>

    @Query("SELECT * FROM distill_style WHERE deleted_at IS NULL ORDER BY updated_at DESC")
    suspend fun listActiveStyles(): List<DistillStyleEntity>

    @Query("SELECT * FROM distill_style WHERE id = :styleId LIMIT 1")
    fun observeStyle(styleId: String): Flow<DistillStyleEntity?>

    @Query("SELECT * FROM distill_style WHERE id = :styleId LIMIT 1")
    suspend fun getStyle(styleId: String): DistillStyleEntity?

    @Query("SELECT MAX(manual_order) FROM distill_style WHERE deleted_at IS NULL")
    suspend fun maxManualOrder(): Long?

    @Query(
        "SELECT DISTINCT s.id FROM distill_style s " +
            "WHERE s.deleted_at IS NULL AND (" +
            "instr(lower(s.name), lower(:needle)) > 0 " +
            "OR instr(lower(s.summary), lower(:needle)) > 0 " +
            "OR EXISTS(SELECT 1 FROM distill_block b WHERE b.style_id = s.id AND (" +
            "instr(lower(b.title), lower(:needle)) > 0 " +
            "OR instr(lower(b.content_preview), lower(:needle)) > 0 " +
            "OR EXISTS(SELECT 1 FROM distill_text_chunk c WHERE c.blob_id = b.content_blob_id AND instr(lower(c.content), lower(:needle)) > 0)" +
            ")))"
    )
    suspend fun searchActiveStyleIds(needle: String): List<String>

    /** Multi-chunk blocks of active styles for boundary-straddling substring verification. */
    @Query(
        "SELECT b.* FROM distill_block b " +
            "JOIN distill_style s ON s.id = b.style_id " +
            "WHERE s.deleted_at IS NULL AND b.content_length > :chunkThreshold"
    )
    suspend fun listLargeActiveBlocks(chunkThreshold: Int): List<DistillBlockEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertStyle(style: DistillStyleEntity)

    @Update
    suspend fun updateStyle(style: DistillStyleEntity): Int

    @Query("UPDATE distill_style SET manual_order = :manualOrder WHERE id = :styleId AND deleted_at IS NULL")
    suspend fun updateManualOrder(styleId: String, manualOrder: Long)

    @Query("UPDATE distill_style SET deleted_at = :deletedAt, updated_at = :updatedAt WHERE id = :styleId AND deleted_at IS NULL")
    suspend fun softDeleteStyle(styleId: String, deletedAt: Long, updatedAt: Long): Int

    @Query("UPDATE distill_style SET deleted_at = NULL, updated_at = :updatedAt WHERE id = :styleId AND deleted_at IS NOT NULL")
    suspend fun restoreSoftDeletedStyle(styleId: String, updatedAt: Long): Int

    @Query("SELECT * FROM distill_style WHERE deleted_at IS NOT NULL AND deleted_at <= :olderThan")
    suspend fun listExpiredSoftDeletedStyles(olderThan: Long): List<DistillStyleEntity>

    @Query("DELETE FROM distill_style WHERE id = :styleId")
    suspend fun hardDeleteStyle(styleId: String)

    // ---- Blocks ----

    @Query("SELECT * FROM distill_block WHERE style_id = :styleId ORDER BY order_index ASC, rowid ASC")
    fun observeBlocks(styleId: String): Flow<List<DistillBlockEntity>>

    @Query("SELECT * FROM distill_block WHERE style_id = :styleId ORDER BY order_index ASC, rowid ASC")
    suspend fun listBlocks(styleId: String): List<DistillBlockEntity>

    @Query("SELECT * FROM distill_block WHERE id = :blockId LIMIT 1")
    suspend fun getBlock(blockId: String): DistillBlockEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertBlocks(blocks: List<DistillBlockEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertBlock(block: DistillBlockEntity)

    @Query("DELETE FROM distill_block WHERE id = :blockId")
    suspend fun deleteBlock(blockId: String)

    @Query("DELETE FROM distill_block WHERE style_id = :styleId")
    suspend fun deleteBlocksForStyle(styleId: String)

    // ---- Sources ----

    @Query("SELECT * FROM distill_source WHERE id = :sourceId LIMIT 1")
    suspend fun getSource(sourceId: String): DistillSourceEntity?

    @Query("SELECT * FROM distill_source WHERE style_id = :styleId ORDER BY updated_at DESC LIMIT 1")
    fun observeLatestSourceForStyle(styleId: String): Flow<DistillSourceEntity?>

    @Query("SELECT * FROM distill_source WHERE style_id = :styleId ORDER BY updated_at DESC LIMIT 1")
    suspend fun getLatestSourceForStyle(styleId: String): DistillSourceEntity?

    @Query("SELECT * FROM distill_source WHERE style_id = :styleId")
    suspend fun listSourcesForStyle(styleId: String): List<DistillSourceEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSource(source: DistillSourceEntity)

    // ---- Materials ----

    @Query("SELECT * FROM distill_material WHERE style_id = :styleId AND deleted_at IS NULL ORDER BY order_index")
    fun observeMaterials(styleId: String): Flow<List<DistillMaterialEntity>>

    @Query("SELECT * FROM distill_material WHERE style_id = :styleId AND deleted_at IS NULL ORDER BY order_index")
    suspend fun listMaterials(styleId: String): List<DistillMaterialEntity>

    @Query("SELECT * FROM distill_material WHERE id = :materialId AND deleted_at IS NULL")
    suspend fun getMaterial(materialId: String): DistillMaterialEntity?

    @Query("SELECT * FROM distill_material WHERE id = :materialId AND deleted_at IS NOT NULL")
    suspend fun getDeletedMaterial(materialId: String): DistillMaterialEntity?

    @Query("SELECT * FROM distill_material WHERE style_id = :styleId AND active = 1 AND deleted_at IS NULL ORDER BY order_index ASC LIMIT 1")
    suspend fun getActiveMaterial(styleId: String): DistillMaterialEntity?

    @Query("SELECT * FROM distill_material WHERE style_id = :styleId AND active = 1 AND deleted_at IS NULL ORDER BY order_index ASC")
    suspend fun listActiveMaterials(styleId: String): List<DistillMaterialEntity>

    @Query("SELECT * FROM distill_material WHERE style_id = :styleId AND active = 1 AND deleted_at IS NULL ORDER BY order_index ASC")
    fun observeActiveMaterials(styleId: String): Flow<List<DistillMaterialEntity>>

    @Query("SELECT COALESCE(MAX(order_index), -1) + 1 FROM distill_material WHERE style_id = :styleId")
    suspend fun nextMaterialOrder(styleId: String): Int

    @Insert
    suspend fun insertMaterial(material: DistillMaterialEntity)

    @Update
    suspend fun updateMaterial(material: DistillMaterialEntity)

    @Query("UPDATE distill_material SET order_index = :orderIndex, updated_at = :updatedAt WHERE id = :materialId")
    suspend fun updateMaterialOrder(materialId: String, orderIndex: Int, updatedAt: Long)

    @Query("UPDATE distill_material SET active = 0, updated_at = :now WHERE style_id = :styleId AND active = 1 AND deleted_at IS NULL")
    suspend fun deactivateMaterials(styleId: String, now: Long)

    @Query("UPDATE distill_material SET active = 1, updated_at = :now WHERE id = :materialId AND style_id = :styleId AND deleted_at IS NULL")
    suspend fun activateMaterial(styleId: String, materialId: String, now: Long)

    @Query("UPDATE distill_material SET deleted_at = :deletedAt, updated_at = :now WHERE id = :materialId AND (deleted_at IS NULL) = (:deletedAt IS NOT NULL)")
    suspend fun setMaterialDeleted(materialId: String, deletedAt: Long?, now: Long): Int

    @Query("SELECT pre_refine_blob_id FROM distill_material WHERE deleted_at IS NOT NULL AND pre_refine_blob_id IS NOT NULL AND pre_refine_blob_id != ''")
    suspend fun listDeletedMaterialRecoveryBlobs(): List<String>

    @Query("SELECT pre_refine_blob_id FROM distill_material WHERE style_id = :styleId AND pre_refine_blob_id IS NOT NULL AND pre_refine_blob_id != ''")
    suspend fun listMaterialPreRefineBlobsForStyle(styleId: String): List<String>

    @Query("DELETE FROM distill_material WHERE deleted_at IS NOT NULL")
    suspend fun purgeDeletedMaterials()

    @Query(
        "SELECT text_file FROM distill_material WHERE text_file != '' " +
            "UNION SELECT original_file FROM distill_material WHERE original_file IS NOT NULL AND original_file != '' " +
            "UNION SELECT pre_refine_text_file FROM distill_material WHERE pre_refine_text_file IS NOT NULL AND pre_refine_text_file != '' " +
            "UNION SELECT text_file FROM distill_job_source WHERE text_file != '' " +
            "UNION SELECT text_file FROM distill_batch WHERE text_file IS NOT NULL AND text_file != '' AND status <> 'DONE'"
    )
    suspend fun allMaterialFiles(): List<String>

    @Query("SELECT * FROM distill_material_section WHERE material_id = :materialId ORDER BY section_index")
    suspend fun listMaterialSections(materialId: String): List<DistillMaterialSectionEntity>

    /** Contents of a text file, taken from one material when copies of a style share it. */
    @Query(
        "SELECT * FROM distill_material_section WHERE material_id = " +
            "(SELECT id FROM distill_material WHERE text_file = :textFile LIMIT 1) ORDER BY section_index"
    )
    suspend fun listSectionsOfText(textFile: String): List<DistillMaterialSectionEntity>

    @Insert
    suspend fun insertMaterialSections(sections: List<DistillMaterialSectionEntity>)

    @Query("DELETE FROM distill_material_section WHERE material_id = :materialId")
    suspend fun deleteMaterialSections(materialId: String)

    // ---- Material PDF scan pages ----

    @Query("SELECT * FROM distill_material_page WHERE material_id = :materialId ORDER BY page_number ASC")
    fun observeMaterialPages(materialId: String): Flow<List<DistillMaterialPageEntity>>

    @Query("SELECT * FROM distill_material_page WHERE material_id = :materialId ORDER BY page_number ASC")
    suspend fun listMaterialPages(materialId: String): List<DistillMaterialPageEntity>

    @Query("SELECT * FROM distill_material_page WHERE material_id = :materialId AND page_number = :pageNumber LIMIT 1")
    suspend fun getMaterialPage(materialId: String, pageNumber: Int): DistillMaterialPageEntity?

    @Query(
        "SELECT COUNT(*) FROM distill_material_page WHERE material_id = :materialId " +
            "AND status IN ('pending', 'recognizing', 'failed')"
    )
    suspend fun countPendingMaterialPages(materialId: String): Int

    @Query(
        "SELECT EXISTS(SELECT 1 FROM distill_material_page WHERE material_id = :materialId " +
            "AND status = 'corrected' AND updated_at > :sinceTimestamp)"
    )
    suspend fun hasMaterialPagesUpdatedAfter(materialId: String, sinceTimestamp: Long): Boolean

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMaterialPages(pages: List<DistillMaterialPageEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMaterialPage(page: DistillMaterialPageEntity)

    @Query("DELETE FROM distill_material_page WHERE material_id = :materialId")
    suspend fun deleteMaterialPages(materialId: String)

    // ---- Job frozen sources ----

    @Query("SELECT * FROM distill_job_source WHERE job_id = :jobId ORDER BY order_index ASC")
    suspend fun listJobSources(jobId: String): List<DistillJobSourceEntity>

    @Query(
        "SELECT js.sections_blob_id FROM distill_job_source js " +
            "JOIN distill_job j ON j.id = js.job_id " +
            "WHERE j.style_id = :styleId AND js.sections_blob_id IS NOT NULL AND js.sections_blob_id != ''"
    )
    suspend fun listJobSourceSectionBlobsForStyle(styleId: String): List<String>

    @Query("SELECT * FROM distill_job_source WHERE job_id = :jobId AND material_id = :materialId LIMIT 1")
    suspend fun getJobSource(jobId: String, materialId: String): DistillJobSourceEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertJobSources(sources: List<DistillJobSourceEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertJobSource(source: DistillJobSourceEntity)

    @Query("DELETE FROM distill_job_source WHERE job_id = :jobId")
    suspend fun deleteJobSources(jobId: String)

    // ---- Pre-distill work checkpoints (AI selection & refine) ----

    @Query("SELECT * FROM distill_work WHERE id = :id LIMIT 1")
    suspend fun getWork(id: String): DistillWorkEntity?

    @Query("SELECT * FROM distill_work WHERE id = :id LIMIT 1")
    fun observeWork(id: String): Flow<DistillWorkEntity?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertWork(row: DistillWorkEntity)

    @Query("SELECT * FROM distill_work WHERE style_id = :styleId ORDER BY updated_at DESC")
    suspend fun listWork(styleId: String): List<DistillWorkEntity>

    @Query("SELECT * FROM distill_work WHERE style_id = :styleId ORDER BY updated_at DESC")
    fun observeWorkForStyle(styleId: String): Flow<List<DistillWorkEntity>>

    @Query("SELECT * FROM distill_work WHERE style_id = :styleId AND kind = :kind ORDER BY updated_at DESC")
    suspend fun listWorkByKind(styleId: String, kind: String): List<DistillWorkEntity>

    @Query("SELECT * FROM distill_work WHERE kind = :kind ORDER BY updated_at DESC")
    suspend fun listAllWorkByKind(kind: String): List<DistillWorkEntity>

    @Query("SELECT * FROM distill_work WHERE style_id = :styleId AND kind = :kind ORDER BY updated_at DESC LIMIT 1")
    suspend fun latestWorkByKind(styleId: String, kind: String): DistillWorkEntity?

    @Query("DELETE FROM distill_work WHERE id = :id")
    suspend fun deleteWork(id: String): Int

    @Query("SELECT referenced_files_json FROM distill_work WHERE referenced_files_json != '[]' AND referenced_files_json != ''")
    suspend fun listWorkReferencedFilesJson(): List<String>

    @Query("SELECT payload_blob_id FROM distill_work WHERE payload_blob_id != ''")
    suspend fun listWorkPayloadBlobIds(): List<String>

    // ---- Batches ----

    @Query("SELECT * FROM distill_batch WHERE job_id = :jobId ORDER BY level, order_index")
    suspend fun listBatches(jobId: String): List<DistillBatchEntity>

    /** Finished readings of the same file with the same instructions, newest first. */
    @Query(
        "SELECT b.* FROM distill_batch b JOIN distill_job j ON j.id = b.job_id " +
            "WHERE j.style_id = :styleId AND b.level = 0 AND b.status = 'DONE' " +
            "AND b.text_file = :textFile AND b.prompt_key = :promptKey ORDER BY b.updated_at DESC"
    )
    suspend fun listReusableBatches(styleId: String, textFile: String, promptKey: String): List<DistillBatchEntity>

    @Insert
    suspend fun insertBatches(batches: List<DistillBatchEntity>)

    @Update
    suspend fun updateBatch(batch: DistillBatchEntity)

    @Query("DELETE FROM distill_batch WHERE id = :batchId")
    suspend fun deleteBatch(batchId: String)

    // ---- Versions ----

    @Query("SELECT * FROM distill_version WHERE style_id = :styleId ORDER BY version_number DESC")
    fun observeVersions(styleId: String): Flow<List<DistillVersionEntity>>

    @Query("SELECT * FROM distill_version WHERE style_id = :styleId ORDER BY version_number DESC")
    suspend fun listVersions(styleId: String): List<DistillVersionEntity>

    @Query("SELECT * FROM distill_version WHERE id = :versionId LIMIT 1")
    suspend fun getVersion(versionId: String): DistillVersionEntity?

    @Query("SELECT MAX(version_number) FROM distill_version WHERE style_id = :styleId")
    suspend fun maxVersionNumber(styleId: String): Int?

    @Query("SELECT COUNT(*) FROM distill_version WHERE style_id = :styleId")
    suspend fun countVersions(styleId: String): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertVersion(version: DistillVersionEntity)

    // ---- User Templates ----

    @Query("SELECT * FROM distill_template WHERE deleted_at IS NULL ORDER BY updated_at DESC")
    fun observeUserTemplates(): Flow<List<DistillTemplateEntity>>

    @Query("SELECT * FROM distill_template WHERE deleted_at IS NULL ORDER BY updated_at DESC")
    suspend fun listUserTemplates(): List<DistillTemplateEntity>

    @Query("SELECT * FROM distill_template WHERE id = :templateId LIMIT 1")
    suspend fun getUserTemplate(templateId: String): DistillTemplateEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertUserTemplate(template: DistillTemplateEntity)

    @Query("UPDATE distill_template SET deleted_at = :deletedAt, updated_at = :updatedAt WHERE id = :templateId AND deleted_at IS NULL")
    suspend fun softDeleteUserTemplate(templateId: String, deletedAt: Long, updatedAt: Long): Int

    @Query("UPDATE distill_template SET deleted_at = NULL, updated_at = :updatedAt WHERE id = :templateId AND deleted_at IS NOT NULL")
    suspend fun restoreSoftDeletedUserTemplate(templateId: String, updatedAt: Long): Int

    // ---- Config ----

    @Query("SELECT * FROM distill_config WHERE config_key = :key LIMIT 1")
    fun observeConfig(key: String): Flow<DistillConfigEntity?>

    @Query("SELECT * FROM distill_config WHERE config_key = :key LIMIT 1")
    suspend fun getConfig(key: String): DistillConfigEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertConfig(config: DistillConfigEntity)

    // ---- Jobs ----

    @Query("SELECT * FROM distill_job WHERE id = :jobId LIMIT 1")
    fun observeJob(jobId: String): Flow<DistillJobEntity?>

    @Query("SELECT * FROM distill_job WHERE id = :jobId LIMIT 1")
    suspend fun getJob(jobId: String): DistillJobEntity?

    @Query("SELECT * FROM distill_job WHERE operation_id = :operationId LIMIT 1")
    suspend fun getJobByOperationId(operationId: String): DistillJobEntity?

    @Query("SELECT * FROM distill_job WHERE style_id = :styleId ORDER BY updated_at DESC LIMIT 1")
    suspend fun latestJobForStyle(styleId: String): DistillJobEntity?

    @Query("SELECT * FROM distill_job WHERE style_id = :styleId ORDER BY updated_at DESC")
    fun observeJobsForStyle(styleId: String): Flow<List<DistillJobEntity>>

    @Query("SELECT * FROM distill_job WHERE style_id = :styleId ORDER BY updated_at DESC")
    suspend fun listJobsForStyle(styleId: String): List<DistillJobEntity>

    @Query(
        "SELECT j.* FROM distill_job j " +
            "JOIN distill_style s ON s.id = j.style_id " +
            "WHERE s.deleted_at IS NULL AND j.status IN ('QUEUED','RUNNING','PAUSING','PAUSED','STOPPING','NEEDS_VERIFICATION') " +
            "ORDER BY j.updated_at DESC"
    )
    fun observeAttentionJobs(): Flow<List<DistillJobEntity>>

    @Query(
        "SELECT j.* FROM distill_job j " +
            "JOIN distill_style s ON s.id = j.style_id " +
            "WHERE s.deleted_at IS NULL AND j.status IN ('QUEUED','RUNNING','PAUSING','PAUSED','STOPPING','NEEDS_VERIFICATION') " +
            "ORDER BY j.updated_at DESC"
    )
    suspend fun listAttentionJobs(): List<DistillJobEntity>

    @Query(
        "SELECT * FROM distill_job WHERE status IN ('QUEUED','RUNNING','PAUSING','STOPPING') " +
            "AND (process_token != :currentProcessToken OR restore_generation != :currentRestoreGeneration)"
    )
    suspend fun listOrphanedInFlightJobs(
        currentProcessToken: String,
        currentRestoreGeneration: String,
    ): List<DistillJobEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertJob(job: DistillJobEntity)

    @Update
    suspend fun updateJob(job: DistillJobEntity): Int

    // ---- Candidates ----

    @Query("SELECT * FROM distill_candidate WHERE style_id = :styleId ORDER BY created_at DESC")
    fun observeCandidates(styleId: String): Flow<List<DistillCandidateEntity>>

    @Query("SELECT * FROM distill_candidate WHERE style_id = :styleId ORDER BY created_at DESC")
    suspend fun listCandidates(styleId: String): List<DistillCandidateEntity>

    @Query("SELECT * FROM distill_candidate WHERE id = :candidateId LIMIT 1")
    suspend fun getCandidate(candidateId: String): DistillCandidateEntity?

    @Query(
        "SELECT COUNT(*) FROM distill_candidate WHERE style_id = :styleId " +
            "AND status IN ('PENDING','INCOMPLETE','PARTIALLY_ADOPTED')"
    )
    suspend fun countPendingCandidates(styleId: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertCandidate(candidate: DistillCandidateEntity)

    // ---- Operation receipts & cross-store merge basis ----

    @Query("SELECT * FROM distill_operation WHERE operation_id = :operationId LIMIT 1")
    suspend fun getOperation(operationId: String): DistillOperationEntity?

    @Query(
        "SELECT * FROM distill_operation WHERE domain = :domain " +
            "AND (:targetId IS NULL OR target_id = :targetId) " +
            "ORDER BY created_at DESC LIMIT :limit"
    )
    suspend fun listOperations(domain: String, targetId: String?, limit: Int): List<DistillOperationEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertOperation(operation: DistillOperationEntity)

    @Query("DELETE FROM distill_operation WHERE operation_id = :operationId")
    suspend fun deleteOperation(operationId: String): Int

    @Query("SELECT * FROM distill_operation WHERE domain = :domain AND created_at < :olderThan")
    suspend fun listOperationsBefore(domain: String, olderThan: Long): List<DistillOperationEntity>

    // ---- Draft recovery ----

    @Query("SELECT * FROM distill_draft_recovery WHERE style_id = :styleId AND client_key = :clientKey LIMIT 1")
    suspend fun getDraftRecovery(styleId: String, clientKey: String): DistillDraftRecoveryEntity?

    @Query(
        "SELECT * FROM distill_draft_recovery " +
            "WHERE (:clientKey IS NULL OR client_key = :clientKey) ORDER BY updated_at DESC"
    )
    suspend fun listDraftRecoveries(clientKey: String?): List<DistillDraftRecoveryEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertDraftRecovery(draft: DistillDraftRecoveryEntity)

    @Query("DELETE FROM distill_draft_recovery WHERE style_id = :styleId AND client_key = :clientKey")
    suspend fun deleteDraftRecovery(styleId: String, clientKey: String): Int

    @Query("SELECT * FROM distill_draft_recovery WHERE style_id = :styleId")
    suspend fun listDraftRecoveriesForStyle(styleId: String): List<DistillDraftRecoveryEntity>

    @Query("DELETE FROM distill_draft_recovery WHERE style_id = :styleId")
    suspend fun deleteDraftRecoveriesForStyle(styleId: String)
}

/**
 * Complete set of [DistillMaterialStore] filenames referenced anywhere in the database, including
 * live/soft-deleted materials, `.orig` files, pre-refine recovery backups, frozen job sources,
 * unfinished batches, and files pinned by active/pending `distill_work` checkpoints.
 */
suspend fun DistillDao.allReferencedMaterialFiles(): Set<String> {
    val result = LinkedHashSet<String>(allMaterialFiles())
    for (raw in listWorkReferencedFilesJson()) {
        val files = runCatching { JsonInstant.decodeFromString<List<String>>(raw) }.getOrNull().orEmpty()
        for (name in files) {
            if (DistillMaterialFiles.isValidName(name)) result.add(name)
        }
    }
    for (blobId in listWorkPayloadBlobIds()) {
        val payload = DistillChunkCodec.readBlob(this, blobId)
        for (name in DistillMaterialFiles.extractValidNames(payload)) {
            result.add(name)
        }
    }
    return result
}
