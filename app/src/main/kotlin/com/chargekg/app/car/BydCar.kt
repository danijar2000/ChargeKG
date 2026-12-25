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
data class CarReading(val percent: Double, val remainKwh: Double?, val odometer: Odometer?)

/**
 * Данные электромобиля BYD, на экране которого запущено приложение.
 *
 * Их отдаёт системная служба autoservice, и только оболочке отладки. Команды
 * зашиты здесь: ничего, кроме чтения этих четырёх чисел, приложение машине не
 * отправляет.
 */
class BydCar(private val shell: AdbShell) {
    fun read(ask: Boolean): CarReading? = parse(shell.run(COMMAND, ask))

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

        private const val INT = 5
        private const val FLOAT = 7

        /** Блок и адрес в службе; проверены владельцами на Leopard 3. */
        private val FIELDS = listOf(
            Triple(FLOAT, 1014, 1246777400), // заряд, %
            Triple(FLOAT, 1005, 882901008), // осталось в батарее, кВт·ч
            Triple(FLOAT, 1014, 1032871984), // израсходовано за всё время, кВт·ч
            Triple(INT, 1014, 1246765072), // пробег
        )

        internal val COMMAND = FIELDS.joinToString("; ") { (type, block, address) ->
            "service call autoservice $type i32 $block i32 $address"
        }

        /** Длинный ответ печатается дампом, и перед словами стоит адрес строки. */
        private val REPLY =
            Regex("""Parcel\(\s*(?:0x[0-9a-fA-F]+:\s*)?([0-9a-fA-F]{8})(?:\s+([0-9a-fA-F]{8}))?""")

        internal fun parse(text: String): CarReading? {
            if ("does not exist" in text) throw IOException("в машине нет autoservice")
            // По одному ответу на команду: отказ в пробеге не должен прятать заряд.
            val words = text.split("Result:").drop(1).map { reply ->
                val (error, value) = REPLY.find(reply)?.destructured ?: return@map null
                // Первое слово — признак ошибки, само значение идёт вторым.
                if (value.isEmpty() || error.any { it != '0' }) null else value.toLong(16).toInt()
            }
            if (words.size != FIELDS.size) return null
            // Служебные коды вроде 65535, прочитанные как дробь, — почти ноль.
            fun float(i: Int) = words[i]?.let(Float::fromBits)?.toDouble()?.takeIf { it.isFinite() && it >= 0.1 }

            // Ноль машина отдаёт и пока не проснулась: с нулём всё равно не едут.
            val percent = float(0)?.takeIf { it <= 100 } ?: return null
            return CarReading(percent, float(1)?.takeIf { it <= 200 }, odometer(words[3], float(2)))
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
