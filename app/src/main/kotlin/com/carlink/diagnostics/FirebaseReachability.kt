package com.carlink.diagnostics

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import java.io.IOException
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException

/**
 * Checks DNS and TLS to Firebase hosts. The public Google connectivity check also
 * reports its HTTP response. Crashlytics report delivery is verified separately.
 *
 * Blocking network I/O: call from a background dispatcher only.
 */
object FirebaseReachability {
    data class Probe(
        val url: String,
        val ok: Boolean,
        val outcome: String,
        val millis: Long,
    )

    private const val TIMEOUT_MS = 5_000

    val TARGETS =
        listOf(
            "https://connectivitycheck.gstatic.com/generate_204",
            "https://firebase-settings.crashlytics.com/",
            "https://crashlyticsreports-pa.googleapis.com/",
            "https://firebaseinstallations.googleapis.com/",
        )

    fun probeAll(): List<Probe> =
        TARGETS.map { url ->
            probe(url).also { p ->
                val fields = arrayOf<Pair<String, Any?>>("url" to p.url, "outcome" to p.outcome, "ms" to p.millis)
                if (p.ok) {
                    DiagnosticJournal.record(DiagnosticJournal.Channel.FIREBASE, "reachability", *fields)
                } else {
                    DiagnosticJournal.warn(DiagnosticJournal.Channel.FIREBASE, "reachability", *fields)
                }
            }
        }

    fun probe(url: String): Probe {
        val start = SystemClock.elapsedRealtime()

        fun done(
            ok: Boolean,
            outcome: String,
        ) = Probe(url, ok, outcome, SystemClock.elapsedRealtime() - start)

        return try {
            val parsed = URL(url)
            val addresses = InetAddress.getAllByName(parsed.host)
            val conn = parsed.openConnection() as HttpsURLConnection
            try {
                conn.connectTimeout = TIMEOUT_MS
                conn.readTimeout = TIMEOUT_MS
                conn.instanceFollowRedirects = false
                conn.useCaches = false
                if (parsed.path == "/") {
                    conn.connect()
                    done(true, "DNS and TLS connected (${addresses.size} address(es), ${conn.cipherSuite})")
                } else {
                    done(true, "HTTP ${conn.responseCode} (dns ${addresses.size} address(es), TLS ok)")
                }
            } finally {
                conn.disconnect()
            }
        } catch (e: UnknownHostException) {
            done(false, "DNS failure: ${e.message}")
        } catch (e: SSLException) {
            done(false, "TLS failure ${e.javaClass.simpleName}: ${e.message} (check clock / TLS-intercepting proxy)")
        } catch (e: SocketTimeoutException) {
            done(false, "Timeout after ${TIMEOUT_MS}ms (firewall or no route)")
        } catch (e: IOException) {
            done(false, "Network error ${e.javaClass.simpleName}: ${e.message}")
        } catch (e: SecurityException) {
            done(false, "Blocked: ${e.message} (INTERNET permission missing?)")
        }
    }

    fun describeActiveNetwork(context: Context): String {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return "ConnectivityManager unavailable"
        return try {
            val network = cm.activeNetwork ?: return "no active network"
            val caps = cm.getNetworkCapabilities(network) ?: return "active network has no capabilities"
            val transports =
                buildList {
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) add("cellular")
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) add("wifi")
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) add("ethernet")
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH)) add("bluetooth")
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) add("vpn")
                }
            val link = cm.getLinkProperties(network)
            val proxy = link?.httpProxy?.let { "${it.host}:${it.port}" } ?: "none"
            "transports=$transports internet=${caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)} " +
                "validated=${caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)} " +
                "captivePortal=${caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)} " +
                "proxy=$proxy privateDns=${link?.isPrivateDnsActive}"
        } catch (e: SecurityException) {
            "network state not readable: ${e.message}"
        }
    }
}
