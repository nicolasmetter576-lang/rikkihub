package me.rerere.rikkihub.ui.pages.setting

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import me.rerere.rikkihub.BuildConfig
import me.rerere.rikkihub.R
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.CardGroup
import me.rerere.rikkihub.ui.components.ui.rememberSettingSearchListState
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.AppTopBarHeight
import me.rerere.rikkihub.ui.theme.CustomColors
import me.rerere.rikkihub.utils.plus

@Composable
fun SettingAboutPage() {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.setting_page_about)) },
                navigationIcon = { BackButton() },
                colors = CustomColors.topBarColors,
                expandedHeight = AppTopBarHeight,
            )
        },
        containerColor = CustomColors.topBarColors.containerColor,
    ) { padding ->
        LazyColumn(
            state = rememberSettingSearchListState(),
            modifier = Modifier.fillMaxSize(),
            contentPadding = padding + PaddingValues(AppSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(AppSpacing.sm),
        ) {
            item {
                CardGroup {
                    item(
                        supportingContent = {
                            Text("${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                        },
                        searchKey = R.string.about_app_version,
                    ) {
                        Text(stringResource(R.string.about_app_version))
                    }
                }
            }
            item {
                CardGroup(title = { Text(stringResource(R.string.about_open_source_licenses)) }) {
                    item(
                        supportingContent = {
                            Text(
                                text = stringResource(R.string.about_license_paddleocr_desc),
                                modifier = Modifier.testTag("about_license_paddleocr"),
                            )
                        },
                        searchKey = R.string.about_open_source_licenses,
                    ) {
                        Text("PaddleOCR (PP-OCRv6)")
                    }
                    item(
                        supportingContent = {
                            Text(
                                text = stringResource(R.string.about_license_onnxruntime_desc),
                                modifier = Modifier.testTag("about_license_onnxruntime"),
                            )
                        },
                    ) {
                        Text("ONNX Runtime")
                    }
                }
            }
        }
    }
}
