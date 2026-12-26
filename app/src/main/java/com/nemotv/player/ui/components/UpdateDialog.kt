package com.nemotv.player.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.window.Dialog
import com.nemotv.player.data.update.ReleaseInfo
import com.nemotv.player.ui.theme.AccentOrange
import com.nemotv.player.ui.theme.FocusCyan
import com.nemotv.player.ui.theme.SurfaceDark
import com.nemotv.player.ui.theme.TextPrimary
import com.nemotv.player.ui.theme.TextSecondary

@Composable
fun UpdateDialog(
    release: ReleaseInfo,
    currentVersion: String,
    isDownloading: Boolean,
    downloadPercent: Int,
    downloadedLabel: String,
    errorMessage: String?,
    onStartUpdate: () -> Unit,
    onDismiss: () -> Unit
) {
    Dialog(onDismissRequest = { if (!isDownloading) onDismiss() }) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(SurfaceDark)
                .border(1.5.dp, FocusCyan.copy(alpha = 0.6f), RoundedCornerShape(16.dp))
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "⬆ Update Available: v${release.version}",
                color = FocusCyan,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold
            )

            val sizeMb = if (release.apkSizeBytes > 0) {
                " • %.1f MB".format(release.apkSizeBytes / (1024f * 1024f))
            } else ""

            Text(
                text = "Installed: v$currentVersion  →  New: v${release.version}$sizeMb",
                color = TextSecondary,
                fontSize = 12.sp
            )

            if (release.notes.isNotBlank()) {
                Text(
                    text = release.notes.take(280),
                    color = TextPrimary,
                    fontSize = 13.sp,
                    lineHeight = 18.sp
                )
            }

            if (isDownloading) {
                Spacer(modifier = Modifier.height(4.dp))
                LinearProgressIndicator(
                    progress = { (downloadPercent / 100f).coerceIn(0f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(RoundedCornerShape(4.dp)),
                    color = FocusCyan,
                    trackColor = Color.White.copy(alpha = 0.12f)
                )
                Text(
                    text = "Downloading update... $downloadPercent% $downloadedLabel",
                    color = AccentOrange,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }

            if (!errorMessage.isNullOrBlank()) {
                Text(
                    text = errorMessage,
                    color = Color(0xFFFF6B6B),
                    fontSize = 12.sp
                )
            }

            Spacer(modifier = Modifier.height(4.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                var laterFocused by remember { mutableStateOf(false) }
                var updateFocused by remember { mutableStateOf(false) }

                if (!isDownloading) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (laterFocused) Color.White.copy(alpha = 0.2f) else Color.White.copy(alpha = 0.08f))
                            .border(
                                1.dp,
                                if (laterFocused) Color.White else Color.White.copy(alpha = 0.18f),
                                RoundedCornerShape(10.dp)
                            )
                            .onFocusChanged { laterFocused = it.isFocused }
                            .focusable()
                            .clickable { onDismiss() }
                            .padding(horizontal = 18.dp, vertical = 8.dp)
                    ) {
                        Text(
                            text = "Later",
                            color = TextPrimary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }

                    Spacer(modifier = Modifier.width(12.dp))

                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (updateFocused) FocusCyan else FocusCyan.copy(alpha = 0.28f))
                            .border(
                                1.5.dp,
                                FocusCyan,
                                RoundedCornerShape(10.dp)
                            )
                            .onFocusChanged { updateFocused = it.isFocused }
                            .focusable()
                            .clickable { onStartUpdate() }
                            .padding(horizontal = 18.dp, vertical = 8.dp)
                    ) {
                        Text(
                            text = "Update Now",
                            color = if (updateFocused) Color.Black else Color.White,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }
}
