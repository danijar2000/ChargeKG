package com.chargekg.app

import com.chargekg.app.pb.Connector
import com.chargekg.app.pb.Station
import com.chargekg.app.pb.StationList
import com.chargekg.app.pb.StationStatus
import com.chargekg.app.pb.StatusList
import com.google.protobuf.MessageLite
import okhttp3.mockwebserver.MockResponse
import okio.Buffer

const val BUILT_AT = 1_786_442_400_000L

fun proto(message: MessageLite, etag: String? = null, code: Int = 200): MockResponse =
    proto(message.toByteArray(), etag, code)

fun proto(body: ByteArray, etag: String? = null, code: Int = 200): MockResponse = MockResponse()
    .setResponseCode(code)
    .setHeader("Content-Type", "application/x-protobuf")
    .setBody(Buffer().write(body))
    .apply { if (etag != null) setHeader("ETag", etag) }

/** null в счётчике — поля нет, то есть занятость неизвестна. */
fun pbStation(
    id: String = "spark:1",
    free: Int? = 2,
    busy: Int = 1,
    total: Int = 3,
    connectors: List<String> = listOf("$id#1"),
): Station = Station.newBuilder()
    .setId(id).setNetwork(id.substringBefore(':')).setName("Вефа")
    .setLat(42.8).setLng(74.6).setTotal(total).setParts(1)
    .apply {
        if (free != null) setFree(free).setBusy(busy).setOffline(0) else setStatusStale(true)
        for (c in connectors) {
            addConnectors(
                Connector.newBuilder().setId(c).setType("GBT_DC").setPower(60.0).setPrice(14.0).setPriceText("14")
            )
        }
    }
    .build()

fun pbStations(vararg stations: Station): StationList =
    StationList.newBuilder().setGeneratedAt(BUILT_AT).addAllStations(stations.toList()).build()

fun pbStatus(id: String = "spark:1", free: Int?, total: Int): StationStatus = StationStatus.newBuilder()
    .setId(id).setTotal(total)
    .apply { if (free != null) setFree(free).setBusy(0).setOffline(0) else setStatusStale(true) }
    .build()

fun pbStatuses(vararg statuses: StationStatus): StatusList =
    StatusList.newBuilder().setGeneratedAt(BUILT_AT).addAllStations(statuses.toList()).build()
