package com.tonyodev.fetch2.provider

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import com.tonyodev.fetch2.NetworkType
import com.tonyodev.fetch2core.FetchLogger
import com.tonyodev.fetch2core.Logger
import com.tonyodev.fetch2core.isNetworkAvailable
import com.tonyodev.fetch2core.isOnMeteredConnection
import com.tonyodev.fetch2core.isOnWiFi
import java.net.HttpURLConnection
import java.net.URL


class NetworkInfoProvider @JvmOverloads constructor(internal val context: Context,
                          private val internetCheckUrl: String?,
                          private val logger: Logger = FetchLogger()) {

    private val lock = Any()
    private val networkChangeListenerSet = hashSetOf<NetworkChangeListener>()
    private val connectivityManager: ConnectivityManager? = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private val networkChangeBroadcastReceiver: BroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            notifyNetworkChangeListeners()
        }
    }
    private var broadcastRegistered = false
    private var networkCallback: Any? = null

    init {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP && connectivityManager != null) {
            val networkRequest = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                    .build()
            val networkCallback: ConnectivityManager.NetworkCallback = object : ConnectivityManager.NetworkCallback() {
                override fun onLost(network: Network) {
                    notifyNetworkChangeListeners()
                }

                override fun onAvailable(network: Network) {
                    notifyNetworkChangeListeners()
                }

                // Capabilities such as INTERNET, and the switch of the active network, can arrive after
                // onAvailable. Without this the priority queue could miss the reconnect and stay backed off.
                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    notifyNetworkChangeListeners()
                }
            }
            // Some Android 11 builds throw SecurityException here (a platform bug), and any device throws once
            // an app holds too many callbacks. Without network callbacks the queue still polls with its
            // capped backoff, so carry on instead of crashing Fetch.getInstance().
            try {
                connectivityManager.registerNetworkCallback(networkRequest, networkCallback)
                this.networkCallback = networkCallback
            } catch (e: RuntimeException) {
                logger.e("NetworkInfoProvider could not register a network callback. Network changes will be " +
                        "picked up by polling instead.", e)
                this.networkCallback = null
            }
        } else {
            try {
                if(Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    context.registerReceiver(networkChangeBroadcastReceiver, IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION), Context.RECEIVER_EXPORTED)
                }
                else {
                    context.registerReceiver(networkChangeBroadcastReceiver, IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION))
                }
                broadcastRegistered = true
            } catch (_: Exception) {

            }
        }
    }

    private fun notifyNetworkChangeListeners() {
        synchronized(lock) {
            networkChangeListenerSet.iterator().forEach { listener ->
                listener.onNetworkChanged()
            }
        }
    }

    fun registerNetworkChangeListener(networkChangeListener: NetworkChangeListener) {
        synchronized(lock) {
            networkChangeListenerSet.add(networkChangeListener)
        }
    }

    fun unregisterNetworkChangeListener(networkChangeListener: NetworkChangeListener) {
        synchronized(lock) {
            networkChangeListenerSet.remove(networkChangeListener)
        }
    }

    fun unregisterAllNetworkChangeListeners() {
        synchronized(lock) {
            networkChangeListenerSet.clear()
            if (broadcastRegistered) {
                broadcastRegistered = false
                try {
                    context.unregisterReceiver(networkChangeBroadcastReceiver)
                } catch (_: Exception) {

                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP && connectivityManager != null) {
                val networkCallback = this.networkCallback
                this.networkCallback = null
                if (networkCallback is ConnectivityManager.NetworkCallback) {
                    try {
                        connectivityManager.unregisterNetworkCallback(networkCallback)
                    } catch (e: RuntimeException) {
                        logger.e("NetworkInfoProvider could not unregister its network callback", e)
                    }
                }
            }
        }
    }

    fun isOnAllowedNetwork(networkType: NetworkType): Boolean {
        if (networkType == NetworkType.WIFI_ONLY && context.isOnWiFi()) {
            return true
        }
        if (networkType == NetworkType.UNMETERED && context.isNetworkAvailable() && !context.isOnMeteredConnection()) {
            return true
        }
        if (networkType == NetworkType.ALL && context.isNetworkAvailable()) {
            return true
        }
        return false
    }

    val isNetworkAvailable: Boolean
        get() {
            val url = internetCheckUrl
            return if (url != null) {
                var connection: HttpURLConnection? = null
                try {
                    connection = URL(url).openConnection() as HttpURLConnection
                    connection.connectTimeout = 15_000
                    connection.readTimeout = 20_000
                    connection.instanceFollowRedirects = true
                    connection.useCaches = false
                    connection.defaultUseCaches = false
                    connection.connect()
                    connection.responseCode != -1
                } catch (e: Exception) {
                    false
                } finally {
                    try {
                        connection?.disconnect()
                    } catch (_: Exception) {
                    }
                }
            } else {
                context.isNetworkAvailable()
            }
        }

    interface NetworkChangeListener {
        fun onNetworkChanged()
    }

}