package app.navi.sadatv

import android.app.Application
import android.app.PendingIntent
import android.content.Intent
import app.navi.sadatv.core.downloads.AndroidDvrAlarmGateway
import app.navi.sadatv.core.downloads.DvrRuntimeRegistry
import app.navi.sadatv.core.downloads.DvrScheduler
import app.navi.sadatv.core.downloads.OfflineDownloadManager
import app.navi.sadatv.core.downloads.OfflineMediaSourceProviderImpl
import app.navi.sadatv.core.downloads.OfflineStorageGuard
import app.navi.sadatv.core.downloads.TiviEngineDvrBridge
import app.navi.sadatv.core.player.IptvMediaSessionService
import app.navi.sadatv.core.player.MultiViewController
import app.navi.sadatv.core.player.OfflineMediaSourceProvider
import app.navi.sadatv.core.player.PlayerController
import app.navi.sadatv.core.player.PlayerSessionRegistry
import app.navi.sadatv.core.rust.KeystoreVaultManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.tivi_core.AppSettings
import uniffi.tivi_core.PlaylistSummary
import uniffi.tivi_core.TiviEngine
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Thread-safe extension registry for app-scoped runtime components (e.g. PlayerController and
 * OfflineMediaSourceProvider wired in Tasks 7/11) without introducing build-order coupling.
 */
class AppRuntimeRegistry {
    private val instances = ConcurrentHashMap<Class<*>, Any>()

    fun <T : Any> register(clazz: Class<T>, instance: T) {
        instances[clazz] = instance
    }

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> getOrNull(clazz: Class<T>): T? = instances[clazz] as? T

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> getOrPut(clazz: Class<T>, factory: () -> T): T {
        return instances.computeIfAbsent(clazz) { factory() } as T
    }
}

class SadaTvApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    lateinit var vaultManager: KeystoreVaultManager
        private set

    val runtimeRegistry: AppRuntimeRegistry = AppRuntimeRegistry()

    val engine: TiviEngine by lazy {
        val dbPath = File(filesDir, DB_FILENAME).absolutePath
        val masterKey = vaultManager.getOrCreateVaultKey()
        try {
            TiviEngine(dbPath, masterKey)
        } finally {
            masterKey.fill(0)
        }
    }

    @Volatile
    private var offlineMediaSourceProvider: OfflineMediaSourceProvider? = null
    private val mediaSessionStarted = AtomicBoolean(false)

    val playerController: PlayerController by lazy {
        PlayerController(
            context = this,
            engine = engine,
            offlineMediaSourceProvider = offlineMediaSourceProvider,
        ).also { controller ->
            runtimeRegistry.register(PlayerController::class.java, controller)
        }
    }

    val multiViewController: MultiViewController by lazy {
        MultiViewController(
            context = this,
            engine = engine,
            offlineMediaSourceProvider = offlineMediaSourceProvider,
        ).also { controller ->
            runtimeRegistry.register(MultiViewController::class.java, controller)
        }
    }

    val offlineStorageGuard: OfflineStorageGuard by lazy {
        OfflineStorageGuard(File(filesDir, "downloads"))
    }

    val downloadManager: OfflineDownloadManager by lazy {
        OfflineDownloadManager(context = this, engine = engine, scope = appScope)
    }

    val dvrScheduler: DvrScheduler by lazy {
        DvrScheduler(
            bridge = TiviEngineDvrBridge(engine),
            alarmGateway = AndroidDvrAlarmGateway(this),
            storageGuard = offlineStorageGuard,
        )
    }

    private val _appSettings = MutableStateFlow(defaultAppSettings())
    val appSettings: StateFlow<AppSettings> = _appSettings.asStateFlow()

    private val _playlists = MutableStateFlow<List<PlaylistSummary>>(emptyList())
    val playlists: StateFlow<List<PlaylistSummary>> = _playlists.asStateFlow()

    private val _isEngineReady = MutableStateFlow(false)
    val isEngineReady: StateFlow<Boolean> = _isEngineReady.asStateFlow()

    override fun onCreate() {
        super.onCreate()
        vaultManager = KeystoreVaultManager(this)

        PlayerSessionRegistry.setSessionActivityProvider {
            val intent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            PendingIntent.getActivity(
                this,
                SESSION_ACTIVITY_REQ_CODE,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        setOfflineMediaSourceProvider(OfflineMediaSourceProviderImpl(this))
        DvrRuntimeRegistry.register(
            bridgeProvider = { TiviEngineDvrBridge(engine) },
            schedulerProvider = { dvrScheduler },
        )

        appScope.launch {
            runCatching {
                val tiviEngine = engine
                val nowTs = System.currentTimeMillis() / 1000L
                tiviEngine.reconcileInterruptedJobs(nowTs)
                runCatching { dvrScheduler.reschedulePendingAlarms() }
                _appSettings.value = tiviEngine.getAppSettings()
                _playlists.value = tiviEngine.listPlaylists()
                _isEngineReady.value = true
            }
        }
    }

    fun setOfflineMediaSourceProvider(provider: OfflineMediaSourceProvider?) {
        offlineMediaSourceProvider = provider
        runtimeRegistry.getOrNull(PlayerController::class.java)?.setOfflineMediaSourceProvider(provider)
        runtimeRegistry.getOrNull(MultiViewController::class.java)?.setOfflineMediaSourceProvider(provider)
    }

    fun ensureMediaSessionServiceStarted() {
        if (mediaSessionStarted.compareAndSet(false, true)) {
            runCatching {
                startService(Intent(this, IptvMediaSessionService::class.java))
            }.onFailure {
                mediaSessionStarted.set(false)
            }
        }
    }

    suspend fun refreshAppSettings() {
        withContext(Dispatchers.IO) {
            runCatching { engine.getAppSettings() }.onSuccess { settings ->
                _appSettings.value = settings
            }
        }
    }

    suspend fun updateAppSettings(settings: AppSettings) {
        withContext(Dispatchers.IO) {
            engine.updateAppSettings(settings)
            _appSettings.value = settings
        }
    }

    suspend fun refreshPlaylists() {
        withContext(Dispatchers.IO) {
            runCatching { engine.listPlaylists() }.onSuccess { list ->
                _playlists.value = list
            }
        }
    }

    companion object {
        private const val DB_FILENAME = "tivi.db"
        private const val SESSION_ACTIVITY_REQ_CODE = 101

        fun defaultAppSettings(): AppSettings = AppSettings(
            amoledBlack = false,
            storageReserveBytes = 2_147_483_648L,
            dvrMaxDurationSecs = 14_400L,
            bufferMinMs = 15_000,
            bufferMaxMs = 50_000,
            biometricLockEnabled = false,
            eqPreset = "Flat",
        )
    }
}
