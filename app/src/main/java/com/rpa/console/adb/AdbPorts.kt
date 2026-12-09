package com.rpa.console.adb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import java.net.NetworkInterface

/**
 * Finds the ports of this phone's wireless debugging, which Android advertises on the local network
 * (mDNS): the pairing service while "Pair device with pairing code" is open, and the debugging
 * service while wireless debugging is on. Only services of this phone count, not other devices on
 * the same Wi-Fi. Listeners are called on a background thread.
 */
internal class AdbPorts(context: Context) {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val discoveries = mutableListOf<NsdManager.DiscoveryListener>()

    @Volatile
    var pairingPort = 0
        private set

    @Volatile
    var connectPort = 0
        private set

    /** Called when a port is found (or changes). */
    @Volatile
    var onChange: (() -> Unit)? = null

    fun start() {
        if (nsd == null) return
        discover(PAIRING) { pairingPort = it }
        discover(CONNECT) { connectPort = it }
    }

    fun stop() {
        for (l in discoveries) {
            try {
                nsd?.stopServiceDiscovery(l)
            } catch (e: Exception) {
                // already stopped
            }
        }
        discoveries.clear()
    }

    private fun discover(type: String, found: (Int) -> Unit) {
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "discovery of $serviceType failed: $errorCode")
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onServiceLost(info: NsdServiceInfo) {}
            override fun onServiceFound(info: NsdServiceInfo) = resolve(type, info, found, 0)
        }
        try {
            nsd!!.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener)
            discoveries.add(listener)
        } catch (e: Exception) {
            Log.w(TAG, "could not look for $type", e)
        }
    }

    /** Resolves [info]; Android before 14 resolves one service at a time, so a busy resolver is retried. */
    private fun resolve(type: String, info: NsdServiceInfo, found: (Int) -> Unit, attempt: Int) {
        try {
            @Suppress("DEPRECATION")
            nsd!!.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                    if (errorCode == NsdManager.FAILURE_ALREADY_ACTIVE && attempt < 10) {
                        Thread {
                            Thread.sleep(300L + 200L * attempt)
                            resolve(type, info, found, attempt + 1)
                        }.start()
                    } else {
                        Log.w(TAG, "could not resolve ${info.serviceName}: $errorCode")
                    }
                }

                override fun onServiceResolved(info: NsdServiceInfo) {
                    @Suppress("DEPRECATION")
                    val host = info.host?.hostAddress
                    if (info.port > 0 && isThisPhone(host)) {
                        Log.i(TAG, "$type on port ${info.port}")
                        found(info.port)
                        onChange?.invoke()
                    } else {
                        Log.i(TAG, "$type of another device ($host) ignored")
                    }
                }
            })
        } catch (e: Exception) {
            Log.w(TAG, "could not resolve ${info.serviceName}", e)
        }
    }

    private fun isThisPhone(host: String?): Boolean {
        if (host == null) return false
        return try {
            NetworkInterface.getNetworkInterfaces().asSequence().any { nif ->
                nif.inetAddresses.asSequence().any { it.hostAddress == host }
            }
        } catch (e: Exception) {
            false
        }
    }

    companion object {
        private const val TAG = "RpaAdbPorts"
        const val PAIRING = "_adb-tls-pairing._tcp"
        const val CONNECT = "_adb-tls-connect._tcp"
    }
}
