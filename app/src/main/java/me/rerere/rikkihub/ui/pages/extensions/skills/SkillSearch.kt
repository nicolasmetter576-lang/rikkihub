package me.rerere.rikkihub.ui.pages.extensions.skills

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.files.SkillManager
import me.rerere.rikkihub.data.files.SkillMetadata

internal const val SKILL_SEARCH_QUERY_MAX_CHARS = 256

@Composable
internal fun skillTitle(skill: SkillMetadata): String =
    if (skill.isBuiltin && skill.name == SkillManager.CONFIGURATION) stringResource(R.string.creator_skill_title)
    else skill.displayName

@Composable
internal fun skillDescription(skill: SkillMetadata): String =
    if (skill.isBuiltin && skill.name == SkillManager.CONFIGURATION) stringResource(R.string.creator_skill_hint)
    else skill.description

/** Only metadata is searched; filtering never changes the source catalogue or reads skill files. */
internal fun filterSkills(
    skills: List<SkillMetadata>,
    query: String,
    configurationLabel: String = "",
): List<SkillMetadata> {
    val term = query.trim()
    if (term.isEmpty()) return skills
    return skills.filter {
        it.displayName.contains(term, ignoreCase = true) || it.description.contains(term, ignoreCase = true) ||
            (it.isBuiltin && it.name == SkillManager.CONFIGURATION && configurationLabel.contains(term, ignoreCase = true))
    }
}
