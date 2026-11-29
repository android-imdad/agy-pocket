package io.github.androidimdad.agypocket

import android.app.Application
import android.content.Context
import io.github.androidimdad.agypocket.data.KeystoreSecretBox
import io.github.androidimdad.agypocket.data.MacStore
import io.github.androidimdad.agypocket.hub.MacHub
import io.github.androidimdad.agypocket.net.PairingClient
import io.github.androidimdad.agypocket.service.AndroidNotifier
import io.github.androidimdad.agypocket.service.LocalNetworks
import io.github.androidimdad.agypocket.update.SemVer
import io.github.androidimdad.agypocket.update.UpdateChecker
import io.github.androidimdad.agypocket.update.UpdateManager
import io.github.androidimdad.agypocket.update.UpdateStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

class AgyPocketApp : Application() {
    lateinit var graph: AppGraph
        private set

    override fun onCreate() {
        super.onCreate()
        AndroidNotifier.createChannels(this)
        graph = AppGraph(this)
    }
}

/** Process-wide objects. */
class AppGraph(context: Context) {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val store = MacStore(context)

    val notifier = AndroidNotifier(context)

    /**
     * Shared base client. Each connection attempt derives a client with its own pinned
     * TLS settings (see PinnedTls), sharing this one's dispatcher and thread pools.
     */
    val okHttp: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        // The daemon pings every 20 s; our own pings detect a dead Wi-Fi link sooner.
        .pingInterval(25, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()

    /** Wi-Fi and Ethernet networks, for dialling LAN addresses; tracked while the service runs. */
    val localNetworks = LocalNetworks(context)

    val hub = MacHub(store, KeystoreSecretBox(), okHttp, notifier, dialer = localNetworks)

    val pairing = PairingClient(okHttp)

    /** This build's version (from mac/Cargo.toml, see app/build.gradle.kts). */
    val version: SemVer = checkNotNull(SemVer.parse(BuildConfig.VERSION_NAME)) { "bad versionName" }

    /**
     * The update check. Its OkHttp client is a separate one with the system trust store,
     * never [okHttp] or the pinned clients derived from it.
     */
    val updates: UpdateManager = run {
        val checker = UpdateChecker(UpdateChecker.newClient(), version)
        UpdateManager(UpdateStore(context), version, notifier, check = checker::check)
    }
}

val Context.appGraph: AppGraph get() = (applicationContext as AgyPocketApp).graph
