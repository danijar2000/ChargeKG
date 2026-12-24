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
 * Charge24 отвечает только с station proof в X-Turnstile-Token. Proof
 * получается в WebView на телефоне ([Charge24Proof]) и переиспользуется,
 * пока не истечёт.
 */
class LiveSources(
    private val client: OkHttpClient,
    private val urls: Map<Network, String> = URLS,
    private val charge24Proof: Charge24ProofSource? = null,
) {
    val networks: Set<Network> get() = urls.keys

    suspend fun fetch(network: Network): List<PortStatus> = withContext(Dispatchers.IO) {
        if (network == Network.CHARGE24) return@withContext fetchCharge24()
        val request = Request.Builder().url(urls.getValue(network)).apply {
            when (network) {
                Network.SPARK -> {
                    header("tenant", "spark")
                    post(SPARK_QUERY.toRequestBody(JSON))
                }
                // Без любого из трёх заголовков сеть отвечает 500.
                Network.EVION -> {
                    header("accept", "application/json, text/plain, */*")
                    header("user-agent", "kg.evion.app")
                    header("protocol", "kg.evion.app|1.7.0|112|android|33")
                }
                // Платформа общая для нескольких сетей и различает их по этому
                // номеру: без него отвечает 400.
                Network.EVOX -> {
                    header("accept", "application/json")
                    header("MobileAppId", "77777777-5933-4ae9-a001-38d33334f9e1")
                    header("MobileOs", "android")
                    header("MobileAppVersion", "1.1.2")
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

    /**
     * Charge24 — GraphQL с RxDB-репликацией: limit ≤ 50, checkpoint обязателен,
     * в выборке нужны success и error. Тянем все страницы, как сервер, и
     * собираем статусы; при отказе proof сбрасываем его, чтобы следующий
     * заход получил новый.
     */
    private suspend fun fetchCharge24(): List<PortStatus> {
        val proofSource = charge24Proof
            ?: throw IOException("charge24: нет способа получить station proof")
        val proof = proofSource.get()
        val url = urls.getValue(Network.CHARGE24)
        val documents = LinkedHashMap<String, JSONObject>()
        var checkpointId = ""
        var checkpointUpdatedAt = 0.0
        var done = false

        for (page in 0 until CHARGE24_MAX_PAGES) {
            val variables = JSONObject()
                .put(
                    "c",
                    JSONObject()
                        .put("id", checkpointId)
                        .put("updatedAt", checkpointUpdatedAt),
                )
                .put("l", CHARGE24_PAGE)
            val payload = JSONObject()
                .put("query", CHARGE24_QUERY)
                .put("variables", variables)
                .toString()
            val request = Request.Builder().url(url)
                .header("accept", "application/json")
                .header("X-App-Version", CHARGE24_VERSION)
                .header("X-App-Platform", "android")
                .header("User-Agent", CHARGE24_USER_AGENT)
                .header("X-Turnstile-Token", proof)
                .post(payload.toRequestBody(JSON))
                .build()
            val body = client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    if (response.code == 401 || response.code == 403) proofSource.invalidate()
                    throw IOException("charge24: HTTP ${response.code}")
                }
                response.body?.string().orEmpty()
            }
            val root = try {
                JSONObject(body)
            } catch (e: Exception) {
                throw IOException("charge24: не разобрать ответ GraphQL", e)
            }
            root.optJSONArray("errors")?.let { errors ->
                val error = errors.optJSONObject(0)
                val code = error?.optJSONObject("extensions")?.optInt("code") ?: 0
                if (code == 202 || code == 517) proofSource.invalidate()
                val message = error?.optString("message").orEmpty().ifEmpty { "неизвестная ошибка" }
                throw IOException("charge24: $message${if (code != 0) " ($code)" else ""}")
            }
            val block = root.optJSONObject("data")?.optJSONObject("pullPoint")
                ?: throw IOException("charge24: пустой ответ")
            val pageDocs = block.optJSONArray("documents")
            val count = pageDocs?.length() ?: 0
            for (i in 0 until count) {
                val doc = pageDocs!!.getJSONObject(i)
                val id = doc.optString("id")
                if (id.isNotEmpty()) documents[id] = doc
            }
            val checkpoint = block.optJSONObject("checkpoint")
            val nextId = checkpoint?.optString("id").orEmpty()
            val nextUpdatedAt = checkpoint?.optDouble("updatedAt", 0.0) ?: 0.0
            if (count < CHARGE24_PAGE || checkpoint == null ||
                (nextId == checkpointId && nextUpdatedAt == checkpointUpdatedAt)
            ) {
                done = true
                break
            }
            checkpointId = nextId
            checkpointUpdatedAt = nextUpdatedAt
        }
        if (!done) throw IOException("charge24: список не закончился за $CHARGE24_MAX_PAGES страниц")
        return parseCharge24Documents(documents.values)
    }

    companion object {
        private val JSON = "application/json".toMediaType()

        private val SPARK_QUERY = JSONObject()
            .put("query", "{ChargingStations(excludeTestCS:true){id connected evses{connectors{id status}}}}")
            .toString()

        private const val CHARGE24_VERSION = "4.3.3"
        private const val CHARGE24_USER_AGENT = "Charge24/$CHARGE24_VERSION (android)"
        private const val CHARGE24_PAGE = 50
        private const val CHARGE24_MAX_PAGES = 40
        private const val CHARGE24_QUERY =
            "query(\$c:PointInputCheckpoint!,\$l:Int){pullPoint(checkpoint:\$c,limit:\$l){" +
                "success error checkpoint{id updatedAt} documents{id status deleted " +
                "connectors{connectorId status} locationGroup{id}}}}"

        private val URLS = mapOf(
            Network.SPARK to "https://api.itcharge.ru/graphql/v1",
            Network.WEWAY to "https://users.weway.tech/api/v1/stations/?size=500",
            Network.EVION to "https://electrifly.ru/api/location/list",
            Network.CHARGE24 to "https://charge24.app/graphql",
            Network.REDPAY to "https://ocpp.charge.redpay.kg/api/v1/locations/?include_stations=true",
            Network.ECOAUTO to "https://api.ecoauto.kg/api/v1/stations",
            Network.EVOX to "https://ezs.sitelectro.com/api/bff/v1/MapData/compressed",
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

        Network.EVOX -> JSONObject(body).getJSONArray("Data").each { st ->
            // NO_CONNECT — отключённая стойка: её коннекторы отдают последний
            // известный статус, поэтому гасим их тем же приёмом, что на сервере.
            val active = st.optString("Status") != "NO_CONNECT"
            st.optJSONArray("Connectors").each { c ->
                add(st.getString("ChargePointId"), c.getString("Id"), c.optString("StatusForUser"), active)
            }
        }

        Network.CHARGE24 -> {
            val docs = JSONObject(body)
                .optJSONObject("data")
                ?.optJSONObject("pullPoint")
                ?.optJSONArray("documents")
            val list = ArrayList<JSONObject>()
            for (i in 0 until (docs?.length() ?: 0)) list += docs!!.getJSONObject(i)
            out += parseCharge24Documents(list)
        }
    }
    return out
}

/** Разбирает документы Charge24 в те же идентификаторы, что собирает сервер. */
fun parseCharge24Documents(documents: Collection<JSONObject>): List<PortStatus> {
    val out = ArrayList<PortStatus>()
    for (doc in documents) {
        if (doc.optBoolean("deleted")) continue
        val pointId = doc.optString("id")
        if (pointId.isEmpty()) continue
        val active = doc.optString("status") == "active"
        val groupId = doc.optJSONObject("locationGroup")?.optString("id").orEmpty()
        val station = groupId.ifEmpty { pointId }
        doc.optJSONArray("connectors").each { c ->
            if (!c.has("connectorId") || c.isNull("connectorId")) return@each
            val connectorId = c.optInt("connectorId")
            val raw = c.optString("status")
            out += PortStatus(
                "charge24:$station#$pointId:$connectorId",
                raw,
                portState(raw, active),
            )
        }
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
