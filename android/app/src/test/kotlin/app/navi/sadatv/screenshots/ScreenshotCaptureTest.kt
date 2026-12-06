package app.navi.sadatv.screenshots

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.LiveTv
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.navi.sadatv.BuildConfig
import app.navi.sadatv.designsystem.SadaTvTheme
import app.navi.sadatv.feature.downloads.DownloadsDvrScreen
import app.navi.sadatv.feature.downloads.DownloadsDvrUiState
import app.navi.sadatv.feature.downloads.DownloadsHubTab
import app.navi.sadatv.feature.downloads.StorageSummaryUi
import app.navi.sadatv.feature.home.HomeScreen
import app.navi.sadatv.feature.home.HomeUiState
import app.navi.sadatv.feature.home.OnNowHighlight
import app.navi.sadatv.feature.live.LiveFilter
import app.navi.sadatv.feature.live.LiveScreen
import app.navi.sadatv.feature.live.LiveUiState
import app.navi.sadatv.feature.live.LiveViewMode
import app.navi.sadatv.feature.onboarding.EpgInputMode
import app.navi.sadatv.feature.onboarding.OnboardingScreen
import app.navi.sadatv.feature.onboarding.OnboardingSourceTab
import app.navi.sadatv.feature.onboarding.OnboardingUiState
import app.navi.sadatv.feature.settings.SettingsEffect
import app.navi.sadatv.feature.settings.SettingsScreen
import app.navi.sadatv.feature.settings.SettingsUiState
import app.navi.sadatv.feature.vod.VodCatalogMode
import app.navi.sadatv.feature.vod.VodCatalogScreen
import app.navi.sadatv.feature.vod.VodCatalogUiState
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import uniffi.tivi_core.AppSettings
import uniffi.tivi_core.BackupSummary
import uniffi.tivi_core.CatchupMode
import uniffi.tivi_core.CategoryItem
import uniffi.tivi_core.ChannelNowNext
import uniffi.tivi_core.ContinueWatchingItem
import uniffi.tivi_core.CustomGroup
import uniffi.tivi_core.DownloadMediaKind
import uniffi.tivi_core.DownloadStatus
import uniffi.tivi_core.DownloadSyncRule
import uniffi.tivi_core.DownloadTaskItem
import uniffi.tivi_core.DvrJob
import uniffi.tivi_core.DvrStatus
import uniffi.tivi_core.EpgProgram
import uniffi.tivi_core.LiveChannel
import uniffi.tivi_core.PlaylistKind
import uniffi.tivi_core.PlaylistSummary
import uniffi.tivi_core.RecentChannelItem
import uniffi.tivi_core.StreamKind
import uniffi.tivi_core.VodMovie
import uniffi.tivi_core.VodSortOrder
import java.io.File
import java.io.FileOutputStream
import java.util.TimeZone

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    application = Application::class,
    sdk = [35],
    qualifiers = "w412dp-h915dp-xxhdpi",
)
class ScreenshotCaptureTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var outputDir: File

    @Before
    fun setUp() {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        outputDir = resolveScreenshotsDir()
        outputDir.mkdirs()
    }

    @Test
    fun capture01Onboarding() {
        capture("01-onboarding.png") {
            OnboardingScreen(
                uiState = OnboardingUiState(
                    activeTab = OnboardingSourceTab.XTREAM,
                    playlistName = "Blender Open Streams",
                    serverUrl = "https://streams.example.org",
                    epgMode = EpgInputMode.URL,
                    customEpgUrl = "https://streams.example.org/xmltv.xml",
                ),
                canNavigateBack = false,
                onNavigateBack = {},
                onAction = {},
            )
        }
    }

    @Test
    fun capture02Home() {
        capture("02-home.png") {
            ScreenshotShell(selectedTabIndex = 0) {
                HomeScreen(
                    uiState = sampleHomeUiState(),
                    onAction = {},
                    onOpenSearch = {},
                    onOpenSettings = {},
                    onOpenOnboarding = {},
                    onOpenLiveTv = {},
                )
            }
        }
    }

    @Test
    fun capture03LiveEpg() {
        capture("03-live-epg.png") {
            ScreenshotShell(selectedTabIndex = 1) {
                LiveScreen(
                    uiState = sampleLiveEpgUiState(),
                    onAction = {},
                    onOpenSearch = {},
                    onOpenSettings = {},
                    onOpenMultiView = {},
                    onOpenOnboarding = {},
                )
            }
        }
    }

    @Test
    fun capture04VodCatalog() {
        capture("04-vod-catalog.png") {
            ScreenshotShell(selectedTabIndex = 2) {
                VodCatalogScreen(
                    uiState = sampleVodCatalogUiState(),
                    onAction = {},
                    onOpenMovieDetail = {},
                    onOpenSeriesDetail = {},
                    onOpenSearch = {},
                    onOpenSettings = {},
                    onOpenOnboarding = {},
                )
            }
        }
    }

    @Test
    fun capture05DownloadsDvr() {
        capture("05-downloads-dvr.png") {
            ScreenshotShell(selectedTabIndex = 4) {
                DownloadsDvrScreen(
                    uiState = sampleDownloadsDvrUiState(),
                    onAction = {},
                    onOpenSearch = {},
                    onOpenSettings = {},
                )
            }
        }
    }

    @Test
    fun capture06Settings() {
        capture(
            filename = "06-settings.png",
            afterRender = {
                composeRule.onNode(hasScrollToNodeAction())
                    .performScrollToNode(hasText("SadaTV v${BuildConfig.VERSION_NAME}"))
                composeRule.waitForIdle()
            },
        ) {
            SettingsScreen(
                uiState = sampleSettingsUiState(),
                effects = MutableSharedFlow<SettingsEffect>(),
                onAction = {},
                onExportBackup = { Result.success(ByteArray(0)) },
                onImportBackup = { _, _ ->
                    Result.success(
                        BackupSummary(
                            version = 1u,
                            exportedAt = FIXED_NOW_TS,
                            playlistCount = 2u,
                            customGroupCount = 2u,
                            virtualChannelCount = 1u,
                            favoriteCount = 4u,
                            historyCount = 8u,
                            syncRuleCount = 1u,
                        ),
                    )
                },
                onNavigateBack = {},
                onAddPlaylist = {},
                onEditPlaylist = {},
                onShowMessage = {},
            )
        }
    }

    private fun capture(
        filename: String,
        afterRender: () -> Unit = {},
        content: @Composable () -> Unit,
    ) {
        composeRule.setContent {
            SadaTvTheme(
                darkTheme = true,
                amoledBlack = true,
                dynamicColor = false,
            ) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    content()
                }
            }
        }
        composeRule.waitForIdle()
        afterRender()
        composeRule.waitForIdle()
        ShadowLooper.idleMainLooper()

        val decorView = composeRule.activity.window.decorView
        val width = decorView.width.coerceAtLeast(1)
        val height = decorView.height.coerceAtLeast(1)
        decorView.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
        )
        decorView.layout(0, 0, width, height)

        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        decorView.draw(canvas)

        val outFile = File(outputDir, filename)
        FileOutputStream(outFile).use { stream ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
        }
        bitmap.recycle()
    }

    companion object {
        // 2026-06-15T18:15:00Z UTC for crisp deterministic EPG times
        private const val FIXED_NOW_TS = 1_781_547_300L
        private const val FIXED_WINDOW_START_TS = 1_781_546_400L // 18:00 UTC
        private const val FIXED_WINDOW_END_TS = 1_781_568_000L // 00:00 UTC

        private fun resolveScreenshotsDir(): File {
            var cursor: File? = File(".").canonicalFile
            while (cursor != null) {
                if (File(cursor, "android/settings.gradle.kts").isFile) {
                    return File(cursor, "docs/screenshots")
                }
                cursor = cursor.parentFile
            }
            return File("docs/screenshots").canonicalFile
        }

        private fun samplePlaylists(): List<PlaylistSummary> = listOf(
            PlaylistSummary(
                id = "pl-open",
                name = "Blender Open Streams",
                kind = PlaylistKind.M3U,
                serverHost = "streams.example.org",
                hasCustomEpg = true,
                userAgent = null,
                epgOffsetMinutes = 0,
                allowCleartextHttp = false,
                liveCount = 24u,
                movieCount = 18u,
                seriesCount = 6u,
                lastRefreshedAt = FIXED_NOW_TS - 900L,
                lastEpgRefreshedAt = FIXED_NOW_TS - 900L,
                enabled = true,
            ),
            PlaylistSummary(
                id = "pl-demo",
                name = "Public HLS Demo",
                kind = PlaylistKind.M3U,
                serverHost = "demo.sadatv.local",
                hasCustomEpg = false,
                userAgent = null,
                epgOffsetMinutes = 0,
                allowCleartextHttp = false,
                liveCount = 4u,
                movieCount = 4u,
                seriesCount = 0u,
                lastRefreshedAt = FIXED_NOW_TS - 3600L,
                lastEpgRefreshedAt = null,
                enabled = true,
            ),
        )

        private fun sampleChannels(): List<LiveChannel> = listOf(
            LiveChannel(
                id = "ch-news",
                playlistId = "pl-open",
                providerStreamId = "101",
                categoryId = "cat-news",
                categoryName = "News",
                name = "News 24",
                streamNumber = 101,
                logoUrl = null,
                epgChannelId = "news24.epg",
                catchupMode = CatchupMode.DEFAULT,
                catchupDays = 3,
                isFavorite = true,
                isHidden = false,
                sortOrder = 1,
            ),
            LiveChannel(
                id = "ch-cinema",
                playlistId = "pl-open",
                providerStreamId = "102",
                categoryId = "cat-movies",
                categoryName = "Cinema",
                name = "Cinema HD",
                streamNumber = 102,
                logoUrl = null,
                epgChannelId = "cinemahd.epg",
                catchupMode = CatchupMode.DEFAULT,
                catchupDays = 3,
                isFavorite = true,
                isHidden = false,
                sortOrder = 2,
            ),
            LiveChannel(
                id = "ch-science",
                playlistId = "pl-open",
                providerStreamId = "103",
                categoryId = "cat-doc",
                categoryName = "Documentary",
                name = "Science Network",
                streamNumber = 103,
                logoUrl = null,
                epgChannelId = "science.epg",
                catchupMode = CatchupMode.NONE,
                catchupDays = 0,
                isFavorite = false,
                isHidden = false,
                sortOrder = 3,
            ),
            LiveChannel(
                id = "ch-sports",
                playlistId = "pl-open",
                providerStreamId = "104",
                categoryId = "cat-sports",
                categoryName = "Sports",
                name = "Sports One",
                streamNumber = 104,
                logoUrl = null,
                epgChannelId = "sports1.epg",
                catchupMode = CatchupMode.DEFAULT,
                catchupDays = 7,
                isFavorite = true,
                isHidden = false,
                sortOrder = 4,
            ),
            LiveChannel(
                id = "ch-open",
                playlistId = "pl-open",
                providerStreamId = "105",
                categoryId = "cat-doc",
                categoryName = "Open Media",
                name = "Blender Open TV",
                streamNumber = 105,
                logoUrl = null,
                epgChannelId = "blender.epg",
                catchupMode = CatchupMode.DEFAULT,
                catchupDays = 1,
                isFavorite = false,
                isHidden = false,
                sortOrder = 5,
            ),
        )

        private fun samplePrograms(channels: List<LiveChannel>): Map<String, List<EpgProgram>> {
            val s = FIXED_WINDOW_START_TS // 18:00 UTC
            return mapOf(
                channels[0].id to listOf(
                    EpgProgram("p-n2", channels[0].id, "news24.epg", "Evening Desk Live", "Live international coverage", "News", s, s + 3600L, true),
                    EpgProgram("p-n3", channels[0].id, "news24.epg", "Tech & Open Source", "FOSS ecosystems weekly", "News", s + 3600L, s + 7200L, false),
                ),
                channels[1].id to listOf(
                    EpgProgram("p-c2", channels[1].id, "cinemahd.epg", "Tears of Steel", "Sci-fi open cinema feature", "Cinema", s, s + 3600L, true),
                    EpgProgram("p-c3", channels[1].id, "cinemahd.epg", "Sintel", "Animated fantasy short", "Cinema", s + 3600L, s + 7200L, false),
                ),
                channels[2].id to listOf(
                    EpgProgram("p-s2", channels[2].id, "science.epg", "Orbital Telescopes", "Infrared star formation", "Science", s, s + 3600L, false),
                    EpgProgram("p-s3", channels[2].id, "science.epg", "Clean Energy Grids", "Battery storage at scale", "Science", s + 3600L, s + 7200L, false),
                ),
                channels[3].id to listOf(
                    EpgProgram("p-sp2", channels[3].id, "sports1.epg", "Alpine Rally Stage 4", "Live stage commentary", "Sports", s, s + 5400L, true),
                    EpgProgram("p-sp3", channels[3].id, "sports1.epg", "Post-Race Analysis", "Telemetry breakdown", "Sports", s + 5400L, s + 9000L, false),
                ),
                channels[4].id to listOf(
                    EpgProgram("p-b1", channels[4].id, "blender.epg", "Big Buck Bunny", "4K open animation showcase", "Animation", s, s + 2700L, true),
                    EpgProgram("p-b2", channels[4].id, "blender.epg", "Agent 327", "Operation Barbershop", "Animation", s + 2700L, s + 6300L, false),
                ),
            )
        }

        private fun sampleMovies(): List<VodMovie> = listOf(
            VodMovie(
                id = "vod-bbb",
                playlistId = "pl-open",
                providerStreamId = "m-1",
                categoryId = "cat-anim",
                categoryName = "Animation",
                title = "Big Buck Bunny",
                posterUrl = null,
                backdropUrl = null,
                plot = "A large and lovable rabbit deals with three tiny bullies in an open-source animated classic.",
                cast = "Blender Institute",
                genre = "Animation • Comedy",
                year = 2008,
                rating = 8.4,
                durationSecs = 596L,
                containerExtension = "mp4",
                isFavorite = true,
                resumePositionMs = 210_000L,
                durationMs = 596_000L,
                isWatched = false,
                isDownloaded = true,
                addedAt = FIXED_NOW_TS - 86_400L,
            ),
            VodMovie(
                id = "vod-tos",
                playlistId = "pl-open",
                providerStreamId = "m-2",
                categoryId = "cat-scifi",
                categoryName = "Sci-Fi",
                title = "Tears of Steel",
                posterUrl = null,
                backdropUrl = null,
                plot = "In a futuristic Amsterdam, warriors and scientists unite to save the world from robots.",
                cast = "Mango Open Movie Team",
                genre = "Sci-Fi • Action",
                year = 2012,
                rating = 8.1,
                durationSecs = 734L,
                containerExtension = "mp4",
                isFavorite = true,
                resumePositionMs = 0L,
                durationMs = 734_000L,
                isWatched = false,
                isDownloaded = false,
                addedAt = FIXED_NOW_TS - 43_200L,
            ),
            VodMovie(
                id = "vod-sintel",
                playlistId = "pl-open",
                providerStreamId = "m-3",
                categoryId = "cat-fantasy",
                categoryName = "Fantasy",
                title = "Sintel",
                posterUrl = null,
                backdropUrl = null,
                plot = "A lonely young woman embarks on a dangerous quest to find a baby dragon she befriended.",
                cast = "Durian Open Movie Team",
                genre = "Fantasy • Adventure",
                year = 2010,
                rating = 8.7,
                durationSecs = 888L,
                containerExtension = "mkv",
                isFavorite = false,
                resumePositionMs = 0L,
                durationMs = 888_000L,
                isWatched = true,
                isDownloaded = true,
                addedAt = FIXED_NOW_TS - 172_800L,
            ),
            VodMovie(
                id = "vod-spring",
                playlistId = "pl-open",
                providerStreamId = "m-4",
                categoryId = "cat-anim",
                categoryName = "Animation",
                title = "Spring",
                posterUrl = null,
                backdropUrl = null,
                plot = "A shepherd girl and her dog face ancient spirits to bring back the cycle of seasons.",
                cast = "Blender Studio",
                genre = "Animation • Fantasy",
                year = 2019,
                rating = 8.5,
                durationSecs = 464L,
                containerExtension = "mp4",
                isFavorite = false,
                resumePositionMs = 0L,
                durationMs = 464_000L,
                isWatched = false,
                isDownloaded = false,
                addedAt = FIXED_NOW_TS - 7_200L,
            ),
        )

        private fun sampleHomeUiState(): HomeUiState {
            val channels = sampleChannels()
            val programs = samplePrograms(channels)
            val movies = sampleMovies()
            val favorites = channels.filter { it.isFavorite }
            val nowNextMap = favorites.associate { ch ->
                val list = programs[ch.id].orEmpty()
                val nowProg = list.firstOrNull { it.startTs <= FIXED_NOW_TS && it.endTs > FIXED_NOW_TS }
                val nextProg = list.firstOrNull { it.startTs >= FIXED_NOW_TS }
                ch.id to ChannelNowNext(ch.id, nowProg, nextProg)
            }
            val highlights = listOfNotNull(
                programs[channels[1].id]?.getOrNull(1)?.let { OnNowHighlight(channels[1], it) },
                programs[channels[0].id]?.getOrNull(1)?.let { OnNowHighlight(channels[0], it) },
                programs[channels[3].id]?.getOrNull(1)?.let { OnNowHighlight(channels[3], it) },
            )
            return HomeUiState(
                isLoading = false,
                isRefreshing = false,
                hasPlaylists = true,
                continueWatching = listOf(
                    ContinueWatchingItem(
                        streamId = "vod-bbb",
                        playlistId = "pl-open",
                        kind = StreamKind.MOVIE,
                        title = "Big Buck Bunny",
                        subtitle = "Animation • 10m",
                        artworkUrl = null,
                        seriesId = null,
                        positionMs = 210_000L,
                        durationMs = 596_000L,
                        lastWatchedAt = FIXED_NOW_TS - 1_800L,
                    ),
                    ContinueWatchingItem(
                        streamId = "vod-tos",
                        playlistId = "pl-open",
                        kind = StreamKind.MOVIE,
                        title = "Tears of Steel",
                        subtitle = "Sci-Fi • 12m",
                        artworkUrl = null,
                        seriesId = null,
                        positionMs = 340_000L,
                        durationMs = 734_000L,
                        lastWatchedAt = FIXED_NOW_TS - 7_200L,
                    ),
                ),
                favoriteChannels = favorites,
                favoriteNowNextByChannelId = nowNextMap,
                recentChannels = listOf(
                    RecentChannelItem(channels[0], FIXED_NOW_TS - 600L, programs[channels[0].id]?.getOrNull(1)),
                    RecentChannelItem(channels[2], FIXED_NOW_TS - 3_600L, programs[channels[2].id]?.getOrNull(1)),
                ),
                onNowHighlights = highlights,
                newlyAddedVod = movies,
                nowTs = FIXED_NOW_TS,
            )
        }

        private fun sampleLiveEpgUiState(): LiveUiState {
            val channels = sampleChannels()
            val programs = samplePrograms(channels)
            val nowNext = channels.associate { ch ->
                val list = programs[ch.id].orEmpty()
                ch.id to ChannelNowNext(
                    ch.id,
                    list.firstOrNull { it.startTs <= FIXED_NOW_TS && it.endTs > FIXED_NOW_TS },
                    list.firstOrNull { it.startTs >= FIXED_NOW_TS },
                )
            }
            return LiveUiState(
                playlists = samplePlaylists(),
                categories = listOf(
                    CategoryItem("cat-news", "pl-open", StreamKind.LIVE, "News", 6u, 1, isHidden = false, isLocked = false),
                    CategoryItem("cat-movies", "pl-open", StreamKind.LIVE, "Cinema", 8u, 2, isHidden = false, isLocked = false),
                    CategoryItem("cat-sports", "pl-open", StreamKind.LIVE, "Sports", 5u, 3, isHidden = false, isLocked = false),
                    CategoryItem("cat-doc", "pl-open", StreamKind.LIVE, "Science", 5u, 4, isHidden = false, isLocked = false),
                ),
                customGroups = listOf(
                    CustomGroup("grp-fav", "Weekend Picks", 1, 4u, isHidden = false, isLocked = false),
                ),
                selectedFilter = LiveFilter.All,
                viewMode = LiveViewMode.EPG_GUIDE,
                channels = channels,
                isLoading = false,
                nowNextByChannelId = nowNext,
                epgWindowStartTs = FIXED_WINDOW_START_TS,
                epgWindowEndTs = FIXED_WINDOW_END_TS,
                epgNowTs = FIXED_NOW_TS,
                epgProgramsByChannelId = programs,
                epgLoadedChannelIds = channels.map { it.id }.toSet(),
            )
        }

        private fun sampleVodCatalogUiState(): VodCatalogUiState = VodCatalogUiState(
            mode = VodCatalogMode.MOVIES,
            playlists = samplePlaylists().take(1),
            categories = listOf(
                CategoryItem("cat-anim", "pl-open", StreamKind.MOVIE, "Animation", 8u, 1, isHidden = false, isLocked = false),
                CategoryItem("cat-scifi", "pl-open", StreamKind.MOVIE, "Sci-Fi", 6u, 2, isHidden = false, isLocked = false),
                CategoryItem("cat-fantasy", "pl-open", StreamKind.MOVIE, "Fantasy", 4u, 3, isHidden = false, isLocked = false),
            ),
            sortOrder = VodSortOrder.ADDED_DESC,
            movies = sampleMovies(),
            isLoading = false,
        )

        private fun sampleDownloadsDvrUiState(): DownloadsDvrUiState = DownloadsDvrUiState(
            selectedTab = DownloadsHubTab.TRANSFERS,
            isLoading = false,
            activeDownloads = listOf(
                DownloadTaskItem(
                    id = "dl-1",
                    playlistId = "pl-open",
                    streamId = "vod-tos",
                    seriesId = null,
                    title = "Tears of Steel (4K)",
                    subtitle = "Sci-Fi • MP4",
                    kind = DownloadMediaKind.MOVIE,
                    status = DownloadStatus.DOWNLOADING,
                    bytesDownloaded = 412L * 1024L * 1024L,
                    totalBytes = 640L * 1024L * 1024L,
                    localUri = null,
                    errorReason = null,
                    createdAt = FIXED_NOW_TS - 300L,
                    updatedAt = FIXED_NOW_TS - 5L,
                ),
                DownloadTaskItem(
                    id = "dl-2",
                    playlistId = "pl-open",
                    streamId = "vod-spring",
                    seriesId = null,
                    title = "Spring (Open Movie)",
                    subtitle = "Animation • MP4",
                    kind = DownloadMediaKind.MOVIE,
                    status = DownloadStatus.PAUSED,
                    bytesDownloaded = 128L * 1024L * 1024L,
                    totalBytes = 320L * 1024L * 1024L,
                    localUri = null,
                    errorReason = null,
                    createdAt = FIXED_NOW_TS - 1_200L,
                    updatedAt = FIXED_NOW_TS - 600L,
                ),
            ),
            completedDownloads = listOf(
                DownloadTaskItem(
                    id = "dl-3",
                    playlistId = "pl-open",
                    streamId = "vod-bbb",
                    seriesId = null,
                    title = "Big Buck Bunny",
                    subtitle = "Offline ready",
                    kind = DownloadMediaKind.MOVIE,
                    status = DownloadStatus.COMPLETED,
                    bytesDownloaded = 280L * 1024L * 1024L,
                    totalBytes = 280L * 1024L * 1024L,
                    localUri = "/offline/bbb.mp4",
                    errorReason = null,
                    createdAt = FIXED_NOW_TS - 86_400L,
                    updatedAt = FIXED_NOW_TS - 86_000L,
                ),
            ),
            syncRules = listOf(
                DownloadSyncRule(
                    seriesId = "ser-open",
                    playlistId = "pl-open",
                    seriesTitle = "Blender Studio Shorts",
                    enabled = true,
                    keepUnwatchedCount = 3u,
                    deleteWatched = true,
                    wifiOnly = true,
                    updatedAt = FIXED_NOW_TS - 3_600L,
                ),
            ),
            dvrJobs = listOf(
                DvrJob(
                    id = "dvr-1",
                    playlistId = "pl-open",
                    channelId = "ch-sports",
                    channelName = "Sports One",
                    programId = "p-sp2",
                    title = "Alpine Rally Stage 4",
                    startTs = FIXED_NOW_TS - 600L,
                    endTs = FIXED_NOW_TS + 4_800L,
                    status = DvrStatus.RECORDING,
                    bytesRecorded = 520L * 1024L * 1024L,
                    localUri = null,
                    errorReason = null,
                    createdAt = FIXED_NOW_TS - 600L,
                ),
            ),
            storage = StorageSummaryUi(
                freeBytes = 42L * 1024L * 1024L * 1024L,
                reserveBytes = 2L * 1024L * 1024L * 1024L,
                downloadsBytes = 820L * 1024L * 1024L,
                dvrBytes = 520L * 1024L * 1024L,
            ),
        )

        private fun sampleSettingsUiState(): SettingsUiState = SettingsUiState(
            isLoading = false,
            isBusy = false,
            settings = AppSettings(
                amoledBlack = true,
                storageReserveBytes = 2_147_483_648L,
                dvrMaxDurationSecs = 14_400L,
                bufferMinMs = 15_000,
                bufferMaxMs = 50_000,
                biometricLockEnabled = true,
                eqPreset = "Cinema",
            ),
            playlists = samplePlaylists(),
            customGroups = listOf(
                CustomGroup("grp-fav", "Weekend Picks", 1, 4u, isHidden = false, isLocked = false),
            ),
            categories = listOf(
                CategoryItem("cat-news", "pl-open", StreamKind.LIVE, "News", 6u, 1, isHidden = false, isLocked = false),
            ),
            hasPinConfigured = true,
            isUnlockedSession = false,
        )
    }
}

private data class NavTab(
    val label: String,
    val icon: ImageVector,
)

private val SHELL_TABS = listOf(
    NavTab("Home", Icons.Rounded.Home),
    NavTab("Live", Icons.Rounded.LiveTv),
    NavTab("Movies", Icons.Rounded.Movie),
    NavTab("Series", Icons.Rounded.Tv),
    NavTab("Downloads", Icons.Rounded.Download),
)

@Composable
private fun ScreenshotShell(
    selectedTabIndex: Int,
    content: @Composable () -> Unit,
) {
    Scaffold(
        modifier = Modifier.fillMaxSize(),
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        bottomBar = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(28.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    tonalElevation = 6.dp,
                    shadowElevation = 8.dp,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    NavigationBar(
                        containerColor = Color.Transparent,
                        windowInsets = WindowInsets(0, 0, 0, 0),
                    ) {
                        SHELL_TABS.forEachIndexed { idx, tab ->
                            NavigationBarItem(
                                selected = idx == selectedTabIndex,
                                onClick = {},
                                icon = {
                                    Icon(
                                        imageVector = tab.icon,
                                        contentDescription = tab.label,
                                    )
                                },
                                label = {
                                    Text(
                                        text = tab.label,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                                alwaysShowLabel = true,
                            )
                        }
                    }
                }
            }
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            content()
        }
    }
}
