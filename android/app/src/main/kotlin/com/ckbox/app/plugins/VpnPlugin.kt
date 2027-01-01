package com.ckbox.app.plugins

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.TelephonyNetworkSpecifier
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.widget.Toast
import androidx.core.content.getSystemService
import com.ckbox.app.CkboxApplication
import com.ckbox.app.GlobalState
import com.ckbox.app.RunState
import com.ckbox.app.core.Core
import com.ckbox.app.extensions.awaitResult
import com.ckbox.app.extensions.asSocketAddressText
import com.ckbox.app.extensions.resolveDns
import com.ckbox.app.extensions.trafficSpeedInfo
import com.ckbox.app.models.StartForegroundParams
import com.ckbox.app.models.VpnOptions
import com.ckbox.app.modules.SuspendModule
import com.ckbox.app.services.BaseServiceInterface
import com.ckbox.app.services.CkboxService
import com.ckbox.app.services.CkboxVpnService
import com.ckbox.app.services.UnderlyingNetworkMode
import com.google.gson.Gson
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import java.util.Collections
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.withLock

data object VpnPlugin : FlutterPlugin, MethodChannel.MethodCallHandler {
    @Volatile
    private var ckboxService: BaseServiceInterface? = null
    @Volatile
    private var options: VpnOptions? = null

    @Volatile
    private var isBind = false
    private val isBinding = AtomicBoolean(false)

    private var job = SupervisorJob()
    private var scope = CoroutineScope(Dispatchers.Default + job as kotlin.coroutines.CoroutineContext)
    private var lastStartForegroundParams: StartForegroundParams? = null
    private val uidPageNameMap = ConcurrentHashMap<Int, String>()
    private var suspendModule: SuspendModule? = null

    private const val OFFLINE_UNDERLYING_DEBOUNCE_MS = 3_000L

    private var speedTickerJob: Job? = null
    private val speedTickerLock = Any()

    @Volatile
    private var defaultNetwork: Network? = null
    private var defaultNetworkTracked = false
    @Volatile
    private var defaultNetworkChangedAt = 0L
    @Volatile
    private var tunStartedAt = 0L
    @Volatile
    private var quickResponseAt = 0L
    private var lastDns = ""
    private var lastNetworkKey = ""
    private val networkUpdateLock = Any()
    private val underlyingSyncLock = Any()
    private var offlineUnderlyingJob: Job? = null

    val networks: MutableSet<Network> = Collections.newSetFromMap(ConcurrentHashMap())

    private val connectivity by lazy {
        CkboxApplication.getAppContext().getSystemService<ConnectivityManager>()
    }

    private var bindTimeoutJob: Job? = null
    private val attachedMessengers = Collections.newSetFromMap(ConcurrentHashMap<BinaryMessenger, Boolean>())
    private val channelMap = ConcurrentHashMap<BinaryMessenger, MethodChannel>()
    private val activeChannels = CopyOnWriteArrayList<MethodChannel>()
    private val networkCallbackRegistered = AtomicBoolean(false)

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(className: ComponentName, service: IBinder) {
            bindTimeoutJob?.cancel()
            bindTimeoutJob = null
            isBind = true
            isBinding.set(false)
            ckboxService = when (service) {
                is CkboxVpnService.LocalBinder -> service.getService()
                is CkboxService.LocalBinder -> service.getService()
                else -> throw Exception("invalid binder")
            }
            handleStartService()
        }

        override fun onServiceDisconnected(arg: ComponentName) {
            isBind = false
            isBinding.set(false)
            ckboxService = null
            if (GlobalState.currentRunState == RunState.START) {
                ServicePlugin.appWarn("VpnPlugin", "Service disconnected while running")
                GlobalState.updateRunState(RunState.STOP)
                ServicePlugin.notifyVpnStartFailed()
                ServicePlugin.notifyRunStateChanged(RunState.STOP)
            }
        }
    }

    override fun onAttachedToEngine(flutterPluginBinding: FlutterPlugin.FlutterPluginBinding) {
        val isFirstAttach = attachedMessengers.isEmpty()
        attachedMessengers.add(flutterPluginBinding.binaryMessenger)

        if (job.isCancelled) {
            job = SupervisorJob()
            scope = CoroutineScope(Dispatchers.Default + job as kotlin.coroutines.CoroutineContext)
            ensureSpeedTicker()
        }

        val channel = MethodChannel(flutterPluginBinding.binaryMessenger, "vpn")
        channel.setMethodCallHandler(this)
        channelMap[flutterPluginBinding.binaryMessenger] = channel
        activeChannels.add(channel)

        if (isFirstAttach) {
            scope.launch { registerNetworkCallback() }
        }

        scope.launch {
            var dns = when {
                lastDns.isNotBlank() -> lastDns
                else -> getCurrentDns()
            }
            if (dns.isBlank()) {
                delay(1000)
                dns = getCurrentDns()
                if (dns.isNotBlank()) lastDns = dns
            }
            withContext(Dispatchers.Main) {
                runCatching {
                    channel.invokeMethod("dnsChanged", dns)
                }
            }
        }

        if (GlobalState.currentRunState == RunState.START && ckboxService == null) {
            android.util.Log.d("VpnPlugin", "VPN is running but service connection lost, rebinding...")
            options?.let { bindService() }
        }
    }

    override fun onDetachedFromEngine(flutterPluginBinding: FlutterPlugin.FlutterPluginBinding) {
        attachedMessengers.remove(flutterPluginBinding.binaryMessenger)
        channelMap.remove(flutterPluginBinding.binaryMessenger)?.let { channel ->
            channel.setMethodCallHandler(null)
            activeChannels.remove(channel)
        }

        if (attachedMessengers.isEmpty()) {
            unRegisterNetworkCallback()
            job.cancel()
        }
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "start" -> {
                try {
                    val data = call.argument<String>("data")
                    if (data == null) {
                        result.error("INVALID_ARGUMENT", "data parameter is required", null)
                        return
                    }
                    val vpnOptions = Gson().fromJson(data, VpnOptions::class.java)
                    result.success(handleStart(vpnOptions))
                } catch (e: Exception) {
                    android.util.Log.e("VpnPlugin", "Failed to start VPN: ${e.message}")
                    result.error("PARSE_ERROR", "Failed to parse VpnOptions: ${e.message}", null)
                }
            }

            "stop" -> {
                handleStop()
                result.success(true)
            }

            "getLocalIpAddresses" -> {
                result.success(getLocalIpAddresses())
            }

            "getLocalGateways" -> {
                result.success(getLocalGateways())
            }

            "getCurrentDns" -> {
                result.success(getCurrentDns())
            }

            "hasPhysicalNetwork" -> {
                result.success(getPhysicalUpstreamNetworks().isNotEmpty())
            }

            "quickResponse" -> {
                handleQuickResponse()
                result.success(true)
            }

            "isSmartStopped" -> {
                result.success(GlobalState.isSmartStopped)
            }

            "isSmartStopOverride" -> {
                result.success(GlobalState.smartStopOverride)
            }

            "clearSmartStopOverride" -> {
                GlobalState.smartStopOverride = false
                result.success(true)
            }

            "smartStop" -> {
                handleSmartStop()
                result.success(true)
            }

            "smartResume" -> {
                val data = call.argument<String>("data")
                result.success(handleSmartResume(Gson().fromJson(data, VpnOptions::class.java)))
            }

            "updateNotificationSpeed" -> {
                handleUpdateNotificationSpeed(
                    call.argument<String>("profileName") ?: "",
                    call.argument<String>("speedInfo") ?: ""
                )
                result.success(true)
            }

            "status" -> {
                result.success(GlobalState.currentRunState == RunState.START)
            }

            else -> {
                result.notImplemented()
            }
        }
    }

    fun hasPhysicalNetwork(): Boolean = getPhysicalUpstreamNetworks().isNotEmpty()


    private fun getActivePhysicalNetworks(): Set<Network> {
        val current = networks
        if (current.isNotEmpty()) return current

        val cm = connectivity ?: return emptySet()
        val isPhysical: (Network) -> Boolean = { net ->
            cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == false
        }

        val available = cm.allNetworks.filter(isPhysical).toSet()
        if (available.isNotEmpty()) return available

        return cm.activeNetwork?.takeIf(isPhysical)?.let { setOf(it) } ?: emptySet()
    }

    private fun getLanNetworks(): List<Network> {
        val cm = connectivity ?: return emptyList()
        return getActivePhysicalNetworks().filter { network ->
            cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == false
        }
    }

    fun getLocalIpAddresses(): List<String> = runCatching {
        getLanNetworks().flatMap { network ->
            connectivity?.getLinkProperties(network)
                ?.linkAddresses
                ?.mapNotNull { it.address }
                ?.filter { !it.isLoopbackAddress && it.hostAddress?.contains(":") == false }
                ?.mapNotNull { it.hostAddress }
                ?: emptyList()
        }
    }.getOrElse {
        android.util.Log.e("VpnPlugin", "getLocalIpAddresses error: ${it.message}")
        emptyList()
    }

    fun getLocalGateways(): List<String> = runCatching {
        getLanNetworks().flatMap { network ->
            connectivity?.getLinkProperties(network)
                ?.routes
                ?.filter { it.isDefaultRoute() }
                ?.mapNotNull { it.gateway }
                ?.filter {
                    !it.isLoopbackAddress && !it.isAnyLocalAddress &&
                        it.hostAddress?.contains(":") == false
                }
                ?.mapNotNull { it.hostAddress }
                ?: emptyList()
        }
    }.getOrElse {
        android.util.Log.e("VpnPlugin", "getLocalGateways error: ${it.message}")
        emptyList()
    }

    private val physicalTransports = listOf(
        NetworkCapabilities.TRANSPORT_ETHERNET to "Ethernet",
        NetworkCapabilities.TRANSPORT_WIFI to "Wi-Fi",
        NetworkCapabilities.TRANSPORT_CELLULAR to "Cellular",
    )

    private fun getDefaultPhysicalNetwork(): Network? {
        val cm = connectivity ?: return null
        val active = cm.activeNetwork
        val activeCaps = active?.let { cm.getNetworkCapabilities(it) }
        if (active != null && activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == false) {
            return active
        }
        defaultNetwork?.takeIf {
            cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == false
        }?.let { return it }
        return getActivePhysicalNetworks().maxByOrNull { network ->
            val caps = cm.getNetworkCapabilities(network) ?: return@maxByOrNull -1
            val index = physicalTransports.indexOfFirst { caps.hasTransport(it.first) }
            var score = if (index < 0) 0 else physicalTransports.size - index
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) score += 4
            if (index >= 0 && activeCaps?.hasTransport(physicalTransports[index].first) == true) score += 8
            score
        }
    }

    fun getNetworkInfo(): Map<String, Any> = runCatching {
        val cm = connectivity
        val network = getDefaultPhysicalNetwork()
        val caps = network?.let { cm?.getNetworkCapabilities(it) }
        val link = network?.let { cm?.getLinkProperties(it) }
        val addresses = link?.linkAddresses
            ?.map { it.address }
            ?.filter { !it.isLoopbackAddress && !it.isLinkLocalAddress }
            .orEmpty()
        val gateway = link?.routes
            ?.filter { it.isDefaultRoute() }
            ?.mapNotNull { it.gateway }
            ?.firstOrNull { it is Inet4Address && !it.isAnyLocalAddress }
        mapOf(
            "type" to (physicalTransports.firstOrNull { caps?.hasTransport(it.first) == true }?.second ?: ""),
            "interface" to (link?.interfaceName ?: ""),
            "ip" to ((addresses.firstOrNull { it is Inet4Address } ?: addresses.firstOrNull())?.hostAddress ?: ""),
            "gateway" to (gateway?.hostAddress ?: ""),
            "dns" to link?.dnsServers?.mapNotNull { it.hostAddress }.orEmpty(),
        )
    }.getOrElse {
        android.util.Log.e("VpnPlugin", "getNetworkInfo error: ${it.message}")
        emptyMap()
    }

    private fun isPhysicalInternetCapabilities(caps: NetworkCapabilities?): Boolean =
        caps != null &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)

    private fun getPhysicalUpstreamNetworks(exclude: Network? = null): Set<Network> {
        val cm = connectivity ?: return emptySet()
        val matches: (Network) -> Boolean = { net ->
            net != exclude && isPhysicalInternetCapabilities(cm.getNetworkCapabilities(net))
        }

        val tracked = networks.filterTo(LinkedHashSet(), matches)
        if (tracked.isNotEmpty()) return tracked

        @Suppress("DEPRECATION")
        val all = runCatching { cm.allNetworks }.getOrNull()
            ?.filterTo(LinkedHashSet(), matches)
            .orEmpty()
        if (all.isNotEmpty()) return all

        return cm.activeNetwork?.takeIf(matches)?.let(::setOf) ?: emptySet()
    }

    private fun getDefaultPhysicalUpstreamNetwork(exclude: Network? = null): Network? {
        val cm = connectivity ?: return null
        val active = cm.activeNetwork
        val activeCaps = active?.let { cm.getNetworkCapabilities(it) }
        if (active != null && active != exclude && isPhysicalInternetCapabilities(activeCaps)) {
            return active
        }
        defaultNetwork?.takeIf {
            it != exclude && isPhysicalInternetCapabilities(cm.getNetworkCapabilities(it))
        }?.let { return it }
        return getPhysicalUpstreamNetworks(exclude).maxByOrNull { network ->
            val caps = cm.getNetworkCapabilities(network) ?: return@maxByOrNull -1
            val index = physicalTransports.indexOfFirst { caps.hasTransport(it.first) }
            var score = if (index < 0) 0 else physicalTransports.size - index
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) score += 4
            if (index >= 0 && activeCaps?.hasTransport(physicalTransports[index].first) == true) score += 8
            score
        }
    }

    fun isCellularUpstream(): Boolean = runCatching {
        getDefaultPhysicalUpstreamNetwork()
            ?.let { connectivity?.getNetworkCapabilities(it) }
            ?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
    }.getOrDefault(false)

    private fun resolveOnlineUnderlyingMode(upstream: Network): UnderlyingNetworkMode =
        if (Build.VERSION.SDK_INT == Build.VERSION_CODES.P) {
            UnderlyingNetworkMode.Explicit(upstream)
        } else {
            UnderlyingNetworkMode.FollowSystemDefault
        }

    internal fun initialUnderlyingNetworkMode(): UnderlyingNetworkMode {
        if (Build.VERSION.SDK_INT != Build.VERSION_CODES.P) {
            return UnderlyingNetworkMode.FollowSystemDefault
        }
        val upstream = getDefaultPhysicalUpstreamNetwork()
        return if (upstream != null) {
            UnderlyingNetworkMode.Explicit(upstream)
        } else {
            UnderlyingNetworkMode.FollowSystemDefault
        }
    }

    private fun activeVpnService(): CkboxVpnService? {
        if (GlobalState.currentRunState != RunState.START || GlobalState.isSmartStopped) return null
        return ckboxService as? CkboxVpnService
    }

    private fun cancelOfflineUnderlyingCheck() {
        synchronized(underlyingSyncLock) {
            offlineUnderlyingJob?.cancel()
            offlineUnderlyingJob = null
        }
    }

    private fun syncUnderlyingNetworks(
        availableNetwork: Network? = null,
        lostNetwork: Network? = null,
    ) {
        synchronized(underlyingSyncLock) {
            val vpnService = activeVpnService()
            if (vpnService == null) {
                offlineUnderlyingJob?.cancel()
                offlineUnderlyingJob = null
                return
            }

            val upstream = getDefaultPhysicalUpstreamNetwork(exclude = lostNetwork)
                ?: availableNetwork?.takeIf { it != lostNetwork }
            if (upstream != null) {
                offlineUnderlyingJob?.cancel()
                offlineUnderlyingJob = null
                vpnService.applyUnderlyingNetworkMode(resolveOnlineUnderlyingMode(upstream))
                return
            }

            if (offlineUnderlyingJob?.isActive == true) return
            offlineUnderlyingJob = scope.launch {
                delay(OFFLINE_UNDERLYING_DEBOUNCE_MS)
                synchronized(underlyingSyncLock) {
                    if (!isActive) return@launch
                    offlineUnderlyingJob = null
                    val activeService = activeVpnService() ?: return@launch
                    val currentUpstream = getDefaultPhysicalUpstreamNetwork()
                    val targetMode = if (currentUpstream != null) {
                        resolveOnlineUnderlyingMode(currentUpstream)
                    } else {
                        UnderlyingNetworkMode.Offline
                    }
                    activeService.applyUnderlyingNetworkMode(targetMode)
                }
            }
        }
    }

    fun handleStart(options: VpnOptions): Boolean {
        registerNetworkCallback()
        onUpdateNetwork()
        if (options.enable != this.options?.enable) {
            this.ckboxService = null
        }
        this.options = options
        handleStartService()
        return true
    }

    fun requestGc() {
        invokeDart("gc")
    }

    fun onUpdateNetwork() = synchronized(networkUpdateLock) {
        val dns = getCurrentDns()
        if (dns != lastDns) {
            lastDns = dns
            invokeDart("dnsChanged", dns)
        }
        val key = getNetworkKey()
        if (key != lastNetworkKey) {
            lastNetworkKey = key
            invokeDart("networkKeyChanged", key)
        }
    }

    private fun getNetworkKey(): String = runCatching {
        val cm = connectivity ?: return ""
        val network = getDefaultPhysicalNetwork() ?: return ""
        val caps = cm.getNetworkCapabilities(network)
        if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true) {
            val operator = getCellularOperator(caps)
            return if (operator.isEmpty()) "" else "cell:$operator"
        }
        val link = cm.getLinkProperties(network) ?: return ""
        val gateway = link.routes
            .filter { it.isDefaultRoute() }
            .mapNotNull { it.gateway }
            .firstOrNull { it is Inet4Address && !it.isAnyLocalAddress && !it.isLoopbackAddress }
            ?.hostAddress
        if (!gateway.isNullOrEmpty()) return "gw:$gateway"
        val dns = link.dnsServers.mapNotNull { it.hostAddress }.sorted()
        if (dns.isEmpty()) "" else "dns:${dns.joinToString(",")}"
    }.getOrElse {
        android.util.Log.e("VpnPlugin", "getNetworkKey error: ${it.message}")
        ""
    }

    private fun getCellularOperator(caps: NetworkCapabilities): String {
        val telephony = CkboxApplication.getAppContext().getSystemService<TelephonyManager>() ?: return ""
        val specified = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            (caps.networkSpecifier as? TelephonyNetworkSpecifier)?.subscriptionId
                ?.takeIf { it != SubscriptionManager.INVALID_SUBSCRIPTION_ID }
        } else {
            null
        }
        val subscriptionId = specified ?: SubscriptionManager.getDefaultDataSubscriptionId()
        val manager = if (subscriptionId == SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
            telephony
        } else {
            telephony.createForSubscriptionId(subscriptionId)
        }
        return manager.networkOperator.orEmpty().ifEmpty { manager.simOperator.orEmpty() }
    }

    fun notifyScreenStateChanged(isOn: Boolean) {
        Core.screenStateChanged(isOn)
        invokeDart("screenStateChanged", isOn)
        ServicePlugin.notifyScreenStateChanged(isOn)
    }

    fun updateSpeedTicker(isScreenOn: Boolean) {
        if (isScreenOn) {
            ensureSpeedTicker()
        } else {
            stopSpeedTicker()
        }
    }

    fun getCurrentDns(): String {
        val defaultDns = getDefaultPhysicalNetwork()?.let { connectivity?.resolveDns(it) }.orEmpty()
        val dnsSet = when {
            defaultDns.isNotEmpty() -> defaultDns
            networkDnsMap.isNotEmpty() -> networkDnsMap.values.flatMap { it }
            else -> emptyList()
        }.toSet()
        return when {
            dnsSet.isNotEmpty() -> dnsSet.joinToString(",")
            else -> getAllNetworksDns()
        }
    }

    private fun getAllNetworksDns(): String {
        return runCatching {
            getActivePhysicalNetworks().flatMap { network ->
                connectivity?.resolveDns(network) ?: emptyList()
            }.filter { it.isNotBlank() }.toSet().joinToString(",")
        }.getOrElse { "" }
    }

    private val networkDnsMap = ConcurrentHashMap<Network, List<String>>()

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            networks.add(network)
            syncUnderlyingNetworks(availableNetwork = network)
            invokeDart("networkChanged")
        }

        override fun onLost(network: Network) {
            networks.remove(network)
            networkDnsMap.remove(network)
            onUpdateNetwork()
            syncUnderlyingNetworks(lostNetwork = network)
            invokeDart("networkChanged")
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            val dnsList = linkProperties.dnsServers.map { it.asSocketAddressText(53) }
            networkDnsMap[network] = dnsList
            onUpdateNetwork()
        }
    }

    private val request = NetworkRequest.Builder().apply {
        addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
    }.build()

    private val defaultNetworkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            handleDefaultNetworkChanged(network)
        }

        override fun onLost(network: Network) {
            if (network == defaultNetwork) defaultNetwork = null
            syncUnderlyingNetworks(lostNetwork = network)
        }
    }

    private fun registerNetworkCallback() {
        if (!networkCallbackRegistered.compareAndSet(false, true)) return
        runCatching {
            networks.clear()
            connectivity?.registerNetworkCallback(request, callback)
        }.onFailure {
            networkCallbackRegistered.set(false)
            android.util.Log.e("VpnPlugin", "Failed to register network callback: ${it.message}")
            return
        }
        registerDefaultNetworkCallback()
    }

    private fun registerDefaultNetworkCallback() {
        val cm = connectivity ?: return
        val handler = Handler(Looper.getMainLooper())
        defaultNetwork = null
        defaultNetworkTracked = false
        runCatching {
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
                    cm.registerBestMatchingNetworkCallback(request, defaultNetworkCallback, handler)
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ->
                    cm.requestNetwork(request, defaultNetworkCallback, handler)
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O ->
                    cm.registerDefaultNetworkCallback(defaultNetworkCallback, handler)
                else -> cm.registerDefaultNetworkCallback(defaultNetworkCallback)
            }
        }.onFailure {
            android.util.Log.e("VpnPlugin", "Failed to register default network callback: ${it.message}")
        }
    }

    private fun unRegisterNetworkCallback() {
        if (!networkCallbackRegistered.compareAndSet(true, false)) return
        cancelOfflineUnderlyingCheck()
        runCatching {
            connectivity?.unregisterNetworkCallback(defaultNetworkCallback)
        }
        runCatching {
            connectivity?.unregisterNetworkCallback(callback)
        }.onFailure {
            android.util.Log.e("VpnPlugin", "Failed to unregister network callback: ${it.message}")
        }.also {
            defaultNetwork = null
            defaultNetworkTracked = false
            networks.clear()
            networkDnsMap.clear()
            onUpdateNetwork()
        }
    }

    private fun handleDefaultNetworkChanged(network: Network) {
        val changed = defaultNetworkTracked && network != defaultNetwork
        defaultNetwork = network
        defaultNetworkTracked = true
        onUpdateNetwork()
        val physicalAvailable = network.takeIf {
            isPhysicalInternetCapabilities(connectivity?.getNetworkCapabilities(it))
        }
        syncUnderlyingNetworks(availableNetwork = physicalAvailable)
        if (!changed) return

        defaultNetworkChangedAt = SystemClock.elapsedRealtime()
        ServicePlugin.notifyNetworkChanged()
        invokeDart("networkChanged", true)
    }

    private fun handleQuickResponse() {
        if (GlobalState.currentRunState != RunState.START) return
        if (defaultNetworkChangedAt <= maxOf(tunStartedAt, quickResponseAt)) return
        quickResponseAt = SystemClock.elapsedRealtime()
        android.util.Log.d("VpnPlugin", "Quick Response: Default network changed")
        scope.launch { Core.onNetworkChanged() }
    }

    fun requestSmartAutoStopCheck() = invokeDart("networkChanged")

    private fun invokeDart(method: String, arguments: Any? = null) {
        if (activeChannels.isEmpty()) return
        scope.launch {
            withContext(Dispatchers.Main) {
                activeChannels.forEach { channel ->
                    runCatching { channel.invokeMethod(method, arguments) }
                        .onFailure {
                            android.util.Log.w("VpnPlugin", "invokeDart($method) failed: ${it.message}")
                        }
                }
            }
        }
    }
    
    private suspend fun startForeground() {
        val shouldUpdate = GlobalState.runLock.withLock {
            GlobalState.currentRunState == RunState.START || GlobalState.isSmartStopped
        }
        if (!shouldUpdate) return

        try {
            ckboxService?.startForeground()
        } catch (e: Exception) {
            android.util.Log.e("VpnPlugin", "startForeground error: ${e.message}")
        }
        ensureSpeedTicker()
    }

    fun handleUpdateNotificationSpeed(profileName: String, speedInfo: String) {
        if (profileName != GlobalState.currentProfileName ||
            !GlobalState.isSpeedNotificationEnabled
        ) {
            GlobalState.currentProfileName = profileName
            GlobalState.isSpeedNotificationEnabled = true
        }
        updateNotificationSpeed(profileName, speedInfo)
        ensureSpeedTicker()
    }

    private fun isInteractive(): Boolean =
        CkboxApplication.getAppContext().getSystemService<PowerManager>()?.isInteractive != false

    private fun ensureSpeedTicker() {
        synchronized(speedTickerLock) {
            if (!GlobalState.isSpeedNotificationEnabled) return
            if (GlobalState.currentRunState != RunState.START) return
            if (speedTickerJob?.isActive == true) return
            if (!isInteractive()) return
            speedTickerJob = scope.launch {
                while (isActive) {
                    delay(1000)
                    if (!GlobalState.isSpeedNotificationEnabled || !isInteractive()) break
                    if (GlobalState.currentRunState == RunState.STOP) break
                    if (GlobalState.currentRunState != RunState.START || ckboxService == null) {
                        continue
                    }
                    val speedInfo = Core.trafficJson()?.let(::trafficSpeedInfo) ?: continue
                    updateNotificationSpeed(GlobalState.currentProfileName, speedInfo)
                }
            }
        }
    }

    private fun stopSpeedTicker() {
        synchronized(speedTickerLock) {
            speedTickerJob?.cancel()
            speedTickerJob = null
        }
    }

    fun updateNotificationSpeed(profileName: String, speedInfo: String) {
        scope.launch {
            runCatching {
                when (val service = ckboxService) {
                    is CkboxVpnService -> service.updateNotificationSpeed(profileName, speedInfo)
                    is CkboxService -> service.updateNotificationSpeed(profileName, speedInfo)
                    else -> Unit
                }
            }.onFailure {
                android.util.Log.e("VpnPlugin", "updateNotificationSpeed error: ${it.message}")
            }
        }
    }

    fun restoreNotification() {
        stopSpeedTicker()
        scope.launch {
            runCatching {
                when (val service = ckboxService) {
                    is CkboxVpnService -> service.restoreNotification()
                    is CkboxService -> service.restoreNotification()
                    else -> Unit
                }
            }.onFailure {
                android.util.Log.e("VpnPlugin", "restoreNotification error: ${it.message}")
            }
        }
    }

    fun setHighPriorityNotification(enabled: Boolean) {
        GlobalState.isNotificationHighPriority = enabled
        (ckboxService as? CkboxService)?.resetNotificationBuilder()
        (ckboxService as? CkboxVpnService)?.resetNotificationBuilder()
        if (GlobalState.currentRunState == RunState.START) {
            scope.launch {
                startForeground()
            }
        }
    }

    fun getStatus(): Boolean {
        return GlobalState.runLock.withLock {
            GlobalState.currentRunState == RunState.START && ckboxService != null
        }
    }

    private fun handleStartFailed() {
        ServicePlugin.notifyVpnStartFailed()
    }

    private fun handleStartService() {
        if (GlobalState.isCurrentlyStopping()) {
            android.util.Log.w("VpnPlugin", "VPN is in stopping state, delay start request")
            scope.launch {
                repeat(10) {
                    delay(100)
                    if (!GlobalState.isCurrentlyStopping()) {
                        handleStartService()
                        return@launch
                    }
                }
                GlobalState.updateRunState(RunState.STOP)
                handleStartFailed()
            }
            return
        }
        if (ckboxService == null) {
            bindService()
            return
        }
        
        scope.launch {
            try {
                val currentOptions = options
                var wasSmartStopped = false
                val startAllowed = GlobalState.runLock.withLock {
                    if (GlobalState.currentRunState == RunState.START) {
                        android.util.Log.d("VpnPlugin", "Service already running, refreshing notification")
                        scope.launch { startForeground() }
                        return@withLock false
                    }
                    if (currentOptions == null) {
                        ServicePlugin.appError("VpnPlugin", "Start failed, no options")
                        GlobalState.updateRunState(RunState.STOP)
                        return@withLock false
                    }
                    wasSmartStopped = GlobalState.isSmartStopped
                    GlobalState.isSmartStopped = false
                    GlobalState.smartStopOverride = wasSmartStopped
                    GlobalState.updateRunState(RunState.START)
                    lastStartForegroundParams = null
                    true
                }

                if (!startAllowed || currentOptions == null) return@launch

                val started = performStartCore(currentOptions, requestPermission = true)
                if (!started) return@launch
                requestSmartAutoStopCheck()
                if (wasSmartStopped) {
                    ServicePlugin.notifyNetworkChanged()
                }
            } catch (e: Exception) {
                ServicePlugin.appError("VpnPlugin", "Start failed: ${e.message}")
                GlobalState.updateRunState(RunState.STOP)
            }
        }
    }

    private suspend fun performStartCore(
        currentOptions: VpnOptions,
        requestPermission: Boolean,
    ): Boolean {
        resumeCore()
        var fd: Int? = 0
        try {
            fd = ckboxService?.start(currentOptions)
        } catch (e: Exception) {
            android.util.Log.e("VpnPlugin", "First start attempt failed: ${e.message}")
        }

        if (currentOptions.enable && (fd == null || fd <= 0)) {
            val prepareIntent = runCatching {
                android.net.VpnService.prepare(CkboxApplication.getAppContext())
            }.getOrNull()
            if (prepareIntent != null) {
                var wasBound = false
                val shouldHandle = GlobalState.runLock.withLock {
                    if (GlobalState.currentRunState != RunState.START) {
                        false
                    } else {
                        GlobalState.updateRunState(RunState.STOP)
                        wasBound = isBind
                        isBind = false
                        ckboxService = null
                        true
                    }
                }
                if (wasBound) {
                    runCatching {
                        CkboxApplication.getAppContext().unbindService(connection)
                    }.onFailure {
                        android.util.Log.e("VpnPlugin", "unbindService error: ${it.message}")
                    }
                }
                if (!shouldHandle) return false
                val appPlugin = if (requestPermission) GlobalState.getCurrentAppPlugin() else null
                if (appPlugin != null) {
                    withContext(Dispatchers.Main) {
                        appPlugin.requestVpnPermission {
                            val granted = runCatching {
                                android.net.VpnService.prepare(CkboxApplication.getAppContext())
                            }.getOrNull() == null
                            if (granted) handleStartService() else handleStartFailed()
                        }
                    }
                    return false
                }
                ServicePlugin.appWarn("VpnPlugin", "VPN permission required")
                handleStartFailed()
                return false
            }
        }

        if (fd == null || (currentOptions.enable && fd <= 0)) {
            android.util.Log.w("VpnPlugin", "VPN establish failed, retrying...")
            delay(300)
            try {
                fd = ckboxService?.start(currentOptions)
            } catch (e: Exception) {
                android.util.Log.e("VpnPlugin", "Retry start failed: ${e.message}")
            }
            }
        }

        if (fd == null || (currentOptions.enable && fd <= 0)) {
            ServicePlugin.appError("VpnPlugin", "Establish VPN failed after retry")
            GlobalState.runLock.withLock { GlobalState.updateRunState(RunState.STOP) }
            handleStartFailed()
            return false
        }

        val canStart = GlobalState.runLock.withLock {
            if (GlobalState.currentRunState != RunState.START) {
                ckboxService?.stop()
                false
            } else true
        }
        if (!canStart) return false

        tunStartedAt = SystemClock.elapsedRealtime()
        val tunStarted = com.ckbox.app.core.Core.startTun(
            fd = fd ?: 0,
            protect = this@VpnPlugin::protect,
            resolverProcess = this@VpnPlugin::resolverProcess,
        )
        if (!tunStarted) {
            ServicePlugin.appError("VpnPlugin", "Start TUN failed")
            GlobalState.runLock.withLock { GlobalState.updateRunState(RunState.STOP) }
            handleStartFailed()
            return false
        }

        GlobalState.runLock.withLock {
            if (GlobalState.currentRunState != RunState.START) {
                Core.stopTun()
                return@withLock
            }
            scope.launch {
                startForeground()
                startStickyService()
            }
            Core.screenStateChanged(isInteractive())
            if (currentOptions.dozeSuspend) {
                suspendModule?.uninstall()
                suspendModule = SuspendModule(CkboxApplication.getAppContext())
                suspendModule?.install()
            }
        }
        onUpdateNetwork()
        syncUnderlyingNetworks()
        return true
    }

    private fun startStickyService() {
        GlobalState.runLock.withLock {
            if (GlobalState.currentRunState != RunState.START) return
            if (ckboxService !is CkboxVpnService) return
            val context = CkboxApplication.getAppContext()
            runCatching {
                context.startService(Intent(context, CkboxVpnService::class.java))
            }.onFailure {
                android.util.Log.w("VpnPlugin", "startService error: ${it.message}")
            }
        }
    }

    private fun protect(fd: Int): Boolean {
        var retries = 0
        while (retries < 5) {
            val success = runCatching {
                (ckboxService as? CkboxVpnService)?.protect(fd) == true
            }.getOrDefault(false)
            
            if (success) return true
            
            retries++
            if (retries < 5) {
                Thread.sleep(60)
            }
        }
        android.util.Log.e("VpnPlugin", "protect failed for fd $fd after retries")
        return false
    }

    private fun resolverProcess(
        protocol: Int,
        source: InetSocketAddress,
        target: InetSocketAddress,
        uid: Int,
    ): String = runCatching {
        val nextUid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            connectivity?.getConnectionOwnerUid(protocol, source, target) ?: -1
        } else {
            uid
        }
        if (nextUid == -1) {
            return@runCatching ""
        }
        uidPageNameMap.getOrPut(nextUid) {
            CkboxApplication.getAppContext().packageManager?.getPackagesForUid(nextUid)
                ?.firstOrNull() ?: ""
        }
    }.getOrElse {
        android.util.Log.e("VpnPlugin", "resolverProcess error: ${it.message}")
        ""
    }

    fun handleStop(force: Boolean = false) {
        val serviceRef: BaseServiceInterface?
        val wasBound: Boolean
        val shouldForceStop: Boolean
        GlobalState.runLock.withLock {
            if (!force && GlobalState.currentRunState == RunState.STOP) return
            GlobalState.isSmartStopped = false
            GlobalState.smartStopOverride = false
            GlobalState.updateIsStopping(true)
            GlobalState.updateRunState(RunState.STOP)
            if (!force) {
                ServicePlugin.notifyRunStateChanged(RunState.STOP)
            }
            serviceRef = ckboxService
            wasBound = isBind
            shouldForceStop = force || ckboxService == null
        }

        stopSpeedTicker()
        cancelOfflineUnderlyingCheck()
        suspendModule?.uninstall()
        suspendModule = null
        Core.stopTun()
        (serviceRef as? CkboxVpnService)?.clearEstablishedState()
        serviceRef?.stop()

        runCatching {
            if (wasBound) {
                CkboxApplication.getAppContext().unbindService(connection)
                isBind = false
            }
            ckboxService = null
        }.onFailure {
            android.util.Log.e("VpnPlugin", "unbindService error: ${it.message}")
        }

        val context = CkboxApplication.getAppContext()
        if (shouldForceStop) {
            context.stopService(Intent(context, CkboxVpnService::class.java))
            context.stopService(Intent(context, CkboxService::class.java))
        }

        runCatching {
            context.getSystemService<android.app.NotificationManager>()
                ?.cancel(GlobalState.NOTIFICATION_ID)
        }.onFailure {
            android.util.Log.e("VpnPlugin", "cancel notification error: ${it.message}")
        }

        scope.launch {
            delay(300)
            GlobalState.updateIsStopping(false)
            delay(200)
            withContext(Dispatchers.Main) {
                GlobalState.handleTryDestroy()
            }
        }
    }

    fun handleSmartStop() {
        GlobalState.runLock.withLock {
            if (GlobalState.currentRunState == RunState.STOP) return
            GlobalState.updateRunState(RunState.STOP)
            GlobalState.isSmartStopped = true
        }
        stopSpeedTicker()
        cancelOfflineUnderlyingCheck()
        suspendModule?.uninstall()
        suspendModule = null
        Core.stopTun()
        (ckboxService as? CkboxVpnService)?.clearEstablishedState()
        Core.suspended(true)
        (ckboxService as? CkboxService)?.resetNotificationBuilder()
        (ckboxService as? CkboxVpnService)?.resetNotificationBuilder()
        scope.launch {
            startForeground()
        }
        scope.launch(Dispatchers.Main) {
            Toast.makeText(CkboxApplication.getAppContext(), "Ckbox Suspended", Toast.LENGTH_SHORT).show()
        }
        ServicePlugin.notifyNetworkChanged()
    }

    fun handleSmartResume(options: VpnOptions): Boolean {
        registerNetworkCallback()
        scope.launch {
            val startAllowed = GlobalState.runLock.withLock {
                if (GlobalState.currentRunState == RunState.START) return@withLock false
                GlobalState.isSmartStopped = false
                this@VpnPlugin.options = options

                if (ckboxService == null) {
                    bindService()
                    return@withLock false
                }

                GlobalState.updateRunState(RunState.START)
                lastStartForegroundParams = null
                true
            }
            if (!startAllowed) return@launch

            (ckboxService as? CkboxService)?.resetNotificationBuilder()
            (ckboxService as? CkboxVpnService)?.resetNotificationBuilder()
            if (performStartCore(options, requestPermission = false)) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(CkboxApplication.getAppContext(), "Ckbox Connected", Toast.LENGTH_SHORT).show()
                }
            }
            }
            ServicePlugin.notifyNetworkChanged()
        }
        return true
    }

    fun resumeCore() {
        Core.suspended(false)
    }

    private fun bindService() {
        if (!isBinding.compareAndSet(false, true)) return

        bindTimeoutJob?.cancel()
        bindTimeoutJob = scope.launch {
            delay(10_000L)
            if (isBinding.compareAndSet(true, false)) {
                ServicePlugin.appWarn("VpnPlugin", "Bind service timeout")
                GlobalState.runLock.withLock {
                    if (GlobalState.currentRunState == RunState.PENDING) {
                        GlobalState.updateRunState(RunState.STOP)
                    }
                }
            }
        }

        try {
            if (isBind) {
                CkboxApplication.getAppContext().unbindService(connection)
                isBind = false
            }
            val intent = Intent(
                CkboxApplication.getAppContext(),
                if (options?.enable == true) CkboxVpnService::class.java else CkboxService::class.java
            )
            val res = CkboxApplication.getAppContext().bindService(intent, connection, Context.BIND_AUTO_CREATE)
            if (!res) {
                isBinding.set(false)
                bindTimeoutJob?.cancel()
                bindTimeoutJob = null
                ServicePlugin.appError("VpnPlugin", "Bind service rejected")
            }
        } catch (e: Exception) {
            isBinding.set(false)
            bindTimeoutJob?.cancel()
            bindTimeoutJob = null
            ServicePlugin.appError("VpnPlugin", "Bind service failed: ${e.message}")
        }
    }
}