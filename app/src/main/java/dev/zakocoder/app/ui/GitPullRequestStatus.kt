package dev.zakocoder.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.zakocoder.app.R
import dev.zakocoder.app.git.PullRequestResult
import java.text.DateFormat
import java.util.Date

/** Scoped to the selected remote and branch. Closing or changing the sheet cancels the guest query. */
@Composable
internal fun GitPullRequestStatus(ready: Boolean, load: suspend () -> PullRequestResult, open: (String) -> Unit) {
    var generation by remember { mutableIntStateOf(0) }
    var result by remember { mutableStateOf<PullRequestResult?>(null) }
    val loading = generation > 0 && result == null
    LaunchedEffect(generation) {
        if (generation > 0) result = load()
    }
    WorkbenchTextButton(onClick = rememberWorkbenchClickFeedback { result = null; generation++ },
        enabled = ready && !loading, modifier = Modifier.fillMaxWidth()) {
        WorkbenchIcon(if (generation == 0) Glyph.Terminal else Glyph.Refresh, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(8.dp))
        Text(stringResource(if (generation == 0) R.string.git_pr_query else R.string.git_pr_refresh))
    }
    if (loading) WorkbenchLinearProgressIndicator(Modifier.fillMaxWidth())
    result?.notice?.let { Text(stringResource(it), style = MaterialTheme.typography.bodySmall) }
    result?.rows?.forEach { pr ->
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            WorkbenchTextButton(onClick = { open(pr.url) }, modifier = Modifier.fillMaxWidth()) {
                Text(pr.title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                WorkbenchIcon(Glyph.OpenWindow, Modifier.size(16.dp))
            }
            Text(stringResource(R.string.git_pr_updated, stringResource(pr.state), DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(pr.updated))),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (pr.checks.isEmpty()) Text(stringResource(R.string.git_pr_no_checks), style = MaterialTheme.typography.bodySmall)
            pr.checks.forEach { check ->
                if (check.url != null) WorkbenchTextButton(onClick = { open(check.url) }, modifier = Modifier.fillMaxWidth()) {
                    Text(check.name, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    Text(stringResource(check.status), color = MaterialTheme.colorScheme.error)
                    WorkbenchIcon(Glyph.Next, Modifier.size(16.dp))
                } else Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Text(check.name, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    Text(stringResource(check.status), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
