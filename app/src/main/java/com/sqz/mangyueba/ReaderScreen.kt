package com.sqz.mangyueba

import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.max

/** 缩放超过该比例才接管单指拖动；轻微误触的缩放不应让列表无法滚动。 */
private const val ZoomLockThreshold = 1.05f

/** 图片交叉淡入时长，短到几乎无感，又足以消除灰块硬切。 */
private const val FadeInMillis = 120

@Composable
fun ReaderScreen(
    book: LibraryBook,
    repository: ComicRepository,
    targetWidth: Int,
    onProgress: (volume: Int, page: Int) -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var tocOpen by rememberSaveable(book.id) { mutableStateOf(false) }
    var labels by remember(book.id) { mutableStateOf<Map<Int, String>>(emptyMap()) }
    var pageCounts by remember(book.id) { mutableStateOf<Map<Int, Int>>(emptyMap()) }
    var pageMemory by remember(book.id) { mutableStateOf<Map<Int, Int>>(emptyMap()) }

    // 扁平化整本书 + 卷会话池：先扫当前卷立即显示，后台再补全其余卷
    var flat by remember(book.id) { mutableStateOf<FlatBook?>(null) }
    val pool = remember(book.id) {
        VolumePool(repository, book.uris, targetWidth, scope)
    }
    var failed by remember(book.id) { mutableStateOf(false) }

    // 扫描进度版本号：后台每补全一卷自增一次，触发重组让列表自然延伸
    var scanVersion by remember(book.id) { mutableStateOf(0) }

    // 当前正在看的卷（响应式，滚动跨卷时实时更新，用于目录高亮）
    var currentVolume by remember(book.id) { mutableStateOf(book.volumeIndex.coerceIn(0, book.uris.lastIndex)) }

    // 目录跳转的目标全局页（响应式，目录点击设置，ReaderAxis 消费后滚动到位）
    var jumpTarget by remember(book.id) { mutableStateOf<Int?>(null) }

    // 渐进式预扫描：先扫「0..当前卷(+下一卷缓冲)」立即显示，再后台升序补全其余卷。
    // 多扫一卷作为「向下滚动」的缓冲：若退出位置恰在当前卷最后一页，定位到该页时
    // 后面已有下一卷的内容，不会被 LazyColumn 贴底 clamp，从而避免「重开无法下滚」。
    LaunchedEffect(book.id) {
        val built = FlatBook(repository, book.uris, targetWidth)
        val current = book.volumeIndex.coerceIn(0, book.uris.lastIndex)
        val last = book.uris.lastIndex
        // 首屏：升序扫到当前卷 + 下一卷（若存在），立即交付显示
        val firstEnd = (current + 1).coerceAtMost(last)
        try {
            built.scanUpTo(firstEnd)
        } catch (_: Exception) {
            failed = true
            return@LaunchedEffect
        }
        if (built.totalPages == 0) {
            failed = true
            return@LaunchedEffect
        }
        flat = built

        // 后台补全：升序扫完剩余卷，逐卷触发重组
        for (vi in (firstEnd + 1)..last) {
            withContext(Dispatchers.IO) {
                try {
                    built.scanVolume(vi)
                } catch (_: Exception) {
                    // 单卷解析失败不影响其它卷
                }
            }
            scanVersion++
        }
    }

    // 冷启动进入时的全局起始页：由上次读到的卷+页换算（flat 就绪后生效）
    val initialGlobal = remember(book.id, flat) {
        flat?.globalIndex(book.volumeIndex, book.pageIndex) ?: 0
    }

    DisposableEffect(book.id) {
        onDispose { pool.close() }
    }

    LaunchedEffect(failed) {
        if (failed) {
            Toast.makeText(context, "无法打开该漫画", Toast.LENGTH_SHORT).show()
            onBack()
        }
    }

    // 后台准备目录条目名称（只需一次，flat 就绪即可）
    LaunchedEffect(book.id, flat) {
        val f = flat ?: return@LaunchedEffect
        if (labels.isEmpty()) {
            labels = withContext(Dispatchers.IO) {
                book.uris.mapIndexed { index, uriString ->
                    index to ComicNaming.volumeLabel(repository.displayName(Uri.parse(uriString)))
                }
            }.toMap()
        }
    }

    // 每卷总页数：已扫描的卷用扁平化结果（精确），未扫描的卷用 pageCount 兜底（磁盘缓存，O(1)）。
    // 响应 scanVersion，后台每补全一卷就刷新一次。
    LaunchedEffect(book.id, flat, scanVersion) {
        val f = flat ?: return@LaunchedEffect
        f.ranges.forEachIndexed { index, range ->
            if (range.count > 0) {
                pageCounts = pageCounts + (index to range.count)
            }
        }
        // 未扫描卷用 pageCount 兜底，让目录能立即显示「已读/总页」
        withContext(Dispatchers.IO) {
            for (index in book.uris.indices) {
                if (!f.isScanned(index) && pageCounts[index] == null) {
                    repository.pageCount(Uri.parse(book.uris[index]), targetWidth)?.let { count ->
                        pageCounts = pageCounts + (index to count)
                    }
                }
            }
        }
    }

    val recordProgress: (Int, Int) -> Unit = { volume, page ->
        onProgress(volume, page)
    }

    // 目录点击某一卷时，视图应定位到的全局页（三态进度语义）：
    // - 已读完的卷 → 该卷首页（从头再翻），但"已读完"进度不变
    // - 未读完的卷 → 记录的进度页
    // - 未打开的卷 → 首页
    val tocGlobalTarget: (Int) -> Int = { index ->
        val f = flat
        if (f == null) {
            0
        } else {
            val total = pageCounts[index]
            val mem = pageMemory[index]
            val pageInVolume =
                if (total != null && mem != null && mem >= total - 1) 0 else (mem ?: 0)
            f.globalIndex(index, pageInVolume)
        }
    }

    BackHandler { onBack() }

    val ready = flat
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (ready == null) {
            // 预扫描全书期间的加载态
            Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = androidx.compose.ui.Alignment.Center) {
                Text(
                    text = "正在打开…",
                    color = Color(0xFF9A9AA2),
                    fontSize = 14.sp
                )
            }
        } else if (ready.totalPages == 0) {
            Box(Modifier.fillMaxSize().background(Color.Black))
        } else {
            ReaderAxis(
                flat = ready,
                pool = pool,
                scanVersion = scanVersion,
                startGlobal = initialGlobal,
                jumpTarget = jumpTarget,
                onJumpConsumed = { jumpTarget = null },
                onCurrentVolumeChange = { currentVolume = it },
                onProgress = recordProgress,
                onTocPage = { volume, page ->
                    // 每卷已读进度单调递增：向上回翻不回退
                    val prev = pageMemory[volume] ?: -1
                    if (page > prev) {
                        pageMemory = pageMemory + (volume to page)
                    }
                },
                onBack = onBack,
                onToggleToc = { tocOpen = !tocOpen }
            )
        }
        if (tocOpen) {
            TocOverlay(
                entries = book.uris.indices.map { index ->
                    TocEntry(index, labels[index] ?: "第${index + 1}卷")
                },
                pageCounts = pageCounts,
                pageMemory = pageMemory,
                currentIndex = currentVolume,
                fallbackPage = book.pageIndex,
                onSelect = { index ->
                    tocOpen = false
                    val f = flat
                    if (f == null) {
                        jumpTarget = null
                    } else if (f.isScanned(index)) {
                        jumpTarget = tocGlobalTarget(index)
                    } else {
                        // 目标卷尚未扫描：后台补扫到该卷后再跳
                        scope.launch {
                            withContext(Dispatchers.IO) { f.scanUpTo(index) }
                            scanVersion++
                            jumpTarget = tocGlobalTarget(index)
                        }
                    }
                },
                onDismiss = { tocOpen = false }
            )
        }
    }

    if (tocOpen) {
        BackHandler { tocOpen = false }
    }
}

@Composable
private fun ReaderAxis(
    flat: FlatBook,
    pool: VolumePool,
    scanVersion: Int,
    startGlobal: Int,
    jumpTarget: Int?,
    onJumpConsumed: () -> Unit,
    onCurrentVolumeChange: (Int) -> Unit,
    onProgress: (volume: Int, page: Int) -> Unit,
    onTocPage: (volume: Int, page: Int) -> Unit,
    onBack: () -> Unit,
    onToggleToc: () -> Unit
) {
    val density = LocalDensity.current
    // 用空状态初始化，避免在「首屏部分卷已扫、后续卷未扫」时把 firstVisibleItemIndex
    // 锁死在当时的列表末尾（退出位置在最后一页时，会导致后续卷补全后无法向下滚动）。
    val listState = remember { LazyListState() }

    // 初始定位：等「目标页后面已有内容」（目标页不再是列表末尾）或「全书扫完」后再定位。
    // 原因：scrollToItem 定位到列表末尾会被 LazyColumn 贴底 clamp，且列表后续增长时
    // 滚动范围不会正确刷新，导致「最后一页重开无法向下滚」。等目标页后有内容再定位，
    // 就能彻底避开这个 clamp。
    var positioned by remember { mutableStateOf(false) }
    LaunchedEffect(flat, scanVersion) {
        if (positioned) return@LaunchedEffect
        val total = flat.totalPages
        if (total == 0) return@LaunchedEffect
        val g = startGlobal.coerceIn(0, total - 1)
        // 目标页仍顶着列表末尾、且后面还有卷没扫完 → 继续等列表增长
        if (g >= total - 1 && !flat.fullyScanned) return@LaunchedEffect
        listState.scrollToItem(g)
        positioned = true
    }

    // 放大状态：对整条 LazyColumn（长画轴）做统一缩放，上下页一起放大、自然衔接。
    // scale/offset 施加在 LazyColumn 容器的 graphicsLayer 上，页与页相对关系完全保持，
    // 不会重叠遮挡，也没有「覆盖层突然冒出」的突兀感。
    var scale by remember(flat) { mutableFloatStateOf(1f) }
    var offset by remember(flat) { mutableStateOf(Offset.Zero) }
    val zoomed = scale > ZoomLockThreshold

    // 单击还原的平滑动画：缩放跟手实时，但「还原到 1f」走一段短动画，观感更丝滑。
    var resetting by remember(flat) { mutableStateOf(false) }
    LaunchedEffect(resetting) {
        if (resetting) {
            val from = scale
            val fromOffset = offset
            val steps = 8
            for (i in 1..steps) {
                val t = i.toFloat() / steps
                // ease-out：减速逼近
                val e = 1f - (1f - t) * (1f - t)
                scale = from + (1f - from) * e
                offset = Offset(fromOffset.x * (1f - e), fromOffset.y * (1f - e))
                delay(12)
            }
            scale = 1f
            offset = Offset.Zero
            resetting = false
        }
    }

    val currentProgress by rememberUpdatedState(onProgress)
    val currentTocPage by rememberUpdatedState(onTocPage)
    val currentBack by rememberUpdatedState(onBack)

    fun leaveReader() {
        val g = listState.firstVisibleItemIndex
        currentProgress(flat.volumeOf(g), flat.pages[g].pageInVolume)
        currentBack()
    }

    BackHandler { leaveReader() }

    // 消费目录跳转：滚动到目标全局页
    LaunchedEffect(jumpTarget) {
        if (jumpTarget != null) {
            listState.scrollToItem(jumpTarget)
            onJumpConsumed()
        }
    }

    // 进度持久化 + 当前卷追踪：
    // - onCurrentVolumeChange 立即更新（轻量内存状态，目录高亮用）
    // - currentProgress 防抖：滚动停止 300ms 后才落盘（写 SharedPreferences 是全库 JSON 序列化，较重）
    LaunchedEffect(listState) {
        snapshotFlow {
            val g = listState.firstVisibleItemIndex
            val p = flat.pages.getOrNull(g)
            (p?.volumeIndex ?: 0) to (p?.pageInVolume ?: 0)
        }
            .distinctUntilChanged()
            .collectLatest { (volume, page) ->
                onCurrentVolumeChange(volume)
                delay(300)
                withContext(Dispatchers.IO) { currentProgress(volume, page) }
            }
    }

    // 目录"已读"按看到的最深一页记录（向下读时最深可见页即读到进度）
    LaunchedEffect(listState) {
        snapshotFlow {
            val info = listState.layoutInfo
            val first = listState.firstVisibleItemIndex
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: first
            max(first, last)
        }
            .distinctUntilChanged()
            .collect { deepest ->
                val p = flat.pages.getOrNull(deepest) ?: return@collect
                currentTocPage(p.volumeIndex, p.pageInVolume)
            }
    }

    // 预载：可见页前后各 2 页，跨卷也一并预解码；并发 fire-and-forget，
    // 不阻塞滚动，也不取消进行中的解码（collect 而非 collectLatest）
    LaunchedEffect(listState, flat) {
        snapshotFlow {
            val info = listState.layoutInfo
            val first = listState.firstVisibleItemIndex
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: first
            first to last
        }
            .distinctUntilChanged()
            .collect { (first, last) ->
                val targets = (first - 2..last + 2).filter { it in 0 until flat.totalPages }
                for (g in targets) {
                    val p = flat.pages[g]
                    pool.prefetch(p.volumeIndex, p.pageInVolume)
                }
            }
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .pointerInput(flat) {
                // 统一手势处理器：单击(还原/目录) + 双指缩放 + 单指拖动平移，共用一个
                // awaitEachGesture，避免多个 pointerInput 之间的事件竞争导致单击失效。
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val downPos = down.position
                    var transformActive = false
                    var zoomAtStart = scale
                    var maxPointers = 1
                    var totalDx = 0f
                    var totalDy = 0f
                    var lastPos = downPos
                    var pressed = true
                    while (pressed) {
                        val event = awaitPointerEvent()
                        val pointers = event.changes.count { it.pressed }
                        maxPointers = max(maxPointers, pointers)
                        if (!transformActive) {
                            transformActive = pointers >= 2 || zoomAtStart > 1f
                        }
                        if (transformActive) {
                            // 双指首次落下：记录起始 scale（用于锚定缩放中心无需额外处理，
                            // graphicsLayer 默认以中心缩放，天然平滑）
                            if (pointers >= 2 && zoomAtStart <= 1f) {
                                zoomAtStart = scale
                            }
                            val newScale = (scale * event.calculateZoom()).coerceIn(1f, 4f)
                            val pan = event.calculatePan()
                            // 单指时也累计位移，供手势结束后的「单击 vs 拖动」判定
                            if (pointers == 1) {
                                event.changes.firstOrNull { it.id == down.id }?.let { c ->
                                    totalDx += c.position.x - lastPos.x
                                    totalDy += c.position.y - lastPos.y
                                    lastPos = c.position
                                }
                            }
                            if (newScale <= 1.001f) {
                                scale = 1f
                                offset = Offset.Zero
                            } else {
                                scale = newScale
                                // 平移限幅：按整屏尺寸，缩放越大可平移范围越大
                                val maxX = (newScale - 1f) * size.width / 2f
                                val maxY = (newScale - 1f) * size.height / 2f
                                offset = Offset(
                                    x = (offset.x + pan.x).coerceIn(-maxX, maxX),
                                    y = (offset.y + pan.y).coerceIn(-maxY, maxY)
                                )
                            }
                            event.changes.forEach { it.consume() }
                        } else {
                            // 未进入缩放：累计单指位移，供单击/左滑判定
                            event.changes.firstOrNull { it.id == down.id }?.let { c ->
                                totalDx += c.position.x - lastPos.x
                                totalDy += c.position.y - lastPos.y
                                lastPos = c.position
                            }
                        }
                        pressed = event.changes.any { it.pressed }
                    }

                    // 手势结束后的判定：
                    if (maxPointers == 1) {
                        val dxPx = totalDx
                        val dyPx = totalDy
                        val isTap = abs(dxPx) < 8.dp.toPx() && abs(dyPx) < 8.dp.toPx()
                        // 注意：这里不能用派生的 zoomed val（闭包捕获的是首次组合时的旧值），
                        // 必须实时读取 scale 判断当前是否处于放大态。
                        val currentlyZoomed = scale > ZoomLockThreshold
                        if (isTap) {
                            // 单击：放大态还原（走平滑动画），非放大态左侧唤目录
                            if (currentlyZoomed) {
                                resetting = true
                            } else if (downPos.x < size.width / 4f) {
                                onToggleToc()
                            }
                        } else if (!currentlyZoomed) {
                            // 非放大态的单指滑动：判定左滑返回
                            val isSwipe = dxPx < -80.dp.toPx() && abs(dxPx) > abs(dyPx) * 1.4f
                            if (isSwipe) {
                                leaveReader()
                            }
                        }
                        // 放大态的单指拖动平移已在 transform 分支处理，这里无需动作
                    }
                }
            }
    ) {
        // 用 scanVersion 作为响应式信号：后台每补全一卷，这里就重新读取最新的 pages 快照，
        // 让 LazyColumn 自然向末尾延伸，滚动位置（listState）保持不变。
        val pages = remember(flat, scanVersion) { flat.pages }
        Box(Modifier.fillMaxSize()) {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        // 整条长画轴统一缩放：页与页相对关系不变，上下页一起放大，
                        // 以屏幕中心为缩放锚点，天然丝滑、无重叠、无遮挡。
                        scaleX = scale
                        scaleY = scale
                        translationX = offset.x
                        translationY = offset.y
                    },
                userScrollEnabled = !zoomed
            ) {
                items(pages, key = { it.globalIndex }) { page ->
                    PageItem(
                        pool = pool,
                        page = page,
                        density = density
                    )
                }
            }
            if (!positioned) {
                // 初始定位尚未完成（正在等目标页后面补出内容），用遮罩盖住列表，
                // 避免「先看到卷首再跳到底部」的闪烁。
                Box(
                    Modifier.fillMaxSize().background(Color.Black),
                    contentAlignment = androidx.compose.ui.Alignment.Center
                ) {
                    Text(
                        text = "正在打开…",
                        color = Color(0xFF9A9AA2),
                        fontSize = 14.sp
                    )
                }
            }
        }
    }
}

@Composable
private fun PageItem(
    pool: VolumePool,
    page: FlatBook.GlobalPage,
    density: androidx.compose.ui.unit.Density
) {
    val cacheKey = pool.cacheKey(page.volumeIndex, page.pageInVolume)
    var bitmap by remember(cacheKey) { mutableStateOf(ComicBitmapCache.get(cacheKey)) }

    LaunchedEffect(cacheKey) {
        if (bitmap == null) {
            val loaded = pool.decode(page.volumeIndex, page.pageInVolume)
            if (loaded != null) bitmap = loaded
        }
    }

    val image = bitmap
    val alpha by animateFloatAsState(
        targetValue = if (image != null) 1f else 0f,
        animationSpec = tween(FadeInMillis),
        label = "pageFade"
    )

    val heightDp = with(density) { page.displayHeight.toDp() }
    Box(
        Modifier
            .fillMaxWidth()
            .height(heightDp)
            .background(Color(0xFF101012))
    ) {
        if (image != null) {
            Image(
                bitmap = image.asImageBitmap(),
                contentDescription = null,
                modifier = Modifier
                    .fillMaxSize()
                    .alpha(alpha),
                contentScale = ContentScale.FillWidth,
                filterQuality = FilterQuality.Medium
            )
        }
    }
}

private data class TocEntry(val index: Int, val label: String)

@Composable
private fun TocOverlay(
    entries: List<TocEntry>,
    pageCounts: Map<Int, Int>,
    pageMemory: Map<Int, Int>,
    currentIndex: Int,
    fallbackPage: Int,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    val listState = remember {
        LazyListState(
            firstVisibleItemIndex = currentIndex.coerceIn(0, (entries.lastIndex).coerceAtLeast(0))
        )
    }
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.45f))
            .pointerInput(Unit) {
                detectTapGestures { onDismiss() }
            }
    ) {
        Column(
            Modifier
                .fillMaxHeight()
                .fillMaxWidth(0.72f)
                .background(Color(0xFF17171A))
        ) {
            Text(
                text = "目录",
                color = Color(0xFF9A9AA2),
                fontSize = 13.sp,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
            )
            Box(Modifier.fillMaxWidth().height(0.5.dp).background(Color(0xFF2A2A30)))
            LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                items(entries, key = { it.index }) { entry ->
                    val isCurrent = entry.index == currentIndex
                    val total = pageCounts[entry.index]
                    val read = when {
                        total == null -> null
                        entry.index < currentIndex -> total
                        entry.index == currentIndex ->
                            ((pageMemory[entry.index] ?: fallbackPage) + 1).coerceIn(1, total)
                        else -> pageMemory[entry.index]?.plus(1) ?: 0
                    }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { onSelect(entry.index) }
                            .padding(horizontal = 16.dp, vertical = 13.dp)
                    ) {
                        Text(
                            text = entry.label,
                            color = if (isCurrent) Color(0xFFFA6658) else Color(0xFFDDDDE2),
                            fontSize = 15.sp,
                            fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Normal,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = if (read == null) "?" else "$read/$total",
                            color = Color(0xFF7C7C84),
                            fontSize = 12.sp
                        )
                    }
                }
            }
        }
    }
}
