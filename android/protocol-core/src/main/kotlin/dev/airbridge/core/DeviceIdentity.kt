package dev.airbridge.core

import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.ExtendedKeyUsage
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Security
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Date
import java.util.UUID

// MARK: - Device identity

/**
 * A per-installation ECDSA P-256 identity with a self-signed X.509 v3 certificate
 * (PROTOCOL §12.1). The certificate is the device's long-term identity.
 */
class DeviceIdentity private constructor(
    val deviceId: UUID,
    val keyPair: KeyPair,
    val certificate: X509Certificate
) {
    val privateKey: PrivateKey get() = keyPair.private
    val publicKey: PublicKey get() = keyPair.public

    /** Lowercase 64-hex SHA-256 of the DER certificate. */
    val fingerprint: String get() = Sha256.hex(certificate.encoded)

    /** First 16 hex characters, used only as a UI hint in mDNS TXT records. */
    val fingerprintPrefix: String get() = fingerprint.take(16)

    val notBefore: Date get() = certificate.notBefore
    val notAfter: Date get() = certificate.notAfter

    // MARK: PKCS#12 / KeyStore persistence

    /** Serializes the key pair and certificate as a PKCS#12 KeyStore. */
    fun toPkcs12(password: CharArray): ByteArray {
        val store = KeyStore.getInstance(PKCS12)
        store.load(null, null)
        store.setKeyEntry(KEY_ALIAS, privateKey, password, arrayOf(certificate))
        val out = ByteArrayOutputStream()
        store.store(out, password)
        return out.toByteArray()
    }

    /** Writes a PKCS#12 file atomically with owner-only permissions. */
    fun savePkcs12(path: Path, password: CharArray) {
        val absolute = path.toAbsolutePath()
        val parent = absolute.parent ?: throw DeviceIdentityException("path has no parent: $path")
        Files.createDirectories(parent)
        val temporary = Files.createTempFile(parent, ".airbridge-identity-", ".p12.tmp")
        try {
            Files.write(temporary, toPkcs12(password))
            try {
                Files.move(
                    temporary,
                    absolute,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary, absolute, StandardCopyOption.REPLACE_EXISTING)
            }
            setOwnerOnlyPermissions(absolute)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    companion object {
        const val KEY_ALIAS = "airbridge-identity"
        private const val PROVIDER = "BC"
        private const val PKCS12 = "PKCS12"

        /** Generates a fresh P-256 key pair and a self-signed X.509 v3 certificate. */
        fun generate(deviceId: UUID = UUID.randomUUID(), validityYears: Int = 10): DeviceIdentity {
            ensureBouncyCastle()
            val generator = KeyPairGenerator.getInstance("EC", PROVIDER)
            generator.initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
            val keyPair = generator.generateKeyPair()

            val now = Instant.now()
            val notBefore = Date.from(now.minus(5, ChronoUnit.MINUTES))
            val notAfter = Date.from(now.plus(validityYears * 365L, ChronoUnit.DAYS))
            val serial = BigInteger(128, SecureRandom()).max(BigInteger.ONE)

            val subject = X500Name("CN=${deviceId.toString().lowercase()}")
            val builder = JcaX509v3CertificateBuilder(
                subject,
                serial,
                notBefore,
                notAfter,
                subject,
                keyPair.public
            )
            builder.addExtension(Extension.basicConstraints, true, BasicConstraints(false))
            builder.addExtension(Extension.keyUsage, true, KeyUsage(KeyUsage.digitalSignature))
            builder.addExtension(
                Extension.extendedKeyUsage,
                false,
                ExtendedKeyUsage(
                    arrayOf(KeyPurposeId.id_kp_serverAuth, KeyPurposeId.id_kp_clientAuth)
                )
            )
            builder.addExtension(
                Extension.subjectKeyIdentifier,
                false,
                JcaX509ExtensionUtils().createSubjectKeyIdentifier(keyPair.public)
            )

            val signer = JcaContentSignerBuilder("SHA256withECDSA")
                .setProvider(PROVIDER)
                .build(keyPair.private)
            val certificate = JcaX509CertificateConverter()
                .setProvider(PROVIDER)
                .getCertificate(builder.build(signer))
            certificate.verify(keyPair.public)

            return DeviceIdentity(deviceId, keyPair, certificate)
        }

        /** Loads an identity from PKCS#12 bytes. */
        fun fromPkcs12(bytes: ByteArray, password: CharArray): DeviceIdentity {
            ensureBouncyCastle()
            val store = KeyStore.getInstance(PKCS12)
            try {
                store.load(ByteArrayInputStream(bytes), password)
            } catch (error: Exception) {
                throw DeviceIdentityException("could not read PKCS#12 identity", error)
            }

            var alias: String? = null
            try {
                val aliases = store.aliases()
                while (aliases.hasMoreElements()) {
                    val candidate = aliases.nextElement()
                    if (store.isKeyEntry(candidate)) {
                        alias = candidate
                        break
                    }
                }
            } catch (error: Exception) {
                throw DeviceIdentityException("could not inspect PKCS#12 identity", error)
            }
            if (alias == null) throw DeviceIdentityException("no identity in PKCS#12 data")

            val key = try {
                store.getKey(alias, password) as? PrivateKey
            } catch (error: Exception) {
                throw DeviceIdentityException("could not read private key", error)
            } ?: throw DeviceIdentityException("no private key in PKCS#12 data")
            val certificate = store.getCertificate(alias) as? X509Certificate
                ?: throw DeviceIdentityException("no certificate in PKCS#12 data")

            return DeviceIdentity(deviceIdFrom(certificate), KeyPair(certificate.publicKey, key), certificate)
        }

        /** Loads an identity from a PKCS#12 file. */
        fun loadPkcs12(path: Path, password: CharArray): DeviceIdentity =
            fromPkcs12(Files.readAllBytes(path), password)

        private fun deviceIdFrom(certificate: X509Certificate): UUID {
            val subject = certificate.subjectX500Principal.name
            val commonName = subject.split(',')
                .map { it.trim() }
                .firstOrNull { it.startsWith("CN=") }
                ?.substring(3)
                ?: throw DeviceIdentityException("certificate has no common name")
            return try {
                UUID.fromString(commonName)
            } catch (error: IllegalArgumentException) {
                throw DeviceIdentityException("certificate common name is not a UUID", error)
            }
        }
    }
}

class DeviceIdentityException(message: String, cause: Throwable? = null) :
    Exception(message, cause)

internal fun ensureBouncyCastle() {
    if (Security.getProvider("BC") == null) {
        Security.addProvider(BouncyCastleProvider())
    }
}

internal fun setOwnerOnlyPermissions(path: Path) {
    try {
        Files.setPosixFilePermissions(
            path,
            java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")
        )
    } catch (_: UnsupportedOperationException) {
        // Non-POSIX file system (e.g. Windows): best effort only.
    }
}
