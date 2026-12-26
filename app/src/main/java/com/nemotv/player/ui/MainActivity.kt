package com.nemotv.player.ui

import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.annotation.OptIn
import androidx.compose.animation.*
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.util.UnstableApi
import com.nemotv.player.data.model.Channel
import com.nemotv.player.data.repository.ChannelRepository
import com.nemotv.player.data.update.OtaUpdateManager
import com.nemotv.player.data.update.ReleaseInfo
import com.nemotv.player.player.NemoExoPlayer
import com.nemotv.player.ui.components.ChannelNumberOSD
import com.nemotv.player.ui.components.SplashView
import com.nemotv.player.ui.components.UpdateDialog
import com.nemotv.player.ui.screens.TVGuideScreen
import com.nemotv.player.ui.screens.TVPlayerScreen
import com.nemotv.player.ui.theme.NemoTVTheme
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(UnstableApi::class)
class MainActivity : ComponentActivity() {

    private lateinit var repository: ChannelRepository
    private lateinit var nemoPlayer: NemoExoPlayer
    private lateinit var otaManager: OtaUpdateManager

    private var availableUpdateState = mutableStateOf<ReleaseInfo?>(null)
    private var showUpdateDialogState = mutableStateOf(false)

    private var activeChannelState = mutableStateOf<Channel?>(null)
    private var isPlayingVideo = mutableStateOf(false)
    private var isMiniEpgOpen = mutableStateOf(false)
    private var numberInput = mutableStateOf("")
    private var matchedChannelName = mutableStateOf<String?>(null)
    private var numberCommitJob: Job? = null

    private var onGuidePageJump: ((Int) -> Unit)? = null
    private var onGuideScrollToTop: (() -> Unit)? = null

    private var lastBackPressTime = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        hideSystemUI()

        repository = ChannelRepository(applicationContext)
        nemoPlayer = NemoExoPlayer(applicationContext, repository)
        otaManager = OtaUpdateManager(applicationContext)

        setContent {
            NemoTVTheme {
                var isSplashActive by remember { mutableStateOf(true) }
                var splashText by remember { mutableStateOf("Initializing Master Fleet...") }
                var isDownloadingUpdate by remember { mutableStateOf(false) }
                var downloadPercent by remember { mutableStateOf(0) }
                var downloadedLabel by remember { mutableStateOf("") }
                var updateError by remember { mutableStateOf<String?>(null) }

                val playingChannel = activeChannelState.value
                val isPlaying = isPlayingVideo.value
                val miniEpgOpen = isMiniEpgOpen.value
                val currentNumber = numberInput.value
                val currentMatch = matchedChannelName.value
                val availableUpdate = availableUpdateState.value
                val showUpdateDialog = showUpdateDialogState.value

                LaunchedEffect(Unit) {
                    val channels = repository.initialize()
                    splashText = "Loaded ${channels.size} Channels • Fleet Ready"
                    delay(3000)
                    isSplashActive = false
                    // Silent background OTA update check after entering guide
                    val latest = otaManager.checkForUpdate()
                    if (latest != null) {
                        availableUpdateState.value = latest
                        showUpdateDialogState.value = true
                    }
                }

                val guideGridState = androidx.compose.foundation.lazy.grid.rememberLazyGridState()
                val coroutineScope = rememberCoroutineScope()

                LaunchedEffect(guideGridState) {
                    onGuidePageJump = { delta ->
                        coroutineScope.launch {
                            val cur = guideGridState.firstVisibleItemIndex
                            val target = if (delta < 0) maxOf(0, cur + delta) else cur + delta
                            guideGridState.animateScrollToItem(target)
                        }
                    }
                    onGuideScrollToTop = {
                        coroutineScope.launch {
                            guideGridState.animateScrollToItem(0)
                        }
                    }
                }

                Box(modifier = Modifier.fillMaxSize()) {
                    if (isSplashActive) {
                        SplashView(statusText = splashText)
                    } else if (isPlaying && playingChannel != null) {
                        TVPlayerScreen(
                            channel = playingChannel,
                            repository = repository,
                            nemoPlayer = nemoPlayer,
                            isMiniEpgOpen = miniEpgOpen,
                            onToggleMiniEpg = { isMiniEpgOpen.value = !isMiniEpgOpen.value },
                            onCloseMiniEpg = { isMiniEpgOpen.value = false },
                            onChannelChange = { newCh ->
                                activeChannelState.value = newCh
                            },
                            onBackToGuide = {
                                isPlayingVideo.value = false
                                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                                nemoPlayer.stop()
                            }
                        )
                    } else {
                        TVGuideScreen(
                            repository = repository,
                            gridState = guideGridState,
                            availableUpdate = availableUpdate,
                            currentVersion = otaManager.currentVersion,
                            onCheckUpdateClick = {
                                if (availableUpdate != null) {
                                    updateError = null
                                    showUpdateDialogState.value = true
                                } else {
                                    coroutineScope.launch {
                                        Toast.makeText(this@MainActivity, "Checking for updates...", Toast.LENGTH_SHORT).show()
                                        val latest = otaManager.checkForUpdate()
                                        if (latest != null) {
                                            availableUpdateState.value = latest
                                            updateError = null
                                            showUpdateDialogState.value = true
                                        } else {
                                            Toast.makeText(this@MainActivity, "✓ You are on the latest version (v${otaManager.currentVersion})", Toast.LENGTH_LONG).show()
                                        }
                                    }
                                }
                            },
                            onChannelSelected = { ch ->
                                activeChannelState.value = ch
                                isPlayingVideo.value = true
                                isMiniEpgOpen.value = false
                                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                            }
                        )
                    }

                    // OTA Update Dialog
                    if (showUpdateDialog && availableUpdate != null) {
                        UpdateDialog(
                            release = availableUpdate,
                            currentVersion = otaManager.currentVersion,
                            isDownloading = isDownloadingUpdate,
                            downloadPercent = downloadPercent,
                            downloadedLabel = downloadedLabel,
                            errorMessage = updateError,
                            onStartUpdate = {
                                if (!otaManager.canInstallPackages()) {
                                    updateError = "Please allow 'Install unknown apps' for NemoTV, then tap Update Now again."
                                    otaManager.openInstallPermissionSettings()
                                    return@UpdateDialog
                                }
                                isDownloadingUpdate = true
                                downloadPercent = 0
                                downloadedLabel = ""
                                updateError = null
                                coroutineScope.launch {
                                    val apkFile = otaManager.downloadApk(availableUpdate) { pct, done, total ->
                                        downloadPercent = pct
                                        val doneMb = done / (1024f * 1024f)
                                        val totalMb = total / (1024f * 1024f)
                                        downloadedLabel = "(%.1f / %.1f MB)".format(doneMb, totalMb)
                                    }
                                    isDownloadingUpdate = false
                                    if (apkFile != null) {
                                        val launched = otaManager.installApk(apkFile)
                                        if (launched) {
                                            showUpdateDialogState.value = false
                                        } else {
                                            updateError = "Could not open installer. Please try again."
                                        }
                                    } else {
                                        updateError = "Download failed. Check internet connection and retry."
                                    }
                                }
                            },
                            onDismiss = {
                                if (!isDownloadingUpdate) {
                                    showUpdateDialogState.value = false
                                }
                            }
                        )
                    }

                    // Direct Numeric Dialing OSD
                    if (currentNumber.isNotBlank()) {
                        ChannelNumberOSD(
                            numberString = currentNumber,
                            channelName = currentMatch
                        )
                    }
                }
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        // Handle Direct Number Dialing (0-9 and Numpad 0-9)
        val digit = when (keyCode) {
            KeyEvent.KEYCODE_0, KeyEvent.KEYCODE_NUMPAD_0 -> "0"
            KeyEvent.KEYCODE_1, KeyEvent.KEYCODE_NUMPAD_1 -> "1"
            KeyEvent.KEYCODE_2, KeyEvent.KEYCODE_NUMPAD_2 -> "2"
            KeyEvent.KEYCODE_3, KeyEvent.KEYCODE_NUMPAD_3 -> "3"
            KeyEvent.KEYCODE_4, KeyEvent.KEYCODE_NUMPAD_4 -> "4"
            KeyEvent.KEYCODE_5, KeyEvent.KEYCODE_NUMPAD_5 -> "5"
            KeyEvent.KEYCODE_6, KeyEvent.KEYCODE_NUMPAD_6 -> "6"
            KeyEvent.KEYCODE_7, KeyEvent.KEYCODE_NUMPAD_7 -> "7"
            KeyEvent.KEYCODE_8, KeyEvent.KEYCODE_NUMPAD_8 -> "8"
            KeyEvent.KEYCODE_9, KeyEvent.KEYCODE_NUMPAD_9 -> "9"
            else -> null
        }

        if (digit != null) {
            numberCommitJob?.cancel()
            val newStr = (numberInput.value + digit).take(4)
            numberInput.value = newStr

            val num = newStr.toIntOrNull()
            val match = repository.allChannels.firstOrNull { it.channelNumber == num }
            matchedChannelName.value = match?.name

            numberCommitJob = lifecycleScope.launch {
                delay(1400)
                commitNumberTuning()
            }
            return true
        }

        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                if (numberInput.value.isNotBlank()) {
                    numberCommitJob?.cancel()
                    commitNumberTuning()
                    return true
                }
                if (isPlayingVideo.value) {
                    isMiniEpgOpen.value = !isMiniEpgOpen.value
                    return true
                }
            }
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> {
                if (numberInput.value.isNotBlank()) {
                    numberCommitJob?.cancel()
                    numberInput.value = ""
                    matchedChannelName.value = null
                    return true
                }
                if (isPlayingVideo.value) {
                    if (isMiniEpgOpen.value) {
                        isMiniEpgOpen.value = false
                        return true
                    }
                    isPlayingVideo.value = false
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    nemoPlayer.stop()
                    return true
                }
                val now = System.currentTimeMillis()
                if (now - lastBackPressTime < 2500) {
                    finish()
                } else {
                    lastBackPressTime = now
                    Toast.makeText(this, "Press Back again to exit", Toast.LENGTH_SHORT).show()
                }
                return true
            }
            KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> {
                if (isPlayingVideo.value) {
                    tuneAdjacentChannel(1)
                } else {
                    onGuidePageJump?.invoke(-24)
                }
                return true
            }
            KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> {
                if (isPlayingVideo.value) {
                    tuneAdjacentChannel(-1)
                } else {
                    onGuidePageJump?.invoke(24)
                }
                return true
            }
            KeyEvent.KEYCODE_PROG_BLUE -> {
                if (!isPlayingVideo.value) {
                    onGuideScrollToTop?.invoke()
                    return true
                }
            }
            KeyEvent.KEYCODE_PROG_YELLOW -> {
                nemoPlayer.switchNextSource("Manual switch")
                return true
            }
        }

        return super.onKeyDown(keyCode, event)
    }

    private fun commitNumberTuning() {
        val num = numberInput.value.toIntOrNull()
        numberInput.value = ""
        matchedChannelName.value = null

        if (num != null) {
            val target = repository.allChannels.firstOrNull { it.channelNumber == num }
            if (target != null) {
                activeChannelState.value = target
                isPlayingVideo.value = true
                isMiniEpgOpen.value = false
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                Toast.makeText(this, "Channel #$num not found", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun tuneAdjacentChannel(delta: Int) {
        val current = activeChannelState.value ?: return
        // Live TV Channel Surfing: Skip VOD Movies
        val list = repository.allChannels.filter { !it.isMovie }
        if (list.isEmpty()) return

        val currentIdx = list.indexOfFirst { it.id == current.id }
        if (currentIdx >= 0) {
            val nextIdx = (currentIdx + delta + list.size) % list.size
            activeChannelState.value = list[nextIdx]
            isPlayingVideo.value = true
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun hideSystemUI() {
        try {
            WindowCompat.setDecorFitsSystemWindows(window, false)
            val controller = WindowCompat.getInsetsController(window, window.decorView)
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } catch (_: Exception) {}
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemUI()
    }

    override fun onPause() {
        super.onPause()
        nemoPlayer.pause()
    }

    override fun onStop() {
        super.onStop()
        // Release hardware decoders immediately when in background so other apps don't crash or force-close
        nemoPlayer.releaseForBackground()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun onResume() {
        super.onResume()
        hideSystemUI()
        nemoPlayer.ensurePlayerInitialized()
        // Resume playing if returning to active player screen
        if (isPlayingVideo.value && activeChannelState.value != null) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            nemoPlayer.playChannel(activeChannelState.value!!, nemoPlayer.currentSourceIndex)
        }
        if (::repository.isInitialized) {
            repository.refreshLiveTokensAsync()
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_BACKGROUND || level >= TRIM_MEMORY_RUNNING_LOW) {
            coil.Coil.imageLoader(this).memoryCache?.clear()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        nemoPlayer.release()
    }
}
