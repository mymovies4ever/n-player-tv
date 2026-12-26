package com.nemotv.player.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nemotv.player.data.model.Channel
import com.nemotv.player.data.repository.ChannelRepository
import com.nemotv.player.data.update.ReleaseInfo
import com.nemotv.player.ui.components.ChannelCard
import com.nemotv.player.ui.components.FilterChipRow
import com.nemotv.player.ui.theme.BgDark
import com.nemotv.player.ui.theme.FocusCyan
import com.nemotv.player.ui.theme.SurfaceDark
import com.nemotv.player.ui.theme.TextPrimary
import com.nemotv.player.ui.theme.TextSecondary
import kotlinx.coroutines.launch

@Composable
fun TVGuideScreen(
    repository: ChannelRepository,
    gridState: LazyGridState = rememberLazyGridState(),
    availableUpdate: ReleaseInfo? = null,
    currentVersion: String = "2.2.0",
    onCheckUpdateClick: () -> Unit = {},
    onChannelSelected: (Channel) -> Unit
) {
    var selectedCategory by remember { mutableStateOf("All Channels") }
    var selectedLanguage by remember { mutableStateOf("All Languages") }
    val coroutineScope = rememberCoroutineScope()

    val displayedChannels = remember(selectedCategory, selectedLanguage, repository.allChannels) {
        repository.getFilteredChannels(
            category = selectedCategory,
            language = selectedLanguage
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(BgDark)
    ) {
        // App Top Header Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Default.Tv,
                    contentDescription = null,
                    tint = FocusCyan,
                    modifier = Modifier.size(28.dp)
                )
                Spacer(modifier = Modifier.width(10.dp))
                Column {
                    Text(
                        text = "Nemo TV",
                        color = Color.White,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Black
                    )
                    Text(
                        text = "Smart Live TV Fleet",
                        color = TextSecondary,
                        fontSize = 11.sp
                    )
                }
            }

            // Right Actions: Update Button, Quick Jump-To-Top Button, Clear & Sync Button & Stats Pill
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                var isTopFocused by remember { mutableStateOf(false) }
                var isSyncFocused by remember { mutableStateOf(false) }
                var isUpdateFocused by remember { mutableStateOf(false) }
                val isSyncing = repository.isSyncing
                val context = androidx.compose.ui.platform.LocalContext.current

                // 0. OTA Update Button
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(16.dp))
                        .background(
                            if (isUpdateFocused) FocusCyan.copy(alpha = 0.35f)
                            else if (availableUpdate != null) com.nemotv.player.ui.theme.AccentOrange.copy(alpha = 0.25f)
                            else Color.White.copy(alpha = 0.08f)
                        )
                        .border(
                            1.dp,
                            if (isUpdateFocused) FocusCyan
                            else if (availableUpdate != null) com.nemotv.player.ui.theme.AccentOrange
                            else Color.White.copy(alpha = 0.15f),
                            RoundedCornerShape(16.dp)
                        )
                        .onFocusChanged { isUpdateFocused = it.isFocused }
                        .focusable()
                        .clickable { onCheckUpdateClick() }
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = if (availableUpdate != null) "⬆ v${availableUpdate.version}" else "⬆ v$currentVersion",
                        color = if (isUpdateFocused) Color.White
                        else if (availableUpdate != null) com.nemotv.player.ui.theme.AccentOrange
                        else TextSecondary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                }

                // 1. One-click Live Sync & Cache Purge Button
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(16.dp))
                        .background(
                            if (isSyncFocused) FocusCyan.copy(alpha = 0.35f)
                            else if (isSyncing) com.nemotv.player.ui.theme.AccentOrange.copy(alpha = 0.25f)
                            else Color.White.copy(alpha = 0.08f)
                        )
                        .border(
                            1.dp,
                            if (isSyncFocused) FocusCyan
                            else if (isSyncing) com.nemotv.player.ui.theme.AccentOrange
                            else Color.White.copy(alpha = 0.15f),
                            RoundedCornerShape(16.dp)
                        )
                        .onFocusChanged { isSyncFocused = it.isFocused }
                        .focusable(!isSyncing)
                        .clickable(enabled = !isSyncing) {
                            coroutineScope.launch {
                                android.widget.Toast.makeText(context, "Clearing cache & syncing latest playlist...", android.widget.Toast.LENGTH_SHORT).show()
                                val count = repository.forceClearCacheAndSync()
                                if (count > 0) {
                                    android.widget.Toast.makeText(context, "✓ Playlist Updated: $count Channels Live", android.widget.Toast.LENGTH_LONG).show()
                                } else {
                                    android.widget.Toast.makeText(context, "✕ Sync failed. Check internet connection.", android.widget.Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = if (isSyncing) "🔄 Syncing..." else "⚡ Sync Fleet",
                        color = if (isSyncFocused) Color.White else if (isSyncing) com.nemotv.player.ui.theme.AccentOrange else FocusCyan,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                }

                // 2. Jump to Top Button
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(16.dp))
                        .background(if (isTopFocused) FocusCyan.copy(alpha = 0.35f) else Color.White.copy(alpha = 0.08f))
                        .border(1.dp, if (isTopFocused) FocusCyan else Color.White.copy(alpha = 0.15f), RoundedCornerShape(16.dp))
                        .onFocusChanged { isTopFocused = it.isFocused }
                        .focusable()
                        .clickable {
                            coroutineScope.launch {
                                gridState.animateScrollToItem(0)
                            }
                        }
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "⬆️ Top",
                        color = if (isTopFocused) Color.White else FocusCyan,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                }

                // 3. Stats Pill
                Box(
                    modifier = Modifier
                        .background(Color.White.copy(alpha = 0.06f), RoundedCornerShape(16.dp))
                        .padding(horizontal = 14.dp, vertical = 6.dp)
                ) {
                    Text(
                        text = "${displayedChannels.size} Channels Active",
                        color = FocusCyan,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }

        // Category Filter Row
        FilterChipRow(
            items = repository.categories,
            selectedItem = selectedCategory,
            onSelect = {
                selectedCategory = it
                coroutineScope.launch { gridState.scrollToItem(0) }
            }
        )

        // Language Filter Row
        FilterChipRow(
            items = repository.languages,
            selectedItem = selectedLanguage,
            prefix = "🌐",
            onSelect = {
                selectedLanguage = it
                coroutineScope.launch { gridState.scrollToItem(0) }
            }
        )

        Spacer(modifier = Modifier.height(8.dp))

        // 6-Column Channel Grid
        LazyVerticalGrid(
            columns = GridCells.Fixed(6),
            state = gridState,
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 20.dp),
            contentPadding = PaddingValues(bottom = 32.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            items(displayedChannels, key = { it.id }) { channel ->
                ChannelCard(
                    channel = channel,
                    modifier = Modifier.height(130.dp),
                    onSelect = onChannelSelected
                )
            }

            // End of List Action Banner for easy return to top
            if (displayedChannels.size > 12) {
                item(span = { GridItemSpan(6) }) {
                    var isBannerFocused by remember { mutableStateOf(false) }

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = "End of Channel Catalog (${displayedChannels.size} Channels)",
                                color = TextSecondary,
                                fontSize = 13.sp
                            )
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (isBannerFocused) FocusCyan.copy(alpha = 0.35f) else SurfaceDark)
                                    .border(if (isBannerFocused) 2.dp else 1.dp, FocusCyan, RoundedCornerShape(10.dp))
                                    .onFocusChanged { isBannerFocused = it.isFocused }
                                    .focusable()
                                    .clickable {
                                        coroutineScope.launch {
                                            gridState.animateScrollToItem(0)
                                        }
                                    }
                                    .padding(horizontal = 24.dp, vertical = 12.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "⬆️ Back to Top & Filter Tabs",
                                    color = FocusCyan,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
