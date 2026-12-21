package com.sleeve.app.util

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import com.sleeve.app.App
import java.io.File
import java.security.MessageDigest

/** The digest GitHub publishes for a release asset, if any. */
internal sealed interface PublishedDigest {
    /** The release carries no digest; verification falls back to signatures. */
    data object Absent : PublishedDigest

    data class Sha256(val hex: String) : PublishedDigest

    /** A digest is published but not in a form this build understands. */
    data object Unsupported : PublishedDigest
}

internal fun parsePublishedDigest(raw: String?): PublishedDigest {
    if (raw.isNullOrBlank()) return PublishedDigest.Absent
    val hex = raw.removePrefix("sha256:")
    val isSha256 =
        raw.startsWith("sha256:") &&
            hex.length == 64 &&
            hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
    return if (isSha256) PublishedDigest.Sha256(hex.lowercase()) else PublishedDigest.Unsupported
}

internal fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

internal fun sha256Hex(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read == -1) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

/**
 * SHA-256 of the release signing certificate (`CN=Sleeve, O=Burry071`). It is the
 * `cert_sha256` recorded in release-record.json and was checked with `apksigner` on the
 * published v2.3.0 asset; ReleaseCertPinTest keeps it equal to the newest published record.
 */
internal const val RELEASE_CERT_SHA256 =
    "2d5fd54b83c2b24d5fc267b8d082c936c44fd113db4267eb1c2f573a36adcad3"

/** True when one of [digests] is the pinned certificate. A blank pin matches nothing. */
internal fun matchesPinnedCert(digests: Set<String>, pinned: String): Boolean =
    pinned.isNotBlank() && digests.any { it.equals(pinned, ignoreCase = true) }

/** Whether this install was signed with the project release key. */
internal sealed interface SignerState {
    data object Official : SignerState

    /** Signed with some other key: a fork, a CI artifact, or a debug build. */
    data object NotOfficial : SignerState

    /** The platform returned no signer, so the build cannot be vouched for. */
    data object Unreadable : SignerState
}

/**
 * Classifies an install from its current signers and, on API 28+, its rotation history. A rotated
 * app still counts when the pinned key appears in its lineage: Android only builds a lineage the
 * old key signed. [history] is null on API 24-27 and for multi-signer apps.
 */
internal fun classifySigners(
    current: Set<String>?,
    history: Set<String>?,
    pinned: String,
): SignerState =
    when {
        current.isNullOrEmpty() -> SignerState.Unreadable
        matchesPinnedCert(current, pinned) -> SignerState.Official
        history != null && matchesPinnedCert(history, pinned) -> SignerState.Official
        else -> SignerState.NotOfficial
    }

/**
 * Integrity gate for the update APK: the published SHA-256 when the release has
 * one, plus signing-certificate continuity with the installed app. Returns null
 * when the file is safe to hand to the installer, otherwise the reason it is not.
 */
object UpdateVerifier {

    internal fun packageNameMismatchError(
        archivePackage: String?,
        installedPackage: String,
        isDebugBuild: Boolean,
    ): String? {
        if (archivePackage.isNullOrBlank()) return "Update APK has no package name"
        if (archivePackage == installedPackage) return null
        if (isDebugBuild) return null
        return "Update package name ($archivePackage) does not match installed app ($installedPackage)"
    }

    /** Reads this install's signers; the Android edge of [classifySigners]. */
    internal fun officialBuildState(context: Context): SignerState {
        val info = installedInfo(context) ?: return SignerState.Unreadable
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            return classifySigners(signerCertificates(info), null, RELEASE_CERT_SHA256)
        }
        val signing = info.signingInfo ?: return SignerState.Unreadable
        val current = signerCertificates(info)
        // The lineage is only defined for a single signer.
        val history =
            if (signing.hasMultipleSigners()) null
            else
                signing.signingCertificateHistory
                    ?.map { sha256Hex(it.toByteArray()) }
                    ?.toSet()
        return classifySigners(current, history, RELEASE_CERT_SHA256)
    }

    fun isOfficialReleaseBuild(context: Context): Boolean =
        officialBuildState(context) == SignerState.Official

    /**
     * Why this build must not download an update, or null when it may. Checked before any
     * transfer so forks, CI artifacts and debug installs fail without spending bandwidth.
     */
    fun downloadBlockedReason(context: Context): String? =
        if (isOfficialReleaseBuild(context)) null else blockedMessage(officialBuildState(context))

    internal fun blockedMessage(state: SignerState): String? =
        when (state) {
            SignerState.Official -> null
            SignerState.NotOfficial ->
                "Updates are only offered to builds signed with the official Sleeve release key"
            SignerState.Unreadable -> "Cannot read this build's signing certificate"
        }

    fun verify(context: Context, file: File, expectedDigest: String?): String? {
        if (expectedDigest != null && !sha256Hex(file).equals(expectedDigest, ignoreCase = true)) {
            return "Update APK checksum mismatch"
        }

        val archiveInfo = archiveInfo(context, file) ?: return "Update is not a valid APK"
        val isDebug = App.isDebugBuild()

        packageNameMismatchError(archiveInfo.packageName, context.packageName, isDebug)?.let {
            return it
        }

        // Only a debug build may install the release app side by side: the
        // package names differ, so Android enforces no signature continuity.
        if (isDebug && archiveInfo.packageName != context.packageName) return null

        val installedInfo =
            installedInfo(context) ?: return "Cannot read the installed signing certificate"
        val installedCerts =
            signerCertificates(installedInfo)
                ?: return "Cannot read the installed signing certificate"
        val archiveCerts =
            signerCertificates(archiveInfo) ?: return "Cannot read the update signing certificate"

        return if (installedCerts == archiveCerts) null else "Update is signed by a different key"
    }

    @Suppress("DEPRECATION")
    private fun archiveInfo(context: Context, file: File): PackageInfo? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            context.packageManager.getPackageArchiveInfo(
                file.absolutePath,
                PackageManager.GET_SIGNING_CERTIFICATES,
            )
        } else {
            context.packageManager.getPackageArchiveInfo(
                file.absolutePath,
                PackageManager.GET_SIGNATURES,
            )
        }

    @Suppress("DEPRECATION")
    private fun installedInfo(context: Context): PackageInfo? =
        runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    context.packageManager.getPackageInfo(
                        context.packageName,
                        PackageManager.GET_SIGNING_CERTIFICATES,
                    )
                } else {
                    context.packageManager.getPackageInfo(
                        context.packageName,
                        PackageManager.GET_SIGNATURES,
                    )
                }
            }
            .getOrNull()

    @Suppress("DEPRECATION")
    private fun signerCertificates(info: PackageInfo): Set<String>? {
        val certs: Array<Signature>? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.signingInfo?.apkContentsSigners
            } else {
                info.signatures
            }
        return certs?.takeIf { it.isNotEmpty() }?.map { sha256Hex(it.toByteArray()) }?.toSet()
    }
}
