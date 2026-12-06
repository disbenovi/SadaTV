package app.navi.sadatv.navigation

import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.LiveTv
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import app.navi.sadatv.SadaTvApp
import app.navi.sadatv.PipLifecycleBridge
import app.navi.sadatv.core.player.ActivePlaybackInfo
import app.navi.sadatv.core.player.PlaybackLoadState
import app.navi.sadatv.feature.downloads.AppDownloadsDvrGateway
import app.navi.sadatv.feature.downloads.DownloadsDvrEffect
import app.navi.sadatv.feature.downloads.DownloadsDvrScreen
import app.navi.sadatv.feature.downloads.DownloadsDvrViewModel
import app.navi.sadatv.feature.home.HomeEffect
import app.navi.sadatv.feature.home.HomeScreen
import app.navi.sadatv.feature.home.HomeViewModel
import app.navi.sadatv.feature.home.RustHomeRepository
import app.navi.sadatv.feature.live.LiveAction
import app.navi.sadatv.feature.live.LiveEffect
import app.navi.sadatv.feature.live.LiveScreen
import app.navi.sadatv.feature.live.LiveViewModel
import app.navi.sadatv.feature.live.RustLiveRepository
import app.navi.sadatv.feature.onboarding.OnboardingScreen
import app.navi.sadatv.feature.onboarding.OnboardingViewModel
import app.navi.sadatv.feature.onboarding.RustPlaylistOnboardingGateway
import app.navi.sadatv.feature.player.MultiViewScreen
import app.navi.sadatv.feature.player.PlayerScreen
import app.navi.sadatv.feature.search.RustSearchRepository
import app.navi.sadatv.feature.search.SearchScreen
import app.navi.sadatv.feature.search.SearchViewModel
import app.navi.sadatv.feature.settings.AppSettingsGateway
import app.navi.sadatv.feature.settings.SettingsScreen
import app.navi.sadatv.feature.settings.SettingsViewModel
import app.navi.sadatv.feature.vod.RustVodRepository
import app.navi.sadatv.feature.vod.VodCatalogMode
import app.navi.sadatv.feature.vod.VodCatalogScreen
import app.navi.sadatv.feature.vod.VodCatalogViewModel
import app.navi.sadatv.feature.vod.VodDetailScreen
import app.navi.sadatv.feature.vod.VodDetailViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import uniffi.tivi_core.DownloadMediaKind
import uniffi.tivi_core.PlaylistSummary
import uniffi.tivi_core.StreamKind

sealed interface TiviRoute {
    @Serializable
    data object Home : TiviRoute

    @Serializable
    data object Live : TiviRoute

    @Serializable
    data object Movies : TiviRoute

    @Serializable
    data object Series : TiviRoute

    @Serializable
    data object Search : TiviRoute

    @Serializable
    data object Downloads : TiviRoute

    @Serializable
    data object Settings : TiviRoute

    @Serializable
    data class Onboarding(val editingPlaylistId: String? = null) : TiviRoute

    @Serializable
    data class VodDetail(val id: String, val kind: String) : TiviRoute

    @Serializable
    data class Player(
        val streamId: String,
        val kind: String,
        val title: String = "",
        val startTs: Long? = null,
        val endTs: Long? = null,
    ) : TiviRoute

    @Serializable
    data class MultiView(val initialStreamId: String? = null) : TiviRoute
}

private data class TopLevelTab(
    val route: TiviRoute,
    val label: String,
    val icon: ImageVector,
)

private val TOP_LEVEL_TABS = listOf(
    TopLevelTab(TiviRoute.Home, "Home", Icons.Rounded.Home),
    TopLevelTab(TiviRoute.Live, "Live", Icons.Rounded.LiveTv),
    TopLevelTab(TiviRoute.Movies, "Movies", Icons.Rounded.Movie),
    TopLevelTab(TiviRoute.Series, "Series", Icons.Rounded.Tv),
    TopLevelTab(TiviRoute.Downloads, "Downloads", Icons.Rounded.Download),
)

@Composable
fun TiviNavHost(
    app: SadaTvApp,
    hasPlaylists: Boolean,
    isEngineReady: Boolean,
    pipBridge: PipLifecycleBridge,
    modifier: Modifier = Modifier,
    navController: NavHostController = rememberNavController(),
) {
    val isInPip by pipBridge.isInPictureInPicture.collectAsStateWithLifecycle()
    val playlists by app.playlists.collectAsStateWithLifecycle()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = backStackEntry?.destination
    val snackbarHostState = remember { SnackbarHostState() }
    val uiScope = rememberCoroutineScope()

    val playerController = remember(app) { app.playerController }
    val multiViewController = remember(app) { app.multiViewController }
    val playbackState by playerController.uiState.collectAsStateWithLifecycle()

    val liveViewModelFactory = remember(app) {
        object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return LiveViewModel(repository = RustLiveRepository(app.engine)) as T
            }
        }
    }
    val liveViewModel: LiveViewModel = viewModel(factory = liveViewModelFactory)
    val liveUiState by liveViewModel.uiState.collectAsStateWithLifecycle()

    LaunchedEffect(playlists) {
        if (isEngineReady) {
            liveViewModel.onAction(LiveAction.Refresh)
        }
    }

    LaunchedEffect(liveViewModel) {
        liveViewModel.effects.collect { effect ->
            when (effect) {
                is LiveEffect.LaunchChannel -> {
                    val channel = effect.channels[effect.startIndex]
                    app.ensureMediaSessionServiceStarted()
                    playerController.playChannelList(
                        channels = effect.channels,
                        startIndex = effect.startIndex,
                    )
                    navController.navigate(
                        TiviRoute.Player(
                            streamId = channel.id,
                            kind = StreamKind.LIVE.name,
                            title = channel.name,
                        ),
                    )
                }
                is LiveEffect.LaunchCatchup -> {
                    app.ensureMediaSessionServiceStarted()
                    playerController.playCatchup(
                        channelId = effect.channel.id,
                        startTs = effect.program.startTs,
                        endTs = effect.program.endTs,
                        title = effect.program.title,
                        subtitle = effect.channel.name,
                        artworkUrl = effect.channel.logoUrl,
                    )
                    navController.navigate(
                        TiviRoute.Player(
                            streamId = effect.channel.id,
                            kind = StreamKind.CATCHUP.name,
                            title = effect.program.title,
                            startTs = effect.program.startTs,
                            endTs = effect.program.endTs,
                        ),
                    )
                }
                is LiveEffect.LaunchVirtualChannel -> {
                    app.ensureMediaSessionServiceStarted()
                    playerController.playVirtualChannel(
                        virtualChannelId = effect.virtualChannel.id,
                        channelTitle = effect.virtualChannel.name,
                        artworkUrl = effect.virtualChannel.logoUrl,
                    )
                    navController.navigate(
                        TiviRoute.Player(
                            streamId = effect.virtualChannel.id,
                            kind = StreamKind.VIRTUAL_CHANNEL.name,
                            title = effect.virtualChannel.name,
                        ),
                    )
                }
                is LiveEffect.LaunchMultiView -> {
                    multiViewController.addChannelSlot(
                        channel = effect.channel,
                        focusAudio = multiViewController.state.value.slots.isEmpty(),
                    )
                    navController.navigate(TiviRoute.MultiView(initialStreamId = effect.channel.id))
                }
                is LiveEffect.TriggerDvrRecord -> {
                    uiScope.launch {
                        val result = withContext(Dispatchers.IO) {
                            app.dvrScheduler.startInstantRecording(
                                channelId = effect.channel.id,
                                title = effect.channel.name,
                            )
                        }
                        val message = result.fold(
                            onSuccess = { "Recording ${effect.channel.name} — view progress in Downloads & DVR." },
                            onFailure = { err -> err.message ?: "Unable to start DVR recording." },
                        )
                        snackbarHostState.showSnackbar(message)
                    }
                }
            }
        }
    }

    var didCheckInitialOnboarding by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(isEngineReady, hasPlaylists) {
        if (isEngineReady && !didCheckInitialOnboarding) {
            didCheckInitialOnboarding = true
            if (!hasPlaylists) {
                navController.navigate(TiviRoute.Onboarding()) {
                    launchSingleTop = true
                }
            }
        }
    }

    val isTopLevelRoute = currentDestination != null && TOP_LEVEL_TABS.any { tab ->
        currentDestination.hasRoute(tab.route::class)
    }
    val showBottomChrome = !isInPip && isTopLevelRoute
    val activePlayback = playbackState.active
    val isActivePlaying = (playbackState.loadState as? PlaybackLoadState.Ready)?.isPlaying == true

    Scaffold(
        modifier = modifier.fillMaxSize(),
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        bottomBar = {
            AnimatedVisibility(
                visible = showBottomChrome,
                enter = slideInVertically { it } + fadeIn(),
                exit = slideOutVertically { it } + fadeOut(),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (activePlayback != null) {
                        MiniPlayerBar(
                            active = activePlayback,
                            isPlaying = isActivePlaying,
                            onOpenPlayer = {
                                navController.navigate(
                                    TiviRoute.Player(
                                        streamId = activePlayback.streamId,
                                        kind = activePlayback.kind.name,
                                        title = activePlayback.title,
                                    ),
                                )
                            },
                            onTogglePlayPause = { playerController.togglePlayPause() },
                            onClose = { playerController.stop() },
                        )
                    }
                    ExpressiveFloatingNavigationBar(
                        tabs = TOP_LEVEL_TABS,
                        isSelected = { route ->
                            currentDestination?.hasRoute(route::class) == true
                        },
                        onSelect = { route ->
                            navController.navigate(route) {
                                popUpTo(navController.graph.findStartDestination().id) {
                                    saveState = true
                                }
                                launchSingleTop = true
                                restoreState = true
                            }
                        },
                    )
                }
            }
        },
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = TiviRoute.Home,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            enterTransition = {
                fadeIn() + slideIntoContainer(AnimatedContentTransitionScope.SlideDirection.Start) { it / 10 }
            },
            exitTransition = {
                fadeOut()
            },
            popEnterTransition = {
                fadeIn()
            },
            popExitTransition = {
                fadeOut() + slideOutOfContainer(AnimatedContentTransitionScope.SlideDirection.End) { it / 10 }
            },
        ) {
            composable<TiviRoute.Home> {
                val homeFactory = remember(app) {
                    object : ViewModelProvider.Factory {
                        @Suppress("UNCHECKED_CAST")
                        override fun <T : ViewModel> create(modelClass: Class<T>): T {
                            return HomeViewModel(repository = RustHomeRepository(app.engine)) as T
                        }
                    }
                }
                val homeViewModel: HomeViewModel = viewModel(factory = homeFactory)
                val homeState by homeViewModel.uiState.collectAsStateWithLifecycle()

                LaunchedEffect(homeViewModel) {
                    homeViewModel.effects.collect { effect ->
                        when (effect) {
                            is HomeEffect.LaunchContinueWatching -> {
                                app.ensureMediaSessionServiceStarted()
                                playerController.playStream(
                                    streamId = effect.item.streamId,
                                    kind = effect.item.kind,
                                )
                                navController.navigate(
                                    TiviRoute.Player(
                                        streamId = effect.item.streamId,
                                        kind = effect.item.kind.name,
                                        title = effect.item.title,
                                    ),
                                )
                            }
                            is HomeEffect.LaunchChannels -> {
                                val target = effect.channels.getOrNull(effect.startIndex)
                                if (target != null) {
                                    app.ensureMediaSessionServiceStarted()
                                    playerController.playChannelList(effect.channels, effect.startIndex)
                                    navController.navigate(
                                        TiviRoute.Player(
                                            streamId = target.id,
                                            kind = StreamKind.LIVE.name,
                                            title = target.name,
                                        ),
                                    )
                                }
                            }
                            is HomeEffect.OpenMovieDetail -> {
                                navController.navigate(
                                    TiviRoute.VodDetail(id = effect.movieId, kind = StreamKind.MOVIE.name),
                                )
                            }
                        }
                    }
                }

                HomeScreen(
                    uiState = homeState,
                    onAction = homeViewModel::onAction,
                    onOpenSearch = { navController.navigate(TiviRoute.Search) },
                    onOpenSettings = { navController.navigate(TiviRoute.Settings) },
                    onOpenOnboarding = { navController.navigate(TiviRoute.Onboarding()) },
                    onOpenLiveTv = {
                        navController.navigate(TiviRoute.Live) {
                            popUpTo(navController.graph.findStartDestination().id) { saveState = true }
                            launchSingleTop = true
                            restoreState = true
                        }
                    },
                )
            }

            composable<TiviRoute.Live> {
                LiveScreen(
                    uiState = liveUiState,
                    onAction = liveViewModel::onAction,
                    onOpenSearch = { navController.navigate(TiviRoute.Search) },
                    onOpenSettings = { navController.navigate(TiviRoute.Settings) },
                    onOpenMultiView = { navController.navigate(TiviRoute.MultiView()) },
                    onOpenOnboarding = { navController.navigate(TiviRoute.Onboarding()) },
                )
            }

            composable<TiviRoute.Movies> {
                val moviesFactory = remember(app) {
                    object : ViewModelProvider.Factory {
                        @Suppress("UNCHECKED_CAST")
                        override fun <T : ViewModel> create(modelClass: Class<T>): T {
                            return VodCatalogViewModel(
                                repository = RustVodRepository(app.engine),
                                initialMode = VodCatalogMode.MOVIES,
                            ) as T
                        }
                    }
                }
                val moviesVm: VodCatalogViewModel = viewModel(key = "vod-movies", factory = moviesFactory)
                val moviesState by moviesVm.uiState.collectAsStateWithLifecycle()

                VodCatalogScreen(
                    uiState = moviesState,
                    onAction = moviesVm::onAction,
                    onOpenMovieDetail = { movieId ->
                        navController.navigate(TiviRoute.VodDetail(id = movieId, kind = StreamKind.MOVIE.name))
                    },
                    onOpenSeriesDetail = { seriesId ->
                        navController.navigate(TiviRoute.VodDetail(id = seriesId, kind = StreamKind.SERIES.name))
                    },
                    onOpenSearch = { navController.navigate(TiviRoute.Search) },
                    onOpenSettings = { navController.navigate(TiviRoute.Settings) },
                    onOpenOnboarding = { navController.navigate(TiviRoute.Onboarding()) },
                )
            }

            composable<TiviRoute.Series> {
                val seriesFactory = remember(app) {
                    object : ViewModelProvider.Factory {
                        @Suppress("UNCHECKED_CAST")
                        override fun <T : ViewModel> create(modelClass: Class<T>): T {
                            return VodCatalogViewModel(
                                repository = RustVodRepository(app.engine),
                                initialMode = VodCatalogMode.SERIES,
                            ) as T
                        }
                    }
                }
                val seriesVm: VodCatalogViewModel = viewModel(key = "vod-series", factory = seriesFactory)
                val seriesState by seriesVm.uiState.collectAsStateWithLifecycle()

                VodCatalogScreen(
                    uiState = seriesState,
                    onAction = seriesVm::onAction,
                    onOpenMovieDetail = { movieId ->
                        navController.navigate(TiviRoute.VodDetail(id = movieId, kind = StreamKind.MOVIE.name))
                    },
                    onOpenSeriesDetail = { seriesId ->
                        navController.navigate(TiviRoute.VodDetail(id = seriesId, kind = StreamKind.SERIES.name))
                    },
                    onOpenSearch = { navController.navigate(TiviRoute.Search) },
                    onOpenSettings = { navController.navigate(TiviRoute.Settings) },
                    onOpenOnboarding = { navController.navigate(TiviRoute.Onboarding()) },
                )
            }

            composable<TiviRoute.Downloads> {
                val downloadsFactory = remember(app) {
                    object : ViewModelProvider.Factory {
                        @Suppress("UNCHECKED_CAST")
                        override fun <T : ViewModel> create(modelClass: Class<T>): T {
                            return DownloadsDvrViewModel(
                                gateway = AppDownloadsDvrGateway(
                                    engine = app.engine,
                                    downloadManager = app.downloadManager,
                                    dvrScheduler = app.dvrScheduler,
                                    storageGuard = app.offlineStorageGuard,
                                ),
                            ) as T
                        }
                    }
                }
                val downloadsVm: DownloadsDvrViewModel = viewModel(factory = downloadsFactory)
                val downloadsState by downloadsVm.uiState.collectAsStateWithLifecycle()

                LaunchedEffect(downloadsVm) {
                    downloadsVm.effects.collect { effect ->
                        when (effect) {
                            is DownloadsDvrEffect.OpenOfflineDownload -> {
                                val kind = if (effect.item.kind == DownloadMediaKind.EPISODE) {
                                    StreamKind.EPISODE
                                } else {
                                    StreamKind.MOVIE
                                }
                                app.ensureMediaSessionServiceStarted()
                                playerController.playStream(streamId = effect.item.streamId, kind = kind)
                                navController.navigate(
                                    TiviRoute.Player(
                                        streamId = effect.item.streamId,
                                        kind = kind.name,
                                        title = effect.item.title,
                                    ),
                                )
                            }
                            is DownloadsDvrEffect.OpenDvrRecording -> {
                                app.ensureMediaSessionServiceStarted()
                                playerController.playStream(streamId = effect.job.id, kind = StreamKind.DVR)
                                navController.navigate(
                                    TiviRoute.Player(
                                        streamId = effect.job.id,
                                        kind = StreamKind.DVR.name,
                                        title = effect.job.title,
                                    ),
                                )
                            }
                            is DownloadsDvrEffect.ShowMessage -> {
                                snackbarHostState.showSnackbar(effect.message)
                            }
                        }
                    }
                }

                DownloadsDvrScreen(
                    uiState = downloadsState,
                    onAction = downloadsVm::onAction,
                    onOpenSearch = { navController.navigate(TiviRoute.Search) },
                    onOpenSettings = { navController.navigate(TiviRoute.Settings) },
                )
            }

            composable<TiviRoute.Search> {
                val searchFactory = remember(app) {
                    object : ViewModelProvider.Factory {
                        @Suppress("UNCHECKED_CAST")
                        override fun <T : ViewModel> create(modelClass: Class<T>): T {
                            return SearchViewModel(repository = RustSearchRepository(app.engine)) as T
                        }
                    }
                }
                val searchVm: SearchViewModel = viewModel(factory = searchFactory)
                val searchState by searchVm.uiState.collectAsStateWithLifecycle()

                SearchScreen(
                    uiState = searchState,
                    onAction = searchVm::onAction,
                    onNavigateBack = { navController.popBackStack() },
                    onPlayChannel = { hit ->
                        app.ensureMediaSessionServiceStarted()
                        playerController.playStream(streamId = hit.id, kind = StreamKind.LIVE)
                        navController.navigate(
                            TiviRoute.Player(streamId = hit.id, kind = StreamKind.LIVE.name, title = hit.title),
                        )
                    },
                    onPlayCatchup = { hit ->
                        val start = hit.startTs
                        val end = hit.endTs
                        if (start != null && end != null) {
                            app.ensureMediaSessionServiceStarted()
                            playerController.playCatchup(
                                channelId = hit.channelId ?: hit.id,
                                startTs = start,
                                endTs = end,
                                title = hit.title,
                            )
                            navController.navigate(
                                TiviRoute.Player(
                                    streamId = hit.channelId ?: hit.id,
                                    kind = StreamKind.CATCHUP.name,
                                    title = hit.title,
                                    startTs = start,
                                    endTs = end,
                                ),
                            )
                        }
                    },
                    onOpenMovie = { hit ->
                        navController.navigate(TiviRoute.VodDetail(id = hit.id, kind = StreamKind.MOVIE.name))
                    },
                    onOpenSeries = { hit ->
                        navController.navigate(TiviRoute.VodDetail(id = hit.id, kind = StreamKind.SERIES.name))
                    },
                )
            }

            composable<TiviRoute.Settings> {
                val settingsFactory = remember(app) {
                    object : ViewModelProvider.Factory {
                        @Suppress("UNCHECKED_CAST")
                        override fun <T : ViewModel> create(modelClass: Class<T>): T {
                            return SettingsViewModel(gateway = AppSettingsGateway(app)) as T
                        }
                    }
                }
                val settingsVm: SettingsViewModel = viewModel(factory = settingsFactory)
                val settingsState by settingsVm.uiState.collectAsStateWithLifecycle()

                SettingsScreen(
                    uiState = settingsState,
                    effects = settingsVm.effects,
                    onAction = settingsVm::onAction,
                    onExportBackup = settingsVm::exportEncryptedBackup,
                    onImportBackup = settingsVm::importEncryptedBackup,
                    onNavigateBack = { navController.popBackStack() },
                    onAddPlaylist = { navController.navigate(TiviRoute.Onboarding()) },
                    onEditPlaylist = { id -> navController.navigate(TiviRoute.Onboarding(editingPlaylistId = id)) },
                    onShowMessage = { msg ->
                        uiScope.launch { snackbarHostState.showSnackbar(msg) }
                    },
                )
            }

            composable<TiviRoute.Onboarding> { entry ->
                val route = entry.toRoute<TiviRoute.Onboarding>()
                val factory = remember(route.editingPlaylistId, app) {
                    object : ViewModelProvider.Factory {
                        @Suppress("UNCHECKED_CAST")
                        override fun <T : ViewModel> create(modelClass: Class<T>): T {
                            return OnboardingViewModel(
                                gateway = RustPlaylistOnboardingGateway(app.engine),
                                editingPlaylistId = route.editingPlaylistId,
                                onPlaylistsChanged = { app.refreshPlaylists() },
                            ) as T
                        }
                    }
                }
                val viewModel: OnboardingViewModel = viewModel(factory = factory)
                val uiState by viewModel.uiState.collectAsStateWithLifecycle()

                LaunchedEffect(viewModel) {
                    viewModel.events.collect {
                        if (navController.previousBackStackEntry != null) {
                            navController.popBackStack()
                        } else {
                            navController.navigate(TiviRoute.Home) {
                                popUpTo<TiviRoute.Onboarding> { inclusive = true }
                                launchSingleTop = true
                            }
                        }
                    }
                }

                OnboardingScreen(
                    uiState = uiState,
                    canNavigateBack = navController.previousBackStackEntry != null,
                    onNavigateBack = { navController.popBackStack() },
                    onAction = viewModel::onAction,
                )
            }

            composable<TiviRoute.VodDetail> { entry ->
                val route = entry.toRoute<TiviRoute.VodDetail>()
                val itemKind = runCatching { StreamKind.valueOf(route.kind) }
                    .getOrDefault(StreamKind.MOVIE)
                val detailFactory = remember(route.id, itemKind, app) {
                    object : ViewModelProvider.Factory {
                        @Suppress("UNCHECKED_CAST")
                        override fun <T : ViewModel> create(modelClass: Class<T>): T {
                            return VodDetailViewModel(
                                repository = RustVodRepository(app.engine),
                                itemId = route.id,
                                itemKind = itemKind,
                            ) as T
                        }
                    }
                }
                val detailVm: VodDetailViewModel = viewModel(key = "vod-${route.id}", factory = detailFactory)
                val detailState by detailVm.uiState.collectAsStateWithLifecycle()

                VodDetailScreen(
                    uiState = detailState,
                    onAction = detailVm::onAction,
                    onPlayMovie = { movieId ->
                        app.ensureMediaSessionServiceStarted()
                        playerController.playStream(streamId = movieId, kind = StreamKind.MOVIE)
                        navController.navigate(
                            TiviRoute.Player(
                                streamId = movieId,
                                kind = StreamKind.MOVIE.name,
                                title = detailState.movieDetail?.movie?.title.orEmpty(),
                            ),
                        )
                    },
                    onPlayEpisode = { episodeId ->
                        app.ensureMediaSessionServiceStarted()
                        playerController.playStream(streamId = episodeId, kind = StreamKind.EPISODE)
                        navController.navigate(
                            TiviRoute.Player(
                                streamId = episodeId,
                                kind = StreamKind.EPISODE.name,
                                title = detailState.series?.title.orEmpty(),
                            ),
                        )
                    },
                    onDownloadMovie = { movie ->
                        uiScope.launch {
                            runCatching {
                                app.downloadManager.queueMovie(
                                    playlistId = movie.playlistId,
                                    movieId = movie.id,
                                )
                            }.onSuccess {
                                snackbarHostState.showSnackbar("Queued download: ${movie.title}")
                            }.onFailure { err ->
                                snackbarHostState.showSnackbar(err.message ?: "Unable to queue download")
                            }
                        }
                    },
                    onDownloadEpisode = { episode ->
                        uiScope.launch {
                            runCatching {
                                app.downloadManager.queueEpisode(
                                    playlistId = episode.playlistId,
                                    episodeId = episode.id,
                                )
                            }.onSuccess {
                                snackbarHostState.showSnackbar("Queued download: ${episode.title}")
                            }.onFailure { err ->
                                snackbarHostState.showSnackbar(err.message ?: "Unable to queue download")
                            }
                        }
                    },
                    onDownloadSeason = { episodes ->
                        uiScope.launch {
                            var queued = 0
                            for (ep in episodes) {
                                runCatching {
                                    app.downloadManager.queueEpisode(
                                        playlistId = ep.playlistId,
                                        episodeId = ep.id,
                                    )
                                }.onSuccess { queued++ }
                            }
                            snackbarHostState.showSnackbar("Queued $queued episode(s) for offline download.")
                        }
                    },
                    onBack = { navController.popBackStack() },
                )
            }

            composable<TiviRoute.Player> { entry ->
                val route = entry.toRoute<TiviRoute.Player>()
                LaunchedEffect(route.streamId, route.kind, route.startTs, route.endTs) {
                    val active = playerController.uiState.value.active
                    val isAlreadyActive = active != null &&
                        (active.streamId == route.streamId || active.virtualChannelId == route.streamId)
                    if (!isAlreadyActive && route.streamId.isNotBlank()) {
                        app.ensureMediaSessionServiceStarted()
                        val kind = runCatching { StreamKind.valueOf(route.kind) }
                            .getOrDefault(StreamKind.LIVE)
                        when {
                            kind == StreamKind.CATCHUP && route.startTs != null && route.endTs != null -> {
                                playerController.playCatchup(
                                    channelId = route.streamId,
                                    startTs = route.startTs,
                                    endTs = route.endTs,
                                    title = route.title,
                                )
                            }
                            kind == StreamKind.VIRTUAL_CHANNEL -> {
                                playerController.playVirtualChannel(
                                    virtualChannelId = route.streamId,
                                    channelTitle = route.title,
                                )
                            }
                            else -> {
                                playerController.playStream(
                                    streamId = route.streamId,
                                    kind = kind,
                                )
                            }
                        }
                    }
                }

                PlayerScreen(
                    playerController = playerController,
                    zapChannels = liveUiState.channels,
                    onNavigateBack = { navController.popBackStack() },
                    onOpenMultiView = { streamId ->
                        if (streamId != null) {
                            val currentActive = playerController.uiState.value.active
                            if (currentActive != null &&
                                multiViewController.state.value.slots.none { it.streamId == currentActive.streamId }
                            ) {
                                multiViewController.addSlot(
                                    streamId = currentActive.streamId,
                                    kind = currentActive.kind,
                                    playlistId = currentActive.playlistId,
                                    title = currentActive.title,
                                    subtitle = currentActive.subtitle,
                                    artworkUrl = currentActive.artworkUrl,
                                    focusAudio = true,
                                )
                            }
                        }
                        navController.navigate(TiviRoute.MultiView(initialStreamId = streamId))
                    },
                    onRequestRecord = { _, title ->
                        uiScope.launch {
                            snackbarHostState.showSnackbar("DVR recording trigger ready for $title (Task 11).")
                        }
                    },
                )
            }

            composable<TiviRoute.MultiView> { entry ->
                val route = entry.toRoute<TiviRoute.MultiView>()
                LaunchedEffect(route.initialStreamId) {
                    val initialId = route.initialStreamId
                    if (!initialId.isNullOrBlank() &&
                        multiViewController.state.value.slots.none { it.streamId == initialId }
                    ) {
                        val channel = liveUiState.channels.firstOrNull { it.id == initialId }
                        if (channel != null) {
                            multiViewController.addChannelSlot(
                                channel = channel,
                                focusAudio = multiViewController.state.value.slots.isEmpty(),
                            )
                        }
                    }
                }

                MultiViewScreen(
                    multiViewController = multiViewController,
                    playerController = playerController,
                    availableChannels = liveUiState.channels,
                    onNavigateBack = { navController.popBackStack() },
                    onPromotedToFullscreen = { streamId, title ->
                        navController.navigate(
                            TiviRoute.Player(
                                streamId = streamId,
                                kind = StreamKind.LIVE.name,
                                title = title,
                            ),
                        ) {
                            popUpTo<TiviRoute.MultiView> { inclusive = true }
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun MiniPlayerBar(
    active: ActivePlaybackInfo,
    isPlaying: Boolean,
    onOpenPlayer: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onClose: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        tonalElevation = 4.dp,
        shadowElevation = 4.dp,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpenPlayer),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.LiveTv,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = active.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val statusLabel = buildString {
                    if (active.isLive) append("LIVE")
                    if (active.isCatchup) append("CATCH-UP")
                    active.subtitle?.takeIf { it.isNotBlank() }?.let { sub ->
                        if (isNotEmpty()) append(" • ")
                        append(sub)
                    }
                }
                if (statusLabel.isNotEmpty()) {
                    Text(
                        text = statusLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            IconButton(onClick = onTogglePlayPause) {
                Icon(
                    imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                    contentDescription = if (isPlaying) "Pause" else "Play",
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
            IconButton(onClick = onClose) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "Stop playback",
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
        }
    }
}

@Composable
private fun ExpressiveFloatingNavigationBar(
    tabs: List<TopLevelTab>,
    isSelected: (TiviRoute) -> Boolean,
    onSelect: (TiviRoute) -> Unit,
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
            tabs.forEach { tab ->
                val selected = isSelected(tab.route)
                NavigationBarItem(
                    selected = selected,
                    onClick = { onSelect(tab.route) },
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ShellTabPlaceholder(
    title: String,
    subtitle: String,
    playlists: List<PlaylistSummary>,
    onOpenSearch: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenOnboarding: () -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title) },
                actions = {
                    IconButton(onClick = onOpenSearch) {
                        Icon(Icons.Rounded.Search, contentDescription = "Search")
                    }
                    IconButton(onClick = onOpenSettings) {
                        Icon(Icons.Rounded.Settings, contentDescription = "Settings")
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            ElevatedCard(
                colors = CardDefaults.elevatedCardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                ),
                shape = MaterialTheme.shapes.large,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleLarge,
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(4.dp))
                    FilledTonalButton(onClick = onOpenOnboarding) {
                        Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(if (playlists.isEmpty()) "Add Playlist or Try Demo HLS" else "Add Another Playlist")
                    }
                }
            }

            if (playlists.isNotEmpty()) {
                Text(
                    text = "Configured Sources (${playlists.size})",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                playlists.forEach { playlist ->
                    ElevatedCard(
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = playlist.name,
                                    style = MaterialTheme.typography.titleMedium,
                                )
                                Text(
                                    text = "${playlist.liveCount} Live • ${playlist.movieCount} Movies • ${playlist.seriesCount} Series",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Icon(
                                imageVector = Icons.Rounded.PlayArrow,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SubDestinationPlaceholder(
    title: String,
    description: String,
    onNavigateBack: () -> Unit,
    primaryActionLabel: String? = null,
    onPrimaryAction: (() -> Unit)? = null,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title) },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "Back",
                        )
                    }
                },
            )
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.headlineSmall,
                )
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (primaryActionLabel != null && onPrimaryAction != null) {
                    Button(onClick = onPrimaryAction) {
                        Text(primaryActionLabel)
                    }
                }
            }
        }
    }
}
