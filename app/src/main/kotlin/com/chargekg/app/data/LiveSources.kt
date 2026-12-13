package com.chargekg.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

enum class PortState { FREE, BUSY, OFFLINE }

/** Состояние одного разъёма, как его назвала сама сеть. */
data class PortStatus(
    /** Тот же идентификатор, что у [Connector.id]. */
    val id: String,
    val raw: String,
    val state: PortState,
)

/**
 * Запросы занятости прямо к серверам зарядных сетей — те же, что делает
 * charge-server (`internal/source`). Правила разбора обязаны совпадать с ним:
 * идентификатор разъёма собирается здесь и там независимо.
 *
 * Charge24 здесь нет намеренно: сеть закрыла выдачу нашему серверу, и без её
 * согласия ходить к ней в обход, с телефонов, нельзя.
 */
class LiveSources(
    private val client: OkHttpClient,
    private val urls: Map<Network, String> = URLS,
) {
    val networks: Set<Network> get() = urls.keys

    suspend fun fetch(network: Network): List<PortStatus> = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(urls.getValue(network)).apply {
            when (network) {
                Network.SPARK -> {
                    header("tenant", "spark")
                    post(SPARK_QUERY.toRequestBody("application/json".toMediaType()))
                }
                // Без любого из трёх заголовков сеть отвечает 500.
                Network.EVION -> {
                    header("accept", "application/json, text/plain, */*")
                    header("user-agent", "kg.evion.app")
                    header("protocol", "kg.evion.app|1.7.0|112|android|33")
                }
                else -> header("accept", "application/json")
            }
        }.build()
        val body = client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("${network.id}: HTTP ${response.code}")
            response.body?.string().orEmpty()
        }
        parseLive(network, body)
    }

    companion object {
        private val SPARK_QUERY = JSONObject()
            .put("query", "{ChargingStations(excludeTestCS:true){id connected evses{connectors{id status}}}}")
            .toString()

        private val URLS = mapOf(
            Network.SPARK to "https://api.itcharge.ru/graphql/v1",
            Network.WEWAY to "https://users.weway.tech/api/v1/stations/?size=500",
            Network.EVION to "https://electrifly.ru/api/location/list",
            Network.REDPAY to "https://ocpp.charge.redpay.kg/api/v1/locations/?include_stations=true",
            Network.ECOAUTO to "https://api.ecoauto.kg/api/v1/stations",
        )
    }
}

fun parseLive(network: Network, body: String): List<PortStatus> {
    val out = ArrayList<PortStatus>()
    fun add(station: String, port: String, raw: String, active: Boolean = true) {
        out += PortStatus("${network.id}:$station#$port", raw, portState(raw, active))
    }
    when (network) {
        Network.SPARK -> {
            val root = JSONObject(body)
            if (root.has("errors")) throw IOException("spark: ${root.opt("errors")}")
            root.getJSONObject("data").getJSONArray("ChargingStations").each { st ->
                st.optJSONArray("evses").each { evse ->
                    evse.optJSONArray("connectors").each { c ->
                        add(st.getString("id"), c.getString("id"), c.optString("status"))
                    }
                }
            }
        }

        Network.WEWAY -> JSONObject(body).getJSONArray("items").each { st ->
            st.optJSONArray("connectors").each { group ->
                group.optJSONArray("items").each { c ->
                    if (!c.isNull("ocpp_16_id")) {
                        add(st.getString("id"), c.getString("ocpp_16_id"), c.optString("status"))
                    }
                }
            }
        }

        Network.EVION -> JSONArray(body).each { st ->
            st.optJSONArray("evses").each { evse ->
                evse.optJSONArray("connectors").each { c ->
                    add(st.getString("_id"), c.getString("_id"), c.optString("status"))
                }
            }
        }

        Network.REDPAY -> {
            val root = JSONObject(body)
            if (!root.optBoolean("success")) throw IOException("redpay: success=false")
            root.getJSONArray("locations").each { loc ->
                loc.optJSONArray("stations").each { stall ->
                    // Стойка в offline или на обслуживании недоступна целиком.
                    val active = stall.optString("status").trim().lowercase() !in setOf("offline", "maintenance")
                    stall.optJSONArray("connectors").each { c ->
                        add(
                            loc.getString("id"),
                            "${stall.getString("id")}-${c.getInt("connector_number")}",
                            c.optString("status"),
                            active,
                        )
                    }
                }
            }
        }

        Network.ECOAUTO -> JSONObject(body).getJSONArray("items").each { st ->
            val online = st.optBoolean("online")
            st.optJSONArray("connectors").each { c ->
                add(st.getString("id"), c.getInt("connector_id").toString(), c.optString("status"), online)
            }
        }

        Network.CHARGE24 -> throw IOException("charge24: прямых запросов нет")
    }
    return out
}

/** То же правило, что NormalizeState на сервере: незнакомое — «не на связи». */
fun portState(raw: String, active: Boolean): PortState {
    if (!active) return PortState.OFFLINE
    return when (raw.trim().uppercase()) {
        "AVAILABLE", "FREE" -> PortState.FREE
        "CHARGING", "OCCUPIED", "BUSY", "PREPARING", "FINISHING", "RESERVED", "SUSPENDED" -> PortState.BUSY
        else -> PortState.OFFLINE
    }
}

private inline fun JSONArray?.each(action: (JSONObject) -> Unit) {
    if (this == null) return
    for (i in 0 until length()) action(getJSONObject(i))
}
