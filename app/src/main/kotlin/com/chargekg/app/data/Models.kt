package com.chargekg.app.data

import com.chargekg.app.pb.NearestList
import com.chargekg.app.pb.StationList
import com.chargekg.app.pb.StatusList
import com.google.protobuf.InvalidProtocolBufferException
import com.chargekg.app.pb.Connector as PbConnector
import com.chargekg.app.pb.Error as PbError
import com.chargekg.app.pb.Meta as PbMeta
import com.chargekg.app.pb.Station as PbStation

/**
 * Доменные модели. Сгенерированные классы `pb` дальше этого файла не уходят:
 * у них нет ни `null`, ни перечислений сетей и разъёмов, и каждый экран
 * помнил бы про `hasFree()` сам — до первого, кто забудет.
 */

enum class Network(val id: String, val title: String, val pkg: String, val scheme: String?) {
    SPARK("spark", "SPARK", "kg.spark.main", "spark"),
    WEWAY("weway", "We way", "tech.weway.app.kg", null),
    EVION("evion", "EVION", "kg.evion.app", null),
    CHARGE24("charge24", "Charge24", "com.pay24.charge24", "charge24"),

    // Собственной browsable-схемы у RedPay в манифесте нет: только ссылки
    // https на redpay.page.link и nambaone.app — их снаружи не собрать.
    REDPAY("redpay", "RedPay", "kg.redpay", null),

    // TazaTok (оператор ecoauto.kg). В манифесте есть browsable intent-filter
    // со схемой `tazatok`, но ссылки на конкретную станцию у сети нет (как у
    // EVION/We way/RedPay), поэтому scheme=null: приложение открываем по имени
    // пакета. Схему не ставим, пока открытие станции не проверено на устройстве.
    ECOAUTO("ecoauto", "TazaTok", "com.aits.tazatok", null),

    // EVOX (оператор «Евокс», evox.kg). Своей browsable-схемы в манифесте нет:
    // только ссылки на sitronics.com, карточку станции ими не открыть.
    EVOX("evox", "EVOX", "com.evox.app", null);

    companion object {
        fun of(id: String): Network? = entries.firstOrNull { it.id == id }
    }
}

/**
 * Типы разъёмов в том же порядке, что в перечислении сервера. UNKNOWN не
 * входит: для него показывается [Connector.rawType].
 */
enum class ConnectorType(val id: String, val title: String) {
    GBT_DC("GBT_DC", "GB/T DC"),
    GBT_AC("GBT_AC", "GB/T AC"),
    CCS2("CCS2", "CCS2"),
    CCS1("CCS1", "CCS1"),
    CHADEMO("CHADEMO", "CHAdeMO"),
    TESLA("TESLA", "Tesla"),
    TYPE2_AC("TYPE2_AC", "Type 2"),
    TYPE1_AC("TYPE1_AC", "Type 1");

    companion object {
        fun of(id: String): ConnectorType? = entries.firstOrNull { it.id == id }
    }
}

data class Connector(
    val id: String,
    val type: ConnectorType?,
    val rawType: String,
    val power: Double,
    val price: Double?,
    val priceText: String,
)

data class MergedPart(
    val id: String,
    val name: String,
    val address: String,
    val total: Int,
)

data class Station(
    val id: String,
    val network: Network?,
    val name: String,
    val address: String,
    val lat: Double,
    val lng: Double,
    val promotions: List<String>,
    /** null — занятость недостоверна. Не подменять нулём: это разные вещи. */
    val free: Int?,
    val busy: Int?,
    val offline: Int?,
    val total: Int,
    val statusStale: Boolean,
    val connectors: List<Connector>,
    val mergedCount: Int,
    val merged: List<MergedPart>,
    /** Метры по прямой. Приходит только из /v2/nearest. */
    val airM: Int? = null,
    /** Метры по дорогам. Нет, если маршрутизация недоступна. */
    val roadM: Int? = null,
    /** Секунды в пути по свободной дороге. */
    val roadS: Int? = null,
) {
    /** Максимальная мощность станции — по ней работает фильтр скорости. */
    val maxPower: Double get() = connectors.maxOfOrNull { it.power } ?: 0.0

    /**
     * Занятость неизвестна. Станцию при этом всё равно показываем: адрес,
     * разъёмы и цены не протухают, а спрятать существующую зарядку вреднее,
     * чем не показать число свободных портов.
     */
    val unknownBusy: Boolean get() = statusStale || free == null

    /** Копия с заведомо неизвестной занятостью — для отдачи из кэша без сети. */
    fun withUnknownBusy(): Station =
        copy(free = null, busy = null, offline = null, statusStale = true)

    /** Наложить свежую занятость, оставив справочные поля нетронутыми. */
    fun withStatus(s: StationStatus): Station =
        copy(free = s.free, busy = s.busy, offline = s.offline, statusStale = s.statusStale)
}

/**
 * Занятость одной станции из `/v2/status`.
 *
 * free/busy/offline остаются обнуляемыми: null означает «неизвестно», а не
 * «нет свободных». total здесь — признак расхождения: изменился, значит у
 * станции поменялся состав портов и пора за полным списком.
 */
data class StationStatus(
    val id: String,
    val free: Int?,
    val busy: Int?,
    val offline: Int?,
    val total: Int,
    val statusStale: Boolean,
)

data class StationsSnapshot(
    val generatedAt: Long,
    val stations: List<Station>,
)

data class NearestResult(
    /** false — расстояния по прямой, маршрутизация была недоступна. */
    val routed: Boolean,
    val stations: List<Station>,
)

data class NetworkMeta(
    val network: String,
    val stations: Int,
    val stale: Boolean,
    val lastError: String,
)

data class Meta(
    val totalStations: Int,
    val networks: List<NetworkMeta>,
)

// --- Разбор protobuf --------------------------------------------------------

private fun PbConnector.toModel() = Connector(
    id = id,
    type = ConnectorType.of(type),
    rawType = rawType,
    power = power,
    price = if (hasPrice()) price else null,
    priceText = priceText,
)

private fun PbStation.toModel() = Station(
    id = id,
    network = Network.of(network),
    name = name,
    address = address,
    lat = lat,
    lng = lng,
    promotions = promotionsList.toList(),
    free = if (hasFree()) free else null,
    busy = if (hasBusy()) busy else null,
    offline = if (hasOffline()) offline else null,
    total = total,
    statusStale = statusStale,
    connectors = connectorsList.map { it.toModel() },
    mergedCount = parts,
    merged = mergedList.map { MergedPart(it.id, it.name, it.address, it.total) },
)

/**
 * Пустое тело для protobuf — правильное сообщение без полей, и обрезанный до
 * нуля ответ разобрался бы как «станций нет». Время слепка сервер ставит
 * всегда, поэтому его отсутствие и есть признак чужого или пустого тела.
 */
private fun requireSnapshot(generatedAt: Long) {
    if (generatedAt == 0L) throw InvalidProtocolBufferException("ответ без времени слепка")
}

fun parseStations(body: ByteArray): StationsSnapshot {
    val list = StationList.parseFrom(body)
    requireSnapshot(list.generatedAt)
    return StationsSnapshot(list.generatedAt, list.stationsList.map { it.toModel() })
}

fun parseStatus(body: ByteArray): List<StationStatus> {
    val list = StatusList.parseFrom(body)
    requireSnapshot(list.generatedAt)
    return list.stationsList.map {
        StationStatus(
            id = it.id,
            free = if (it.hasFree()) it.free else null,
            busy = if (it.hasBusy()) it.busy else null,
            offline = if (it.hasOffline()) it.offline else null,
            total = it.total,
            statusStale = it.statusStale,
        )
    }
}

fun parseNearest(body: ByteArray): NearestResult {
    val list = NearestList.parseFrom(body)
    return NearestResult(
        routed = list.routed,
        stations = list.stationsList.map {
            it.station.toModel().copy(
                airM = it.airM,
                roadM = if (it.hasRoadM()) it.roadM else null,
                roadS = if (it.hasRoadS()) it.roadS else null,
            )
        },
    )
}

fun parseMeta(body: ByteArray): Meta {
    val meta = PbMeta.parseFrom(body)
    return Meta(
        totalStations = meta.totalStations,
        networks = meta.networksList.map { NetworkMeta(it.network, it.stations, it.stale, it.lastError) },
    )
}

/** Пояснение ошибки из тела ответа; пустая строка, если тело не разобрать. */
fun parseErrorMessage(body: ByteArray): String = try {
    PbError.parseFrom(body).let { it.message.ifEmpty { it.code } }
} catch (_: InvalidProtocolBufferException) {
    ""
}
