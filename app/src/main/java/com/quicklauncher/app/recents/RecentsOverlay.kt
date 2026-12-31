package com.quicklauncher.app.recents

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PageSize
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * HyperOS-style overview drawn on top of whatever app is currently showing.
 *
 * During the upward swipe the current screen is captured by the root helper, shrunk into a
 * rounded card and laid over a blurred copy of itself; once the gesture reaches the overview,
 * the card joins a horizontal pager of recent tasks. A swipe-up from the home screen skips
 * the morph and fades the carousel in directly over a blurred home screen.
 */
@Composable
fun RecentsOverlay(controller: RecentsOverlayController) {
    val state by controller.state.collectAsState()
    if (!state.visible || state.mode == RecentsMode.HIDDEN) return
    RecentsScene(state = state, controller = controller)
}

@Composable
private fun RecentsScene(state: RecentsUiState, controller: RecentsOverlayController) {
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val screenW = constraints.maxWidth.toFloat()
        val screenH = constraints.maxHeight.toFloat()
        if (screenW <= 0f || screenH <= 0f) return@BoxWithConstraints

        val statusH = WindowInsets.statusBars.getTop(density).toFloat()
        val navH = WindowInsets.navigationBars.getBottom(density).toFloat()
        val bottomBarPx = with(density) { BOTTOM_BAR_HEIGHT.toPx() }
        val headerBlockPx = with(density) { HEADER_BLOCK_HEIGHT.toPx() }
        val verticalSlackPx = with(density) { 16.dp.toPx() }
        val pageSpacingPx = with(density) { PAGE_SPACING.toPx() }

        // The carousel sits between the status bar and the bottom "Clear all" bar. Its cards
        // keep the phone's aspect ratio so a full screenshot never needs to be cropped.
        val contentH = (screenH - statusH - navH - bottomBarPx).coerceAtLeast(1f)
        val maxCardW = (screenW - pageSpacingPx).coerceAtLeast(1f)
        val aspect = screenW / screenH
        val cardW = min(maxCardW, ((contentH - headerBlockPx - verticalSlackPx) * aspect).coerceAtLeast(1f))
        val cardH = cardW / aspect
        val cardWdp = with(density) { cardW.toDp() }
        val cardHdp = with(density) { cardH.toDp() }
        val sidePadding = with(density) { ((screenW - cardW) / 2f).coerceAtLeast(0f).toDp() }
        val groupCenterY = statusH + contentH / 2f
        val cardCenterY = groupCenterY + headerBlockPx / 2f
        val targetCardTop = cardCenterY - cardH / 2f
        val targetScale = cardW / screenW
        val targetTy = cardCenterY - screenH / 2f

        // Finger progress during DRAG, then a short settle animation to 1 when the overview
        // opens (HOLD or release near the top).
        val morph = remember { Animatable(0f) }
        LaunchedEffect(state.mode, state.progress) {
            when (state.mode) {
                RecentsMode.DRAG -> morph.snapTo(state.progress.coerceIn(0f, 1f))
                RecentsMode.OVERVIEW -> morph.animateTo(1f, tween(durationMillis = 230, easing = FastOutSlowInEasing))
                RecentsMode.HIDDEN -> Unit
            }
        }
        val p = morph.value

        val backgroundImage = rememberFileImage(state.backgroundColorPath, maxWidthPx = 192)
        val currentImage = rememberFileImage(state.currentPath, maxWidthPx = 900)
        val currentTask = state.tasks.firstOrNull { it.taskId >= 0 && it.taskId == state.currentTaskId }
            ?: state.tasks.firstOrNull { it.packageName == state.topPackage && it.packageName.isNotEmpty() }

        val backdropAlpha = if (state.fromHome) p else (p * 1.25f).coerceIn(0f, 1f)
        val pagerAlpha = when {
            state.fromHome -> p
            state.mode == RecentsMode.OVERVIEW -> ((p - 0.35f) / 0.65f).coerceIn(0f, 1f)
            else -> 0f
        }
        val pagerScale = 0.94f + 0.06f * p
        val pagerOffsetY = with(density) { 24.dp.toPx() } * (1f - p)

        // ---- blurred / dimmed wallpaper-like backdrop -----------------------------------
        Box(modifier = Modifier.fillMaxSize().graphicsLayer { alpha = backdropAlpha }) {
            if (backgroundImage != null) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .blur(26.dp, edgeTreatment = BlurredEdgeTreatment.Unbounded)
                ) {
                    Image(
                        bitmap = backgroundImage,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize().graphicsLayer {
                            scaleX = 1.08f
                            scaleY = 1.08f
                        }
                    )
                }
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                listOf(Color(0xFF232832), Color(0xFF0D1015), Color(0xFF050608))
                            )
                        )
                )
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.30f + 0.18f * p))
            )
        }

        // ---- current app morphing into its card (swipe up from an app) --------------------
        val showMorph = !state.fromHome &&
            currentImage != null &&
            !(state.mode == RecentsMode.OVERVIEW && state.tasksLoaded && pagerAlpha > 0.995f)
        if (showMorph && currentImage != null) {
            val scale = 1f + (targetScale - 1f) * p
            val cornerRadiusDp = CARD_CORNER * p / scale.coerceAtLeast(0.01f)
            val shape = RoundedCornerShape(cornerRadiusDp)
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        translationY = targetTy * p
                        transformOrigin = TransformOrigin(0.5f, 0.5f)
                    }
                    .shadow(16.dp * p, shape, clip = false)
                    .clip(shape)
                    .background(Color(0xFF14161B))
            ) {
                Image(
                    bitmap = currentImage,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            }

            // App icon + name above the card, identical to the carousel header so the handoff
            // from the morphing screenshot to the real pager card is invisible.
            if (currentTask != null) {
                val headerAlpha = ((p - 0.55f) / 0.30f).coerceIn(0f, 1f)
                if (headerAlpha > 0.01f) {
                    val headerTop = targetCardTop - with(density) { (HEADER_HEIGHT + HEADER_GAP).toPx() }
                    TaskHeader(
                        task = currentTask,
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .offset { IntOffset(0, headerTop.roundToInt()) }
                            .graphicsLayer { alpha = headerAlpha }
                            .widthIn(max = cardWdp)
                    )
                }
            }
        }

        // ---- overview carousel ------------------------------------------------------------
        val showPager = state.fromHome || (state.mode == RecentsMode.OVERVIEW && state.tasksLoaded)
        if (showPager) {
            OverviewCarousel(
                state = state,
                controller = controller,
                cardWidth = cardWdp,
                cardHeight = cardHdp,
                sidePadding = sidePadding,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        alpha = pagerAlpha
                        scaleX = pagerScale
                        scaleY = pagerScale
                        translationY = pagerOffsetY
                    }
            )
        }

        // While a from-home gesture is still waiting for the task list, show a subtle spinner.
        if (state.fromHome && !state.tasksLoaded) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding(),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator(
                    color = Color.White.copy(alpha = 0.85f * p),
                    strokeWidth = 2.5.dp,
                    modifier = Modifier.size(32.dp)
                )
            }
        }
    }
}

@Composable
private fun OverviewCarousel(
    state: RecentsUiState,
    controller: RecentsOverlayController,
    cardWidth: Dp,
    cardHeight: Dp,
    sidePadding: Dp,
    modifier: Modifier = Modifier
) {
    val tasks = state.tasks
    Column(
        modifier = modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
            if (tasks.isEmpty()) {
                Column(
                    modifier = Modifier.align(Alignment.Center),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = "No recent apps",
                        color = Color.White.copy(alpha = 0.92f),
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "Swipe down to go back",
                        color = Color.White.copy(alpha = 0.62f),
                        fontSize = 13.sp
                    )
                }
            } else {
                val initialTaskId = state.selectedTaskId.takeIf { it >= 0 }
                    ?: state.currentTaskId.takeIf { it >= 0 }
                val initialPage = tasks.indexOfFirst { it.taskId == initialTaskId }
                    .takeIf { it >= 0 } ?: 0
                val pagerState = rememberPagerState(
                    initialPage = initialPage.coerceIn(0, tasks.lastIndex),
                    pageCount = { tasks.size }
                )

                LaunchedEffect(pagerState, tasks) {
                    snapshotFlow { pagerState.currentPage }.distinctUntilChanged().collect { page ->
                        tasks.getOrNull(page)?.let { controller.onPageSelected(it.taskId) }
                    }
                }
                LaunchedEffect(tasks, state.selectedTaskId) {
                    val index = tasks.indexOfFirst { it.taskId == state.selectedTaskId }
                    if (index >= 0 && index != pagerState.currentPage && !pagerState.isScrollInProgress) {
                        pagerState.scrollToPage(index)
                    }
                }

                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier.fillMaxSize(),
                    pageSize = PageSize.Fixed(cardWidth),
                    pageSpacing = PAGE_SPACING,
                    contentPadding = PaddingValues(horizontal = sidePadding),
                    beyondViewportPageCount = 1
                ) { page ->
                    val task = tasks.getOrNull(page) ?: return@HorizontalPager
                    val offset = abs((pagerState.currentPage - page) + pagerState.currentPageOffsetFraction)
                    val pageScale = 1f - 0.07f * offset.coerceIn(0f, 1f)
                    val pageAlpha = 1f - 0.28f * offset.coerceIn(0f, 1f)
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .pointerInputTap { controller.dismiss() }
                    ) {
                        Column(
                            modifier = Modifier
                                .align(Alignment.Center)
                                .width(cardWidth)
                                .graphicsLayer {
                                    scaleX = pageScale
                                    scaleY = pageScale
                                    alpha = pageAlpha
                                },
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            TaskHeader(
                                task = task,
                                modifier = Modifier
                                    .height(HEADER_HEIGHT)
                                    .widthIn(max = cardWidth)
                                    .clickable { controller.launchTask(task) }
                            )
                            Spacer(Modifier.height(HEADER_GAP))
                            TaskCard(
                                task = task,
                                state = state,
                                width = cardWidth,
                                height = cardHeight,
                                onClick = { controller.launchTask(task) },
                                onDismiss = { controller.removeTask(task) }
                            )
                        }
                    }
                }
            }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(BOTTOM_BAR_HEIGHT),
            contentAlignment = Alignment.Center
        ) {
            val enabled = tasks.isNotEmpty()
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(
                        if (enabled) Color.White.copy(alpha = 0.17f)
                        else Color.White.copy(alpha = 0.07f)
                    )
                    .clickable(enabled = enabled) { controller.clearAll() }
                    .padding(horizontal = 22.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                Text(
                    text = "Clear all",
                    color = Color.White.copy(alpha = if (enabled) 0.95f else 0.4f),
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }
    }
}

@Composable
private fun TaskHeader(
    task: RecentsTask,
    modifier: Modifier = Modifier
) {
    val icon = rememberAppIcon(task.packageName)
    val label = task.label.ifBlank { task.packageName }
    Row(
        modifier = modifier
            .height(HEADER_HEIGHT)
            .clip(RoundedCornerShape(999.dp))
            .background(Color.Black.copy(alpha = 0.34f))
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        if (icon != null) {
            Image(
                bitmap = icon,
                contentDescription = null,
                modifier = Modifier.size(20.dp)
            )
        } else {
            Box(
                modifier = Modifier
                    .size(20.dp)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.18f))
            )
        }
        Spacer(Modifier.width(8.dp))
        Text(
            text = label,
            color = Color.White.copy(alpha = 0.95f),
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun TaskCard(
    task: RecentsTask,
    state: RecentsUiState,
    width: Dp,
    height: Dp,
    onClick: () -> Unit,
    onDismiss: () -> Unit
) {
    val density = LocalDensity.current
    val isCurrent = task.taskId == state.currentTaskId
    val imagePath = if (isCurrent && state.currentPath.isNotEmpty()) state.currentPath else task.snapshotPath
    val image = rememberFileImage(imagePath, maxWidthPx = 900)
    val fallbackBg = if (isCurrent) rememberFileImage(state.backgroundColorPath, maxWidthPx = 192) else null
    val bitmap = image ?: fallbackBg

    var dragY by remember(task.taskId) { mutableFloatStateOf(0f) }
    var dragging by remember(task.taskId) { mutableStateOf(false) }
    val animatedY = remember(task.taskId) { Animatable(0f) }
    LaunchedEffect(dragging, dragY) {
        if (dragging) {
            animatedY.snapTo(dragY)
        } else if (dragY == 0f) {
            animatedY.animateTo(
                0f,
                spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow)
            )
        }
    }
    val y = animatedY.value
    val heightPx = with(density) { height.toPx() }.coerceAtLeast(1f)
    val dismissThreshold = with(density) { 96.dp.toPx() }
    val dragProgress = (-y / heightPx).coerceIn(0f, 1f)
    val shape = RoundedCornerShape(CARD_CORNER)

    Box(
        modifier = Modifier
            .width(width)
            .height(height)
            .graphicsLayer {
                translationY = y
                alpha = 1f - 0.55f * dragProgress
                scaleX = 1f - 0.04f * dragProgress
                scaleY = 1f - 0.04f * dragProgress
            }
            .shadow(18.dp, shape, clip = false)
            .clip(shape)
            .background(Color(0xFF12151A))
            .clickable(onClick = onClick)
            .pointerInput(task.taskId, dismissThreshold) {
                detectVerticalDragGestures(
                    onDragStart = {
                        dragging = true
                        dragY = 0f
                    },
                    onVerticalDrag = { change, dragAmount ->
                        change.consume()
                        dragY = (dragY + dragAmount).coerceAtMost(0f)
                    },
                    onDragEnd = {
                        dragging = false
                        if (dragY < -dismissThreshold) {
                            onDismiss()
                        } else {
                            dragY = 0f
                        }
                    },
                    onDragCancel = {
                        dragging = false
                        dragY = 0f
                    }
                )
            }
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            FallbackCard(task = task, modifier = Modifier.fillMaxSize())
        }
    }
}

@Composable
private fun FallbackCard(task: RecentsTask, modifier: Modifier = Modifier) {
    val icon = rememberAppIcon(task.packageName)
    Column(
        modifier = modifier
            .background(
                Brush.verticalGradient(listOf(Color(0xFF2A303C), Color(0xFF141821)))
            ),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (icon != null) {
            Image(
                bitmap = icon,
                contentDescription = null,
                modifier = Modifier.size(72.dp)
            )
        } else {
            Box(
                modifier = Modifier
                    .size(72.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(Color.White.copy(alpha = 0.14f))
            )
        }
        Spacer(Modifier.height(14.dp))
        Text(
            text = task.label.ifBlank { task.packageName },
            color = Color.White.copy(alpha = 0.9f),
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 20.dp)
        )
    }
}

// ---------------------------------------------------------------------------------------------
// Image / icon caches
// ---------------------------------------------------------------------------------------------

private val bitmapCache = LruCache<String, ImageBitmap>(24)
private val iconCache = LruCache<String, ImageBitmap>(64)

private fun decodeScaled(path: String, maxWidthPx: Int): ImageBitmap? {
    return try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxWidthPx) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        val bitmap = BitmapFactory.decodeFile(path, opts) ?: return null
        bitmap.asImageBitmap()
    } catch (_: Throwable) {
        null
    }
}

@Composable
private fun rememberFileImage(path: String, maxWidthPx: Int): ImageBitmap? {
    val stamp = remember(path) {
        if (path.isEmpty()) 0L
        else runCatching { File(path).lastModified() }.getOrDefault(0L)
    }
    val key = "$path|$stamp|$maxWidthPx"
    return produceState(initialValue = if (path.isEmpty()) null else bitmapCache.get(key), key) {
        if (path.isEmpty()) {
            value = null
            return@produceState
        }
        val cached = bitmapCache.get(key)
        if (cached != null) {
            value = cached
            return@produceState
        }
        val decoded = withContext(Dispatchers.IO) { decodeScaled(path, maxWidthPx) }
        if (decoded != null) bitmapCache.put(key, decoded)
        value = decoded
    }.value
}

@Composable
private fun rememberAppIcon(packageName: String): ImageBitmap? {
    val appContext = LocalContext.current.applicationContext
    return produceState(
        initialValue = packageName.takeIf { it.isNotEmpty() }?.let { iconCache.get(it) },
        packageName
    ) {
        if (packageName.isEmpty()) {
            value = null
            return@produceState
        }
        val cached = iconCache.get(packageName)
        if (cached != null) {
            value = cached
            return@produceState
        }
        val loaded = withContext(Dispatchers.IO) {
            runCatching {
                val drawable = appContext.packageManager.getApplicationIcon(packageName)
                drawable.toBitmap(96, 96).asImageBitmap()
            }.getOrNull()
        }
        if (loaded != null) iconCache.put(packageName, loaded)
        value = loaded
    }.value
}

// ---------------------------------------------------------------------------------------------
// Small helpers / constants
// ---------------------------------------------------------------------------------------------

private val HEADER_HEIGHT = 28.dp
private val HEADER_GAP = 12.dp
private val HEADER_BLOCK_HEIGHT = 40.dp
private val CARD_CORNER = 26.dp
private val PAGE_SPACING = 12.dp
private val BOTTOM_BAR_HEIGHT = 72.dp

/**
 * Tap detector for the empty area around cards. Kept as a small helper so the composable above
 * stays readable.
 */
private fun Modifier.pointerInputTap(onTap: () -> Unit): Modifier =
    this.then(
        Modifier.pointerInput(Unit) {
            detectTapGestures(onTap = { onTap() })
        }
    )
