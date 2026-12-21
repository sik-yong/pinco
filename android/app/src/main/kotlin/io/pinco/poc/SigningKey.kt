package io.pinco.poc

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.ProviderException
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Locale

/**
 * 이 휴대폰이 보낸 메시지임을 Mac에 증명하는 서명 키. Android Keystore 밖으로 꺼낼 수 없다.
 * 화면이 잠긴 동안에도 알림을 보내야 하므로 사용자 인증은 요구하지 않는다. 등록할 때마다 새로 만든다.
 */
internal object SigningKey {
    private const val ALIAS = "pinco"
    private const val STORE = "AndroidKeyStore"
    private val store get() = KeyStore.getInstance(STORE).apply { load(null) }

    val exists get() = guarded { store.containsAlias(ALIAS) }

    /** 새 키를 만들고 공개키(SPKI DER)를 돌려준다. */
    fun create(): ByteArray = guarded { KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, STORE).apply {
        initialize(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .build(),
        )
    }.generateKeyPair().public.encoded }

    fun delete() = guarded { store.deleteEntry(ALIAS) }

    /** Keystore는 실패를 여러 예외로 알리므로 호출하는 쪽에는 하나로 보여 준다. */
    private inline fun <T> guarded(block: () -> T): T = try {
        block()
    } catch (error: ProviderException) {
        throw GeneralSecurityException(error)
    } catch (error: IOException) {
        throw GeneralSecurityException(error)
    }

    /** docs/PROTOCOL.md의 서명 메시지: 0x01, 서명 길이, DER 서명, JSON. */
    fun seal(nonce: ByteArray, json: ByteArray): ByteArray = guarded {
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(store.getKey(ALIAS, null) as? PrivateKey ?: throw KeyStoreException())
            update("pinco/1 galaxy>mac\u0000".toByteArray())
            update(nonce)
            update(json)
            sign()
        }
        byteArrayOf(1, signature.size.toByte()) + signature + json
    }

    /** 두 화면에서 비교할 30자리 숫자. */
    fun fingerprint(spki: ByteArray): String {
        val hash = MessageDigest.getInstance("SHA-256").digest("pinco/1 key\u0000".toByteArray() + spki)
        return (0 until 6).joinToString("") { i ->
            var n = 0L
            for (j in 0 until 5) n = n shl 8 or (hash[i * 5 + j].toLong() and 0xff)
            "%05d".format(Locale.ROOT, n % 100_000)
        }
    }
}
