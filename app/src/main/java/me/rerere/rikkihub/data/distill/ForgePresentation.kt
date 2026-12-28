package me.rerere.rikkihub.data.distill

import android.content.Context
import android.content.res.Configuration
import kotlinx.serialization.Serializable
import me.rerere.rikkihub.R
import java.util.Locale

data class ForgeErrorPresentation(
    val titleRes: Int,
    val reasonRes: Int,
    val actionRes: Int,
    val action: String,
)

@Serializable
data class ForgeErrorText(val title: String, val reason: String, val actionLabel: String, val action: String)

@Serializable
data class ForgeDictionary(
    val version: Int = 1,
    val allowed: Map<String, List<String>>,
    val labels: Map<String, String>,
    val values: Map<String, String>,
    val warnings: Map<String, String>,
    val errors: Map<String, ForgeErrorText>,
)

object ForgePresentation {
    private val allowed = mapOf(
        "blend/analyze_blend/*" to setOf("escalated", "locked"),
        "blend/compose/change" to setOf("status", "violation", "proposedText"),
        "temper/revise_and_retest/change" to setOf("status", "violation", "proposedText"),
        "compare/compare/dimension" to setOf("common", "differences", "conflicts", "unique"),
        "temper/diagnose/finding" to setOf("cause", "matchedTasks", "completedTasks", "hasLockedTarget"),
        "condense/revise/group" to setOf("keptIn"),
        "generalize/revise/dependency" to setOf("lostTrait"),
        "branch/revise/change" to setOf("keptCheck", "keep", "direction", "status"),
        "branch/revise/finding" to setOf("keep", "direction", "status"),
    )

    private val labels = mapOf(
        "escalated" to R.string.forge_present_escalated,
        "locked" to R.string.forge_present_locked,
        "status" to R.string.forge_present_status,
        "violation" to R.string.forge_present_violation,
        "proposedText" to R.string.forge_present_proposed_text,
        "common" to R.string.forge_present_common,
        "differences" to R.string.forge_present_differences,
        "conflicts" to R.string.forge_present_conflicts,
        "unique" to R.string.forge_present_unique,
        "cause" to R.string.forge_present_cause,
        "matchedTasks" to R.string.forge_present_matched_tasks,
        "completedTasks" to R.string.forge_present_completed_tasks,
        "hasLockedTarget" to R.string.forge_present_has_locked_target,
        "keptIn" to R.string.forge_present_kept_in,
        "lostTrait" to R.string.forge_present_lost_trait,
        "keptCheck" to R.string.forge_present_kept_check,
        "keep" to R.string.forge_present_keep,
        "direction" to R.string.forge_present_direction,
    )

    private val values = mapOf(
        "locked:whole" to R.string.forge_present_whole,
        "locked:span" to R.string.forge_present_span,
        "hasLockedTarget:true" to R.string.forge_present_has_locked_target,
        "escalated:lock_conflict" to R.string.forge_present_lock_conflict,
        "escalated:violates_keep" to R.string.forge_present_violates_keep,
        "escalated:insufficient_evidence" to R.string.forge_present_insufficient_evidence,
        "escalated:contradictory_classification" to R.string.forge_present_conflict,
        "cause:style_conflict" to R.string.forge_present_style_conflict,
        "cause:task_conflict" to R.string.forge_present_task_conflict,
        "cause:model_noncompliance" to R.string.forge_present_noncompliance,
        "cause:incomplete_input" to R.string.forge_present_incomplete_input,
        "cause:insufficient_evidence" to R.string.forge_present_insufficient_evidence,
        "status:review_required" to R.string.forge_present_review_required,
        "status:no_actual_change" to R.string.forge_present_unchanged,
        "status:unchanged" to R.string.forge_present_unchanged,
        "status:applied" to R.string.forge_present_applied,
        "status:changed" to R.string.forge_present_applied,
        "status:omitted" to R.string.forge_present_omitted,
        "status:skipped_locked" to R.string.forge_present_locked,
        "status:rejected" to R.string.forge_present_unchanged,
        "status:kept_primary" to R.string.forge_present_unchanged,
        "status:skipped" to R.string.forge_present_skipped,
        "status:skipped_conflict" to R.string.forge_present_conflict,
        "status:pending_placement" to R.string.forge_present_pending,
        "status:unassigned_passthrough" to R.string.forge_present_pending,
        "status:no_editable_target" to R.string.forge_present_unchanged,
        "status:lock_violation" to R.string.forge_present_lock_conflict,
        "status:preserved" to R.string.forge_present_unchanged,
        "status:partial" to R.string.forge_present_partial,
        "status:conflict" to R.string.forge_present_conflict,
        "violation:unapproved_decision_ref" to R.string.forge_present_unapproved,
        "violation:lock_violated" to R.string.forge_present_lock_conflict,
        "violation:unexpected_blank_edit" to R.string.forge_present_blank,
        "violation:decision_violated" to R.string.forge_present_decision,
        "violation:incomplete_cross_block_edit" to R.string.forge_present_missing,
    )

    private val warnings = buildMap<String, Int> {
        fun add(res: Int, vararg codes: String) = codes.forEach { put(it, res) }
        add(R.string.forge_present_review_required, "unknown", "missing_explanation", "cli_no_answer", "forced_free_mode")
        add(R.string.forge_present_compacted, "cli_compacted")
        add(R.string.forge_present_receipt, "input_receipt_unverified")
        add(R.string.forge_present_fallback, "fallback_heading_parse")
        add(R.string.forge_present_merged, "overlapping_patches_merged", "duplicate_ref", "duplicate_blocks", "duplicate_part")
        add(R.string.forge_present_unverified, "dimension_missing_sources", "dimension_unverified_sources", "unknown_piece",
            "unknown_part", "unknown_target", "unknown_inspiration_piece", "unknown_link_block", "truncated_links_recovered")
        add(R.string.forge_present_missing, "missing_blocks", "unparseable_output", "unparseable_json",
            "missing_dependencies_array", "missing_dimensions_array", "missing_edits_array", "missing_findings_array",
            "missing_issues_array", "missing_traits_array", "truncated_json_recovered", "missing_condense_payload",
            "missing_branch_payload", "no_matched_blocks", "output_truncated", "output_incomplete", "empty_output")
        add(R.string.forge_present_pending, "has_unassigned_segments")
        add(R.string.forge_present_lock_conflict, "lock_violated", "block_lock_violation", "lock_boundary_conflict",
            "lock_missing", "lock_conflict", "lock_moved", "lock_repeated", "lock_marker_in_patch")
        add(R.string.forge_present_unchanged, "no_changes", "implicit_block_delete_rejected", "implicit_delete_rejected",
            "unlocatable_before", "ambiguous_before", "overlapping_group_skipped", "locked_part", "overlapping_part_edits",
            "incomplete_cross_block_edit")
        add(R.string.forge_present_unapproved, "unapproved_decision_ref", "unapproved_unassigned")
        add(R.string.forge_present_blank, "unexpected_blank_edit")
        add(R.string.forge_present_violates_keep, "keep_conflict")
        add(R.string.forge_present_decision, "decision_violated")
        add(R.string.forge_present_omitted, "omitted_part", "forge_invalid_task_omitted")
        add(R.string.forge_present_large, "cli_budget_error")
    }

    private val errors = buildMap<String, ForgeErrorPresentation> {
        fun add(title: Int, reason: Int, label: Int, action: String, vararg codes: String) {
            val value = ForgeErrorPresentation(title, reason, label, action)
            codes.forEach { put(it, value) }
        }
        add(R.string.forge_present_model, R.string.forge_present_model_why,
            R.string.forge_present_choose_model, "model",
            "no_model", "model_unavailable", "provider_unavailable", "siwc_phone_chat_only",
            "cli_env_unbound", "trial_model_changed", "trial_assistant_missing",
        )
        add(R.string.forge_present_auth, R.string.forge_present_auth_why,
            R.string.forge_present_choose_model, "model",
            "auth_error", "cli_auth_required", "http_401", "http_403",
        )
        add(R.string.forge_present_limited, R.string.forge_present_limited_why,
            R.string.forge_present_choose_model, "model",
            "rate_limited", "spend_limit_reached", "step_limit_reached", "http_429",
        )
        add(R.string.forge_present_stream, R.string.forge_present_stream_why,
            R.string.forge_present_retry_alt, "retryNonStream",
            "retry_non_stream",
        )
        add(R.string.forge_present_stream, R.string.forge_present_stream_why,
            R.string.forge_present_choose_model, "model",
            "stream_incompatible",
        )
        add(R.string.forge_present_range, R.string.forge_present_range_why,
            R.string.forge_present_choose_range, "range",
            "ranges_need_review", "selection_work_invalid", "forge_range_mismatch",
            "forge_range_unauthorized", "forge_invalid_range", "forge_invalid_lock", "forge_invalid_mark",
            "forge_span_mismatch", "forge_block_not_authorized", "forge_block_not_found",
            "lock_out_of_sync", "lock_delete_conflict", "all_locked", "approved_targets_locked",
            "forge_all_blocks_locked", "no_target_blocks", "patch_baseline_mismatch",
            "overlapping_patches", "source_mismatch", "invalid_patch_range", "lock_range_boundary_conflict",
        )
        add(R.string.forge_present_large, R.string.forge_present_large_why,
            R.string.forge_present_choose_range, "range",
            "input_too_large", "context_budget_exceeded",
        )
        add(R.string.forge_present_analysis, R.string.forge_present_analysis_why,
            R.string.forge_present_analyze, "analyze",
            "forge_analysis_stale", "forge_analysis_required", "analysis_missing", "diagnose_missing",
            "diagnose_write_mismatch", "forge_retest_baseline_missing", "approved_item_not_found",
            "choice_item_not_found", "forge_choice_not_found",
        )
        add(R.string.forge_present_save_conflict, R.string.forge_present_save_why,
            R.string.forge_present_compare, "conflict",
            "style_revision_conflict", "operation_conflict", "forge_revision_conflict",
            "forge_projection_changed", "trial_revision_conflict", "trial_note_mismatch",
            "trial_candidate_mismatch", "candidate_revision_conflict",
        )
        add(R.string.forge_present_restored, R.string.forge_present_restored_why,
            R.string.forge_present_reload, "reload",
            "restore_generation_changed",
        )
        add(R.string.forge_present_instance, R.string.forge_present_restored_why,
            R.string.forge_present_reload, "reload",
            "forge_instance_changed",
        )
        add(R.string.forge_present_uncertain, R.string.forge_present_uncertain_why,
            R.string.forge_present_confirm, "confirm",
            "unconfirmed_result", "batch_unconfirmed", "cli_choice_unconfirmed",
            "forge_unconfirmed_required",
        )
        add(R.string.forge_present_network, R.string.forge_present_network_why,
            R.string.forge_present_retry, "retry",
            "timeout", "network_error", "http_error", "cli_failed", "http_5xx", "process_interrupted",
        )
        add(R.string.forge_present_incomplete, R.string.forge_present_incomplete_why,
            R.string.forge_present_review, "review",
            "output_truncated", "output_incomplete", "empty_output", "input_partial", "input_zero",
            "content_filter", "forge_parse_failed", "forge_output_partial", "forge_step_has_no_style",
            "forge_step_has_no_original", "forge_analysis_not_ready", "forge_incomplete_writes",
            "forge_no_completed_writes", "forge_no_writes_to_diagnose", "no_completed_writes",
            "prose_not_extracted",
        )
        add(R.string.forge_present_stopped, R.string.forge_present_unknown_why,
            R.string.forge_present_review, "review",
            "stopped_by_user", "paused_by_user",
        )
        add(R.string.forge_present_busy, R.string.forge_present_busy_why,
            R.string.forge_present_review, "review",
            "forge_session_busy", "job_already_active", "trial_busy", "forge_step_not_ready",
            "forge_live_ended", "forge_step_superseded", "forge_step_not_retryable",
            "forge_run_not_retryable",
        )
        add(R.string.forge_present_source, R.string.forge_present_source_why,
            R.string.forge_present_reload, "reload",
            "style_not_found", "job_not_found", "source_unavailable", "forge_session_not_found",
            "forge_step_not_found", "forge_run_not_found", "forge_version_not_found",
            "forge_candidate_not_found", "forge_candidate_missing", "candidate_not_found",
            "trial_not_found", "trial_round_missing", "trial_version_missing", "trial_candidate_missing",
            "transfer_no_source_content", "write_step_not_found",
        )
        add(R.string.forge_present_primary, R.string.forge_present_primary_why,
            R.string.forge_present_review, "review",
            "primary_style_required", "forge_style_required",
        )
        add(R.string.forge_present_input, R.string.forge_present_input_why,
            R.string.forge_present_review, "review",
            "empty_source", "empty_selection", "forge_empty_draft", "forge_empty_edits",
            "forge_empty_feedback", "forge_empty_input", "forge_empty_intent", "forge_empty_name",
            "forge_empty_request", "forge_empty_selection", "forge_empty_style", "forge_empty_tasks",
            "forge_empty_transfer", "forge_insufficient_sources", "forge_missing_prose",
            "forge_prose_required", "forge_nothing_to_run", "forge_pending_decisions",
            "forge_compare_need_two", "compare_needs_two_sources", "compare_source_empty",
            "blend_needs_materials", "empty_direction", "empty_transfer_selection", "trial_empty_feedback",
            "trial_invalid_question", "custom_choice_empty", "unresolved_major_issues",
            "no_approved_items", "invalid_choice", "forge_invalid_choice", "forge_invalid_item_id",
            "forge_invalid_task_id", "forge_invalid_tasks", "forge_invalid_source", "forge_invalid_block",
            "forge_invalid_approval", "forge_duplicate_choice", "forge_invalid_projection",
            "retest_task_not_found", "invalid_material_mode",
        )
        add(R.string.forge_present_conflict, R.string.forge_present_input_why,
            R.string.forge_present_review, "review",
            "mutually_exclusive_locks", "skip_adopt_conflict",
        )
        add(R.string.forge_present_preview, R.string.forge_present_preview_why,
            R.string.forge_present_review, "review",
            "forge_preview_expired", "trial_preview_expired",
        )
        add(R.string.forge_present_unknown, R.string.forge_present_unknown_why,
            R.string.forge_present_review, "review",
            "unknown", "unknown_error", "forge_error", "trial_error",
        )
    }

    fun allowedKeys(method: String, stepKind: String, itemKind: String): Set<String> =
        allowed["$method/$stepKind/$itemKind"] ?: allowed["$method/$stepKind/*"].orEmpty()

    fun keyRes(key: String): Int? = labels[key]

    fun valueRes(key: String, value: String): Int? = values["$key:$value"]

    fun warningRes(warning: String): Int =
        warnings[warning.substringBefore(':')] ?: warnings.getValue("unknown")

    fun errorPresentation(
        code: String?,
        httpStatus: Int? = null,
        canRetryNonStream: Boolean = false,
    ): ForgeErrorPresentation {
        val key = code.orEmpty().substringBefore(':')
        val known = errors[key]
        return when {
            known != null && known.action == "confirm" -> known
            httpStatus == 401 || httpStatus == 403 || httpStatus == 429 -> errors.getValue("http_$httpStatus")
            canRetryNonStream -> errors.getValue("retry_non_stream")
            httpStatus != null && httpStatus in 500..599 -> errors.getValue("http_5xx")
            else -> known ?: errors.getValue("unknown")
        }
    }

    internal fun dictionary(context: Context, lang: String): ForgeDictionary {
        val config = Configuration(context.resources.configuration)
        config.setLocale(Locale.forLanguageTag(lang))
        val resources = context.createConfigurationContext(config).resources
        return ForgeDictionary(
            allowed = allowed.mapValues { it.value.toList() },
            labels = labels.mapValues { resources.getString(it.value) },
            values = values.mapValues { resources.getString(it.value) },
            warnings = warnings.mapValues { resources.getString(it.value) },
            errors = errors.mapValues { (_, value) ->
                ForgeErrorText(
                    title = resources.getString(value.titleRes),
                    reason = resources.getString(value.reasonRes),
                    actionLabel = resources.getString(value.actionRes),
                    action = value.action,
                )
            },
        )
    }
}
