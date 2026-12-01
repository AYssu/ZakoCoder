package dev.zakocoder.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.zakocoder.app.R
import dev.zakocoder.app.ai.AiProfile
import dev.zakocoder.app.ai.AiThinking

@Composable
internal fun composerModelSummary(profile: AiProfile?): String? {
    val thinking = when {
        profile?.parameters?.thinking == AiThinking.Disabled -> stringResource(R.string.ai_composer_thinking_disabled)
        profile?.parameters?.reasoningEffort != null -> stringResource(R.string.ai_composer_thinking_effort, stringResource(profile.parameters.reasoningEffort.labelResource()))
        profile?.parameters?.thinking == AiThinking.Enabled -> stringResource(R.string.ai_composer_thinking_enabled)
        else -> stringResource(R.string.ai_composer_thinking_default)
    }
    val window = profile?.context?.contextWindowTokens?.toLong()?.let(::tokenWindowLabel)
    return window?.let { stringResource(R.string.ai_composer_model_state, thinking, it) }
}

/** Keep the model readable; secondary settings live in the model picker. */
@Composable
internal fun AiComposerModelButton(profile: AiProfile?, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val description = stringResource(R.string.ai_switch_model)
    val model = profile?.model ?: stringResource(R.string.ai_choose_model)
    val summary = composerModelSummary(profile)
    val color = if (LocalWorkbenchDark.current) Color(0xFF9AA5B1) else MaterialTheme.colorScheme.onSurfaceVariant
    Box(modifier.heightIn(min = 48.dp), contentAlignment = Alignment.CenterStart) {
        Row(Modifier.heightIn(min = 48.dp).widthIn(min = 48.dp).clip(CircleShape)
            .clickable(onClick = onClick).semantics(mergeDescendants = true) {
                contentDescription = description
                stateDescription = listOfNotNull(model, summary).joinToString(" · ")
                role = Role.Button
            }.padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(model, Modifier.weight(1f, fill = false), maxLines = 1, softWrap = false,
                overflow = TextOverflow.Ellipsis, fontSize = 11.sp, lineHeight = 16.sp,
                fontWeight = FontWeight.Medium, color = color)
            WorkbenchIcon(Glyph.ChevronDown, Modifier.size(16.dp), tint = color)
        }
    }
}
