// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.security.cert.CertPathValidatorException;
import java.security.cert.CertificateException;
import java.security.cert.CertificateExpiredException;
import java.security.cert.CertificateNotYetValidException;
import java.security.cert.PKIXReason;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLProtocolException;

final class TlsReport {
    static boolean passed(String status) {
        return "IPv4 TLS ok".equals(status) || "IPv6 TLS ok".equals(status) || "dual TLS ok".equals(status);
    }

    // Don't print exception messages. They can contain addresses,
    // certificate details or server-provided strings.
    static String failureLabel(IOException failure, boolean connected) {
        if (!connected) return failure instanceof SocketTimeoutException ? "TCP timeout" : "TCP failed";
        boolean certificate = false;
        int remaining = 8;
        for (Throwable error = failure; error != null && remaining-- > 0; error = error.getCause()) {
            if (error instanceof CertPathValidatorException) {
                CertPathValidatorException.Reason reason = ((CertPathValidatorException) error).getReason();
                if (reason == PKIXReason.NO_TRUST_ANCHOR) return "no trust anchor";
                if (reason == CertPathValidatorException.BasicReason.EXPIRED) return "expired certificate";
                if (reason == CertPathValidatorException.BasicReason.NOT_YET_VALID) return "early certificate";
                if (reason == CertPathValidatorException.BasicReason.REVOKED) return "revoked certificate";
                if (reason == CertPathValidatorException.BasicReason.UNDETERMINED_REVOCATION_STATUS)
                    return "unknown revocation status";
                if ("Trust anchor for certification path not found.".equals(error.getMessage()))
                    return "no trust anchor";
                return "certificate path";
            }
            if (error instanceof CertificateExpiredException) return "expired certificate";
            if (error instanceof CertificateNotYetValidException) return "early certificate";
            if (error instanceof CertificateException) {
                // Conscrypt's HTTPS endpoint check throws a plain CertificateException.
                // Recognize just its fixed diagnostic, never a server-provided suffix.
                String message = error.getMessage();
                if ("No subjectAltNames on the certificate match".equals(message))
                    return "hostname mismatch";
                // Conscrypt adds the policy result to this fixed prefix.
                // Discard it even when it appears to be just an enum.
                if (message != null && (message.equals("Certificate chain does not conform to required transparency policy")
                        || message.startsWith("Certificate chain does not conform to required transparency policy: ")))
                    return "certificate transparency";
                if ("Trusted chain does not end in a TrustAnchor".equals(message)) return "no trust anchor";
                if ("Certificate chain too long".equals(message)) return "chain length limit";
                if ("Path-building iteration limit exceeded".equals(message)) return "chain search limit";
                if ("Pin verification failed".equals(message)) return "certificate pin check";
                if (message != null && message.startsWith("Certificate blocklisted by public key: "))
                    return "blocked certificate";
                if (message != null && message.startsWith("Unacceptable certificate: "))
                    return "unacceptable certificate";
                if ("Trust anchor for certification path not found.".equals(message))
                    return "no trust anchor";
                certificate = true;
            }
            if (error instanceof SSLPeerUnverifiedException) return "unverified peer";
            if (error instanceof SocketTimeoutException) return "TLS timeout";
        }
        if (certificate) return "certificate check";
        if (failure instanceof SSLHandshakeException) return "TLS handshake";
        if (failure instanceof SSLProtocolException) return "TLS protocol";
        return "TLS I/O";
    }
}
