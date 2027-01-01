package com.ogh.shared.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ogh.shared.domain.LocalRecordingItem
import com.ogh.shared.ui.theme.OghColors

/** Platform-neutral UI state for browsing locally saved MP4 recordings. */
data class RecordingsUiState(
    val items: List<LocalRecordingItem> = emptyList(),
    val isLoading: Boolean = false,
    val folderLabel: String = "Movies/Ogh",
    val errorMessage: String? = null,
    val noteMessage: String? = null,
    val needsStoragePermission: Boolean = false,
)

/** Local archive screen showing playable MP4 files in the active storage location. */
@Composable
fun RecordingsScreen(
    state: RecordingsUiState,
    onRefresh: () -> Unit,
    onPlay: (LocalRecordingItem) -> Unit,
    onDelete: (LocalRecordingItem) -> Unit,
    onRequestPermission: () -> Unit,
    onBack: () -> Unit,
) {
    var deleteTarget by remember { mutableStateOf<LocalRecordingItem?>(null) }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "←",
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier
                            .size(48.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(onClick = onBack)
                            .wrapContentSize(Alignment.Center),
                    )
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text(
                            text = "Recordings",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = state.folderLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = OghColors.OnSurfaceMuted,
                        )
                    }
                }
                IconButton(
                    onClick = onRefresh,
                    modifier = Modifier
                        .size(48.dp)
                        .semantics { contentDescription = "Refresh recordings" },
                ) {
                    OghIconImage(OghIcon.REFRESH, tint = MaterialTheme.colorScheme.onSurface)
                }
            }
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp),
        ) {
            if (state.noteMessage != null) {
                Text(
                    text = state.noteMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = OghColors.OnSurfaceMuted,
                    modifier = Modifier.padding(bottom = 10.dp),
                )
            }
            if (state.errorMessage != null) {
                Text(
                    text = state.errorMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = OghColors.Error,
                    modifier = Modifier.padding(bottom = 10.dp),
                )
            }

            when {
                state.isLoading -> Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(color = OghColors.Violet)
                }
                state.needsStoragePermission -> Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(32.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            text = "Storage permission is needed to browse Movies/Ogh on this Android version.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = OghColors.OnSurfaceMuted,
                        )
                        OutlinedButton(
                            onClick = onRequestPermission,
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text("Allow Storage")
                        }
                    }
                }
                state.items.isEmpty() -> Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(32.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "No recordings found",
                            style = MaterialTheme.typography.titleMedium,
                            color = OghColors.OnSurfaceMuted,
                        )
                        Text(
                            text = "Recordings saved to ${state.folderLabel} appear here.",
                            style = MaterialTheme.typography.bodySmall,
                            color = OghColors.OnSurfaceMuted,
                        )
                    }
                }
                else -> LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(state.items, key = LocalRecordingItem::id) { item ->
                        RecordingRow(
                            item = item,
                            onPlay = { onPlay(item) },
                            onDelete = { deleteTarget = item },
                        )
                    }
                    item { Spacer(Modifier.height(24.dp)) }
                }
            }
        }
    }

    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("Delete recording?") },
            text = { Text("Removes \"${target.displayName}\" from local storage.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        deleteTarget = null
                        onDelete(target)
                    },
                ) {
                    Text("Delete", color = OghColors.Error)
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) { Text("Cancel") }
            },
            containerColor = OghColors.SurfaceContainerHigh,
        )
    }
}

@Composable
private fun RecordingRow(
    item: LocalRecordingItem,
    onPlay: () -> Unit,
    onDelete: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(8.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 64.dp)
                .clickable(onClick = onPlay)
                .padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.displayName,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = item.formattedSize,
                    style = MaterialTheme.typography.bodySmall,
                    color = OghColors.OnSurfaceMuted,
                )
            }
            IconButton(
                onClick = onPlay,
                modifier = Modifier
                    .size(48.dp)
                    .semantics { contentDescription = "Play ${item.displayName}" },
            ) {
                OghIconImage(OghIcon.PLAY, tint = OghColors.VioletLight, size = 18.dp)
            }
            HorizontalDivider(modifier = Modifier.width(0.dp))
            IconButton(
                onClick = onDelete,
                modifier = Modifier
                    .size(48.dp)
                    .semantics { contentDescription = "Delete ${item.displayName}" },
            ) {
                OghIconImage(OghIcon.DELETE, tint = OghColors.Error, size = 18.dp)
            }
        }
    }
}
