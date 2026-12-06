package app.navi.sadatv.core.downloads

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadHelper
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import app.navi.sadatv.core.player.CleartextBlockedException
import app.navi.sadatv.core.player.OfflineMediaSourceProvider
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class DownloadNetworkPolicy(
    val allowCleartextHttp: Boolean,
    val userAgent: String? = null,
    val headers: Map<String, String> = emptyMap(),
)

/**
 * Thread-safe registry mapping active Media3 download IDs and source hosts/URIs
 * to their per-playlist transport policy (`allowCleartextHttp`, `User-Agent`, headers).
 * Defaults to fail-closed (`allowCleartextHttp = false`) if no policy is registered.
 */
class DownloadPolicyRegistry {
    private val byTaskId = ConcurrentHashMap<String, DownloadNetworkPolicy>()
    private val byUri = ConcurrentHashMap<String, DownloadNetworkPolicy>()
    private val byAuthority = ConcurrentHashMap<String, DownloadNetworkPolicy>()

    fun register(taskId: String, uri: String, policy: DownloadNetworkPolicy) {
        byTaskId[taskId] = policy
        byUri[uri] = policy
        uri.toHttpUrlOrNull()?.let { httpUrl ->
            byAuthority[authorityKey(httpUrl.host, httpUrl.port)] = policy
        }
    }

    fun unregister(taskId: String, uri: String? = null) {
        byTaskId.remove(taskId)
        if (uri != null) {
            byUri.remove(uri)
        }
    }

    fun resolveForUrl(url: okhttp3.HttpUrl, taskIdHeader: String? = null): DownloadNetworkPolicy? {
        if (!taskIdHeader.isNullOrBlank()) {
            byTaskId[taskIdHeader]?.let { return it }
        }
        byUri[url.toString()]?.let { return it }
        return byAuthority[authorityKey(url.host, url.port)]
    }

    private fun authorityKey(host: String, port: Int): String = "${host.lowercase()}:$port"
}

internal class DownloadPolicyInterceptor(
    private val policyRegistry: DownloadPolicyRegistry,
    private val defaultUserAgent: String,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        val taskIdHeader = original.header(HEADER_DOWNLOAD_TASK_ID)
        val policy = policyRegistry.resolveForUrl(original.url, taskIdHeader)

        if (original.url.scheme.equals("http", ignoreCase = true) && policy?.allowCleartextHttp != true) {
            throw CleartextBlockedException()
        }

        val builder = original.newBuilder()
        if (taskIdHeader != null) {
            builder.removeHeader(HEADER_DOWNLOAD_TASK_ID)
        }

        val effectiveUa = policy?.userAgent?.takeIf { it.isNotBlank() } ?: defaultUserAgent
        if (original.header("User-Agent").isNullOrBlank()) {
            builder.header("User-Agent", effectiveUa)
        }
        policy?.headers?.forEach { (name, value) ->
            if (name.isNotBlank() && !name.equals("User-Agent", ignoreCase = true)) {
                builder.header(name, value)
            }
        }
        return chain.proceed(builder.build())
    }

    companion object {
        const val HEADER_DOWNLOAD_TASK_ID = "X-Tivi-Download-Id"
    }
}

/**
 * Module-singleton holding the single [SimpleCache] (`NoOpCacheEvictor`),
 * [StandaloneDatabaseProvider], and Media3 [DownloadManager] instance so
 * downloads and offline playback share the exact same cache without lock collisions.
 */
@OptIn(UnstableApi::class)
class DownloadsMedia3Runtime private constructor(
    context: Context,
) {
    private val appContext = context.applicationContext

    val policyRegistry: DownloadPolicyRegistry = DownloadPolicyRegistry()

    val databaseProvider: StandaloneDatabaseProvider = StandaloneDatabaseProvider(appContext)

    val cacheDirectory: File = File(appContext.filesDir, CACHE_DIR_NAME).apply { mkdirs() }

    val simpleCache: SimpleCache = SimpleCache(
        cacheDirectory,
        NoOpCacheEvictor(),
        databaseProvider,
    )

    val okHttpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .addInterceptor(DownloadPolicyInterceptor(policyRegistry, DEFAULT_USER_AGENT))
        .build()

    val upstreamDataSourceFactory: DataSource.Factory = DefaultDataSource.Factory(
        appContext,
        OkHttpDataSource.Factory(okHttpClient).setUserAgent(DEFAULT_USER_AGENT),
    )

    val downloadExecutor: Executor = Executors.newFixedThreadPool(2)

    val downloadManager: DownloadManager = DownloadManager(
        appContext,
        databaseProvider,
        simpleCache,
        upstreamDataSourceFactory,
        downloadExecutor,
    ).apply {
        maxParallelDownloads = 2
    }

    val readOnlyCacheDataSourceFactory: CacheDataSource.Factory = CacheDataSource.Factory()
        .setCache(simpleCache)
        .setUpstreamDataSourceFactory(null)
        .setCacheWriteDataSinkFactory(null)
        .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

    companion object {
        private const val CACHE_DIR_NAME = "media3_offline_cache"
        private const val DEFAULT_USER_AGENT = "SadaTV/0.1.2"

        @Volatile
        private var instance: DownloadsMedia3Runtime? = null

        fun getInstance(context: Context): DownloadsMedia3Runtime {
            val existing = instance
            if (existing != null) return existing
            return synchronized(this) {
                instance ?: DownloadsMedia3Runtime(context.applicationContext).also {
                    instance = it
                }
            }
        }
    }
}

/**
 * Implements `:core:player`'s [OfflineMediaSourceProvider] using the module-singleton
 * [SimpleCache] and Media3 [DownloadManager] so offline HLS/DASH playback reuses
 * the exact single cache instance without cycle or lock collisions.
 */
@OptIn(UnstableApi::class)
class OfflineMediaSourceProviderImpl(
    context: Context,
) : OfflineMediaSourceProvider {
    private val runtime = DownloadsMedia3Runtime.getInstance(context.applicationContext)

    override fun createOfflineMediaSource(cacheKey: String, uri: String): MediaSource? {
        if (cacheKey.isBlank()) return null

        val completedDownload = runCatching {
            runtime.downloadManager.downloadIndex.getDownload(cacheKey)
        }.getOrNull()

        if (completedDownload != null && completedDownload.state == Download.STATE_COMPLETED) {
            return DownloadHelper.createMediaSource(
                completedDownload.request,
                runtime.readOnlyCacheDataSourceFactory,
            )
        }

        val hasCachedContent = runCatching {
            runtime.simpleCache.keys.contains(cacheKey) ||
                runtime.simpleCache.getCachedBytes(cacheKey, 0L, 1L) > 0L
        }.getOrDefault(false)

        if (hasCachedContent && uri.isNotBlank()) {
            val item = MediaItem.Builder()
                .setUri(uri)
                .setCustomCacheKey(cacheKey)
                .build()
            return DefaultMediaSourceFactory(runtime.readOnlyCacheDataSourceFactory)
                .createMediaSource(item)
        }

        return null
    }
}
