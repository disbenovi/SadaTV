package app.navi.sadatv.feature.settings

import app.navi.sadatv.SadaTvApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import uniffi.tivi_core.AppSettings
import uniffi.tivi_core.BackupSummary
import uniffi.tivi_core.CategoryItem
import uniffi.tivi_core.CustomGroup
import uniffi.tivi_core.PlaylistSummary
import uniffi.tivi_core.StreamKind

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private class FakeSettingsGateway : SettingsGateway {
        var settings: AppSettings = SadaTvApp.defaultAppSettings()
        val groups = mutableListOf<CustomGroup>()
        val categories = mutableListOf(
            CategoryItem("cat-1", "pl-1", StreamKind.LIVE, "Sports", 40u, 0, isHidden = false, isLocked = false),
        )
        var storedPin: String? = null

        override fun getAppSettings(): AppSettings = settings
        override suspend fun updateAppSettings(settings: AppSettings) {
            this.settings = settings
        }
        override fun listPlaylists(): List<PlaylistSummary> = emptyList()
        override suspend fun refreshPlaylist(playlistId: String) = Unit
        override suspend fun deletePlaylist(playlistId: String) = Unit
        override fun listCustomGroups(): List<CustomGroup> = groups.toList()
        override fun createCustomGroup(name: String): CustomGroup {
            val g = CustomGroup("cg-${groups.size + 1}", name, 0, 0u, isHidden = false, isLocked = false)
            groups.add(g)
            return g
        }
        override fun deleteCustomGroup(groupId: String) {
            groups.removeAll { it.id == groupId }
        }
        override fun listAllCategories(): List<CategoryItem> = categories.toList()
        override fun setCategoryHidden(categoryId: String, hidden: Boolean) {
            val idx = categories.indexOfFirst { it.id == categoryId }
            if (idx >= 0) categories[idx] = categories[idx].copy(isHidden = hidden)
        }
        override fun setCategoryLocked(categoryId: String, locked: Boolean) {
            val idx = categories.indexOfFirst { it.id == categoryId }
            if (idx >= 0) categories[idx] = categories[idx].copy(isLocked = locked)
        }
        override fun hasPinConfigured(): Boolean = storedPin != null
        override fun setPin(pin: String) {
            this.storedPin = pin
        }
        override fun clearPin(oldPin: String?, biometricAuthorized: Boolean) {
            this.storedPin = null
        }
        override fun verifyPin(pin: String): Boolean = this.storedPin == pin
        override fun exportBackup(passphrase: String, nowTs: Long): ByteArray = "TIVI-ENC:$passphrase".toByteArray()
        override fun importBackup(passphrase: String, payload: ByteArray): BackupSummary =
            BackupSummary(
                version = 1u,
                exportedAt = 1_000L,
                playlistCount = 1u,
                customGroupCount = 1u,
                virtualChannelCount = 0u,
                favoriteCount = 5u,
                historyCount = 2u,
                syncRuleCount = 1u,
            )
    }

    @Test
    fun updatesAmoledThemeCustomGroupsCategoryLocksAndPin() = runTest {
        val gateway = FakeSettingsGateway()
        val vm = SettingsViewModel(gateway, ioDispatcher = testDispatcher)
        val effects = mutableListOf<SettingsEffect>()
        val job = launch { vm.effects.collect { effects.add(it) } }
        advanceUntilIdle()

        vm.onAction(SettingsAction.SetAmoledBlack(true))
        vm.onAction(SettingsAction.CreateCustomGroup("My News"))
        vm.onAction(SettingsAction.SetCategoryHidden("cat-1", true))
        vm.onAction(SettingsAction.SetCategoryLocked("cat-1", true))
        vm.onAction(SettingsAction.SetNewPin("1234"))
        advanceUntilIdle()

        assertTrue(vm.uiState.value.settings.amoledBlack)
        assertEquals(1, vm.uiState.value.customGroups.size)
        assertTrue(vm.uiState.value.categories.first().isHidden)
        assertTrue(vm.uiState.value.categories.first().isLocked)
        assertTrue(vm.uiState.value.hasPinConfigured)

        vm.onAction(SettingsAction.VerifyPinForSession("9999"))
        advanceUntilIdle()
        assertFalse(vm.uiState.value.isUnlockedSession)

        vm.onAction(SettingsAction.VerifyPinForSession("1234"))
        advanceUntilIdle()
        assertTrue(vm.uiState.value.isUnlockedSession)

        val exported = vm.exportEncryptedBackup("secret123").getOrThrow()
        assertTrue(exported.isNotEmpty())
        val restored = vm.importEncryptedBackup("secret123", exported).getOrThrow()
        assertEquals(1u, restored.playlistCount)

        job.cancel()
    }
}
