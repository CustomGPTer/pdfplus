package uk.jj.pdfplus.sign

import com.artifex.mupdf.fitz.FitzInputStream
import com.artifex.mupdf.fitz.PDFWidget
import com.artifex.mupdf.fitz.PKCS7Verifier
import org.bouncycastle.cert.X509CertificateHolder
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cms.CMSSignedData
import org.bouncycastle.cms.CMSSignedDataParser
import org.bouncycastle.cms.CMSTypedStream
import org.bouncycastle.cms.jcajce.JcaSimpleSignerInfoVerifierBuilder
import org.bouncycastle.operator.jcajce.JcaDigestCalculatorProviderBuilder
import java.security.KeyStore
import java.security.cert.CertPathBuilder
import java.security.cert.CertStore
import java.security.cert.CollectionCertStoreParameters
import java.security.cert.PKIXBuilderParameters
import java.security.cert.TrustAnchor
import java.security.cert.X509CertSelector
import java.security.cert.X509Certificate

internal object SignatureCheck {
    fun report(widget: PDFWidget): String {
        var subject = ""
        val verifier = object : PKCS7Verifier() {
            override fun checkDigest(stream: FitzInputStream, signature: ByteArray): Int {
                val parser = CMSSignedDataParser(JcaDigestCalculatorProviderBuilder().build(), CMSTypedStream(SignatureInput(stream)), signature)
                return try {
                    parser.signedContent.drain()
                    val certificates = parser.certificates.getMatches(null).filterIsInstance<X509CertificateHolder>()
                    val signers = parser.signerInfos.signers
                    val matches = signers.isNotEmpty() && signers.all { signer ->
                        val cert = certificates.singleOrNull { signer.sid.match(it) }
                        cert != null && signer.verify(JcaSimpleSignerInfoVerifierBuilder().build(cert))
                    }
                    if (matches) PKCS7VerifierOK else PKCS7VerifierDigestFailure
                } catch (_: Exception) { PKCS7VerifierUnknown } finally { parser.close() }
            }

            override fun checkCertificate(signature: ByteArray): Int = try {
                val cms = CMSSignedData(signature)
                val certificates = cms.certificates.getMatches(null)
                val converter = JcaX509CertificateConverter()
                val available = certificates.map { converter.getCertificate(it) }
                val ks = KeyStore.getInstance("AndroidCAStore").apply { load(null) }
                val anchors = ks.aliases().asSequence().mapNotNull { ks.getCertificate(it) as? X509Certificate }.map { TrustAnchor(it, null) }.toSet()
                val signers = cms.signerInfos.signers
                val trusted = signers.isNotEmpty() && signers.all { signer ->
                    val holder: X509CertificateHolder = certificates.singleOrNull { signer.sid.match(it) } ?: return@all false
                    val cert = converter.getCertificate(holder)
                    subject = cert.subjectX500Principal.name
                    cert.checkValidity()
                    val selector = X509CertSelector().apply { certificate = cert }
                    val params = PKIXBuilderParameters(anchors, selector).apply {
                        isRevocationEnabled = false
                        addCertStore(CertStore.getInstance("Collection", CollectionCertStoreParameters(available)))
                    }
                    CertPathBuilder.getInstance("PKIX").build(params)
                    true
                }
                if (trusted) PKCS7VerifierOK else PKCS7VerifierNotTrusted
            } catch (_: Exception) { PKCS7VerifierNotTrusted }
        }
        return try {
            val digest = runCatching { widget.checkDigest(verifier) }.getOrDefault(PKCS7Verifier.PKCS7VerifierUnknown)
            val trust = runCatching { widget.checkCertificate(verifier) }.getOrDefault(PKCS7Verifier.PKCS7VerifierUnknown)
            val changes = runCatching { widget.incrementalChangesSinceSigning() }.getOrNull()
            listOfNotNull(
                subject.takeIf { it.isNotEmpty() },
                when (digest) { PKCS7Verifier.PKCS7VerifierOK -> "Signed content matches its signature."; PKCS7Verifier.PKCS7VerifierDigestFailure -> "Signature integrity check failed."; else -> "Signature integrity could not be verified." },
                if (trust == PKCS7Verifier.PKCS7VerifierOK) "Certificate is currently valid and chains to a trusted device authority." else "Certificate trust or current validity could not be established.",
                when (changes) { true -> "The PDF contains changes made after signing."; false -> "No later PDF revision was detected."; null -> "Later revisions could not be checked." },
                "Offline verification. Certificate revocation and trusted signing time are not checked."
            ).joinToString("\n\n")
        } finally { verifier.destroy() }
    }
}
