package me.rerere.rikkihub.ui.components.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBarDefaults
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.ui.theme.composerSurface

internal interface PagerTab {
    val icon: ImageVector
    val label: String
        @Composable get
}

// 分页切换：可横向滚动的切换按钮，选中项带图标；tabs 的顺序要和 pager 的页一一对应
@Composable
internal fun PagerTabs(
    pagerState: PagerState,
    tabs: List<PagerTab>,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(0.dp),
) {
    val scope = rememberCoroutineScope()
    // 用 targetPage 而不是 currentPage，跨多页跳转时中间的按钮不会依次闪过
    val selectedIndex = pagerState.targetPage
    ScrollablePageTabs(
        count = tabs.size,
        selectedIndex = selectedIndex,
        modifier = modifier,
        contentPadding = contentPadding,
    ) { index, tabModifier ->
        val tab = tabs[index]
        val selected = index == selectedIndex
        ChoiceButton(
            selected = selected,
            onClick = {
                if (!selected) scope.launch { pagerState.animateScrollToPage(index) }
            },
            modifier = tabModifier,
            role = Role.Tab,
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            AnimatedVisibility(
                visible = selected,
                enter = expandHorizontally(MaterialTheme.motionScheme.fastSpatialSpec()) + fadeIn(),
                exit = shrinkHorizontally(MaterialTheme.motionScheme.fastSpatialSpec()) + fadeOut(),
            ) {
                Row {
                    Icon(
                        imageVector = tab.icon,
                        contentDescription = null,
                        modifier = Modifier.size(ToggleButtonDefaults.IconSize),
                    )
                    Spacer(Modifier.width(ToggleButtonDefaults.IconSpacing))
                }
            }
            Text(
                text = tab.label,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
internal fun BottomTabs(content: @Composable RowScope.() -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .composerSurface()
            .windowInsetsPadding(NavigationBarDefaults.windowInsets)
            .selectableGroup()
            .height(IntrinsicSize.Min),
        content = content,
    )
}

@Composable
internal fun RowScope.BottomTab(
    selected: Boolean,
    onClick: () -> Unit,
    icon: @Composable () -> Unit,
    label: @Composable () -> Unit,
) {
    val face = LocalFinishes.current
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = Modifier
            .weight(1f)
            .fillMaxHeight()
            .heightIn(min = 58.dp)
            .selectable(selected, role = Role.Tab, onClick = onClick)
            .padding(horizontal = 3.dp, vertical = 5.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val highlight = if (selected) {
            Modifier.keySurface(face.action, MaterialTheme.shapes.small, pressed = false)
        } else Modifier
        Box(Modifier.size(width = 40.dp, height = 28.dp).then(highlight), contentAlignment = Alignment.Center) {
            CompositionLocalProvider(LocalContentColor provides if (selected) face.actionInk else colors.onSurfaceVariant) {
                Box(Modifier.size(20.dp)) { icon() }
            }
        }
        val style = if (selected) MaterialTheme.typography.labelMediumEmphasized else MaterialTheme.typography.labelMedium
        ProvideTextStyle(
            style.copy(
                color = if (selected) colors.onSurface else colors.onSurfaceVariant,
                textAlign = TextAlign.Center,
            ),
            label,
        )
    }
}

@Composable
internal fun PageTabs(
    labels: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    lineLimit: (String) -> Int = { 2 },
) {
    val compact = with(LocalDensity.current) { 11.dp.toSp() }
    Row(
        modifier = Modifier.fillMaxWidth().selectableGroup().height(IntrinsicSize.Min)
            .padding(horizontal = 4.dp, vertical = 3.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        labels.forEachIndexed { index, label ->
            val selected = index == selectedIndex
            ChoiceButton(
                selected = selected,
                onClick = { onSelect(index) },
                modifier = Modifier.weight(1f).fillMaxHeight(),
                role = Role.Tab,
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                shape = segmentShape(index, labels.size),
                height = 38.dp,
                contentPadding = PaddingValues(horizontal = 2.dp, vertical = 5.dp),
            ) {
                val style = if (selected) MaterialTheme.typography.labelLargeEmphasized else MaterialTheme.typography.labelLarge
                Text(
                    text = label,
                    style = style.copy(lineHeight = 1.2.em, letterSpacing = 0.sp, textAlign = TextAlign.Center),
                    autoSize = TextAutoSize.StepBased(if (compact < 11.sp) compact else 11.sp, 14.sp, .25.sp),
                    maxLines = lineLimit(label),
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
internal fun ScrollablePageTabs(
    count: Int,
    selectedIndex: Int,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    item: @Composable (index: Int, modifier: Modifier) -> Unit,
) {
    val requesters = remember(count) { List(count) { BringIntoViewRequester() } }
    LaunchedEffect(selectedIndex, requesters) {
        requesters[selectedIndex].bringIntoView()
    }
    Row(
        modifier = modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
            .padding(contentPadding).selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        requesters.forEachIndexed { index, requester ->
            item(index, Modifier.bringIntoViewRequester(requester))
        }
    }
}
