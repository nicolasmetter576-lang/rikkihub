package me.rerere.rikkihub.ui.pages.setting

import me.rerere.rikkihub.ui.theme.LocalFinishes
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Link01
import me.rerere.rikkihub.BuildConfig
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.datastore.DisplaySetting
import me.rerere.rikkihub.data.update.AppUpdateChecker
import me.rerere.rikkihub.data.update.UpdateCheckStatus
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.CardGroup
import me.rerere.rikkihub.ui.components.ui.SearchableText
import me.rerere.rikkihub.ui.components.ui.rememberSettingSearchListState
import me.rerere.rikkihub.ui.components.ui.switchItem
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.utils.openUrl
import me.rerere.rikkihub.utils.plus
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject

private enum class Notice(
    val path: String,
    @StringRes val title: Int,
) {
    Project("/notices/project.txt", R.string.about_project_license),
    Paddle("/notices/paddleocr.txt", R.string.about_license_paddleocr_name),
    Onnx("/notices/onnxruntime.txt", R.string.about_license_onnxruntime_name),
    Android("/notices/android.txt", R.string.about_license_android),
    Web("/static/web-licenses.md", R.string.about_license_web),
    Assets("/notices/assets.txt", R.string.about_license_assets),
    Ports("/notices/ports.txt", R.string.about_license_ports),
    Terms("/notices/terms.txt", R.string.about_license_terms),
}

@Composable
fun SettingAboutPage(vm: SettingVM = koinViewModel()) {
    val context = LocalContext.current
    val upstream = stringResource(R.string.about_upstream_name)
    val list = rememberSettingSearchListState(Screen.SettingAbout)
    val settings by vm.settings.collectAsStateWithLifecycle()
    var displaySetting by remember(settings) { mutableStateOf(settings.displaySetting) }
    fun updateDisplaySetting(next: DisplaySetting) {
        val previous = displaySetting
        displaySetting = next
        vm.updateDisplaySettings(previous, next)
    }
    val updateChecker = koinInject<AppUpdateChecker>()
    val updateStatus by updateChecker.status.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var selected by rememberSaveable { mutableStateOf<Notice?>(null) }
    val search = me.rerere.rikkihub.ui.context.LocalNavController.current.settingSearch
    androidx.compose.runtime.LaunchedEffect(search) {
        if (search?.screen == Screen.SettingAbout) selected = null
    }
    val notice = selected
    val close = { selected = null }
    BackHandler(enabled = notice != null, onBack = close)
    Scaffold(
        topBar = {
            AppTopBar(
                title = {
                    Text(stringResource(notice?.title ?: R.string.setting_page_about))
                },
                navigationIcon = { BackButton(onClick = if (notice == null) null else close) },
            )
        },
        containerColor = LocalFinishes.current.linen,
    ) { padding ->
        if (notice != null) {
            val missing = stringResource(R.string.about_license_unavailable)
            val body by produceState<String?>(null, notice, missing) {
                value = withContext(Dispatchers.IO) {
                    Notice::class.java.getResourceAsStream(notice.path)?.bufferedReader()?.use { it.readText() } ?: missing
                }
            }
            var query by rememberSaveable(notice) { mutableStateOf("") }
            Column(
                modifier = Modifier.fillMaxSize().padding(padding).imePadding().padding(horizontal = AppSpacing.md),
                verticalArrangement = Arrangement.spacedBy(AppSpacing.sm),
            ) {
                SearchableText(body, query, { query = it }, tagPrefix = "about_license")
            }
            return@Scaffold
        }
        LazyColumn(
            state = list,
            modifier = Modifier.fillMaxSize(),
            contentPadding = padding + PaddingValues(AppSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(AppSpacing.sm),
        ) {
            item {
                CardGroup {
                    item(
                        supportingContent = { Text("${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})") },
                        searchKey = R.string.about_app_version,
                    ) {
                        Text(stringResource(R.string.about_app_version))
                    }
                    item(
                        onClick = when (val status = updateStatus) {
                            UpdateCheckStatus.Checking -> null
                            is UpdateCheckStatus.Available -> ({ context.openUrl(status.release.url) })
                            else -> ({ scope.launch { updateChecker.checkNow() } })
                        },
                        supportingContent = {
                            when (val status = updateStatus) {
                                UpdateCheckStatus.Idle -> Text(stringResource(R.string.about_check_update_desc))
                                UpdateCheckStatus.Checking -> Text(stringResource(R.string.about_check_update_checking))
                                is UpdateCheckStatus.UpToDate -> Text(stringResource(R.string.about_check_update_latest))
                                is UpdateCheckStatus.Available -> Text(
                                    text = stringResource(
                                        R.string.about_check_update_available,
                                        status.release.displayVersion,
                                    ),
                                    color = MaterialTheme.colorScheme.primary,
                                )
                                UpdateCheckStatus.Failed -> Text(
                                    text = stringResource(R.string.about_check_update_failed),
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        },
                        trailingContent = when (updateStatus) {
                            UpdateCheckStatus.Checking -> {
                                { CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp) }
                            }
                            is UpdateCheckStatus.Available -> {
                                { Icon(HugeIcons.Link01, null) }
                            }
                            else -> null
                        },
                        searchKey = R.string.about_check_update,
                    ) {
                        Text(stringResource(R.string.about_check_update))
                    }
                    switchItem(
                        headlineContent = { Text(stringResource(R.string.about_auto_check_update)) },
                        supportingContent = { Text(stringResource(R.string.about_auto_check_update_desc)) },
                        checked = displaySetting.autoCheckUpdate,
                        onCheckedChange = {
                            updateDisplaySetting(displaySetting.copy(autoCheckUpdate = it))
                        },
                        searchKey = R.string.about_auto_check_update,
                    )
                    item(
                        onClick = { context.openUrl("https://github.com/nicolasmetter576-lang/rikkihub") },
                        supportingContent = { Text("nicolasmetter576-lang/rikkihub") },
                        trailingContent = { Icon(HugeIcons.Link01, null) },
                    ) {
                        Text(stringResource(R.string.about_project_source))
                    }
                }
            }
            item {
                CardGroup(title = { Text(stringResource(R.string.about_open_source_licenses)) }) {
                    item(
                        onClick = { context.openUrl("https://github.com/rikkahub/rikkahub") },
                        supportingContent = { Text(stringResource(R.string.about_license_upstream_desc, upstream)) },
                        trailingContent = { Icon(HugeIcons.Link01, null) },
                        searchKey = R.string.about_open_source_licenses,
                    ) {
                        Text(upstream, Modifier.testTag("about_license_rikkahub"))
                    }
                    item(
                        onClick = { selected = Notice.Project },
                        supportingContent = { Text("GNU Affero General Public License v3.0") },
                    ) {
                        Text(stringResource(Notice.Project.title))
                    }
                    item(
                        onClick = { selected = Notice.Paddle },
                        supportingContent = {
                            Text(
                                text = stringResource(R.string.about_license_paddleocr_desc),
                                modifier = Modifier.testTag("about_license_paddleocr"),
                            )
                        },
                    ) {
                        Text(stringResource(Notice.Paddle.title))
                    }
                    item(
                        onClick = { selected = Notice.Onnx },
                        supportingContent = {
                            Text(
                                text = stringResource(R.string.about_license_onnxruntime_desc),
                                modifier = Modifier.testTag("about_license_onnxruntime"),
                            )
                        },
                    ) {
                        Text(stringResource(Notice.Onnx.title))
                    }
                }
            }
            item {
                CardGroup(title = { Text(stringResource(R.string.about_third_party_notices)) }) {
                    item(
                        onClick = { selected = Notice.Ports },
                        supportingContent = { Text("SillyTavern · highlight.js · Syncthing") },
                    ) {
                        Text(stringResource(Notice.Ports.title))
                    }
                    item(
                        onClick = { selected = Notice.Assets },
                        supportingContent = { Text("MuPDF · PRoot · libsimple · JetBrains Mono") },
                    ) {
                        Text(stringResource(Notice.Assets.title))
                    }
                    item(
                        onClick = { selected = Notice.Android },
                        supportingContent = { Text("AndroidX · Kotlin · Termux · Material Color Utilities") },
                    ) {
                        Text(stringResource(Notice.Android.title))
                    }
                    item(
                        onClick = { selected = Notice.Web },
                        supportingContent = { Text("React · KaTeX · Mermaid") },
                    ) {
                        Text(stringResource(Notice.Web.title))
                    }
                    item(
                        onClick = { selected = Notice.Terms },
                        supportingContent = { Text("Apache · GPL · LGPL · MPL") },
                    ) {
                        Text(stringResource(Notice.Terms.title))
                    }
                }
            }
        }
    }
}
