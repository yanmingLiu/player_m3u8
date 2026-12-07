package com.ai3.player_m3u8.player_m3u8

import android.content.Context
import org.mockito.Mockito
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class M3u8CacheManagerTest {
    private val temporaryDirectories = mutableListOf<File>()

    @AfterTest
    fun tearDown() {
        temporaryDirectories.forEach { it.deleteRecursively() }
        temporaryDirectories.clear()
        M3u8CacheManager.configure(512L * 1024L * 1024L)
    }

    @Test
    fun resolveMediaDataSourceFactory_whenCacheNotReady_fallsBackToDirectWithoutBlocking() {
        val cacheDir = Files.createTempDirectory("cache_mgr_test").toFile().also {
            temporaryDirectories.add(it)
        }
        val context: Context = Mockito.mock(Context::class.java)
        Mockito.`when`(context.cacheDir).thenReturn(cacheDir)
        Mockito.`when`(context.applicationContext).thenReturn(context)

        M3u8CacheManager.clear(context)
        assertNull(M3u8CacheManager.cachedInstanceOrNull())

        val resolution = M3u8CacheManager.resolveMediaDataSourceFactory(
            context = context,
            headers = emptyMap(),
            cacheKey = "ep-1",
            preferNonBlocking = true,
        )

        assertFalse(resolution.usingDiskCache)
    }

    @Test
    fun configure_bumpingMaxSize_incrementsEpochAndInfoReportsDirectorySize() {
        val cacheDir = Files.createTempDirectory("cache_mgr_info_test").toFile().also {
            temporaryDirectories.add(it)
        }
        val mediaCacheDir = File(cacheDir, "player_m3u8_media_cache").apply { mkdirs() }
        File(mediaCacheDir, "chunk.bin").writeBytes(ByteArray(32))
        val context: Context = Mockito.mock(Context::class.java)
        Mockito.`when`(context.cacheDir).thenReturn(cacheDir)

        val beforeEpoch = M3u8CacheManager.currentEpoch()
        M3u8CacheManager.configure(8192L, maxConcurrentPrecacheTasks = 3)
        val afterEpoch = M3u8CacheManager.currentEpoch()

        assertTrue(afterEpoch > beforeEpoch)
        assertEquals(3, M3u8CacheManager.maxConcurrentPrecacheTasks())
        val info = M3u8CacheManager.info(context)
        assertEquals(8192L, info["maxSizeBytes"])
        assertEquals(32L, info["sizeBytes"])
    }
}
