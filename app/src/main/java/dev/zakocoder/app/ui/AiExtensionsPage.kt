package dev.zakocoder.app.ui

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntOffset
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.zakocoder.app.R
import dev.zakocoder.app.Workbench
import dev.zakocoder.app.WorkbenchState

@Composable
internal fun AiExtensionsPage(workbench: Workbench, workbenchState: WorkbenchState, initialTab: Int = 0, standalone: Boolean = false, contentPadding: PaddingValues = PaddingValues(0.dp), close: () -> Unit) {
    val back = rememberWorkbenchBackMotion(onBack = close)
    val ai by workbench.ai.state.collectAsStateWithLifecycle()
    var tab by rememberSaveable(initialTab) { mutableIntStateOf(initialTab.coerceIn(0, 1)) }
    val globalSkills by workbench.ai.globalSkills.collectAsStateWithLifecycle()
    val editable = !ai.active && !ai.restoring && !workbenchState.busy
    LaunchedEffect(Unit) { workbench.ai.refreshGlobalSkills() }
    Column(Modifier.fillMaxSize().then(back.modifier).background(MaterialTheme.colorScheme.background)
        .padding(contentPadding).consumeWindowInsets(contentPadding).imePadding().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            WorkbenchIconButton(onClick = back.close, modifier = Modifier.size(48.dp)) { WorkbenchIcon(Glyph.Back, description = stringResource(R.string.ai_extensions_back)) }
            Text(stringResource(if (standalone) { if (initialTab == 0) R.string.ai_skills else R.string.mcp_title } else R.string.ai_extensions), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
        }
        if (!standalone) ExtensionTabs(
            tabs = listOf(stringResource(R.string.ai_skills), stringResource(R.string.mcp_title)),
            selectedTabIndex = tab, onTabSelected = { tab = it },
        )
        Text(stringResource(R.string.extensions_global_scope), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (!editable) Text(stringResource(R.string.extensions_readonly), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary)
        if (tab == 0) AiSkillsPanel(globalSkills.copy(active = globalSkills.active || !editable), workbench.ai,
            Modifier.weight(1f))
        else McpManagementPanel(workbench.mcp, ai.projectId, editable, Modifier.weight(1f))
    }
}

/** One quiet rail; the selected surface moves while both native button targets stay 48dp. */
@Composable
private fun ExtensionTabs(tabs: List<String>, selectedTabIndex: Int, onTabSelected: (Int) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth().height(48.dp)
        .background(MaterialTheme.colorScheme.surfaceContainerLow, RoundedCornerShape(12.dp))) {
        val segmentWidth = (maxWidth - 8.dp) / tabs.size
        val indicatorOffset by animateDpAsState(4.dp + segmentWidth * selectedTabIndex,
            animationSpec = spring(dampingRatio = 1f, stiffness = 500f), label = "extension-tab")
        Box(Modifier.offset { IntOffset(indicatorOffset.roundToPx(), 4.dp.roundToPx()) }.width(segmentWidth).height(40.dp)
            .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(8.dp)))
        Row(Modifier.fillMaxSize().padding(horizontal = 4.dp).selectableGroup()) {
            tabs.forEachIndexed { index, title ->
                val isSelected = index == selectedTabIndex
                WorkbenchTextButton(onClick = rememberWorkbenchClickFeedback { onTabSelected(index) },
                    modifier = Modifier.weight(1f).fillMaxHeight().semantics {
                        role = Role.Tab
                        selected = isSelected
                    }, shape = RoundedCornerShape(8.dp), contentPadding = PaddingValues(0.dp),
                    colors = ButtonDefaults.textButtonColors(contentColor = if (isSelected)
                        MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)) {
                    Text(title, style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}
