package com.nielsync.forge.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nielsync.forge.listing.ForgeApp

private val PREVIEW_BACKGROUND_DARK = 0xFF1C1B1F.toInt()

/**
 * The single screen: extraction preview grid (icons shown BEFORE generation -
 * the extraction product is always visible), per-icon generated preview
 * dialogs, and the pack build + install flow.
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun ForgeScreen(viewModel: ForgeViewModel) {
    val state by viewModel.state.collectAsState()

    var previewIndex by remember { mutableStateOf<Int?>(null) }

    // Listing starts automatically; persisted generated icons restore with it.
    LaunchedEffect(Unit) {
        viewModel.listApps()
    }

    Scaffold(
        topBar = {
            TopAppBar(title = { Text("Alchemicon Forge") })
        },
        bottomBar = {
            ForgeActionBar(viewModel, state)
        }
    ) { padding ->
        Column(modifier = Modifier.padding(padding).fillMaxSize()) {
            when (state.phase) {
                Phase.LISTING, Phase.GENERATING, Phase.BUILDING, Phase.INSTALLING -> {
                    ProgressBlock(state)
                }
                else -> {}
            }

            if (state.apps.isEmpty() && state.phase == Phase.IDLE) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("No apps listed")
                }
            } else {
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    items(state.apps.size, key = { state.apps[it].packageName + state.apps[it].activityName }) { index ->
                        AppRow(
                            app = state.apps[index],
                            generated = state.generated[index],
                            selected = index in state.selected,
                            onToggle = { viewModel.toggle(index) },
                            onPreview = { previewIndex = index }
                        )
                        HorizontalDivider()
                    }
                }
            }
        }
    }

    previewIndex?.let { index ->
        val app = state.apps.getOrNull(index)
        val generated = state.generated[index]
        if (app != null && generated != null) {
            PreviewDialog(
                app = app,
                generated = generated,
                onDismiss = { previewIndex = null }
            )
        } else {
            previewIndex = null
        }
    }

    if (state.phase == Phase.ERROR && state.error != null) {
        AlertDialog(
            onDismissRequest = viewModel::dismissError,
            title = { Text("Error") },
            text = { Text(state.error ?: "") },
            confirmButton = {
                TextButton(onClick = viewModel::dismissError) { Text("OK") }
            }
        )
    }
}

@Composable
private fun ProgressBlock(state: ForgeState) {
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        Text(
            text = state.phaseDetail,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(top = 4.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun AppRow(
    app: ForgeApp,
    generated: GeneratedIcon?,
    selected: Boolean,
    onToggle: () -> Unit,
    onPreview: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable { onToggle() }.padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Image(
            bitmap = app.icon.asImageBitmap(),
            contentDescription = app.appName,
            modifier = Modifier.size(52.dp),
            contentScale = ContentScale.Fit
        )

        Column(modifier = Modifier.weight(1F).padding(horizontal = 10.dp)) {
            Text(app.appName, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(app.packageName, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }

        if (generated != null) {
            GeneratedThumbnail(generated, onClick = onPreview)
        }

        Checkbox(checked = selected, onCheckedChange = { onToggle() })
    }
}

@Composable
private fun GeneratedThumbnail(generated: GeneratedIcon, onClick: () -> Unit) {
    val bitmap = remember(generated) {
        generated.traced.renderPreview(112, PREVIEW_BACKGROUND_DARK, android.graphics.Color.WHITE)
    }

    Image(
        bitmap = bitmap.asImageBitmap(),
        contentDescription = "Generated preview",
        modifier = Modifier.size(52.dp).clickable { onClick() },
        contentScale = ContentScale.Fit
    )
}

@Composable
private fun PreviewDialog(app: ForgeApp, generated: GeneratedIcon, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(app.appName) },
        text = {
            PreviewPair(
                left = app.icon,
                right = generated.traced.renderPreview(
                    256,
                    PREVIEW_BACKGROUND_DARK,
                    android.graphics.Color.WHITE
                ),
                leftLabel = "Extracted",
                rightLabel = "Traced (${generated.traced.pathCount} paths)"
            )
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        }
    )
}

@Composable
private fun PreviewPair(left: Bitmap, right: Bitmap, leftLabel: String, rightLabel: String) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(modifier = Modifier.weight(1F), horizontalAlignment = Alignment.CenterHorizontally) {
            Image(bitmap = left.asImageBitmap(), contentDescription = leftLabel, modifier = Modifier.size(128.dp), contentScale = ContentScale.Fit)
            Text(leftLabel, style = MaterialTheme.typography.labelSmall)
        }
        Column(modifier = Modifier.weight(1F), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(
                modifier = Modifier.size(128.dp).background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center
            ) {
                Image(bitmap = right.asImageBitmap(), contentDescription = rightLabel, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            }
            Text(rightLabel, style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
private fun ForgeActionBar(viewModel: ForgeViewModel, state: ForgeState) {
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
        if (state.phase == Phase.DONE) {
            state.installMessage?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(bottom = 6.dp))
            }
        }

        if (state.skipped > 0) {
            Text(
                "$state.skipped app(s) skipped (see logcat AlchemiconForge)",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(bottom = 6.dp)
            )
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val busy = state.phase == Phase.LISTING || state.phase == Phase.GENERATING ||
                state.phase == Phase.BUILDING || state.phase == Phase.INSTALLING

            if (state.apps.isEmpty()) {
                Button(onClick = viewModel::listApps, enabled = !busy, modifier = Modifier.weight(1F)) {
                    Text("List apps")
                }
            } else {
                Button(onClick = viewModel::selectAll, enabled = !busy) { Text("All") }
                Button(onClick = viewModel::selectNone, enabled = !busy) { Text("None") }
                Button(onClick = viewModel::generate, enabled = !busy && state.selected.isNotEmpty(), modifier = Modifier.weight(1F)) {
                    Text("Generate (${state.selected.size})")
                }
            }
        }

        val generatedCount = state.generated.size
        if (generatedCount > 0 && state.phase != Phase.GENERATING) {
            Button(
                onClick = viewModel::buildAndInstallPack,
                enabled = state.phase == Phase.IDLE,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
            ) {
                Text("Build & install pack ($generatedCount icons)")
            }
        }
    }
}
