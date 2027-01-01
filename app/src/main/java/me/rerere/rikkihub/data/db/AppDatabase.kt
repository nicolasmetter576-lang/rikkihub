package me.rerere.rikkihub.data.db

import androidx.room.AutoMigration
import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import me.rerere.ai.core.TokenUsage
import me.rerere.rikkihub.data.board.WorkAttempt
import me.rerere.rikkihub.data.board.WorkBlock
import me.rerere.rikkihub.data.board.WorkDelivery
import me.rerere.rikkihub.data.board.WorkOperation
import me.rerere.rikkihub.data.board.WorkReference
import me.rerere.rikkihub.data.board.WorkTask
import me.rerere.rikkihub.data.board.WorkVersion
import me.rerere.rikkihub.data.db.dao.CharacterDAO
import me.rerere.rikkihub.data.db.dao.ConversationDAO
import me.rerere.rikkihub.data.db.dao.FavoriteDAO
import me.rerere.rikkihub.data.db.dao.FolderDAO
import me.rerere.rikkihub.data.db.dao.GenMediaDAO
import me.rerere.rikkihub.data.db.dao.BoardDAO
import me.rerere.rikkihub.data.db.dao.BoardStewardDAO
import me.rerere.rikkihub.data.db.dao.LanSyncDAO
import me.rerere.rikkihub.data.db.dao.ManagedFileDAO
import me.rerere.rikkihub.data.db.dao.MediaCreationDAO
import me.rerere.rikkihub.data.db.dao.MemoryConsolidationDAO
import me.rerere.rikkihub.data.db.dao.MemoryDAO
import me.rerere.rikkihub.data.db.dao.MessageNodeDAO
import me.rerere.rikkihub.data.db.dao.AttachmentRetentionDAO
import me.rerere.rikkihub.data.db.dao.NoteDAO
import me.rerere.rikkihub.data.db.dao.OperationReceiptDAO
import me.rerere.rikkihub.data.db.dao.ReplyTailDAO
import me.rerere.rikkihub.data.db.dao.SubagentPresetLibraryDAO
import me.rerere.rikkihub.data.db.dao.TranslationHistoryDAO
import me.rerere.rikkihub.data.db.dao.UsageRecordDAO
import me.rerere.rikkihub.data.db.dao.WorkDAO
import me.rerere.rikkihub.data.db.dao.WorkspaceDAO
import me.rerere.rikkihub.data.db.dao.WorkspaceDeviceMountDAO
import me.rerere.rikkihub.data.db.dao.WorkspaceRemoteConfigDAO
import me.rerere.rikkihub.data.db.dao.WorkspaceSandboxConfigDAO
import me.rerere.rikkihub.data.db.entity.CharacterEntity
import me.rerere.rikkihub.data.db.entity.ChatSendInputEntity
import me.rerere.rikkihub.data.db.entity.ConversationEntity
import me.rerere.rikkihub.data.db.entity.FavoriteEntity
import me.rerere.rikkihub.data.db.entity.FolderEntity
import me.rerere.rikkihub.data.db.entity.GenMediaEntity
import me.rerere.rikkihub.data.db.entity.BoardAssistantBindingEntity
import me.rerere.rikkihub.data.db.entity.BoardBlobEntity
import me.rerere.rikkihub.data.db.entity.BoardConversationBindingEntity
import me.rerere.rikkihub.data.db.entity.BoardEntity
import me.rerere.rikkihub.data.db.entity.BoardRevisionEntity
import me.rerere.rikkihub.data.db.entity.BoardSessionEntity
import me.rerere.rikkihub.data.db.entity.BoardStewardEntity
import me.rerere.rikkihub.data.db.entity.BoardStewardInboxEntity
import me.rerere.rikkihub.data.db.entity.BoardStewardMailEntity
import me.rerere.rikkihub.data.db.entity.BoardStewardMessageEntity
import me.rerere.rikkihub.data.db.entity.LanSyncDeviceEntity
import me.rerere.rikkihub.data.db.entity.LanSyncFolderEntity
import me.rerere.rikkihub.data.db.entity.LanSyncMetaEntity
import me.rerere.rikkihub.data.db.entity.ManagedFileEntity
import me.rerere.rikkihub.data.db.entity.MediaCreationNodeEntity
import me.rerere.rikkihub.data.db.entity.MediaCreationRecordEntity
import me.rerere.rikkihub.data.db.entity.MediaCreationSessionEntity
import me.rerere.rikkihub.data.db.entity.MemoryConsolidationEntity
import me.rerere.rikkihub.data.db.entity.MemoryFileEntity
import me.rerere.rikkihub.data.db.entity.MessageNodeEntity
import me.rerere.rikkihub.data.db.entity.AttachmentRetentionEntity
import me.rerere.rikkihub.data.db.entity.NoteEntity
import me.rerere.rikkihub.data.db.entity.OperationReceiptEntity
import me.rerere.rikkihub.data.db.entity.ReplyChoiceEntity
import me.rerere.rikkihub.data.db.entity.ReplyContextPartEntity
import me.rerere.rikkihub.data.db.entity.ReplyTailEntity
import me.rerere.rikkihub.data.db.entity.ReplyTailNodeEntity
import me.rerere.rikkihub.data.db.entity.ReplyTurnEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceDeviceMountEntity
import me.rerere.rikkihub.data.db.entity.SubagentPresetLibraryEntity
import me.rerere.rikkihub.data.db.entity.TranslationHistoryEntity
import me.rerere.rikkihub.data.db.entity.QuotaSnapshotEntity
import me.rerere.rikkihub.data.db.entity.UsageRecordEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceRemoteConfigEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceSandboxConfigEntity
import me.rerere.workspace.ssh.WorkspaceBackendKind
import me.rerere.rikkihub.data.db.fts.FtsRebuildRuntime
import me.rerere.rikkihub.data.db.migrations.Migration_16_17
import me.rerere.rikkihub.data.db.migrations.Migration_22_23
import me.rerere.rikkihub.data.db.migrations.Migration_8_9
import me.rerere.rikkihub.data.distill.DistillBatchEntity
import me.rerere.rikkihub.data.distill.DistillBlockEntity
import me.rerere.rikkihub.data.distill.DistillCandidateEntity
import me.rerere.rikkihub.data.distill.DistillConfigEntity
import me.rerere.rikkihub.data.distill.DistillDao
import me.rerere.rikkihub.data.distill.DistillReadingSampleEntity
import me.rerere.rikkihub.data.distill.DistillRecipeEntity
import me.rerere.rikkihub.data.distill.DistillSessionEntity
import me.rerere.rikkihub.data.distill.DistillSessionStepEntity
import me.rerere.rikkihub.data.distill.DistillTrialTaskEntity
import me.rerere.rikkihub.data.distill.DistillTrialGroupEntity
import me.rerere.rikkihub.data.distill.DistillTrialQuestionEntity
import me.rerere.rikkihub.data.distill.DistillTrialRoundEntity
import me.rerere.rikkihub.data.distill.DistillTrialPieceEntity
import me.rerere.rikkihub.data.distill.DistillTrialNoteEntity
import me.rerere.rikkihub.data.distill.DistillDraftRecoveryEntity
import me.rerere.rikkihub.data.distill.DistillJobEntity
import me.rerere.rikkihub.data.distill.DistillJobPreviewEntity
import me.rerere.rikkihub.data.distill.DistillJobSourceEntity
import me.rerere.rikkihub.data.distill.DistillMaterialEntity
import me.rerere.rikkihub.data.distill.DistillMaterialPageEntity
import me.rerere.rikkihub.data.distill.DistillMaterialSectionEntity
import me.rerere.rikkihub.data.distill.DistillOperationEntity
import me.rerere.rikkihub.data.distill.DistillSourceEntity
import me.rerere.rikkihub.data.distill.DistillStyleEntity
import me.rerere.rikkihub.data.distill.DistillTemplateEntity
import me.rerere.rikkihub.data.distill.DistillTextChunkEntity
import me.rerere.rikkihub.data.distill.DistillVersionEntity
import me.rerere.rikkihub.data.distill.DistillWorkEntity
import me.rerere.rikkihub.utils.JsonInstant

internal const val APP_DATABASE_VERSION = 72

@Database(
    entities = [
        ConversationEntity::class,
        me.rerere.rikkihub.data.codex.CodexDialogEntity::class,
        MemoryFileEntity::class,
        GenMediaEntity::class,
        MessageNodeEntity::class,
        ReplyTailEntity::class,
        ReplyChoiceEntity::class,
        ReplyTailNodeEntity::class,
        ReplyTurnEntity::class,
        ReplyContextPartEntity::class,
        ManagedFileEntity::class,
        FavoriteEntity::class,
        WorkspaceEntity::class,
        WorkspaceDeviceMountEntity::class,
        WorkspaceRemoteConfigEntity::class,
        WorkspaceSandboxConfigEntity::class,
        SubagentPresetLibraryEntity::class,
        FolderEntity::class,
        OperationReceiptEntity::class,
        ChatSendInputEntity::class,
        AttachmentRetentionEntity::class,
        TranslationHistoryEntity::class,
        MediaCreationSessionEntity::class,
        MediaCreationNodeEntity::class,
        MediaCreationRecordEntity::class,
        MemoryConsolidationEntity::class,
        CharacterEntity::class,
        UsageRecordEntity::class,
        QuotaSnapshotEntity::class,
        NoteEntity::class,
        LanSyncDeviceEntity::class,
        LanSyncFolderEntity::class,
        LanSyncMetaEntity::class,
        BoardEntity::class,
        BoardAssistantBindingEntity::class,
        BoardConversationBindingEntity::class,
        BoardSessionEntity::class,
        BoardRevisionEntity::class,
        BoardBlobEntity::class,
        BoardStewardEntity::class,
        BoardStewardMessageEntity::class,
        BoardStewardInboxEntity::class,
        BoardStewardMailEntity::class,
        WorkTask::class,
        WorkAttempt::class,
        WorkOperation::class,
        WorkDelivery::class,
        WorkVersion::class,
        WorkBlock::class,
        WorkReference::class,
        DistillTextChunkEntity::class,
        DistillStyleEntity::class,
        DistillBlockEntity::class,
        DistillSourceEntity::class,
        DistillMaterialEntity::class,
        DistillMaterialSectionEntity::class,
        DistillMaterialPageEntity::class,
        DistillJobSourceEntity::class,
        DistillWorkEntity::class,
        DistillBatchEntity::class,
        DistillVersionEntity::class,
        DistillTemplateEntity::class,
        DistillConfigEntity::class,
        DistillJobEntity::class,
        DistillJobPreviewEntity::class,
        DistillCandidateEntity::class,
        DistillOperationEntity::class,
        DistillDraftRecoveryEntity::class,
        DistillReadingSampleEntity::class,
        DistillTrialTaskEntity::class,
        DistillTrialGroupEntity::class,
        DistillTrialQuestionEntity::class,
        DistillTrialRoundEntity::class,
        DistillTrialPieceEntity::class,
        DistillTrialNoteEntity::class,
        DistillRecipeEntity::class,
        DistillSessionEntity::class,
        DistillSessionStepEntity::class,
    ],
    version = APP_DATABASE_VERSION,
    autoMigrations = [
        AutoMigration(from = 1, to = 2),
        AutoMigration(from = 2, to = 3),
        AutoMigration(from = 3, to = 4),
        AutoMigration(from = 4, to = 5),
        AutoMigration(from = 5, to = 6),
        AutoMigration(from = 7, to = 8),
        AutoMigration(from = 8, to = 9, spec = Migration_8_9::class),
        AutoMigration(from = 9, to = 10),
        AutoMigration(from = 10, to = 11),
        AutoMigration(from = 12, to = 13),
        AutoMigration(from = 16, to = 17, spec = Migration_16_17::class),
        AutoMigration(from = 17, to = 18),
        AutoMigration(from = 18, to = 19),
        AutoMigration(from = 19, to = 20),
        AutoMigration(from = 20, to = 21),
        AutoMigration(from = 21, to = 22),
        AutoMigration(from = 22, to = 23, spec = Migration_22_23::class),
        AutoMigration(from = 23, to = 24),
        AutoMigration(from = 24, to = 25),
        AutoMigration(from = 27, to = 28),
        AutoMigration(from = 28, to = 29),
        AutoMigration(from = 29, to = 30),
        AutoMigration(from = 30, to = 31),
        AutoMigration(from = 31, to = 32),
        AutoMigration(from = 32, to = 33),
        AutoMigration(from = 33, to = 34),
        AutoMigration(from = 34, to = 35),
        AutoMigration(from = 35, to = 36),
        AutoMigration(from = 36, to = 37),
        AutoMigration(from = 37, to = 38),
        AutoMigration(from = 38, to = 39),
        // 39→40 是手写的 Migration_39_40（AppDatabaseFactory 注册）
        AutoMigration(from = 40, to = 41),
        AutoMigration(from = 41, to = 42),
        // 42→43 是手写的 Migration_42_43（建用量表并回填）
        AutoMigration(from = 43, to = 44),
        // 44→45 是手写的 Migration_44_45（message_node 复合索引，AppDatabaseFactory 注册）
        AutoMigration(from = 45, to = 46),
        // 46→47 是手写的 Migration_46_47（memory_consolidation 复合主键，AppDatabaseFactory 注册）
        AutoMigration(from = 47, to = 48),
        AutoMigration(from = 48, to = 49),
        AutoMigration(from = 49, to = 50),
        AutoMigration(from = 50, to = 51),
        AutoMigration(from = 51, to = 52),
        AutoMigration(from = 52, to = 53),
        AutoMigration(from = 53, to = 54),
        AutoMigration(from = 54, to = 55),
        AutoMigration(from = 55, to = 56),
        AutoMigration(from = 56, to = 57),
        AutoMigration(from = 57, to = 58),
        AutoMigration(from = 58, to = 59),
        AutoMigration(from = 59, to = 60),
        AutoMigration(from = 61, to = 62),
        AutoMigration(from = 62, to = 63),
        AutoMigration(from = 63, to = 64),
        AutoMigration(from = 64, to = 65),
        AutoMigration(from = 65, to = 66),
        AutoMigration(from = 66, to = 67),
        AutoMigration(from = 67, to = 68),
        AutoMigration(from = 68, to = 69),
        AutoMigration(from = 69, to = 70),
        AutoMigration(from = 70, to = 71),
        // 71→72 是手写的 Migration_71_72（distill_job_preview + 22 条索引，AppDatabaseFactory 注册；严禁 AutoMigration）
    ]
)
@TypeConverters(TokenUsageConverter::class, WorkspaceBackendKindConverter::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun codexDialogDao(): me.rerere.rikkihub.data.codex.CodexDialogDao

    abstract fun conversationDao(): ConversationDAO

    abstract fun memoryDao(): MemoryDAO

    abstract fun memoryConsolidationDao(): MemoryConsolidationDAO

    abstract fun genMediaDao(): GenMediaDAO

    abstract fun messageNodeDao(): MessageNodeDAO

    fun replyTailDao(): ReplyTailDAO = messageNodeDao()

    abstract fun managedFileDao(): ManagedFileDAO

    abstract fun noteDao(): NoteDAO

    abstract fun favoriteDao(): FavoriteDAO

    abstract fun workspaceDao(): WorkspaceDAO

    abstract fun workspaceDeviceMountDao(): WorkspaceDeviceMountDAO

    abstract fun workspaceRemoteConfigDao(): WorkspaceRemoteConfigDAO

    abstract fun workspaceSandboxConfigDao(): WorkspaceSandboxConfigDAO

    abstract fun subagentPresetLibraryDao(): SubagentPresetLibraryDAO

    abstract fun folderDao(): FolderDAO

    abstract fun operationReceiptDao(): OperationReceiptDAO

    abstract fun attachmentRetentionDao(): AttachmentRetentionDAO

    abstract fun translationHistoryDao(): TranslationHistoryDAO

    abstract fun mediaCreationDao(): MediaCreationDAO

    abstract fun characterDao(): CharacterDAO

    abstract fun usageRecordDao(): UsageRecordDAO

    abstract fun lanSyncDao(): LanSyncDAO

    abstract fun boardDao(): BoardDAO

    abstract fun boardStewardDao(): BoardStewardDAO

    abstract fun workDao(): WorkDAO

    abstract fun distillDao(): DistillDao

    internal val ftsRebuildRuntime: FtsRebuildRuntime = FtsRebuildRuntime()

    companion object {
        const val VERSION = APP_DATABASE_VERSION
    }
}

object TokenUsageConverter {
    @TypeConverter
    fun fromTokenUsage(usage: TokenUsage?): String {
        return JsonInstant.encodeToString(usage)
    }

    @TypeConverter
    fun toTokenUsage(usage: String): TokenUsage? {
        return JsonInstant.decodeFromString(usage)
    }
}

object WorkspaceBackendKindConverter {
    @TypeConverter
    fun fromBackendKind(kind: WorkspaceBackendKind): Int = kind.dbCode

    @TypeConverter
    fun toBackendKind(code: Int): WorkspaceBackendKind = WorkspaceBackendKind.fromDbCode(code)
}
