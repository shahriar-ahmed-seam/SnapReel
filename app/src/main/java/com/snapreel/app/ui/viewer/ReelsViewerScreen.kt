package com.snapreel.app.ui.viewer

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.snapreel.app.data.repository.FolderLoadError
import com.snapreel.app.data.repository.displayMessage
import com.snapreel.app.ui.common.FolderAccessLost
import com.snapreel.app.ui.theme.*
import kotlinx.coroutines.launch
import kotlin.math.abs

// Switch playback when the incoming reel covers 60% of the viewport. The gap around
// the midpoint keeps a small reversal during a drag from starting another video.
private const val PLAYBACK_PAGE_MAX_OFFSET = 0.4f

@Suppress("DEPRECATION")
@Composable
fun ReelsViewerScreen(
    folderUri: Uri,
    startIndex: Int = 0,
    fresh: Boolean = false,
    onBack: (Int) -> Unit,
    onOpenOtherFolder: (Uri) -> Unit = {},
    viewModel: ReelsViewerViewModel = hiltViewModel()
) {
    val uiState by viewModel.uiState.collectAsState()
    val view = LocalView.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val currentOnOpenOtherFolder by rememberUpdatedState(onOpenOtherFolder)

    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            when (event) {
                is FolderEvent.OpenOtherFolder -> currentOnOpenOtherFolder(event.uri)
            }
        }
    }

    // Leaving: pause and free the neighbors first, then pop.
    val leave: () -> Unit = {
        viewModel.onLeaving()
        onBack(uiState.currentIndex)
    }

    // Intercept system back button / back gesture
    BackHandler {
        leave()
    }

    // Load media on first composition
    LaunchedEffect(folderUri, startIndex) {
        viewModel.loadMedia(folderUri, startIndex, fresh)
    }

    // Lifecycle-aware pause and Screen Keep-On
    DisposableEffect(lifecycleOwner, view) {
        view.keepScreenOn = true

        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> viewModel.onAppPaused()
                Lifecycle.Event.ON_STOP -> viewModel.onAppStopped()
                Lifecycle.Event.ON_START -> viewModel.onAppStarted()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            view.keepScreenOn = false
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        if (uiState.isLoading) {
            LoadingContent()
        } else if (uiState.error != null) {
            ErrorContent(
                error = uiState.error!!,
                folderUri = folderUri,
                onRePicked = { picked -> viewModel.onFolderRePicked(folderUri, picked, startIndex) },
                onBack = leave
            )
        } else if (uiState.mediaItems.isNotEmpty()) {
            ReelsContent(
                folderUri = folderUri,
                uiState = uiState,
                viewModel = viewModel,
                view = view,
                scope = scope
            )
        }

        // Back button (hide in immersive)
        AnimatedVisibility(
            visible = uiState.showControls,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .statusBarsPadding()
                .padding(top = 8.dp, start = 4.dp)
                .align(Alignment.TopStart)
        ) {
            IconButton(
                onClick = leave
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Back",
                    tint = Color.White,
                    modifier = Modifier.size(24.dp)
                )
            }
        }
    }
}

@Composable
private fun LoadingContent() {
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator(
                color = Violet500,
                strokeWidth = 3.dp,
                modifier = Modifier.size(48.dp)
            )
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = "Scanning media...",
                color = TextSecondary,
                fontSize = 14.sp
            )
        }
    }
}

@Composable
private fun ErrorContent(
    error: FolderLoadError,
    folderUri: Uri,
    onRePicked: (Uri) -> Unit,
    onBack: () -> Unit
) {
    if (error is FolderLoadError.AccessLost) {
        FolderAccessLost(folderUri = folderUri, onRePicked = onRePicked, onBack = onBack)
        return
    }
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                imageVector = Icons.Filled.ErrorOutline,
                contentDescription = null,
                tint = ErrorRed,
                modifier = Modifier.size(56.dp)
            )
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = error.displayMessage,
                color = TextSecondary,
                fontSize = 14.sp
            )
            Spacer(modifier = Modifier.height(24.dp))
            OutlinedButton(onClick = onBack) {
                Text("Go Back")
            }
        }
    }
}

@Composable
private fun ReelsContent(
    folderUri: android.net.Uri,
    uiState: ViewerUiState,
    viewModel: ReelsViewerViewModel,
    view: android.view.View,
    scope: kotlinx.coroutines.CoroutineScope
) {
    val pagerState = rememberPagerState(
        initialPage = uiState.currentIndex,
        pageCount = { uiState.mediaItems.size }
    )
    val pages by viewModel.pages.collectAsState()
    val lifecycleOwner = LocalLifecycleOwner.current
    val mediaItems by rememberUpdatedState(uiState.mediaItems)
    val hapticsEnabled by rememberUpdatedState(uiState.settings.hapticFeedback)
    var lastSettledUri by remember { mutableStateOf<Uri?>(null) }
    val flingBehavior = PagerDefaults.flingBehavior(
        state = pagerState,
        snapAnimationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMedium),
    )

    LaunchedEffect(pagerState, lifecycleOwner, viewModel) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            snapshotFlow {
                if (!pagerState.isScrollInProgress) {
                    pagerState.settledPage
                } else {
                    pagerState.currentPage.takeIf { abs(pagerState.currentPageOffsetFraction) <= PLAYBACK_PAGE_MAX_OFFSET }
                }
            }.collect { page ->
                if (page != null && page != viewModel.uiState.value.currentIndex) {
                    viewModel.onPageSelected(page)
                }
            }
        }
    }

    LaunchedEffect(pagerState, folderUri) {
        snapshotFlow { pagerState.settledPage }.collect { page ->
            val settledUri = mediaItems.getOrNull(page)?.uri ?: return@collect
            if (shouldTick(lastSettledUri, settledUri, hapticsEnabled)) {
                view.performHapticFeedback(hapticTickConstant())
            }
            lastSettledUri = settledUri
            viewModel.saveLastViewed(folderUri, page)
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        VerticalPager(
            state = pagerState,
            modifier = Modifier.fillMaxSize(),
            beyondViewportPageCount = 1,
            flingBehavior = flingBehavior,
            key = { uiState.mediaItems[it].uri.toString() }
        ) { pageIndex ->
            val mediaItem = uiState.mediaItems[pageIndex]
            val isCurrentPage = uiState.currentIndex == pageIndex

            if (mediaItem.isVideo) {
                VideoPage(
                    mediaItem = mediaItem,
                    pageState = pages[mediaItem.uri],
                    onRetry = { viewModel.retry() },
                    isCurrentPage = isCurrentPage,
                    isPlaying = uiState.isPlaying,
                    isMuted = uiState.isMuted,
                    showControls = isCurrentPage && uiState.showControls,
                    showFileName = uiState.settings.showFileName,
                    aspectRatioMode = uiState.settings.aspectRatioMode,
                    // Zero logic in lambdas — just call ViewModel
                    onTap = { viewModel.onVideoTap() },
                    onDoubleTapLeft = { viewModel.seekBackward() },
                    onDoubleTapRight = { viewModel.seekForward() },
                    onMuteToggle = { viewModel.toggleMute() },
                    onSeekTo = { pos -> viewModel.seekTo(pos) },
                    onSliderDragStart = { viewModel.onSliderDragStart() },
                    onSliderDragEnd = { seekPos -> viewModel.onSliderDragEnd(seekPos) },
                    onControlsTimeout = { viewModel.onControlsTimeout() }
                )
            } else {
                ImagePage(
                    mediaItem = mediaItem,
                    isCurrentPage = pagerState.settledPage == pageIndex,
                    showControls = isCurrentPage && uiState.showControls,
                    showFileName = uiState.settings.showFileName,
                    autoAdvance = uiState.settings.autoAdvanceImages && !pagerState.isScrollInProgress,
                    autoAdvanceDelay = uiState.settings.autoAdvanceDelaySeconds,
                    aspectRatioMode = uiState.settings.aspectRatioMode,
                    onTap = { if (isCurrentPage) viewModel.onImageTap() },
                    onAutoAdvance = {
                        if (pageIndex < uiState.mediaItems.size - 1) {
                            scope.launch {
                                pagerState.animateScrollToPage(pageIndex + 1)
                            }
                        }
                    }
                )
            }
        }

        // Media counter (hide in immersive)
        AnimatedVisibility(
            visible = uiState.showControls,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(top = 12.dp, end = 16.dp),
        ) {
            Box(contentAlignment = Alignment.TopEnd) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = Color.Black.copy(alpha = 0.5f)
                ) {
                    Text(
                        text = "${uiState.currentIndex + 1} / ${uiState.mediaItems.size}",
                        color = Color.White,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }
        }
    }
}
