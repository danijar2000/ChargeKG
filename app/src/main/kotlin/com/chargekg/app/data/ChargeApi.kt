package com.chargekg.app.data

import com.chargekg.app.domain.Filters
import com.chargekg.app.domain.LatLng
import com.chargekg.app.domain.Route
import com.chargekg.app.domain.decodePolyline
import com.chargekg.app.pb.ConnectorReport
import com.chargekg.app.pb.ConnectorState
import com.chargekg.app.pb.HelloRequest
import com.chargekg.app.pb.HelloResponse
import com.chargekg.app.pb.NetworkReport
import com.chargekg.app.pb.ReportRequest
import com.chargekg.app.pb.Route as RoutePb
import com.google.protobuf.MessageLite
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import okio.GzipSink
import okio.buffer
import java.io.IOException

/** Ответ на условный запрос: либо новые данные, либо «не изменилось». */
sealed interface StationsFetch {
    class Fresh(val body: ByteArray, val etag: String?) : StationsFetch
    data object NotModified : StationsFetch
}

sealed interface StatusFetch {
    class Fresh(val body: ByteArray, val etag: String?) : StatusFetch
    data object NotModified : StatusFetch

    /**
     * Сервер не знает такого маршрута. Приложение обновляется само и может
     * оказаться новее сервера — тогда оно просто возвращается к полному
     * списку, а не показывает человеку ошибку.
     */
    data object Unsupported : StatusFetch
}

class ApiException(message: String) : IOException(message)

/**
 * Клиент ChargeKG API v2: запросы и ответы — protobuf, авторизации нет.
 * Договор — `charge-server/proto/chargekg/v2/chargekg.proto`, классы `pb`
 * создаёт `scripts/proto.sh` из charge-main.
 *
 * Список станций берётся без параметров: сервер держит готовый слепок в памяти
 * и отдаёт его байтами вместе с ETag. Фильтрация делается на устройстве.
 */
class ChargeApi(
    private val client: OkHttpClient,
    private val baseUrl: HttpUrl,
) {
    constructor(client: OkHttpClient, baseUrl: String) : this(client, baseUrl.toHttpUrl())

    suspend fun stations(etag: String?): StationsFetch = withContext(Dispatchers.IO) {
        client.newCall(conditional("stations", etag)).execute().use { response ->
            if (response.code == 304) StationsFetch.NotModified
            else StationsFetch.Fresh(response.proto(), response.header("ETag"))
        }
    }

    /**
     * Только занятость: между циклами синхронизации меняется лишь она, а весит
     * ответ в несколько раз меньше полного списка.
     */
    suspend fun status(etag: String?): StatusFetch = withContext(Dispatchers.IO) {
        client.newCall(conditional("status", etag)).execute().use { response ->
            when (response.code) {
                304 -> StatusFetch.NotModified
                404 -> StatusFetch.Unsupported
                else -> StatusFetch.Fresh(response.proto(), response.header("ETag"))
            }
        }
    }

    suspend fun nearest(
        lat: Double,
        lng: Double,
        filters: Filters,
        limit: Int = 10,
        bearing: Int? = null,
    ): NearestResult = withContext(Dispatchers.IO) {
        val url = url("nearest")
            .addQueryParameter("lat", lat.toString())
            .addQueryParameter("lng", lng.toString())
            .addQueryParameter("limit", limit.toString())
            .apply { filters.toQuery().forEach { (k, v) -> addQueryParameter(k, v) } }
            .apply { if (bearing != null) addQueryParameter("bearing", bearing.toString()) }
            .build()
        client.newCall(Request.Builder().url(url).build()).execute().use { parseNearest(it.proto()) }
    }

    /**
     * Дорога до станции вместе с линией для карты. [bearing] — курс машины на
     * ходу: дорога начнётся по нему, а не разворотом на месте.
     */
    suspend fun route(from: LatLng, to: LatLng, bearing: Int? = null): Route = withContext(Dispatchers.IO) {
        val url = url("route")
            .addQueryParameter("from_lat", from.lat.toString())
            .addQueryParameter("from_lng", from.lng.toString())
            .addQueryParameter("to_lat", to.lat.toString())
            .addQueryParameter("to_lng", to.lng.toString())
            .apply { if (bearing != null) addQueryParameter("bearing", bearing.toString()) }
            .build()
        val answer = client.newCall(Request.Builder().url(url).build()).execute()
            .use { RoutePb.parseFrom(it.proto()) }
        // Дорога начинается и кончается у ближайшей улицы. Без самих точек
        // машина на парковке считалась бы съехавшей с маршрута.
        Route(listOf(from) + decodePolyline(answer.polyline) + to, answer.roadM, answer.roadS)
    }

    suspend fun meta(): Meta = withContext(Dispatchers.IO) {
        client.newCall(Request.Builder().url(url("meta").build()).build()).execute()
            .use { parseMeta(it.proto()) }
    }

    /** Сообщить об этой установке; true — сервер видит её впервые. */
    suspend fun hello(request: HelloRequest): Boolean = withContext(Dispatchers.IO) {
        HelloResponse.parseFrom(post("hello", request)).isNew
    }

    /** Поделиться занятостью, полученной от самих сетей. */
    suspend fun report(installId: String, reports: List<LiveReport>, now: Long) {
        withContext(Dispatchers.IO) {
            val request = ReportRequest.newBuilder().setInstallId(installId)
            for (report in reports) {
                val network = NetworkReport.newBuilder()
                    .setNetwork(report.network.id)
                    .setAgeMs((now - report.at).toInt())
                for (port in report.ports) {
                    network.addConnectors(
                        ConnectorReport.newBuilder()
                            .setId(port.id).setRawStatus(port.raw).setState(port.state.toProto())
                    )
                }
                request.addNetworks(network)
            }
            post("reports", request.build())
        }
    }

    private fun url(path: String) = baseUrl.newBuilder().addPathSegments("v2/$path")

    private fun conditional(path: String, etag: String?): Request =
        Request.Builder().url(url(path).build())
            .apply { if (!etag.isNullOrEmpty()) header("If-None-Match", etag) }
            .build()

    private fun post(path: String, message: MessageLite): ByteArray {
        val packed = Buffer()
        GzipSink(packed).buffer().use { it.write(message.toByteArray()) }
        val request = Request.Builder().url(url(path).build())
            .header("Content-Encoding", "gzip")
            .post(packed.readByteString().toRequestBody(PROTO.toMediaType()))
            .build()
        return client.newCall(request).execute().use { it.proto() }
    }

    /**
     * Тело ответа, если это действительно наш protobuf.
     *
     * Тип проверяется обязательно: портал Wi-Fi в кафе отвечает своей
     * страницей с кодом 200, а protobuf, в отличие от JSON, может принять
     * чужие байты за сообщение с незнакомыми полями.
     */
    private fun Response.proto(): ByteArray {
        val bytes = body?.bytes() ?: ByteArray(0)
        val ours = header("Content-Type")?.startsWith(PROTO) == true
        if (!isSuccessful) {
            // Сервер объясняет ошибку по-русски в теле — показываем это, а не
            // голый код.
            val message = if (ours) parseErrorMessage(bytes) else ""
            throw ApiException(message.ifEmpty { "HTTP $code" })
        }
        if (!ours) throw IOException("ответ не protobuf: ${header("Content-Type")}")
        return bytes
    }

    private fun PortState.toProto() = when (this) {
        PortState.FREE -> ConnectorState.CONNECTOR_STATE_FREE
        PortState.BUSY -> ConnectorState.CONNECTOR_STATE_BUSY
        PortState.OFFLINE -> ConnectorState.CONNECTOR_STATE_OFFLINE
    }

    private companion object {
        const val PROTO = "application/x-protobuf"
    }
}
