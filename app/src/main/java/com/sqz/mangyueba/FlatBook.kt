package com.sqz.mangyueba

import android.graphics.Bitmap
import android.net.Uri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import java.util.LinkedHashMap

/**
 * 扁平化整本书：把多个卷的所有页拼接成一条连续的"长画轴"。
 *
 * [pages] 里每个 [GlobalPage] 记着它归属哪一卷、该卷的第几页，以及精确展示高度。
 * 阅读器用一个 LazyColumn 渲染 [pages]，向上/向下滚动就是跨卷切换，
 * 中间没有任何"切换"动作——这是"无限画轴"无感跨卷的基础。
 */
class FlatBook(
    private val repository: ComicRepository,
    private val uris: List<String>,
    private val targetWidth: Int
) {
    /** 全局页（扁平化后的一页）。 */
    data class GlobalPage(
        val globalIndex: Int,
        val volumeIndex: Int,
        val pageInVolume: Int,
        val displayHeight: Int
    )

    /** 每一卷的全局起始页号 + 页数，用于全局页号 ↔ (卷, 页) 快速换算。 */
    data class VolumeRange(val start: Int, val count: Int) {
        val end: Int get() = start + count
    }

    val pages: List<GlobalPage> get() = _pages
    val ranges: List<VolumeRange> get() = _ranges
    val totalPages: Int get() = _pages.size

    /** 已扫描的卷数（渐进式预扫描：当前卷先扫，其余卷后台补全）。 */
    val scannedCount: Int get() = _scannedCount

    /** 是否已扫描完全部卷。 */
    val fullyScanned: Boolean get() = _scannedCount >= uris.size

    /** 某一卷是否已扫描（用于目录/跳转对未扫描卷的降级）。 */
    fun isScanned(volumeIndex: Int): Boolean = _scanned.getOrElse(volumeIndex) { false }

    private val _pages = ArrayList<GlobalPage>()
    private val _ranges = ArrayList<VolumeRange>(uris.size)
    private val _scanned = BooleanArray(uris.size)
    private var _scannedCount = 0

    /** 卷索引 → 全局起始页号。 */
    private val volumeStart = IntArray(uris.size)

    /**
     * 扫描并追加一卷：读取该卷每页的展示尺寸，拼到长画轴末尾。
     * 线程安全，可在后台协程反复调用；重复扫描同一卷会被忽略。
     * 注意：为保证全局页号连续，务必按卷索引升序扫描。
     */
    @Synchronized
    fun scanVolume(volumeIndex: Int) {
        if (volumeIndex !in uris.indices) return
        if (_scanned[volumeIndex]) return
        val uri = Uri.parse(uris[volumeIndex])
        // 打开该卷读取页尺寸；失败则该卷记 0 页，仍保留卷边界（避免后续卷错位）
        val dims: List<ReaderPage> = try {
            repository.openPagesCached(uri, targetWidth)
        } catch (_: Exception) {
            emptyList()
        }
        val start = _pages.size
        volumeStart[volumeIndex] = start
        for (pi in dims.indices) {
            _pages.add(GlobalPage(_pages.size, volumeIndex, pi, dims[pi].displayHeight))
        }
        _ranges.add(VolumeRange(start, dims.size))
        _scanned[volumeIndex] = true
        _scannedCount++
    }

    /** 升序扫描到（含）指定卷为止，供目录跳转到未扫描卷时临时补全。 */
    fun scanUpTo(volumeIndex: Int) {
        for (vi in 0..volumeIndex.coerceAtMost(uris.lastIndex)) {
            if (!_scanned[vi]) scanVolume(vi)
        }
    }

    /** 全局页号 → 卷索引。 */
    fun volumeOf(globalIndex: Int): Int {
        if (globalIndex < 0) return 0
        if (globalIndex >= pages.size) return uris.lastIndex.coerceAtLeast(0)
        return pages[globalIndex].volumeIndex
    }

    /** 卷索引 + 卷内页号 → 全局页号。 */
    fun globalIndex(volumeIndex: Int, pageInVolume: Int): Int {
        val v = volumeIndex.coerceIn(0, uris.lastIndex.coerceAtLeast(0))
        val start = volumeStart[v]
        val count = ranges.getOrNull(v)?.count ?: 0
        return start + pageInVolume.coerceIn(0, (count - 1).coerceAtLeast(0))
    }
}

/**
 * 卷会话池：按需打开/关闭各卷的文件句柄，最多同时持有 [capacity] 个卷。
 * 长画轴滚动跨卷时，解码某页需要它归属卷的 [ComicVolume]，这里负责复用与 LRU 淘汰，
 * 避免同时打开所有卷导致文件句柄和内存爆炸。
 */
class VolumePool(
    private val repository: ComicRepository,
    private val uris: List<String>,
    private val targetWidth: Int,
    private val scope: CoroutineScope,
    private val capacity: Int = 2
) {
    private class Entry(val volume: ComicVolume, val jobs: HashMap<Int, Deferred<Bitmap?>>)

    private val lock = Any()
    private val pool = LinkedHashMap<Int, Entry>()
    private var closed = false

    fun cacheKey(volumeIndex: Int, pageInVolume: Int): String =
        ComicRepository.cacheKey(Uri.parse(uris[volumeIndex]), pageInVolume)

    /** 取某卷的会话；不在池中则打开并淘汰最久未用的卷。 */
    private fun entryFor(volumeIndex: Int): Entry? {
        synchronized(lock) {
            if (closed) return null
            pool[volumeIndex]?.let {
                // 命中：移到末尾表示最近使用
                pool.remove(volumeIndex)
                pool[volumeIndex] = it
                return it
            }
        }
        // 未命中：在锁外打开新卷（openVolume 含文件复制等 IO，不能阻塞其他解码）
        val opened = try {
            repository.openVolume(Uri.parse(uris[volumeIndex]), targetWidth)
        } catch (_: Exception) {
            return null
        }
        val entry = Entry(opened, HashMap())
        synchronized(lock) {
            if (closed) {
                // 打开期间被关闭，直接释放
                try {
                    opened.close()
                } catch (_: Exception) {
                }
                return null
            }
            pool[volumeIndex] = entry
            // 超出容量：淘汰最久未用（链表头）
            while (pool.size > capacity) {
                val eldest = pool.entries.first()
                pool.remove(eldest.key)
                closeEntry(eldest.value)
            }
        }
        return entry
    }

    private fun closeEntry(entry: Entry) {
        entry.jobs.values.forEach { it.cancel() }
        entry.jobs.clear()
        try {
            entry.volume.close()
        } catch (_: Exception) {
            // 忽略关闭失败
        }
    }

    /** 解码某卷某页；带并发去重 + 磁盘二级缓存 + 内存缓存。 */
    suspend fun decode(volumeIndex: Int, pageInVolume: Int): Bitmap? {
        val key = cacheKey(volumeIndex, pageInVolume)
        ComicBitmapCache.get(key)?.let { return it }
        val entry = entryFor(volumeIndex) ?: return null
        val job = synchronized(lock) {
            entry.jobs[pageInVolume] ?: scope.async(Dispatchers.IO) {
                ComicBitmapCache.get(key)
                    ?: repository.readPageCache(Uri.parse(uris[volumeIndex]), pageInVolume)
                    ?: entry.volume.decode(pageInVolume)?.also {
                        ComicBitmapCache.put(key, it)
                        repository.writePageCache(Uri.parse(uris[volumeIndex]), pageInVolume, it)
                    }
            }.also { d ->
                entry.jobs[pageInVolume] = d
                d.invokeOnCompletion {
                    synchronized(lock) { entry.jobs.remove(pageInVolume) }
                }
            }
        }
        return job.await()
    }

    /**
     * 预热某页：发起解码但不等待结果（fire-and-forget）。
     * 预载相邻页时并发调用，避免顺序 await 阻塞；结果写入内存/磁盘缓存，
     * 真正的 PageItem 显示时用 [decode] 命中缓存即时返回。
     */
    fun prefetch(volumeIndex: Int, pageInVolume: Int) {
        val key = cacheKey(volumeIndex, pageInVolume)
        if (ComicBitmapCache.get(key) != null) return
        val entry = entryFor(volumeIndex) ?: return
        synchronized(lock) {
            if (entry.jobs.containsKey(pageInVolume)) return
            val d = scope.async(Dispatchers.IO) {
                ComicBitmapCache.get(key)
                    ?: repository.readPageCache(Uri.parse(uris[volumeIndex]), pageInVolume)
                    ?: entry.volume.decode(pageInVolume)?.also {
                        ComicBitmapCache.put(key, it)
                        repository.writePageCache(Uri.parse(uris[volumeIndex]), pageInVolume, it)
                    }
            }
            entry.jobs[pageInVolume] = d
            d.invokeOnCompletion {
                synchronized(lock) { entry.jobs.remove(pageInVolume) }
            }
        }
    }

    fun close() {
        val entries: List<Entry>
        synchronized(lock) {
            closed = true
            entries = pool.values.toList()
            pool.clear()
        }
        entries.forEach { closeEntry(it) }
    }
}
