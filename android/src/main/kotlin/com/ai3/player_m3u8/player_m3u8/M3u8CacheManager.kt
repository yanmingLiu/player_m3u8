package com.ai3.player_m3u8.player_m3u8

import android.content.Context
import android.os.Looper
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheKeyFactory
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import java.io.File
import java.net.URI
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal object M3u8CacheManager {
    private const val CACHE_DIRECTORY_NAME = "player_m3u8_media_cache"
    private const val DEFAULT_MAX_CACHE_BYTES = 512L * 1024L * 1024L

    private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "player_m3u8_cache_io").apply { isDaemon = true }
    }
    private val cacheLock = Any()
    private val simpleCacheRef = AtomicReference<SimpleCache?>(null)
    private val cacheEpoch = AtomicLong(0L)

    @Volatile
    private var maxCacheBytes = DEFAULT_MAX_CACHE_BYTES

    @Volatile
    private var maxConcurrentPrecacheTasks = 2

    data class MediaDataSourceResolution(
        val factory: DataSource.Factory,
        val usingDiskCache: Boolean,
    )

    fun submitIo(task: () -> Unit) {
        ioExecutor.execute(task)
    }

    fun cachedInstanceOrNull(): SimpleCache? = simpleCacheRef.get()

    fun currentEpoch(): Long = cacheEpoch.get()

    fun warmUpAsync(context: Context) {
        if (simpleCacheRef.get() != null) {
            return
        }
        val appContext = context.applicationContext ?: context
        val expectedEpoch = cacheEpoch.get()
        submitIo {
            if (simpleCacheRef.get() != null || cacheEpoch.get() != expectedEpoch) {
                return@submitIo
            }
            val startNs = System.nanoTime()
            synchronized(cacheLock) {
                if (simpleCacheRef.get() != null || cacheEpoch.get() != expectedEpoch) {
                    return@synchronized
                }
                val created = createSimpleCache(appContext)
                if (cacheEpoch.get() == expectedEpoch) {
                    simpleCacheRef.set(created)
                    val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                    M3u8Log.info("cacheWarmUp elapsedMs=$elapsedMs maxSizeBytes=$maxCacheBytes")
                } else {
                    runCatching { created.release() }
                }
            }
        }
    }

    fun cache(context: Context): SimpleCache {
        simpleCacheRef.get()?.let { return it }
        val appContext = context.applicationContext ?: context
        return synchronized(cacheLock) {
            simpleCacheRef.get() ?: createSimpleCache(appContext).also {
                simpleCacheRef.set(it)
            }
        }
    }

    fun configure(maxSizeBytes: Long, maxConcurrentPrecacheTasks: Int = this.maxConcurrentPrecacheTasks) {
        require(maxSizeBytes > 0L) { "maxSizeBytes must be greater than zero." }
        require(maxConcurrentPrecacheTasks > 0) {
            "maxConcurrentPrecacheTasks must be greater than zero."
        }
        val startNs = System.nanoTime()
        synchronized(cacheLock) {
            if (maxCacheBytes != maxSizeBytes) {
                cacheEpoch.incrementAndGet()
                val oldCache = simpleCacheRef.getAndSet(null)
                oldCache?.let { runCatching { it.release() } }
            }
            maxCacheBytes = maxSizeBytes
            this.maxConcurrentPrecacheTasks = maxConcurrentPrecacheTasks
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        M3u8Log.info(
            "cacheConfigure maxSizeBytes=$maxSizeBytes " +
                "maxConcurrent=$maxConcurrentPrecacheTasks elapsedMs=$elapsedMs",
        )
    }

    fun maxConcurrentPrecacheTasks(): Int = maxConcurrentPrecacheTasks

    fun maxSizeBytes(): Long = maxCacheBytes

    fun clear(context: Context) {
        val startNs = System.nanoTime()
        synchronized(cacheLock) {
            cacheEpoch.incrementAndGet()
            val oldCache = simpleCacheRef.getAndSet(null)
            oldCache?.let { runCatching { it.release() } }
            cacheDirectory(context).deleteRecursively()
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        M3u8Log.info("cacheClear elapsedMs=$elapsedMs")
    }

    fun info(context: Context): Map<String, Long> {
        val startNs = System.nanoTime()
        val configuredMaxCacheBytes = maxCacheBytes
        val sizeBytes = directorySize(cacheDirectory(context))
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        M3u8Log.info("cacheInfo sizeBytes=$sizeBytes elapsedMs=$elapsedMs")
        return mapOf(
            "maxSizeBytes" to configuredMaxCacheBytes,
            "sizeBytes" to sizeBytes,
        )
    }

    fun sourceInfo(
        context: Context,
        url: String,
        headers: Map<String, String>,
        cacheKey: String?,
    ): Map<String, Long> {
        val startNs = System.nanoTime()
        val cache = cache(context)
        val keys = matchingKeys(cache, url, headers, cacheKey)
        val size = keys.sumOf { key ->
            cache.getCachedSpans(key).sumOf { it.length }
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        M3u8Log.info("cacheSourceInfo sizeBytes=$size elapsedMs=$elapsedMs")
        return mapOf(
            "maxSizeBytes" to maxCacheBytes,
            "sizeBytes" to size.coerceAtLeast(0L),
        )
    }

    fun clearSource(
        context: Context,
        url: String,
        headers: Map<String, String>,
        cacheKey: String?,
    ) {
        val startNs = System.nanoTime()
        val cache = cache(context)
        matchingKeys(cache, url, headers, cacheKey).forEach { key ->
            cache.removeResource(key)
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        M3u8Log.info("cacheClearSource elapsedMs=$elapsedMs")
    }

    fun resolveMediaDataSourceFactory(
        context: Context,
        headers: Map<String, String>,
        cacheKey: String? = null,
        preferNonBlocking: Boolean = true,
    ): MediaDataSourceResolution {
        val nonBlocking = preferNonBlocking || isMainThread()
        if (nonBlocking) {
            val readyCache = simpleCacheRef.get()
            if (readyCache == null) {
                warmUpAsync(context)
                M3u8Log.info("cacheNotReady fallback=direct")
                return MediaDataSourceResolution(
                    factory = DefaultDataSource.Factory(context, httpDataSourceFactory(headers)),
                    usingDiskCache = false,
                )
            }
            return MediaDataSourceResolution(
                factory = cacheDataSourceFactory(context, readyCache, headers, cacheKey),
                usingDiskCache = true,
            )
        }
        return MediaDataSourceResolution(
            factory = cacheDataSourceFactory(context, cache(context), headers, cacheKey),
            usingDiskCache = true,
        )
    }

    fun mediaDataSourceFactory(
        context: Context,
        headers: Map<String, String>,
        cacheKey: String? = null,
        preferNonBlocking: Boolean = true,
    ): DataSource.Factory {
        return resolveMediaDataSourceFactory(
            context = context,
            headers = headers,
            cacheKey = cacheKey,
            preferNonBlocking = preferNonBlocking,
        ).factory
    }

    fun downloadDataSourceFactory(
        context: Context,
        headers: Map<String, String>,
        cacheKey: String? = null,
    ): CacheDataSource.Factory {
        return cacheDataSourceFactory(context, cache(context), headers, cacheKey)
    }

    private fun cacheDataSourceFactory(
        context: Context,
        cache: SimpleCache,
        headers: Map<String, String>,
        cacheKey: String?,
    ): CacheDataSource.Factory {
        return CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(
                DefaultDataSource.Factory(context, httpDataSourceFactory(headers)),
            )
            .setCacheKeyFactory(headerAwareCacheKeyFactory(headers, cacheKey))
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }

    private fun createSimpleCache(context: Context): SimpleCache {
        val startNs = System.nanoTime()
        val cache = SimpleCache(
            cacheDirectory(context),
            LeastRecentlyUsedCacheEvictor(maxCacheBytes),
            StandaloneDatabaseProvider(context),
        )
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        M3u8Log.info("simpleCacheInit elapsedMs=$elapsedMs")
        return cache
    }

    fun cacheKey(uri: String, headers: Map<String, String>, cacheKey: String? = null): String {
        if (!cacheKey.isNullOrBlank()) {
            return "$cacheKey\n${resourceIdentity(uri)}"
        }
        val headerIdentity = headers
            .toSortedMap(String.CASE_INSENSITIVE_ORDER)
            .entries
            .joinToString(separator = "\n") { (key, value) ->
                "${key.lowercase()}=$value"
            }
        return "$uri\n$headerIdentity"
    }

    fun hasCachedData(
        context: Context,
        uri: String,
        headers: Map<String, String>,
        cacheKey: String? = null,
    ): Boolean {
        return cache(context).getCachedSpans(cacheKey(uri, headers, cacheKey)).isNotEmpty()
    }

    private fun isMainThread(): Boolean {
        return runCatching { Looper.myLooper() == Looper.getMainLooper() }.getOrDefault(false)
    }

    private fun headerAwareCacheKeyFactory(
        headers: Map<String, String>,
        cacheKey: String?,
    ): CacheKeyFactory {
        return CacheKeyFactory { dataSpec: DataSpec ->
            cacheKey(dataSpec.uri.toString(), headers, cacheKey)
        }
    }

    private fun matchingKeys(
        cache: SimpleCache,
        url: String,
        headers: Map<String, String>,
        cacheKey: String?,
    ): Set<String> {
        if (!cacheKey.isNullOrBlank()) {
            val prefix = "$cacheKey\n"
            return cache.keys.filter { it.startsWith(prefix) }.toSet()
        }
        return setOf(cacheKey(url, headers, null))
    }

    private fun resourceIdentity(uri: String): String {
        return runCatching {
            val parsed = URI(uri)
            parsed.rawPath?.takeIf { it.isNotBlank() } ?: uri.substringBefore('?').substringBefore('#')
        }.getOrElse {
            uri.substringBefore('?').substringBefore('#')
        }
    }

    private fun httpDataSourceFactory(headers: Map<String, String>): DefaultHttpDataSource.Factory {
        val factory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
        if (headers.isNotEmpty()) {
            factory.setDefaultRequestProperties(headers)
        }
        return factory
    }

    private fun cacheDirectory(context: Context): File {
        return File(context.cacheDir, CACHE_DIRECTORY_NAME)
    }

    private fun directorySize(file: File): Long {
        if (!file.exists()) return 0L
        if (file.isFile) return file.length()
        return file.listFiles()?.sumOf { directorySize(it) } ?: 0L
    }
}
