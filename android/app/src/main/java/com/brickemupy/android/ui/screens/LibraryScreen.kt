package com.brickemupy.android.ui.screens

import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.FileOpen
import androidx.compose.material.icons.rounded.FolderShared
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.brickemupy.android.model.BrickGameEntry
import com.brickemupy.android.model.GameCategory
import com.brickemupy.android.ui.EmulatorUiState
import com.brickemupy.android.ui.EmulatorViewModel

private data class TamaModelFamily(
    val groupId: String,
    val title: String,
    val core: String,
    val releaseOrder: Int,
    val releaseYear: String,
    val entries: List<BrickGameEntry>
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LibraryScreen(
    uiState: EmulatorUiState,
    viewModel: EmulatorViewModel,
    onOpenDocumentPicker: () -> Unit,
    onOpenFolderPicker: () -> Unit,
    onPickRomForGame: (BrickGameEntry, Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    var query by remember { mutableStateOf("") }
    var selectedCategory by remember { mutableStateOf(GameCategory.ALL) }
    var onlyPlayable by remember { mutableStateOf(false) }
    var newSessionDialogFamily by remember { mutableStateOf<TamaModelFamily?>(null) }

    // Tamagotchi & Digimon are expanded by default; all other categories start collapsed!
    val expandedGroups = remember {
        mutableStateMapOf(
            GameCategory.TAMAGOTCHI to true,
            GameCategory.DIGIMON to true,
            GameCategory.VIRTUAL_PETS to false,
            GameCategory.BRICK_GAMES to false,
            GameCategory.LCD_GAMES to false,
            GameCategory.IMPORTED to false
        )
    }

    // Per-model Tamagotchi dropdown expand states
    val expandedTamaModels = remember { mutableStateMapOf<String, Boolean>() }

    val filteredGames = remember(uiState.catalog, query, selectedCategory, onlyPlayable) {
        val q = query.trim().lowercase()
        uiState.catalog.filter { g ->
            val catOk = selectedCategory == GameCategory.ALL || g.category == selectedCategory
            val playableOk = !onlyPlayable || g.isPlayable
            val queryOk = q.isEmpty() ||
                g.displayName.lowercase().contains(q) ||
                g.modelGroupTitle.lowercase().contains(q) ||
                (g.variantLabel?.lowercase()?.contains(q) == true) ||
                g.core.lowercase().contains(q) ||
                g.fileName.lowercase().contains(q) ||
                g.releaseYear.lowercase().contains(q)
            catOk && playableOk && queryOk
        }
    }

    fun groupTamaFamilies(entries: List<BrickGameEntry>): List<TamaModelFamily> {
        val map = LinkedHashMap<String, MutableList<BrickGameEntry>>()
        for (e in entries) {
            map.getOrPut(e.modelGroupId) { mutableListOf() }.add(e)
        }
        return map.entries.map { (gid, list) ->
            val first = list.first()
            TamaModelFamily(
                groupId = gid,
                title = first.modelGroupTitle,
                core = first.core,
                releaseOrder = list.minOf { it.releaseOrder },
                releaseYear = first.releaseYear,
                entries = list
            )
        }.sortedBy { it.releaseOrder }
    }

    val groupedCategories = remember(filteredGames) {
        val orderedCats = listOf(
            GameCategory.TAMAGOTCHI,
            GameCategory.DIGIMON,
            GameCategory.VIRTUAL_PETS,
            GameCategory.BRICK_GAMES,
            GameCategory.LCD_GAMES,
            GameCategory.IMPORTED
        )
        orderedCats.mapNotNull { cat ->
            val list = filteredGames.filter { it.category == cat }
            if (list.isNotEmpty()) cat to list else null
        }
    }

    val useGroupedSections = selectedCategory == GameCategory.ALL && query.isBlank()
    val playableCount = remember(uiState.catalog) { uiState.catalog.count { it.isPlayable } }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Column {
                Text(
                    text = "Handheld Library",
                    style = MaterialTheme.typography.headlineMedium
                )
                Text(
                    text = "$playableCount ready to play • ${uiState.catalog.size} total entries",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // System Files Selector (Android SAF) Expressive Card
        item {
            Card(
                shape = MaterialTheme.shapes.extraLarge,
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                )
            ) {
                Column(modifier = Modifier.padding(18.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Rounded.FolderShared,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "System Files & ROM Access",
                                style = MaterialTheme.typography.titleMedium
                            )
                            Text(
                                text = "Import .brick configs, .svg faceplates, or link a device folder with your ROMs (.bin / .srom).",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    Spacer(Modifier.height(14.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Button(
                            onClick = onOpenDocumentPicker,
                            modifier = Modifier.weight(1f),
                            shape = MaterialTheme.shapes.large
                        ) {
                            Icon(Icons.Rounded.FileOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Open File", maxLines = 1)
                        }
                        FilledTonalButton(
                            onClick = onOpenFolderPicker,
                            modifier = Modifier.weight(1f),
                            shape = MaterialTheme.shapes.large
                        ) {
                            Icon(Icons.Rounded.CreateNewFolder, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Link Folder", maxLines = 1)
                        }
                    }

                    uiState.prefs.systemFolderUri?.let { uriStr ->
                        val friendlyFolder = remember(uriStr) {
                            runCatching {
                                Uri.parse(uriStr).lastPathSegment?.substringAfter(':') ?: uriStr
                            }.getOrDefault(uriStr)
                        }
                        Spacer(Modifier.height(10.dp))
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f)
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "Linked: $friendlyFolder",
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                IconButton(
                                    onClick = { viewModel.clearSystemFolder() },
                                    modifier = Modifier.size(32.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.LinkOff,
                                        contentDescription = "Unlink folder",
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Search Bar
        item {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.extraLarge,
                singleLine = true,
                placeholder = { Text("Search Tamagotchi, editions, Digimon, or MCU cores…") },
                leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                trailingIcon = {
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { query = "" }) {
                            Icon(Icons.Rounded.Close, contentDescription = "Clear search")
                        }
                    }
                }
            )
        }

        // Expressive Filter Chips
        item {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    FilterChip(
                        selected = onlyPlayable,
                        onClick = { onlyPlayable = !onlyPlayable },
                        label = { Text("Ready Only") },
                        leadingIcon = if (onlyPlayable) {
                            { Icon(Icons.Rounded.CheckCircle, contentDescription = null, modifier = Modifier.size(16.dp)) }
                        } else null
                    )
                }
                items(GameCategory.entries) { cat ->
                    FilterChip(
                        selected = selectedCategory == cat,
                        onClick = { selectedCategory = cat },
                        label = { Text(cat.displayName) }
                    )
                }
            }
        }

        if (useGroupedSections) {
            groupedCategories.forEach { (category, gamesInGroup) ->
                val isExpanded = expandedGroups[category] ?: false
                val readyInGroup = gamesInGroup.count { it.isPlayable }
                val tamaFamilies = if (category == GameCategory.TAMAGOTCHI) groupTamaFamilies(gamesInGroup) else emptyList()
                val subtitle = when (category) {
                    GameCategory.TAMAGOTCHI -> "Ordered by release • ${tamaFamilies.size} models • $readyInGroup ready"
                    GameCategory.DIGIMON -> "Ordered by release • $readyInGroup/${gamesInGroup.size} ready"
                    else -> "$readyInGroup/${gamesInGroup.size} ready • Tap to ${if (isExpanded) "collapse" else "expand"}"
                }

                item(key = "hdr_${category.name}") {
                    LibraryGroupHeader(
                        title = category.displayName,
                        subtitle = subtitle,
                        expanded = isExpanded,
                        highlighted = category == GameCategory.TAMAGOTCHI || category == GameCategory.DIGIMON,
                        onClick = { expandedGroups[category] = !isExpanded }
                    )
                }

                if (isExpanded) {
                    if (category == GameCategory.TAMAGOTCHI) {
                        items(tamaFamilies, key = { "tama_fam_${it.groupId}" }) { family ->
                            val activeInFamily = family.entries.any { uiState.activeGame?.id == it.id && !uiState.isStopped }
                            val isModelExpanded = expandedTamaModels[family.groupId] ?: activeInFamily
                            TamagotchiModelDropdownCard(
                                family = family,
                                activeGameId = if (uiState.isStopped) null else uiState.activeGame?.id,
                                expanded = isModelExpanded,
                                onToggleExpand = { expandedTamaModels[family.groupId] = !isModelExpanded },
                                onPlay = { viewModel.loadGame(it) },
                                onAttachRom = { onPickRomForGame(it, false) },
                                onStartNewTama = {
                                    val builtins = family.entries.filter { !it.isCustomSession }
                                    if (builtins.size <= 1) {
                                        viewModel.startNewTamaSession(builtins.firstOrNull() ?: family.entries.first())
                                    } else {
                                        newSessionDialogFamily = family
                                    }
                                },
                                onDeleteSession = { viewModel.deleteCustomTamaSession(it) }
                            )
                        }
                    } else {
                        items(gamesInGroup, key = { it.id + "_" + it.fileName }) { game ->
                            val isActive = uiState.activeGame?.id == game.id && !uiState.isStopped
                            GameLibraryCard(
                                game = game,
                                isActive = isActive,
                                onPlay = { viewModel.loadGame(game) },
                                onAttachRom = { onPickRomForGame(game, false) }
                            )
                        }
                    }
                }
            }
        } else if (selectedCategory == GameCategory.TAMAGOTCHI && query.isBlank()) {
            val tamaFamilies = groupTamaFamilies(filteredGames)
            items(tamaFamilies, key = { "tama_fam_only_${it.groupId}" }) { family ->
                val activeInFamily = family.entries.any { uiState.activeGame?.id == it.id && !uiState.isStopped }
                val isModelExpanded = expandedTamaModels[family.groupId] ?: activeInFamily
                TamagotchiModelDropdownCard(
                    family = family,
                    activeGameId = if (uiState.isStopped) null else uiState.activeGame?.id,
                    expanded = isModelExpanded,
                    onToggleExpand = { expandedTamaModels[family.groupId] = !isModelExpanded },
                    onPlay = { viewModel.loadGame(it) },
                    onAttachRom = { onPickRomForGame(it, false) },
                    onStartNewTama = {
                        val builtins = family.entries.filter { !it.isCustomSession }
                        if (builtins.size <= 1) {
                            viewModel.startNewTamaSession(builtins.firstOrNull() ?: family.entries.first())
                        } else {
                            newSessionDialogFamily = family
                        }
                    },
                    onDeleteSession = { viewModel.deleteCustomTamaSession(it) }
                )
            }
        } else {
            // Flat search or category-filtered view
            items(filteredGames, key = { it.id + "_" + it.fileName }) { game ->
                val isActive = uiState.activeGame?.id == game.id && !uiState.isStopped
                GameLibraryCard(
                    game = game,
                    isActive = isActive,
                    onPlay = { viewModel.loadGame(game) },
                    onAttachRom = { onPickRomForGame(game, false) }
                )
            }
        }

        item { Spacer(Modifier.height(16.dp)) }
    }

    // "+ Start New Tama" multi-session creation dialog (choose edition/variant + optional session name)
    newSessionDialogFamily?.let { family ->
        val builtins = remember(family) { family.entries.filter { !it.isCustomSession } }
        var selectedBase by remember(family) {
            mutableStateOf(builtins.firstOrNull { it.isPlayable } ?: builtins.firstOrNull() ?: family.entries.first())
        }
        var customName by remember(family) { mutableStateOf("") }

        AlertDialog(
            onDismissRequest = { newSessionDialogFamily = null },
            title = { Text("Start New ${family.title}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "Create an independent co-current session with its own save, shell, and LCD colors.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text("Edition / Language", style = MaterialTheme.typography.labelLarge)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        builtins.forEach { variant ->
                            FilterChip(
                                selected = selectedBase.id == variant.id,
                                onClick = { selectedBase = variant },
                                label = { Text(variant.variantLabel ?: variant.displayName, maxLines = 1) }
                            )
                        }
                    }
                    OutlinedTextField(
                        value = customName,
                        onValueChange = { customName = it },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("Session Name (optional)") },
                        placeholder = { Text("e.g. ${selectedBase.variantLabel ?: "Tama"} #2") }
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.startNewTamaSession(selectedBase, customName.ifBlank { null })
                        expandedTamaModels[family.groupId] = true
                        newSessionDialogFamily = null
                    }
                ) {
                    Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Start New Tama")
                }
            },
            dismissButton = {
                TextButton(onClick = { newSessionDialogFamily = null }) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
private fun TamagotchiModelDropdownCard(
    family: TamaModelFamily,
    activeGameId: String?,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onPlay: (BrickGameEntry) -> Unit,
    onAttachRom: (BrickGameEntry) -> Unit,
    onStartNewTama: () -> Unit,
    onDeleteSession: (String) -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val hasActive = family.entries.any { it.id == activeGameId }
    val readyCount = family.entries.count { it.isPlayable }
    val customCount = family.entries.count { it.isCustomSession }
    val editionCount = family.entries.size - customCount

    ElevatedCard(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.elevatedCardColors(
            containerColor = if (hasActive) cs.secondaryContainer.copy(alpha = 0.55f) else cs.surfaceContainerLow
        )
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            // Dropdown Header Row
            Surface(
                onClick = onToggleExpand,
                color = androidx.compose.ui.graphics.Color.Transparent,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = family.title,
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                            if (hasActive) {
                                Surface(
                                    shape = RoundedCornerShape(50),
                                    color = cs.primary
                                ) {
                                    Text(
                                        text = "PLAYING",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = cs.onPrimary,
                                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                    )
                                }
                            }
                        }

                        Spacer(Modifier.height(6.dp))

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            if (family.releaseYear.isNotBlank()) {
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = cs.secondaryContainer
                                ) {
                                    Text(
                                        text = family.releaseYear,
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                        color = cs.onSecondaryContainer,
                                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                                    )
                                }
                            }
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = cs.surfaceContainerHighest
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Memory,
                                        contentDescription = null,
                                        modifier = Modifier.size(12.dp),
                                        tint = cs.primary
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text(text = family.core, style = MaterialTheme.typography.labelSmall)
                                }
                            }
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = if (readyCount > 0) {
                                    cs.primaryContainer.copy(alpha = 0.72f)
                                } else {
                                    cs.tertiaryContainer.copy(alpha = 0.72f)
                                }
                            ) {
                                val summaryText = buildString {
                                    if (readyCount > 0) append("$readyCount ready") else append("Needs ROM")
                                    if (editionCount > 1) append(" • $editionCount editions")
                                    if (customCount > 0) append(" • +$customCount Tama")
                                }
                                Text(
                                    text = summaryText,
                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                    color = if (readyCount > 0) cs.onPrimaryContainer else cs.onTertiaryContainer,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                                )
                            }
                        }
                    }

                    Icon(
                        imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = if (expanded) "Collapse ${family.title}" else "Expand ${family.title}",
                        tint = cs.onSurfaceVariant
                    )
                }
            }

            // Expanded Dropdown: Variants, Languages, Co-Current Sessions + "Start New Tama" Button
            if (expanded) {
                HorizontalDivider(modifier = Modifier.padding(horizontal = 14.dp))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    family.entries.forEach { variant ->
                        val isVariantActive = variant.id == activeGameId
                        Surface(
                            onClick = { if (variant.isPlayable) onPlay(variant) else onAttachRom(variant) },
                            shape = MaterialTheme.shapes.medium,
                            color = if (isVariantActive) {
                                cs.primaryContainer.copy(alpha = 0.72f)
                            } else {
                                cs.surfaceContainerHigh.copy(alpha = 0.78f)
                            },
                            border = if (isVariantActive) BorderStroke(1.5.dp, cs.primary) else null,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Text(
                                            text = variant.variantLabel ?: variant.displayName,
                                            style = MaterialTheme.typography.titleSmall.copy(
                                                fontWeight = if (isVariantActive) FontWeight.Bold else FontWeight.Medium
                                            ),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false)
                                        )
                                        if (variant.isCustomSession) {
                                            Surface(
                                                shape = RoundedCornerShape(50),
                                                color = cs.tertiaryContainer
                                            ) {
                                                Text(
                                                    text = "Session",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = cs.onTertiaryContainer,
                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                                                )
                                            }
                                        }
                                    }
                                    Text(
                                        text = when {
                                            isVariantActive -> "Playing now"
                                            variant.isPlayable -> "Ready • Save isolated"
                                            else -> "Needs ROM file (.bin)"
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (variant.isPlayable) cs.primary else cs.onSurfaceVariant
                                    )
                                }

                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    if (variant.isCustomSession) {
                                        IconButton(
                                            onClick = { onDeleteSession(variant.id) },
                                            modifier = Modifier.size(36.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.DeleteOutline,
                                                contentDescription = "Delete session",
                                                tint = cs.error,
                                                modifier = Modifier.size(19.dp)
                                            )
                                        }
                                    }
                                    if (variant.isPlayable) {
                                        if (variant.romPathRaw != null) {
                                            IconButton(
                                                onClick = { onAttachRom(variant) },
                                                modifier = Modifier.size(36.dp)
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Rounded.UploadFile,
                                                    contentDescription = "Change ROM",
                                                    tint = cs.onSurfaceVariant,
                                                    modifier = Modifier.size(19.dp)
                                                )
                                            }
                                        }
                                        FilledTonalButton(
                                            onClick = { onPlay(variant) },
                                            shape = MaterialTheme.shapes.medium,
                                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                        ) {
                                            Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                                            Spacer(Modifier.width(3.dp))
                                            Text("Play", style = MaterialTheme.typography.labelLarge)
                                        }
                                    } else {
                                        OutlinedButton(
                                            onClick = { onAttachRom(variant) },
                                            shape = MaterialTheme.shapes.medium,
                                            border = BorderStroke(1.2.dp, cs.tertiary),
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                                        ) {
                                            Icon(Icons.Rounded.UploadFile, contentDescription = null, modifier = Modifier.size(15.dp))
                                            Spacer(Modifier.width(4.dp))
                                            Text("ROM", style = MaterialTheme.typography.labelLarge)
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // "+ Start New Tama" button for co-current independent sessions of this model!
                    FilledTonalButton(
                        onClick = onStartNewTama,
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.medium
                    ) {
                        Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Start New Tama")
                    }
                }
            }
        }
    }
}

@Composable
private fun LibraryGroupHeader(
    title: String,
    subtitle: String,
    expanded: Boolean,
    highlighted: Boolean,
    onClick: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.large,
        color = if (highlighted) {
            cs.secondaryContainer.copy(alpha = 0.55f)
        } else {
            cs.surfaceContainerHigh
        },
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = if (highlighted) cs.onSecondaryContainer else cs.onSurface
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelMedium,
                    color = cs.onSurfaceVariant
                )
            }
            Icon(
                imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                contentDescription = if (expanded) "Collapse $title" else "Expand $title",
                tint = cs.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun GameLibraryCard(
    game: BrickGameEntry,
    isActive: Boolean,
    onPlay: () -> Unit,
    onAttachRom: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    ElevatedCard(
        onClick = { if (game.isPlayable) onPlay() else onAttachRom() },
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.elevatedCardColors(
            containerColor = if (isActive) cs.secondaryContainer.copy(alpha = 0.65f) else cs.surfaceContainerLow
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = game.displayName,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (isActive) {
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = cs.primary
                        ) {
                            Text(
                                text = "PLAYING",
                                style = MaterialTheme.typography.labelMedium,
                                color = cs.onPrimary,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                            )
                        }
                    }
                }

                Spacer(Modifier.height(6.dp))

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (game.releaseYear.isNotBlank()) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = cs.secondaryContainer
                        ) {
                            Text(
                                text = game.releaseYear,
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = cs.onSecondaryContainer,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                            )
                        }
                    }

                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = cs.surfaceContainerHighest
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Memory,
                                contentDescription = null,
                                modifier = Modifier.size(13.dp),
                                tint = cs.primary
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                text = game.core,
                                style = MaterialTheme.typography.labelMedium
                            )
                        }
                    }

                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = if (game.isPlayable) {
                            cs.primaryContainer.copy(alpha = 0.7f)
                        } else {
                            cs.tertiaryContainer.copy(alpha = 0.7f)
                        }
                    ) {
                        Text(
                            text = if (game.isPlayable) "Ready" else "Needs ROM",
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                            color = if (game.isPlayable) cs.onPrimaryContainer else cs.onTertiaryContainer,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                        )
                    }
                }

                if (game.credits.isNotBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = game.credits,
                        style = MaterialTheme.typography.bodyMedium,
                        color = cs.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Spacer(Modifier.width(10.dp))

            if (game.isPlayable) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    if (game.romPathRaw != null) {
                        IconButton(onClick = onAttachRom) {
                            Icon(
                                imageVector = Icons.Rounded.UploadFile,
                                contentDescription = "Change ROM file for ${game.displayName}",
                                tint = cs.onSurfaceVariant,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                    FilledTonalButton(
                        onClick = onPlay,
                        shape = MaterialTheme.shapes.large,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)
                    ) {
                        Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Play")
                    }
                }
            } else {
                OutlinedButton(
                    onClick = onAttachRom,
                    shape = MaterialTheme.shapes.large,
                    border = BorderStroke(1.5.dp, cs.tertiary),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                ) {
                    Icon(Icons.Rounded.UploadFile, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("ROM")
                }
            }
        }
    }
}
