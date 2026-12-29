package com.prism.family

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * Who is family. Every Prism app carries a card in its manifest (`com.prism.family.CARD`): a signature, by the family
 * key, over the app's package name and the certificate it is signed with. Any Prism app can check it on the phone, with no
 * list to keep up to date, and each app keeps its own signing key. The card isn't secret: copied into another app it
 * doesn't verify, as Android itself says which package and certificate that app has.
 *
 * This folder is copied into each Prism app as it is ([FamilyDoor.CODE_VERSION]); nothing in it may name one of them.
 */
object FamilyCard {
    const val META = "com.prism.family.CARD"

    /** The family key's public half, and the one that signs test copies' cards (its private half opens nothing real). */
    private const val FAMILY_KEY =
        "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEy+j7vlZlOYHs4SN453WISjo3mUKU1xISZyisCjI6PjorW+qn0QK9UDBloQZAMAZDavhHFNhYGRAViRPm85mDvw=="
    private const val TEST_KEY =
        "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEt+kh0Mfh5AaA6AolWKLHTv0DfRoNsU9XHD/1qOW9SHBZiDmtAOQ9qVc6NiStMjdkmwmBoG4zyMk2Ck2NfO0YIQ=="

    enum class Kind { REAL, TEST }

    /** What a card signs. [cert]: the SHA-256 of the signing certificate, in small hex letters. */
    fun message(pkg: String, cert: String): String = "PRISMFAMILY1|$pkg|$cert"

    /** The kind of family [card] makes the app [pkg] signed with [cert], or null when it is none. */
    fun kindOf(card: String?, pkg: String, cert: String): Kind? {
        // A P-256 signature is at most 72 bytes; anything longer isn't one and isn't worth reading.
        if (card.isNullOrEmpty() || card.length > 120) return null
        val signature = runCatching { Base64.getUrlDecoder().decode(card) }.getOrNull() ?: return null
        val signed = message(pkg, cert).toByteArray(Charsets.UTF_8)
        return when {
            verified(FAMILY_KEY, signed, signature) -> Kind.REAL
            verified(TEST_KEY, signed, signature) -> Kind.TEST
            else -> null
        }
    }

    private fun verified(key: String, signed: ByteArray, signature: ByteArray): Boolean = runCatching {
        Signature.getInstance("SHA256withECDSA").run {
            initVerify(publicKey(key))
            update(signed)
            verify(signature)
        }
    }.getOrDefault(false)

    private fun publicKey(key: String): PublicKey =
        KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(key)))

    /** The installed app [pkg]'s kind, read from Android itself; null when it isn't family, isn't there or can't be seen. */
    fun kindOf(context: Context, pkg: String): Kind? = runCatching {
        val info = packageInfo(context.packageManager, pkg)
        val cert = certificateOf(info) ?: return null
        kindOf(info.applicationInfo?.metaData?.getString(META), pkg, cert)
    }.getOrNull()

    /** Whether [pkg] and this app are the same family: real apps know real ones only, test copies only test copies. */
    fun isFamily(context: Context, pkg: String): Boolean {
        if (pkg == context.packageName) return true
        val mine = own ?: (kindOf(context, context.packageName) ?: return false).also { own = it }
        return kindOf(context, pkg) == mine
    }

    /** This app's own kind: it can't change while the app runs. */
    @Volatile private var own: Kind? = null

    /** Forgets this app's own kind (for tests, where one process is several apps). */
    fun forget() { own = null }

    @Suppress("DEPRECATION")
    private fun packageInfo(manager: PackageManager, pkg: String): PackageInfo = manager.getPackageInfo(
        pkg, PackageManager.GET_META_DATA or if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES,
    )

    /** The one certificate the app is signed with now. An app with several signers has no card. */
    @Suppress("DEPRECATION")
    private fun certificateOf(info: PackageInfo): String? {
        val signers = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures
        val only = signers?.singleOrNull() ?: return null
        return MessageDigest.getInstance("SHA-256").digest(only.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
