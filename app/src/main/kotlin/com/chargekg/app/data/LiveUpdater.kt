package com.chargekg.app.data

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/** Ответ одной сети и когда он получен по часам телефона. */
class LiveReport(val network: Network, val at: Long, val ports: List<PortStatus>)

/**
 * Обновляет занятость сетей, чьи станции сейчас на экране: спрашивает сами
 * сети, показывает ответ и делится им с сервером.
 *
 * Сбои глотаются: на экране остаются данные сервера, а человек ничего не
 * просил и объяснять ему нечего.
 */
class LiveUpdater(
    private val sources: LiveSources,
    private val repository: StationRepository,
    private val api: ChargeApi,
    private val presence: Presence,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) {
    /** Когда сеть спрашивали в последний раз, удачно или нет. */
    private val asked = HashMap<Network, Long>()

    suspend fun refresh(networks: Set<Network>) {
        val due = take(networks)
        if (due.isEmpty()) return
        val reports = coroutineScope {
            due.map { network -> async { fetch(network) } }.awaitAll().filterNotNull()
        }
        if (reports.isEmpty()) return
        try {
            // Сервер берёт отчёты только от знакомых установок.
            if (presence.ensureKnown()) api.report(presence.installId, reports, clock())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "отчёт не принят", e)
        }
    }

    private suspend fun fetch(network: Network): LiveReport? = try {
        val ports = sources.fetch(network)
        val states = withContext(Dispatchers.Default) { ports.associate { it.id to it.state } }
        if (ports.isEmpty()) null else {
            repository.applyLive(network, states)
            LiveReport(network, clock(), ports)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "${network.id} не ответила", e)
        null
    }

    /** Карту двигают постоянно, а сети столько запросов не нужно. */
    @Synchronized
    private fun take(networks: Set<Network>): List<Network> {
        val now = clock()
        return networks.filter { network ->
            val last = asked[network]
            network in sources.networks && (last == null || now - last >= pause(network))
        }.onEach { asked[it] = now }
    }

    /** У We way нет ответа с одной занятостью: каждый раз 35 КБ против 5. */
    private fun pause(network: Network) = if (network == Network.WEWAY) 180_000L else 60_000L

    private companion object {
        const val TAG = "LiveUpdater"
    }
}
