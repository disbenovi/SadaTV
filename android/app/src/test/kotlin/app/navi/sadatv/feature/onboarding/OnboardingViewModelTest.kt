package app.navi.sadatv.feature.onboarding

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import uniffi.tivi_core.PlaylistInput
import uniffi.tivi_core.PlaylistKind
import uniffi.tivi_core.PlaylistSummary
import uniffi.tivi_core.RefreshSummary
import uniffi.tivi_core.TiviException

@OptIn(ExperimentalCoroutinesApi::class)
class MainDispatcherRule(
    private val testDispatcher: TestDispatcher = UnconfinedTestDispatcher(),
) : TestWatcher() {
    override fun starting(description: Description) {
        Dispatchers.setMain(testDispatcher)
    }

    override fun finished(description: Description) {
        Dispatchers.resetMain()
    }
}

private class FakeOnboardingGateway : PlaylistOnboardingGateway {
    val upsertedInputs = mutableListOf<PlaylistInput>()
    val refreshedPlaylistIds = mutableListOf<String>()
    val refreshedEpgIds = mutableListOf<String>()
    val importedM3uTexts = mutableListOf<Pair<String, String>>()
    val importedM3uFiles = mutableListOf<Pair<String, String>>()
    val importedXmltvFiles = mutableListOf<Pair<String, String>>()
    var storedPlaylists: MutableList<PlaylistSummary> = mutableListOf()

    var upsertError: Throwable? = null
    var refreshError: Throwable? = null
    var epgError: Throwable? = null
    var m3uFileError: Throwable? = null
    var xmltvFileError: Throwable? = null
    var demoImportError: Throwable? = null

    override suspend fun upsertPlaylist(input: PlaylistInput): PlaylistSummary {
        upsertError?.let { throw it }
        upsertedInputs += input
        val summary = PlaylistSummary(
            id = input.id ?: "pl-${upsertedInputs.size}",
            name = input.name,
            kind = input.kind,
            serverHost = "https://example.invalid",
            hasCustomEpg = !input.customEpgUrl.isNullOrBlank(),
            userAgent = input.userAgent,
            epgOffsetMinutes = input.epgOffsetMinutes,
            allowCleartextHttp = input.allowCleartextHttp,
            liveCount = 12u,
            movieCount = 4u,
            seriesCount = 2u,
            lastRefreshedAt = 1_700_000_000L,
            lastEpgRefreshedAt = null,
            enabled = true,
        )
        storedPlaylists.add(summary)
        return summary
    }

    override suspend fun refreshPlaylist(playlistId: String): RefreshSummary {
        refreshError?.let { throw it }
        refreshedPlaylistIds += playlistId
        return RefreshSummary(
            playlistId = playlistId,
            liveCount = 12u,
            movieCount = 4u,
            seriesCount = 2u,
            epgProgramCount = 0u,
            durationMs = 45uL,
        )
    }

    override suspend fun refreshEpg(playlistId: String): RefreshSummary {
        epgError?.let { throw it }
        refreshedEpgIds += playlistId
        return RefreshSummary(
            playlistId = playlistId,
            liveCount = 12u,
            movieCount = 4u,
            seriesCount = 2u,
            epgProgramCount = 150u,
            durationMs = 80uL,
        )
    }

    override suspend fun importM3uText(playlistId: String, m3uContent: String): RefreshSummary {
        demoImportError?.let { throw it }
        importedM3uTexts += playlistId to m3uContent
        return RefreshSummary(
            playlistId = playlistId,
            liveCount = 4u,
            movieCount = 0u,
            seriesCount = 0u,
            epgProgramCount = 0u,
            durationMs = 10uL,
        )
    }

    override suspend fun importM3uFile(playlistId: String, filePath: String): RefreshSummary {
        m3uFileError?.let { throw it }
        importedM3uFiles += playlistId to filePath
        return RefreshSummary(
            playlistId = playlistId,
            liveCount = 25u,
            movieCount = 3u,
            seriesCount = 1u,
            epgProgramCount = 0u,
            durationMs = 30uL,
        )
    }

    override suspend fun importXmltvFile(playlistId: String, filePath: String): UInt {
        xmltvFileError?.let { throw it }
        importedXmltvFiles += playlistId to filePath
        return 320u
    }

    override suspend fun listPlaylists(): List<PlaylistSummary> = storedPlaylists.toList()
}

@OptIn(ExperimentalCoroutinesApi::class)
class OnboardingViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @Test
    fun xtreamValidationBlocksEmptyAndCleartextUrls() = runTest {
        val gateway = FakeOnboardingGateway()
        val vm = OnboardingViewModel(gateway)

        vm.onAction(OnboardingAction.SelectTab(OnboardingSourceTab.XTREAM))
        vm.onAction(OnboardingAction.Submit)

        val emptyErrors = vm.uiState.value.fieldErrors
        assertNotNull(emptyErrors.playlistName)
        assertNotNull(emptyErrors.serverUrl)
        assertNotNull(emptyErrors.username)
        assertNotNull(emptyErrors.password)
        assertTrue(gateway.upsertedInputs.isEmpty())

        vm.onAction(OnboardingAction.UpdatePlaylistName("Main IPTV"))
        vm.onAction(OnboardingAction.UpdateServerUrl("http://portal.example.com:8080"))
        vm.onAction(OnboardingAction.UpdateUsername("alice"))
        vm.onAction(OnboardingAction.UpdatePassword("s3cret"))
        vm.onAction(OnboardingAction.Submit)

        val cleartextErr = vm.uiState.value.fieldErrors.serverUrl
        assertNotNull(cleartextErr)
        assertFalse(cleartextErr!!.contains("http://portal.example.com"))
        assertTrue(gateway.upsertedInputs.isEmpty())
    }

    @Test
    fun xtreamValidSubmitWithCustomEpgRefreshesBoth() = runTest {
        val gateway = FakeOnboardingGateway()
        var playlistsChangedCalls = 0
        val vm = OnboardingViewModel(
            gateway = gateway,
            onPlaylistsChanged = { playlistsChangedCalls++ },
        )

        val eventDeferred = async(start = CoroutineStart.UNDISPATCHED) { vm.events.first() }
        vm.onAction(OnboardingAction.UpdatePlaylistName("Studio Xtream"))
        vm.onAction(OnboardingAction.UpdateServerUrl("https://xtream.example.com:8443"))
        vm.onAction(OnboardingAction.UpdateUsername("demo_user"))
        vm.onAction(OnboardingAction.UpdatePassword("demo_pass"))
        vm.onAction(OnboardingAction.SelectEpgMode(EpgInputMode.URL))
        vm.onAction(OnboardingAction.UpdateCustomEpgUrl("https://epg.example.com/guide.xml.gz"))
        vm.onAction(OnboardingAction.Submit)

        val event = eventDeferred.await() as OnboardingEvent.Completed
        assertEquals(1, gateway.upsertedInputs.size)
        val input = gateway.upsertedInputs.single()
        assertEquals(PlaylistKind.XTREAM, input.kind)
        assertEquals("Studio Xtream", input.name)
        assertEquals("https://epg.example.com/guide.xml.gz", input.customEpgUrl)
        assertEquals(listOf("pl-1"), gateway.refreshedPlaylistIds)
        assertEquals(listOf("pl-1"), gateway.refreshedEpgIds)
        assertEquals(150u, event.summary.epgProgramCount)
        assertEquals(1, playlistsChangedCalls)
    }

    @Test
    fun xtreamGetPhpUrlAllowsBlankSeparateUsernamePassword() = runTest {
        val gateway = FakeOnboardingGateway()
        val vm = OnboardingViewModel(gateway)

        vm.onAction(OnboardingAction.UpdatePlaylistName("GetPhp"))
        vm.onAction(
            OnboardingAction.UpdateServerUrl(
                "https://panel.example.com/get.php?username=u1&password=p1&type=m3u_plus",
            ),
        )
        vm.onAction(OnboardingAction.Submit)

        assertFalse(vm.uiState.value.fieldErrors.hasErrors)
        assertEquals(1, gateway.upsertedInputs.size)
    }

    @Test
    fun m3uLocalFileUsesImportM3uFileAndCleansTempFile() = runTest {
        val gateway = FakeOnboardingGateway()
        val cleaned = mutableListOf<String>()
        val vm = OnboardingViewModel(
            gateway = gateway,
            tempFileCleaner = { cleaned += it },
        )

        vm.onAction(OnboardingAction.SelectTab(OnboardingSourceTab.M3U))
        vm.onAction(OnboardingAction.SelectM3uFile("/tmp/cache/sample.m3u8", "sample.m3u8"))
        assertEquals("sample", vm.uiState.value.playlistName)

        vm.onAction(OnboardingAction.Submit)

        assertEquals(1, gateway.upsertedInputs.size)
        assertEquals(PlaylistKind.M3U, gateway.upsertedInputs.single().kind)
        assertEquals(listOf("pl-1" to "/tmp/cache/sample.m3u8"), gateway.importedM3uFiles)
        assertTrue(gateway.refreshedPlaylistIds.isEmpty())
        assertEquals(listOf("/tmp/cache/sample.m3u8"), cleaned)
        assertNull(vm.uiState.value.selectedM3uFilePath)
    }

    @Test
    fun stalkerValidationChecksMacAndNormalizesFormat() = runTest {
        val gateway = FakeOnboardingGateway()
        val vm = OnboardingViewModel(gateway)

        vm.onAction(OnboardingAction.SelectTab(OnboardingSourceTab.STALKER))
        vm.onAction(OnboardingAction.UpdatePlaylistName("MAG Box"))
        vm.onAction(OnboardingAction.UpdateServerUrl("https://mag.example.com/portal"))
        vm.onAction(OnboardingAction.UpdateStalkerMac("invalid-mac"))
        vm.onAction(OnboardingAction.Submit)

        assertNotNull(vm.uiState.value.fieldErrors.stalkerMac)
        assertTrue(gateway.upsertedInputs.isEmpty())

        vm.onAction(OnboardingAction.UpdateStalkerMac("00-1a-79-aa-bb-cc"))
        vm.onAction(OnboardingAction.Submit)

        assertFalse(vm.uiState.value.fieldErrors.hasErrors)
        assertEquals("00:1A:79:AA:BB:CC", gateway.upsertedInputs.single().stalkerMac)
        assertEquals(PlaylistKind.STALKER, gateway.upsertedInputs.single().kind)
    }

    @Test
    fun xmltvLocalFileImportsIntoPlaylistAndCleansTempFile() = runTest {
        val gateway = FakeOnboardingGateway()
        val cleaned = mutableListOf<String>()
        val vm = OnboardingViewModel(
            gateway = gateway,
            tempFileCleaner = { cleaned += it },
        )

        vm.onAction(OnboardingAction.SelectTab(OnboardingSourceTab.M3U))
        vm.onAction(OnboardingAction.UpdatePlaylistName("Local + Guide"))
        vm.onAction(OnboardingAction.SelectM3uMode(M3uInputMode.URL))
        vm.onAction(OnboardingAction.UpdateServerUrl("https://cdn.example.com/list.m3u"))
        vm.onAction(OnboardingAction.SelectXmltvFile("/tmp/cache/guide.xml.gz", "guide.xml.gz"))
        vm.onAction(OnboardingAction.Submit)

        assertEquals(listOf("pl-1" to "/tmp/cache/guide.xml.gz"), gateway.importedXmltvFiles)
        assertEquals(listOf("/tmp/cache/guide.xml.gz"), cleaned)
        assertEquals(320u, vm.uiState.value.successSummary?.epgProgramCount)
    }

    @Test
    fun oneTapDemoHlsLoadsBuiltInPublicStreams() = runTest {
        val gateway = FakeOnboardingGateway()
        val vm = OnboardingViewModel(gateway)

        val eventDeferred = async(start = CoroutineStart.UNDISPATCHED) { vm.events.first() }
        vm.onAction(OnboardingAction.LoadDemoHls)

        val event = eventDeferred.await() as OnboardingEvent.Completed
        assertEquals("Demo HLS", event.summary.playlistName)
        assertEquals(4u, event.summary.liveCount)
        assertEquals(1, gateway.upsertedInputs.size)
        assertFalse(gateway.upsertedInputs.single().allowCleartextHttp)
        assertEquals(1, gateway.importedM3uTexts.size)
        assertTrue(gateway.importedM3uTexts.single().second.contains("#EXTM3U"))
        assertTrue(gateway.importedM3uTexts.single().second.contains("https://"))
    }

    @Test
    fun errorsAreSanitizedAndNeverLeakUrlsOrCredentials() = runTest {
        val gateway = FakeOnboardingGateway().apply {
            refreshError = TiviException.Network(
                reason = "Failed connecting to https://secret.host.invalid:8443/player_api.php?username=alice&password=supersecret&token=tok123&mac=00:1A:79:11:22:33",
            )
        }
        val vm = OnboardingViewModel(gateway)

        vm.onAction(OnboardingAction.UpdatePlaylistName("Leak Check"))
        vm.onAction(OnboardingAction.UpdateServerUrl("https://secret.host.invalid:8443"))
        vm.onAction(OnboardingAction.UpdateUsername("alice"))
        vm.onAction(OnboardingAction.UpdatePassword("supersecret"))
        vm.onAction(OnboardingAction.Submit)

        val banner = vm.uiState.value.errorBanner
        assertNotNull(banner)
        assertFalse(banner!!.contains("https://"))
        assertFalse(banner.contains("secret.host.invalid"))
        assertFalse(banner.contains("alice"))
        assertFalse(banner.contains("supersecret"))
        assertFalse(banner.contains("tok123"))
        assertFalse(banner.contains("00:1A:79:11:22:33"))
        assertTrue(banner.contains("[redacted-url]"))
    }
}
