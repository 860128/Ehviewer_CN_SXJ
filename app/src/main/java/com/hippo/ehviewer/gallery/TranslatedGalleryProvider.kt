package com.hippo.ehviewer.gallery

import android.os.SystemClock
import com.hippo.ehviewer.translate.MangaTranslationStore
import com.hippo.lib.glgallery.GalleryProvider
import com.hippo.lib.glview.image.ImageWrapper
import com.hippo.lib.glview.view.GLRoot
import com.hippo.lib.image.Image
import com.hippo.lib.yorozuya.IOUtils
import com.hippo.unifile.UniFile
import com.hippo.util.IoThreadPoolExecutor
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * 包装任意 [GalleryProvider2]（在线/本地/压缩包），在不修改原图的前提下优先展示已缓存的中文译图，并支持一键切回原文。
 */
class TranslatedGalleryProvider(
    private val delegate: GalleryProvider2,
    private val store: MangaTranslationStore,
    val galleryKey: String,
    showTranslatedInitially: Boolean = true
) : GalleryProvider2(), GalleryProvider.Listener {

    @Volatile
    var isShowTranslated: Boolean = showTranslatedInitially
        private set

    private val pendingTranslatedIndexes = Collections.synchronizedSet(HashSet<Int>())
    private val failedOriginalPages = Collections.synchronizedSet(HashSet<Int>())
    private val generation = AtomicInteger(0)

    fun isShowingTranslatedPage(index: Int): Boolean {
        return isShowTranslated && index >= 0 && store.hasTranslatedPage(galleryKey, index)
    }

    fun setShowTranslated(show: Boolean) {
        if (isShowTranslated == show) {
            return
        }
        isShowTranslated = show
        generation.incrementAndGet()
        pendingTranslatedIndexes.clear()
        clearCache()
        notifyPagesRefresh()
    }

    fun notifyPageTranslated(index: Int) {
        removeCache(index)
        notifyDataChanged(index)
    }

    fun saveOriginalPage(index: Int, destFile: File): Boolean {
        val parent = destFile.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val uniFile = UniFile.fromFile(destFile) ?: return false
        return delegate.save(index, uniFile)
    }

    /**
     * 读取并导出原图；若是在线本子且该页尚未下载完成，主动触发下载并等待就绪（本地已下载本子会立即返回）。
     */
    fun saveOriginalPageWaitReady(
        index: Int,
        destFile: File,
        timeoutMs: Long = 25_000L,
        isCancelled: () -> Boolean = { false }
    ): Boolean {
        if (saveOriginalPage(index, destFile) && destFile.isFile && destFile.length() > 0L) {
            return true
        }
        val ehDelegate = delegate as? EhGalleryProvider ?: return false
        failedOriginalPages.remove(index)
        ehDelegate.requestPageDownloadOnly(index)

        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline && !isCancelled()) {
            try {
                Thread.sleep(250L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
            if (isCancelled()) {
                break
            }
            if (saveOriginalPage(index, destFile) && destFile.isFile && destFile.length() > 0L) {
                return true
            }
            if (failedOriginalPages.contains(index)) {
                return false
            }
        }
        ehDelegate.cancelRequest(index)
        return false
    }

    override fun start() {
        super.start()
        delegate.setListener(this)
        delegate.start()
    }

    override fun stop() {
        generation.incrementAndGet()
        pendingTranslatedIndexes.clear()
        failedOriginalPages.clear()
        delegate.setListener(null)
        delegate.stop()
        super.stop()
    }

    override fun setGLRoot(glRoot: GLRoot?) {
        super.setGLRoot(glRoot)
        delegate.setGLRoot(glRoot)
    }

    override fun size(): Int = delegate.size()

    override fun getStartPage(): Int = delegate.getStartPage()

    override fun putStartPage(page: Int) {
        delegate.putStartPage(page)
    }

    override fun getImageFilename(index: Int): String = delegate.getImageFilename(index)

    override fun getError(): String? = delegate.getError()

    override fun removeCache(index: Int) {
        super.removeCache(index)
        delegate.removeCache(index)
    }

    override fun clearCache() {
        super.clearCache()
        delegate.clearCache()
    }

    override fun onRequest(index: Int) {
        if (tryServeTranslatedPage(index, forceOriginalOnMiss = false)) {
            return
        }
        delegate.request(index)
    }

    override fun onForceRequest(index: Int) {
        if (tryServeTranslatedPage(index, forceOriginalOnMiss = true)) {
            return
        }
        delegate.forceRequest(index)
    }

    override fun onCancelRequest(index: Int) {
        pendingTranslatedIndexes.remove(index)
        delegate.cancelRequest(index)
    }

    private fun tryServeTranslatedPage(index: Int, forceOriginalOnMiss: Boolean): Boolean {
        if (!isShowTranslated || !store.hasTranslatedPage(galleryKey, index)) {
            return false
        }
        val file = store.getTranslatedFile(galleryKey, index)
        if (!file.isFile || file.length() <= 0L) {
            return false
        }
        val capturedGen = generation.get()
        pendingTranslatedIndexes.add(index)
        IoThreadPoolExecutor.instance.execute {
            if (!pendingTranslatedIndexes.contains(index) || capturedGen != generation.get() || !isShowTranslated) {
                pendingTranslatedIndexes.remove(index)
                if (capturedGen == generation.get() && !isShowTranslated) {
                    if (forceOriginalOnMiss) {
                        delegate.forceRequest(index)
                    } else {
                        delegate.request(index)
                    }
                }
                return@execute
            }
            var image: Image? = null
            var fis: FileInputStream? = null
            try {
                fis = FileInputStream(file)
                image = Image.decode(fis, false)
            } catch (_: Exception) {
                image = null
            } finally {
                IOUtils.closeQuietly(fis)
            }

            val stillWanted = pendingTranslatedIndexes.remove(index) &&
                capturedGen == generation.get() &&
                isShowTranslated
            when {
                image != null && stillWanted -> notifyPageSucceed(index, image)
                image != null -> {
                    // Request was cancelled or user toggled back to original during decode: do not populate mImageCache
                    image.recycle()
                }
                else -> {
                    store.deleteTranslatedPage(galleryKey, index)
                    if (capturedGen == generation.get()) {
                        if (forceOriginalOnMiss) {
                            delegate.forceRequest(index)
                        } else {
                            delegate.request(index)
                        }
                    }
                }
            }
        }
        return true
    }

    override fun save(index: Int, file: UniFile): Boolean {
        if (isShowingTranslatedPage(index)) {
            val translated = store.getTranslatedFile(galleryKey, index)
            if (copyFileToUniFile(translated, file)) {
                return true
            }
        }
        return delegate.save(index, file)
    }

    override fun save(index: Int, dir: UniFile, filename: String): UniFile? {
        if (isShowingTranslatedPage(index)) {
            val translated = store.getTranslatedFile(galleryKey, index)
            val dst = dir.subFile("$filename.jpg")
            if (dst != null && copyFileToUniFile(translated, dst)) {
                return dst
            }
        }
        return delegate.save(index, dir, filename)
    }

    private fun copyFileToUniFile(src: File, dst: UniFile): Boolean {
        if (!src.isFile) {
            return false
        }
        var input: FileInputStream? = null
        var output: java.io.OutputStream? = null
        return try {
            input = FileInputStream(src)
            output = dst.openOutputStream()
            IOUtils.copy(input, output)
            true
        } catch (_: IOException) {
            false
        } finally {
            IOUtils.closeQuietly(input)
            IOUtils.closeQuietly(output)
        }
    }

    // GalleryProvider.Listener callbacks from delegate
    override fun onDataChanged() {
        notifyDataChanged()
    }

    override fun onDataChanged(index: Int) {
        notifyDataChanged(index)
    }

    override fun onPagesRefresh() {
        notifyPagesRefresh()
    }

    override fun onPageWait(index: Int) {
        if (!isShowingTranslatedPage(index)) {
            notifyPageWait(index)
        }
    }

    override fun onPagePercent(index: Int, percent: Float) {
        if (!isShowingTranslatedPage(index)) {
            notifyPagePercent(index, percent)
        }
    }

    override fun onPageSucceed(index: Int, image: ImageWrapper) {
        failedOriginalPages.remove(index)
        if (!isShowingTranslatedPage(index)) {
            notifyPageSucceed(index, image)
        }
    }

    override fun onPageFailed(index: Int, error: String?) {
        failedOriginalPages.add(index)
        if (!isShowingTranslatedPage(index)) {
            notifyPageFailed(index, error)
        }
    }
}
