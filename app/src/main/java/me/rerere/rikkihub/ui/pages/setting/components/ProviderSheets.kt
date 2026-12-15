package me.rerere.rikkihub.ui.pages.setting.components

import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import me.rerere.rikkihub.ui.components.ui.CardGroupCorner
import me.rerere.rikkihub.ui.components.ui.CardGroupDivider
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastForEachIndexed
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.ui.components.ui.AutoAIIcon
import me.rerere.rikkihub.ui.theme.compactSheetTitle
import me.rerere.rikkihub.ui.theme.formLabel

// 新建服务商时先选类型的面板
@Composable
internal fun <T> ProviderTypeSheet(
    title: String,
    types: List<T>,
    typeName: @Composable (T) -> String,
    onSelect: (T) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp)
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.compactSheetTitle,
                modifier = Modifier.padding(bottom = 4.dp)
            )
            Column(
                modifier = Modifier
                    .clip(RoundedCornerShape(CardGroupCorner))
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            ) {
                types.fastForEachIndexed { index, type ->
                    val name = typeName(type)
                    if (index > 0) CardGroupDivider()
                    Surface(
                        onClick = { onSelect(type) },
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            AutoAIIcon(
                                name = name,
                                modifier = Modifier.size(32.dp)
                            )
                            Text(
                                text = name,
                                style = MaterialTheme.typography.formLabel,
                                modifier = Modifier.weight(1f),
                            )
                            Icon(HugeIcons.ArrowRight01, contentDescription = null)
                        }
                    }
                }
            }
        }
    }
}
