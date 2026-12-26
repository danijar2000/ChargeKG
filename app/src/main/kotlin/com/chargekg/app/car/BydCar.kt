package com.chargekg.app.car

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.chargekg.app.BuildConfig
import com.chargekg.app.domain.Odometer
import com.chargekg.app.domain.SANE_PER_100
import java.io.IOException
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.PrivateKey
import java.security.Signature
import java.security.UnrecoverableKeyException
import java.security.interfaces.RSAPublicKey

/** Что машина рассказала о себе; null — этого она не отдаёт. */
data class CarReading(
    val percent: Double,
    val remainKwh: Double?,
    val odometer: Odometer?,
    /** Запас хода, который машина показывает на приборке. */
    val rangeKm: Int?,
)

/** Где в службе машины лежат нужные числа. У разных прошивок места разные. */
internal data class CarTable(val percent: Int, val remain: Int, val spent: Int, val mileage: Int, val range: Int) {
    val command: String
        get() = listOf(
            Triple(FLOAT, STATISTIC, percent), // заряд, %
            Triple(FLOAT, POWER, remain), // осталось в батарее, кВт·ч
            Triple(FLOAT, STATISTIC, spent), // израсходовано за всё время, кВт·ч
            Triple(INT, STATISTIC, mileage), // пробег
            Triple(INT, STATISTIC, range), // запас хода, км
        ).joinToString("; ") { (type, block, address) -> "service call autoservice $type i32 $block i32 $address" }

    companion object {
        const val COMMANDS = 5
        private const val INT = 5
        private const val FLOAT = 7
        private const val STATISTIC = 1014
        private const val POWER = 1005

        /** Leopard 3 и другие на DiLink 4 и 5. */
        val NEW = CarTable(1246777400, 882901008, 1032871984, 1246765072, 1246765118)

        /** DiLink 3: Song Plus, Yuan Pro. */
        val OLD = CarTable(1033543720, 882901008, 1033199632, 1033543696, 1033203771)

        /**
         * Сначала места, которые называет сама прошивка, потом известные нам:
         * прочитать их у прошивки приложению могут и не разрешить.
         */
        val all: List<CarTable> by lazy {
            listOfNotNull(
                named { group, name -> field("BYDAutoFeatureIds\$$group", name) ?: field("BYDAutoFeatureIds", name) },
                NEW, OLD,
            ).distinct()
        }

        internal fun named(find: (group: String, name: String) -> Int?): CarTable? {
            return CarTable(
                percent = find("Statistic", "STATISTIC_ELEC_PERCENTAGE") ?: return null,
                remain = find("Power", "POWER_BATTERY_REMAIN_ELECTRICITY") ?: NEW.remain,
                spent = find("Statistic", "STATISTIC_TOTAL_ELEC_CONSUMPTION") ?: return null,
                mileage = find("Statistic", "STATISTIC_TOTAL_MILEAGE") ?: return null,
                range = find("Statistic", "STATISTIC_ELEC_DRIVING_RANGE") ?: NEW.range,
            )
        }

        private fun field(owner: String, name: String): Int? = try {
            Class.forName("android.hardware.bydauto.$owner").getField(name).getInt(null)
        } catch (_: ReflectiveOperationException) {
            null
        } catch (_: LinkageError) {
            null
        }
    }
}

/**
 * Данные электромобиля BYD, на экране которого запущено приложение.
 *
 * Их отдаёт системная служба autoservice, и только оболочке отладки. Команды
 * зашиты здесь: ничего, кроме чтения этих пяти чисел, приложение машине не
 * отправляет.
 */
class BydCar internal constructor(
    private val shell: AdbShell,
    private val tables: List<CarTable> = CarTable.all,
) {
    /** Таблица, которая подошла этой машине. */
    private var known: CarTable? = null

    /** Что машина ответила в последний раз — видно на экране, если заряда нет. */
    var answer: String = ""
        private set

    fun read(ask: Boolean): CarReading? {
        val asked = known?.let(::listOf) ?: tables
        val text = shell.run(asked.joinToString("; ") { it.command }, ask)
        answer = brief(text)
        if ("does not exist" in text) throw IOException("no autoservice")
        val replies = text.split("Result:").drop(1)
        if (replies.size != asked.size * CarTable.COMMANDS) return null
        replies.chunked(CarTable.COMMANDS).forEachIndexed { i, part ->
            parse(part)?.let {
                known = asked[i]
                return it
            }
        }
        return null
    }

    fun close() = shell.close()

    companion object {
        /** Приложение запущено на экране машины, а не на телефоне. */
        val isHere: Boolean by lazy {
            BuildConfig.FAKE_CAR ||
                listOf(Build.MANUFACTURER, Build.BRAND, Build.MODEL, Build.PRODUCT, Build.DEVICE)
                    .any { it.contains("byd", true) || it.contains("dilink", true) } ||
                // Библиотека машины есть только в её собственной прошивке.
                runCatching { Class.forName("android.hardware.bydauto.BYDAutoDevice") }.isSuccess
        }

        /** Ноль — машина ещё не проснулась, 2046 и больше — служебные коды. */
        private val RANGE_KM = 1..2000

        /** Длинный ответ печатается дампом, и перед словами стоит адрес строки. */
        private val REPLY =
            Regex("""Parcel\(\s*(?:0x[0-9a-fA-F]+:\s*)?([0-9a-fA-F]{8})(?:\s+([0-9a-fA-F]{8}))?""")

        /** Ответ для человека и для нас: только сами числа. */
        private fun brief(text: String): String =
            REPLY.findAll(text).joinToString(" ") { it.groupValues[2].ifEmpty { it.groupValues[1] } }
                .ifEmpty { text.trim().take(120) }

        /** По одному ответу на команду: отказ в пробеге не должен прятать заряд. */
        internal fun parse(replies: List<String>): CarReading? {
            val words = replies.map { reply ->
                val (error, value) = REPLY.find(reply)?.destructured ?: return@map null
                // Первое слово — признак ошибки, само значение идёт вторым.
                if (value.isEmpty() || error.any { it != '0' }) null else value.toLong(16).toInt()
            }
            // Служебные коды вроде 65535, прочитанные как дробь, — почти ноль.
            fun float(i: Int) = words[i]?.let(Float::fromBits)?.toDouble()?.takeIf { it.isFinite() && it >= 0.1 }

            // Ноль машина отдаёт и пока не проснулась: с нулём всё равно не едут.
            val percent = float(0)?.takeIf { it <= 100 } ?: return null
            return CarReading(percent, float(1)?.takeIf { it <= 200 }, odometer(words[3], float(2)), words[4]?.takeIf { it in RANGE_KM })
        }

        /**
         * Пробег приходит в десятых долях километра, а на части прошивок — в
         * целых. Верный вариант тот, при котором средний расход похож на правду.
         */
        private fun odometer(raw: Int?, kwh: Double?): Odometer? {
            if (raw == null || kwh == null || raw <= 0) return null
            return listOf(raw * 0.1, raw.toDouble())
                .firstOrNull { it >= 100 && kwh / it * 100 in SANE_PER_100 }
                ?.let { Odometer(it, kwh) }
        }
    }
}

/**
 * Ключ живёт в защищённом хранилище Android: его нельзя ни прочитать, ни
 * унести в резервной копии, а доступ он открывает серьёзный.
 */
class KeystoreAdbKey : AdbKey {
    private val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    // Запись в хранилище бывает повреждена: тогда заводим ключ заново.
    private val pair = load() ?: run {
        if (store.containsAlias(ALIAS)) store.deleteEntry(ALIAS)
        generate()
        load() ?: throw KeyStoreException("ключ не сохранился")
    }

    override val public: RSAPublicKey get() = pair.first

    private fun load(): Pair<RSAPublicKey, PrivateKey>? {
        val public = store.getCertificate(ALIAS)?.publicKey as? RSAPublicKey ?: return null
        val private = try {
            store.getKey(ALIAS, null) as? PrivateKey
        } catch (_: UnrecoverableKeyException) {
            null
        }
        return private?.let { public to it }
    }

    private fun generate() {
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore").apply {
            initialize(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                    .setKeySize(2048)
                    .setDigests(KeyProperties.DIGEST_NONE)
                    .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
                    .build()
            )
            generateKeyPair()
        }
    }

    override fun sign(data: ByteArray): ByteArray = Signature.getInstance("NONEwithRSA").run {
        initSign(pair.second)
        update(data)
        sign()
    }

    companion object {
        private const val ALIAS = "car"

        /** Машина продолжит доверять ключу, но самого ключа больше нет. */
        fun delete() = KeyStore.getInstance("AndroidKeyStore").run {
            load(null)
            deleteEntry(ALIAS)
        }
    }
}
