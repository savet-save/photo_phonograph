package com.photophonograph.app.ui.nearby

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceInfo
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceRequest
import android.os.Build
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.photophonograph.app.R
import java.io.Closeable
import java.security.MessageDigest

// NearbyShareFragment requests the API-specific permission before opening a session.
@SuppressLint("MissingPermission")
internal class WifiDirect(
    private val context: Context,
    private val peers: (List<WifiP2pDevice>) -> Unit,
    private val connected: (WifiP2pInfo, String?) -> Unit,
    private val disconnected: () -> Unit,
    private val error: (String) -> Unit,
) : Closeable {
    private val manager = checkNotNull(context.getSystemService(WifiP2pManager::class.java)) {
        context.getString(R.string.wifi_direct_unsupported)
    }
    private var closed = false
    private var joined = false
    private var connecting = false
    private val channel = checkNotNull(manager.initialize(context, Looper.getMainLooper()) {
        if (!closed) error(context.getString(R.string.wifi_direct_service_disconnected))
    }) { context.getString(R.string.wifi_direct_init_failed) }
    private var service: WifiP2pDnsSdServiceInfo? = null
    private var request: WifiP2pDnsSdServiceRequest? = null
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (closed) return
            when (intent.action) {
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                    if (intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1) ==
                        WifiP2pManager.WIFI_P2P_STATE_DISABLED
                    ) error(context.getString(R.string.enable_wifi_retry))
                }
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> updatePeers()
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> updateConnection()
            }
        }
    }

    init {
        ContextCompat.registerReceiver(context, receiver, IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        }, ContextCompat.RECEIVER_EXPORTED)
        if (Build.VERSION.SDK_INT >= 29) {
            manager.requestP2pState(channel) { state ->
                if (!closed && state == WifiP2pManager.WIFI_P2P_STATE_DISABLED) error(context.getString(R.string.enable_wifi_retry))
            }
        }
    }

    fun discoverPeers() {
        manager.discoverPeers(channel, action(context.getString(R.string.discover_peers), ::updatePeers))
    }

    fun advertise(token: String, ready: () -> Unit) {
        val entry = WifiP2pDnsSdServiceInfo.newInstance(instance(token), SERVICE, emptyMap())
        service = entry
        // Manual discovery remains available if advertising fails.
        manager.addLocalService(channel, entry, action(context.getString(R.string.advertise_invite), ready, reportFailure = false))
    }

    fun findSender(token: String, onMatch: (WifiP2pDevice) -> Unit) {
        val name = instance(token)
        manager.setDnsSdResponseListeners(channel, { instanceName, _, device ->
            val matches = instanceName.equals(name, ignoreCase = true)
            Log.d(TAG, "DNS-SD service response, matches invitation=$matches")
            if (!closed && !joined && !connecting && matches) onMatch(device)
        }, null)
        // The instance-and-type overload queries TXT and does not invoke the service listener.
        val query = WifiP2pDnsSdServiceRequest.newInstance(SERVICE)
        request = query
        manager.addServiceRequest(channel, query, action(context.getString(R.string.add_invite_search), {
            manager.discoverServices(channel, action(context.getString(R.string.find_sender)))
        }))
    }

    @Suppress("DEPRECATION")
    fun connect(device: WifiP2pDevice) {
        if (closed || joined || connecting) return
        connecting = true
        val config = WifiP2pConfig().apply {
            deviceAddress = device.deviceAddress
            wps.setup = WpsInfo.PBC
        }
        manager.connect(channel, config, action(context.getString(R.string.connect_device), ::updateConnection))
    }

    private fun updatePeers() {
        manager.requestPeers(channel) { result ->
            if (!closed && !joined && !connecting) peers(result.deviceList.filter { it.status != WifiP2pDevice.UNAVAILABLE })
        }
    }

    private fun updateConnection() {
        manager.requestConnectionInfo(channel) { info ->
            if (closed) return@requestConnectionInfo
            if (info.groupFormed && (info.isGroupOwner || info.groupOwnerAddress != null) && !joined) {
                joined = true
                if (info.isGroupOwner) {
                    manager.requestGroupInfo(channel) { group ->
                        if (!closed) connected(info, group?.`interface`)
                    }
                } else {
                    connected(info, null)
                }
            } else if (!info.groupFormed && joined) {
                disconnected()
            }
        }
    }

    private fun action(
        operation: String,
        success: () -> Unit = {},
        reportFailure: Boolean = true,
    ) = object : WifiP2pManager.ActionListener {
        override fun onSuccess() {
            if (!closed) {
                Log.d(TAG, "$operation accepted by system")
                success()
            }
        }

        override fun onFailure(reason: Int) {
            if (closed) return
            Log.w(TAG, "$operation rejected by system (reason=$reason)")
            if (reportFailure) {
                val detail = when (reason) {
                    WifiP2pManager.BUSY -> context.getString(R.string.wifi_direct_busy)
                    WifiP2pManager.P2P_UNSUPPORTED -> context.getString(R.string.wifi_direct_device_unsupported)
                    else -> context.getString(R.string.check_wifi_and_location)
                }
                error(context.getString(R.string.wifi_operation_failed, operation, detail))
            }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        context.unregisterReceiver(receiver)
        runCatching {
            manager.stopPeerDiscovery(channel, null)
            request?.let { manager.removeServiceRequest(channel, it, null) }
            service?.let { manager.removeLocalService(channel, it, null) }
            if (joined) manager.removeGroup(channel, null)
            else if (connecting) manager.cancelConnect(channel, null)
        }
        // Keep the channel open until Android has handled the group or connection cleanup.
        android.os.Handler(Looper.getMainLooper()).postDelayed({ channel.close() }, 1500)
    }

    private fun instance(token: String): String =
        MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8))
            .take(12).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private companion object {
        const val TAG = "PhotoNearbyP2p"
        const val SERVICE = "_pps-share._tcp"
    }
}
