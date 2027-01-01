package me.rerere.rikkihub.data.distill

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable
import me.rerere.rikkihub.utils.JsonInstant

internal const val DISTILL_OP_DOMAIN_JOB = "distill_job"
internal const val DISTILL_OP_PREFIX_JOB = "distill_job:"
internal const val DISTILL_OP_DOMAIN_JOB_RETRY = "distill_job_retry"
internal const val DISTILL_OP_PREFIX_JOB_RETRY = "distill_job_retry:"

internal fun distillJobBasisOperationId(jobId: String): String = "$DISTILL_OP_PREFIX_JOB$jobId"

internal fun distillJobRetryOperationId(jobId: String): String = "$DISTILL_OP_PREFIX_JOB_RETRY$jobId"

private const val NOT_SUPERSEDED_BY_RETRY_SQL =
    "NOT EXISTS (" +
        "SELECT 1 FROM distill_operation r " +
        "JOIN distill_job succ ON succ.id = r.fingerprint " +
        "WHERE r.domain = '$DISTILL_OP_DOMAIN_JOB_RETRY' " +
        "AND r.target_id = j.id " +
        "AND r.status = 'APPLIED' " +
        "AND succ.style_id = j.style_id " +
        "AND succ.id != j.id" +
        ")"

private const val ATTENTION_JOBS_QUERY =
    "SELECT j.* FROM distill_job j " +
        "JOIN distill_style s ON s.id = j.style_id " +
        "WHERE s.deleted_at IS NULL " +
        "AND j.status IN ('QUEUED','RUNNING','PAUSING','PAUSED','STOPPING','NEEDS_VERIFICATION') " +
        "AND (" +
        "j.status IN ('QUEUED','RUNNING','PAUSING','STOPPING') " +
        "OR $NOT_SUPERSEDED_BY_RETRY_SQL" +
        ") " +
        "ORDER BY j.updated_at DESC, j.rowid DESC"

private const val ATTENTION_JOBS_FOR_STYLE_QUERY =
    "SELECT j.* FROM distill_job j " +
        "JOIN distill_style s ON s.id = j.style_id " +
        "WHERE s.deleted_at IS NULL " +
        "AND j.style_id = :styleId " +
        "AND j.status IN ('QUEUED','RUNNING','PAUSING','PAUSED','STOPPING','NEEDS_VERIFICATION') " +
        "AND (" +
        "j.status IN ('QUEUED','RUNNING','PAUSING','STOPPING') " +
        "OR $NOT_SUPERSEDED_BY_RETRY_SQL" +
        ") " +
        "ORDER BY j.updated_at DESC, j.rowid DESC"

@Dao
interface DistillDao {
    // ---- Backup, live-data & cover references (used by E & BackupManager) ----

    @Query(
        "SELECT EXISTS(SELECT 1 FROM distill_style WHERE deleted_at IS NULL) " +
            "OR EXISTS(SELECT 1 FROM distill_source WHERE char_length > 0) " +
            "OR EXISTS(SELECT 1 FROM distill_template WHERE deleted_at IS NULL) " +
            "OR EXISTS(SELECT 1 FROM distill_trial_task WHERE deleted = 0) " +
            "OR EXISTS(SELECT 1 FROM distill_recipe WHERE deleted_at IS NULL) " +
            "OR EXISTS(SELECT 1 FROM distill_session WHERE deleted_at IS NULL)"
    )
    suspend fun hasLiveData(): Boolean

    @Query("SELECT COUNT(*) FROM distill_style WHERE deleted_at IS NULL AND unfiled = 0")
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
        "SELECT EXISTS(SELECT 1 FROM distill_style WHERE template_snapshot_blob_id = :blobId) " +
            "OR EXISTS(SELECT 1 FROM distill_style WHERE supplement_blob_id = :blobId) " +
            "OR EXISTS(SELECT 1 FROM distill_block WHERE content_blob_id = :blobId) " +
            "OR EXISTS(SELECT 1 FROM distill_source WHERE content_blob_id = :blobId) " +
            "OR EXISTS(SELECT 1 FROM distill_version WHERE payload_blob_id = :blobId) " +
            "OR EXISTS(SELECT 1 FROM distill_template WHERE payload_blob_id = :blobId) " +
            "OR EXISTS(SELECT 1 FROM distill_job WHERE source_blob_id = :blobId) " +
            "OR EXISTS(SELECT 1 FROM distill_job WHERE template_snapshot_blob_id = :blobId) " +
            "OR EXISTS(SELECT 1 FROM distill_job WHERE streaming_preview_blob_id = :blobId) " +
            "OR EXISTS(SELECT 1 FROM distill_job WHERE output_blob_id = :blobId) " +
            "OR EXISTS(SELECT 1 FROM distill_job_preview WHERE preview_blob_id = :blobId) " +
            "OR EXISTS(SELECT 1 FROM distill_batch WHERE output_blob_id = :blobId) " +
            "OR EXISTS(SELECT 1 FROM distill_candidate WHERE raw_text_blob_id = :blobId) " +
            "OR EXISTS(SELECT 1 FROM distill_candidate WHERE payload_blob_id = :blobId) " +
            "OR EXISTS(SELECT 1 FROM distill_operation WHERE payload_blob_id = :blobId) " +
            "OR EXISTS(SELECT 1 FROM distill_draft_recovery WHERE payload_blob_id = :blobId) " +
            "OR EXISTS(SELECT 1 FROM distill_material WHERE pre_refine_blob_id = :blobId) " +
            "OR EXISTS(SELECT 1 FROM distill_job_source WHERE sections_blob_id = :blobId) " +
            "OR EXISTS(SELECT 1 FROM distill_trial_task WHERE body_blob_id = :blobId) " +
            "OR EXISTS(SELECT 1 FROM distill_reading_sample WHERE body_blob_id = :blobId) " +
            "OR EXISTS(SELECT 1 FROM distill_trial_group WHERE condition_blob_id = :blobId) " +
            "OR EXISTS(SELECT 1 FROM distill_trial_group WHERE adjustment_blob_id = :blobId) " +
            "OR EXISTS(SELECT 1 FROM distill_trial_question WHERE input_blob_id = :blobId) " +
            "OR EXISTS(SELECT 1 FROM distill_trial_round WHERE plan_blob_id = :blobId) " +
            "OR EXISTS(SELECT 1 FROM distill_trial_piece WHERE output_blob_id = :blobId) " +
            "OR EXISTS(SELECT 1 FROM distill_trial_note WHERE payload_blob_id = :blobId) " +
            "OR EXISTS(SELECT 1 FROM distill_work WHERE payload_blob_id = :blobId) " +
            "OR EXISTS(SELECT 1 FROM distill_recipe WHERE payload_blob_id = :blobId) " +
            "OR EXISTS(SELECT 1 FROM distill_session WHERE state_blob_id = :blobId) " +
            "OR EXISTS(SELECT 1 FROM distill_session_step WHERE input_blob_id = :blobId) " +
            "OR EXISTS(SELECT 1 FROM distill_session_step WHERE output_blob_id = :blobId)"
    )
    suspend fun isBlobReferenced(blobId: String): Boolean

    // ---- Styles ----

    @Query("SELECT * FROM distill_style WHERE deleted_at IS NULL AND unfiled = 0 ORDER BY updated_at DESC")
    fun observeActiveStyles(): Flow<List<DistillStyleEntity>>

    @Query("SELECT * FROM distill_style WHERE deleted_at IS NULL AND unfiled = 0 ORDER BY updated_at DESC")
    suspend fun listActiveStyles(): List<DistillStyleEntity>

    @Query("SELECT * FROM distill_style WHERE id = :styleId LIMIT 1")
    fun observeStyle(styleId: String): Flow<DistillStyleEntity?>

    @Query("SELECT * FROM distill_style WHERE id = :styleId LIMIT 1")
    suspend fun getStyle(styleId: String): DistillStyleEntity?

    @Query("SELECT MAX(manual_order) FROM distill_style WHERE deleted_at IS NULL AND unfiled = 0")
    suspend fun maxManualOrder(): Long?

    @Query(
        "SELECT DISTINCT s.id FROM distill_style s " +
            "WHERE s.deleted_at IS NULL AND s.unfiled = 0 AND (" +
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
            "WHERE s.deleted_at IS NULL AND s.unfiled = 0 AND b.content_length > :chunkThreshold"
    )
    suspend fun listLargeActiveBlocks(chunkThreshold: Int): List<DistillBlockEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertStyle(style: DistillStyleEntity)

    @Update
    suspend fun updateStyle(style: DistillStyleEntity): Int

    @Query("UPDATE distill_style SET manual_order = :manualOrder WHERE id = :styleId AND deleted_at IS NULL AND unfiled = 0")
    suspend fun updateManualOrder(styleId: String, manualOrder: Long)

    @Query("UPDATE distill_style SET deleted_at = :deletedAt, updated_at = :updatedAt WHERE id = :styleId AND deleted_at IS NULL")
    suspend fun softDeleteStyle(styleId: String, deletedAt: Long, updatedAt: Long): Int

    @Query("UPDATE distill_style SET deleted_at = NULL, updated_at = :updatedAt WHERE id = :styleId AND deleted_at IS NOT NULL")
    suspend fun restoreSoftDeletedStyle(styleId: String, updatedAt: Long): Int

    @Query("SELECT * FROM distill_style WHERE deleted_at IS NOT NULL AND deleted_at <= :olderThan")
    suspend fun listExpiredSoftDeletedStyles(olderThan: Long): List<DistillStyleEntity>

    @Query("SELECT * FROM distill_style WHERE unfiled = 1 AND deleted_at IS NOT NULL AND deleted_at <= :olderThan")
    suspend fun listExpiredUnfiledStyles(olderThan: Long): List<DistillStyleEntity>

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

    // ---- Furnace & recipes ----

    @Query("SELECT * FROM distill_recipe WHERE id = :id LIMIT 1")
    suspend fun getRecipe(id: String): DistillRecipeEntity?

    @Query("SELECT * FROM distill_recipe WHERE id = :id LIMIT 1")
    fun observeRecipe(id: String): Flow<DistillRecipeEntity?>

    @Query("SELECT * FROM distill_recipe WHERE kind = :kind AND deleted_at IS NULL ORDER BY updated_at DESC")
    fun observeRecipes(kind: String): Flow<List<DistillRecipeEntity>>

    @Query("SELECT * FROM distill_recipe WHERE kind = :kind AND deleted_at IS NULL ORDER BY updated_at DESC")
    suspend fun listRecipes(kind: String): List<DistillRecipeEntity>

    /** Includes a just-discarded row, so clearing a furnace leaves none current instead of an older one. */
    @Query("SELECT * FROM distill_recipe WHERE kind = :kind ORDER BY updated_at DESC LIMIT 1")
    fun observeLatestRecipe(kind: String): Flow<DistillRecipeEntity?>

    @Query("SELECT * FROM distill_recipe WHERE kind = :kind ORDER BY updated_at DESC LIMIT 1")
    suspend fun latestRecipe(kind: String): DistillRecipeEntity?

    @Upsert
    suspend fun putRecipe(row: DistillRecipeEntity)

    @Query("DELETE FROM distill_recipe WHERE id = :id")
    suspend fun deleteRecipe(id: String)

    @Query("SELECT * FROM distill_recipe WHERE deleted_at IS NOT NULL AND deleted_at <= :olderThan")
    suspend fun listExpiredRecipes(olderThan: Long): List<DistillRecipeEntity>

    /** Runs filed into the library and deleted there stay listed; their text comes from the run record. */
    @Query(
        "SELECT w.* FROM distill_work w JOIN distill_style s ON s.id = w.style_id " +
            "WHERE w.kind = 'furnace' AND s.furnace_id = :furnaceId " +
            "AND (s.deleted_at IS NULL OR s.unfiled = 0) ORDER BY w.updated_at DESC"
    )
    fun observeFurnaceWork(furnaceId: String): Flow<List<DistillWorkEntity>>

    /** Every run of a furnace, including discarded ones. */
    @Query(
        "SELECT w.* FROM distill_work w JOIN distill_style s ON s.id = w.style_id " +
            "WHERE w.kind = 'furnace' AND s.furnace_id = :furnaceId ORDER BY w.updated_at DESC"
    )
    suspend fun listFurnaceWork(furnaceId: String): List<DistillWorkEntity>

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

    @Query("SELECT * FROM distill_job WHERE style_id = :styleId ORDER BY updated_at DESC, rowid DESC LIMIT 1")
    suspend fun latestJobForStyle(styleId: String): DistillJobEntity?

    @Query(
        "SELECT id FROM distill_job WHERE style_id = :styleId " +
            "ORDER BY created_at DESC, updated_at DESC, rowid DESC LIMIT 1"
    )
    fun observeLatestJobIdForStyle(styleId: String): Flow<String?>

    @Query(
        "SELECT id FROM distill_job WHERE style_id = :styleId " +
            "ORDER BY created_at DESC, updated_at DESC, rowid DESC LIMIT 1"
    )
    suspend fun latestJobIdForStyle(styleId: String): String?

    // ---- Job Streaming Previews ----

    @Query("SELECT * FROM distill_job_preview WHERE job_id = :jobId LIMIT 1")
    fun observeJobPreview(jobId: String): Flow<DistillJobPreviewEntity?>

    @Query("SELECT * FROM distill_job_preview WHERE job_id = :jobId LIMIT 1")
    suspend fun getJobPreview(jobId: String): DistillJobPreviewEntity?

    @Query("SELECT * FROM distill_job_preview")
    suspend fun listAllJobPreviews(): List<DistillJobPreviewEntity>

    @Upsert
    suspend fun upsertJobPreview(preview: DistillJobPreviewEntity)

    @Query("DELETE FROM distill_job_preview WHERE job_id = :jobId")
    suspend fun deleteJobPreview(jobId: String): Int

    @Query(
        "SELECT p.preview_blob_id FROM distill_job_preview p " +
            "JOIN distill_job j ON j.id = p.job_id " +
            "WHERE j.style_id = :styleId AND p.preview_blob_id != ''"
    )
    suspend fun listJobPreviewBlobIdsForStyle(styleId: String): List<String>

    @Query("SELECT * FROM distill_job WHERE style_id = :styleId ORDER BY updated_at DESC, rowid DESC")
    fun observeJobsForStyle(styleId: String): Flow<List<DistillJobEntity>>

    @Query("SELECT * FROM distill_job WHERE style_id = :styleId ORDER BY updated_at DESC, rowid DESC")
    suspend fun listJobsForStyle(styleId: String): List<DistillJobEntity>

    @Query(ATTENTION_JOBS_QUERY)
    fun observeAttentionJobs(): Flow<List<DistillJobEntity>>

    @Query(ATTENTION_JOBS_QUERY)
    suspend fun listAttentionJobs(): List<DistillJobEntity>

    @Query(ATTENTION_JOBS_FOR_STYLE_QUERY)
    suspend fun listAttentionJobsForStyle(styleId: String): List<DistillJobEntity>

    @Query(
        "SELECT j.* FROM distill_job j " +
            "WHERE j.style_id IN (:styleIds) " +
            "AND j.attempt > 1 " +
            "AND NOT EXISTS (" +
            "SELECT 1 FROM distill_operation r " +
            "WHERE r.operation_id = '$DISTILL_OP_PREFIX_JOB_RETRY' || j.id" +
            ")"
    )
    suspend fun listUnindexedRetryJobsForStyles(styleIds: List<String>): List<DistillJobEntity>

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

    @Query("SELECT * FROM distill_operation WHERE domain = 'distill_publish' AND status = 'PENDING' AND (:styleId IS NULL OR target_id = :styleId)")
    suspend fun pendingPublications(styleId: String?): List<DistillOperationEntity>

    @Query("SELECT * FROM distill_operation WHERE domain = 'distill_publish' AND status = 'CONFLICT' AND (:styleId IS NULL OR target_id = :styleId) ORDER BY created_at DESC")
    suspend fun conflictPublications(styleId: String?): List<DistillOperationEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertOperation(operation: DistillOperationEntity)

    @Query("DELETE FROM distill_operation WHERE operation_id = :operationId")
    suspend fun deleteOperation(operationId: String): Int

    @Query("SELECT * FROM distill_operation WHERE domain = :domain AND created_at < :olderThan")
    suspend fun listOperationsBefore(domain: String, olderThan: Long): List<DistillOperationEntity>

    /**
     * Batch-selects expired `style_update` receipt rows whose chunk payload can be safely pruned
     * while strictly protecting any pending recovery key (stored either raw or with domain prefix).
     */
    @Query(
        "SELECT * FROM distill_operation " +
            "WHERE domain = '$DISTILL_OP_STYLE_UPDATE' " +
            "AND updated_at < :cutoff " +
            "AND payload_blob_id != '' " +
            "AND operation_id NOT IN (" +
            "SELECT pending_operation_id FROM distill_draft_recovery WHERE pending_operation_id IS NOT NULL" +
            ") " +
            "AND operation_id NOT IN (" +
            "SELECT '$DISTILL_OP_STYLE_UPDATE:' || pending_operation_id FROM distill_draft_recovery WHERE pending_operation_id IS NOT NULL" +
            ") " +
            "ORDER BY updated_at ASC, rowid ASC " +
            "LIMIT :limit"
    )
    suspend fun listPrunableStyleUpdateOperations(cutoff: Long, limit: Int): List<DistillOperationEntity>

    @Query(
        "UPDATE distill_operation SET payload_blob_id = '' " +
            "WHERE operation_id = :operationId AND payload_blob_id = :expectedPayloadBlobId"
    )
    suspend fun clearOperationPayloadBlob(operationId: String, expectedPayloadBlobId: String): Int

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

    // ---- Trial writing and reading samples ----

    @Query("SELECT * FROM distill_trial_task WHERE style_id IS NULL OR style_id = :styleId ORDER BY rowid")
    suspend fun tasks(styleId: String): List<DistillTrialTaskEntity>

    @Query("SELECT * FROM distill_trial_task WHERE id = :id")
    suspend fun task(id: String): DistillTrialTaskEntity?

    @Upsert suspend fun putTask(row: DistillTrialTaskEntity)

    @Query("SELECT * FROM distill_reading_sample WHERE style_id = :styleId ORDER BY order_index, rowid")
    suspend fun samples(styleId: String): List<DistillReadingSampleEntity>

    @Query("SELECT * FROM distill_reading_sample WHERE id = :id")
    suspend fun sample(id: String): DistillReadingSampleEntity?

    @Upsert suspend fun putSample(row: DistillReadingSampleEntity)

    @Query("SELECT * FROM distill_trial_group WHERE style_id = :styleId ORDER BY updated_at DESC")
    suspend fun groups(styleId: String): List<DistillTrialGroupEntity>

    @Query("SELECT * FROM distill_trial_group WHERE id = :id")
    suspend fun group(id: String): DistillTrialGroupEntity?

    @Query("SELECT * FROM distill_trial_group WHERE status = 'running'")
    suspend fun runningGroups(): List<DistillTrialGroupEntity>

    @Upsert suspend fun putGroup(row: DistillTrialGroupEntity)

    @Query("SELECT * FROM distill_trial_question WHERE group_id = :groupId ORDER BY ordinal")
    suspend fun questions(groupId: String): List<DistillTrialQuestionEntity>

    @Insert suspend fun addQuestion(row: DistillTrialQuestionEntity)

    @Query("SELECT * FROM distill_trial_round WHERE group_id = :groupId ORDER BY ordinal")
    suspend fun rounds(groupId: String): List<DistillTrialRoundEntity>

    @Query("SELECT * FROM distill_trial_round WHERE id = :id")
    suspend fun round(id: String): DistillTrialRoundEntity?

    @Insert suspend fun addRound(row: DistillTrialRoundEntity)

    @Query("SELECT * FROM distill_trial_piece WHERE id = :id")
    suspend fun piece(id: String): DistillTrialPieceEntity?

    @Query("SELECT p.* FROM distill_trial_piece p JOIN distill_trial_round r ON r.id = p.round_id WHERE r.group_id = :groupId")
    suspend fun pieces(groupId: String): List<DistillTrialPieceEntity>

    @Upsert suspend fun putPiece(row: DistillTrialPieceEntity)

    @Query("SELECT * FROM distill_trial_note WHERE piece_id = :pieceId ORDER BY ordinal")
    suspend fun notes(pieceId: String): List<DistillTrialNoteEntity>

    @Query("DELETE FROM distill_trial_note WHERE piece_id = :pieceId")
    suspend fun clearNotes(pieceId: String)

    @Insert suspend fun addNote(row: DistillTrialNoteEntity)

    @Query("""
        WITH groups_to_remove AS (SELECT id FROM distill_trial_group WHERE style_id = :styleId),
             rounds_to_remove AS (SELECT id FROM distill_trial_round WHERE group_id IN (SELECT id FROM groups_to_remove)),
             pieces_to_remove AS (SELECT * FROM distill_trial_piece WHERE round_id IN (SELECT id FROM rounds_to_remove))
        SELECT body_blob_id FROM distill_trial_task WHERE style_id = :styleId
        UNION ALL SELECT body_blob_id FROM distill_reading_sample WHERE style_id = :styleId
        UNION ALL SELECT condition_blob_id FROM distill_trial_group WHERE style_id = :styleId
        UNION ALL SELECT adjustment_blob_id FROM distill_trial_group WHERE style_id = :styleId AND adjustment_blob_id IS NOT NULL
        UNION ALL SELECT input_blob_id FROM distill_trial_question WHERE group_id IN (SELECT id FROM groups_to_remove)
        UNION ALL SELECT plan_blob_id FROM distill_trial_round WHERE group_id IN (SELECT id FROM groups_to_remove)
        UNION ALL SELECT output_blob_id FROM pieces_to_remove
        UNION ALL SELECT payload_blob_id FROM distill_trial_note WHERE piece_id IN (SELECT id FROM pieces_to_remove)
    """)
    suspend fun blobsForStyle(styleId: String): List<String>

    // ---- Forge sessions ----

    @Query("SELECT * FROM distill_session WHERE id = :id LIMIT 1")
    suspend fun session(id: String): DistillSessionEntity?

    @Query("SELECT * FROM distill_session ORDER BY updated_at DESC, rowid DESC")
    suspend fun sessions(): List<DistillSessionEntity>

    @Query(
        """SELECT * FROM distill_session WHERE active_run_id IS NOT NULL OR id IN (
           SELECT session_id FROM distill_session_step WHERE status IN ('queued', 'running') OR process_token IS NOT NULL
        )"""
    )
    suspend fun sessionsToFreeze(): List<DistillSessionEntity>

    @Query("SELECT * FROM distill_session WHERE deleted_at IS NULL ORDER BY updated_at DESC, rowid DESC")
    fun observeSessions(): Flow<List<DistillSessionEntity>>

    data class MethodStatusRow(val sessionId: String, val method: String, val status: String?)

    @Query(
        """SELECT s.id AS sessionId, s.method AS method, p.status AS status
           FROM distill_session s LEFT JOIN distill_session_step p
             ON p.session_id = s.id AND p.run_id = COALESCE(s.active_run_id, (
                SELECT r.run_id FROM distill_session_step r
                WHERE r.session_id = s.id AND r.kind NOT IN ('edit', 'apply', 'materials')
                ORDER BY r.seq DESC, r.rowid DESC LIMIT 1
             )) AND NOT EXISTS (
                SELECT 1 FROM distill_session_step n WHERE n.session_id = p.session_id
                AND n.run_id = p.run_id AND n.unit_key = p.unit_key AND n.attempt > p.attempt
             )
           WHERE s.deleted_at IS NULL"""
    )
    suspend fun forgeMethodStatuses(): List<MethodStatusRow>

    @Query("SELECT * FROM distill_session_step WHERE id = :id LIMIT 1")
    suspend fun sessionStep(id: String): DistillSessionStepEntity?

    @Query("SELECT * FROM distill_session_step WHERE session_id = :sessionId ORDER BY created_at ASC, rowid ASC")
    suspend fun sessionSteps(sessionId: String): List<DistillSessionStepEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertSession(row: DistillSessionEntity)

    @Update
    suspend fun updateSession(row: DistillSessionEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertSessionStep(row: DistillSessionStepEntity)

    @Update
    suspend fun updateSessionStep(row: DistillSessionStepEntity)

    @Query("DELETE FROM distill_session WHERE id = :id")
    suspend fun deleteSession(id: String)

    @Query("SELECT referenced_files_json FROM distill_session_step WHERE referenced_files_json != '[]' AND referenced_files_json != ''")
    suspend fun listSessionStepReferencedFilesJson(): List<String>
}

/**
 * Complete set of [DistillMaterialStore] filenames referenced anywhere in the database, including
 * live/soft-deleted materials, `.orig` files, pre-refine recovery backups, frozen job sources,
 * unfinished batches, files pinned by active/pending `distill_work` checkpoints, and
 * `distill_session_step` references (including undoable soft-deleted sessions).
 */
suspend fun DistillDao.allReferencedMaterialFiles(): Set<String> {
    val result = LinkedHashSet<String>(allMaterialFiles())
    for (raw in listWorkReferencedFilesJson() + listSessionStepReferencedFilesJson()) {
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

@Serializable
private data class DistillJobBasisRetryRef(
    val retryOfJobId: String? = null,
)

internal fun DistillJobEntity.isResolvableAttentionJob(): Boolean =
    status == DistillJobStatus.PAUSED.name || status == DistillJobStatus.NEEDS_VERIFICATION.name

/**
 * Resolves legacy retry relationships (persisted in `DistillJobFrozenBasis.retryOfJobId` before
 * indexed `distill_job_retry` markers existed) strictly for styles that currently have un-superseded
 * `PAUSED` or `NEEDS_VERIFICATION` jobs and unindexed `attempt > 1` rows.
 */
internal suspend fun DistillDao.findLegacySupersededJobIdsInTx(
    candidates: List<DistillJobEntity>,
    backfillRetryMarkers: Boolean = false,
): Set<String> {
    val resolvable = candidates.filter { it.isResolvableAttentionJob() }
    if (resolvable.isEmpty()) return emptySet()

    val resolvableById = resolvable.associateBy { it.id }
    val styleIds = resolvable.map { it.styleId }.distinct()
    val unindexedSuccessors = ArrayList<DistillJobEntity>()
    for (chunk in styleIds.chunked(500)) {
        unindexedSuccessors.addAll(listUnindexedRetryJobsForStyles(chunk))
    }
    if (unindexedSuccessors.isEmpty()) return emptySet()

    val superseded = HashSet<String>()
    for (succ in unindexedSuccessors) {
        val op = getOperation(distillJobBasisOperationId(succ.id)) ?: continue
        if (op.domain != DISTILL_OP_DOMAIN_JOB || op.payloadBlobId.isBlank()) continue
        val raw = DistillChunkCodec.readBlob(this, op.payloadBlobId)
        if (raw.isBlank()) continue
        val retryOfJobId = runCatching {
            JsonInstant.decodeFromString<DistillJobBasisRetryRef>(raw).retryOfJobId
        }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: continue
        if (retryOfJobId == succ.id) continue

        val prior = resolvableById[retryOfJobId] ?: getJob(retryOfJobId)
        if (prior == null || prior.styleId != succ.styleId) continue

        if (retryOfJobId in resolvableById) {
            superseded.add(retryOfJobId)
        }
        if (backfillRetryMarkers) {
            upsertOperation(
                DistillOperationEntity(
                    operationId = distillJobRetryOperationId(succ.id),
                    domain = DISTILL_OP_DOMAIN_JOB_RETRY,
                    targetId = retryOfJobId,
                    restoreGeneration = succ.restoreGeneration,
                    settingsRestoreGeneration = "",
                    fingerprint = succ.id,
                    status = DistillOperationStatus.APPLIED.name,
                    payloadBlobId = "",
                    createdAt = succ.createdAt,
                    updatedAt = succ.updatedAt,
                ),
            )
        }
    }
    return superseded
}

internal suspend fun DistillDao.listEffectiveAttentionJobsInTx(): List<DistillJobEntity> {
    val rows = listAttentionJobs()
    val superseded = findLegacySupersededJobIdsInTx(rows, backfillRetryMarkers = false)
    return if (superseded.isEmpty()) rows else rows.filterNot { it.id in superseded }
}

internal suspend fun DistillDao.listEffectiveAttentionJobsForStyleInTx(styleId: String): List<DistillJobEntity> {
    val rows = listAttentionJobsForStyle(styleId)
    val superseded = findLegacySupersededJobIdsInTx(rows, backfillRetryMarkers = false)
    return if (superseded.isEmpty()) rows else rows.filterNot { it.id in superseded }
}
