package me.rerere.rikkihub.data.db.migrations

import android.util.Log
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import me.rerere.rikkihub.data.db.DatabaseMigrationTracker

private const val TAG = "Migration_71_72"

/**
 * Pure additive whitelist DDL for DB71 -> DB72 (1 new table + 22 new indexes = 23 statements).
 *
 * Room 2.8.5 AutoMigration rebuilds 14 tables with DROP TABLE + RENAME TO when adding indexes
 * to existing tables, which cascades deletes across ConversationEntity and distill_style children
 * when foreign keys are enabled. This hand-written migration only executes CREATE TABLE IF NOT
 * EXISTS and CREATE INDEX IF NOT EXISTS — never DROP, ALTER, or PRAGMA foreign_keys = OFF.
 */
internal val MIGRATION_71_72_SQL: List<String> = listOf(
    "CREATE TABLE IF NOT EXISTS `distill_job_preview` (" +
        "`job_id` TEXT NOT NULL, " +
        "`attempt` INTEGER NOT NULL, " +
        "`restore_generation` TEXT NOT NULL, " +
        "`process_token` TEXT NOT NULL, " +
        "`seq` INTEGER NOT NULL, " +
        "`preview_blob_id` TEXT NOT NULL, " +
        "`usage_json` TEXT NOT NULL, " +
        "`updated_at` INTEGER NOT NULL, " +
        "PRIMARY KEY(`job_id`), " +
        "FOREIGN KEY(`job_id`) REFERENCES `distill_job`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE" +
        ")",
    "CREATE INDEX IF NOT EXISTS `index_distill_job_preview_preview_blob_id` ON `distill_job_preview` (`preview_blob_id`)",
    "CREATE INDEX IF NOT EXISTS `index_distill_style_template_snapshot_blob_id` ON `distill_style` (`template_snapshot_blob_id`)",
    "CREATE INDEX IF NOT EXISTS `index_distill_style_supplement_blob_id` ON `distill_style` (`supplement_blob_id`)",
    "CREATE INDEX IF NOT EXISTS `index_distill_job_template_snapshot_blob_id` ON `distill_job` (`template_snapshot_blob_id`)",
    "CREATE INDEX IF NOT EXISTS `index_distill_job_streaming_preview_blob_id` ON `distill_job` (`streaming_preview_blob_id`)",
    "CREATE INDEX IF NOT EXISTS `index_distill_job_output_blob_id` ON `distill_job` (`output_blob_id`)",
    "CREATE INDEX IF NOT EXISTS `index_distill_candidate_raw_text_blob_id` ON `distill_candidate` (`raw_text_blob_id`)",
    "CREATE INDEX IF NOT EXISTS `index_distill_candidate_payload_blob_id` ON `distill_candidate` (`payload_blob_id`)",
    "CREATE INDEX IF NOT EXISTS `index_distill_operation_payload_blob_id` ON `distill_operation` (`payload_blob_id`)",
    "CREATE INDEX IF NOT EXISTS `index_distill_draft_recovery_payload_blob_id` ON `distill_draft_recovery` (`payload_blob_id`)",
    "CREATE INDEX IF NOT EXISTS `index_distill_trial_task_body_blob_id` ON `distill_trial_task` (`body_blob_id`)",
    "CREATE INDEX IF NOT EXISTS `index_distill_reading_sample_body_blob_id` ON `distill_reading_sample` (`body_blob_id`)",
    "CREATE INDEX IF NOT EXISTS `index_distill_trial_group_condition_blob_id` ON `distill_trial_group` (`condition_blob_id`)",
    "CREATE INDEX IF NOT EXISTS `index_distill_trial_group_adjustment_blob_id` ON `distill_trial_group` (`adjustment_blob_id`)",
    "CREATE INDEX IF NOT EXISTS `index_distill_trial_question_input_blob_id` ON `distill_trial_question` (`input_blob_id`)",
    "CREATE INDEX IF NOT EXISTS `index_distill_trial_round_plan_blob_id` ON `distill_trial_round` (`plan_blob_id`)",
    "CREATE INDEX IF NOT EXISTS `index_distill_trial_piece_output_blob_id` ON `distill_trial_piece` (`output_blob_id`)",
    "CREATE INDEX IF NOT EXISTS `index_distill_trial_note_payload_blob_id` ON `distill_trial_note` (`payload_blob_id`)",
    "CREATE INDEX IF NOT EXISTS `index_work_version_task_id` ON `work_version` (`task_id`)",
    "CREATE INDEX IF NOT EXISTS `idx_chat_assistant_update` ON `ConversationEntity` (`assistant_id`, `deleted_at`, `is_pinned`, `update_at`, `id`)",
    "CREATE INDEX IF NOT EXISTS `idx_chat_folder_update` ON `ConversationEntity` (`folder_id`, `deleted_at`, `is_pinned`, `update_at`, `id`)",
    "CREATE INDEX IF NOT EXISTS `idx_chat_home_update` ON `ConversationEntity` (`deleted_at`, `is_pinned`, `update_at`, `id`)",
)

val Migration_71_72 = object : Migration(71, 72) {
    override fun migrate(db: SupportSQLiteDatabase) {
        Log.i(TAG, "migrate: start migrate from 71 to 72 (distill_job_preview + 22 indexes)")
        DatabaseMigrationTracker.onMigrationStart(71, 72)
        try {
            for (sql in MIGRATION_71_72_SQL) {
                db.execSQL(sql)
            }
            Log.i(TAG, "migrate: migrate from 71 to 72 success")
        } finally {
            DatabaseMigrationTracker.onMigrationEnd()
        }
    }
}
