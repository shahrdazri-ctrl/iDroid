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

/** Keep diagnostic output fixed and the control separate from the actual result. */
public final class TlsReportTest {
    private static void check(IOException failure, boolean connected, String expected) {
        String label = TlsReport.failureLabel(failure, connected);
        if (!expected.equals(label) || TlsReport.passed("dual " + label + ", Android control TLS ok"))
            throw new AssertionError(expected);
    }

    public static void main(String[] args) {
        String detail = "private.example.invalid";
        check(new IOException(detail), false, "TCP failed");
        check(new SocketTimeoutException(detail), false, "TCP timeout");
        check(new SocketTimeoutException(detail), true, "TLS timeout");
        check(new SSLHandshakeException(detail), true, "TLS handshake");
        check(new SSLProtocolException(detail), true, "TLS protocol");
        check(new SSLPeerUnverifiedException(detail), true, "unverified peer");
        check(new IOException(new CertificateException(detail)), true, "certificate check");
        String mismatch = "No subjectAltNames on the certificate match";
        check(new IOException(new CertificateException(mismatch)), true, "hostname mismatch");
        check(new IOException(new CertificateException(mismatch + detail)), true, "certificate check");
        check(new IOException(new CertificateException()), true, "certificate check");
        String ct = "Certificate chain does not conform to required transparency policy";
        check(new IOException(new CertificateException(ct)), true, "certificate transparency");
        check(new IOException(new CertificateException(ct + ": " + detail)), true, "certificate transparency");
        check(new IOException(new CertificateException(detail + ct)), true, "certificate check");
        check(new IOException(new CertPathValidatorException("Trust anchor for certification path not found.")),
                true, "no trust anchor");
        check(new IOException(new CertPathValidatorException(detail, null, null, -1,
                CertPathValidatorException.BasicReason.REVOKED)), true, "revoked certificate");
        check(new IOException(new CertPathValidatorException(detail, null, null, -1,
                CertPathValidatorException.BasicReason.UNDETERMINED_REVOCATION_STATUS)), true, "unknown revocation status");
        check(new IOException(new CertificateException("Trusted chain does not end in a TrustAnchor")),
                true, "no trust anchor");
        check(new IOException(new CertificateException("Certificate chain too long")), true, "chain length limit");
        check(new IOException(new CertificateException("Path-building iteration limit exceeded")), true, "chain search limit");
        check(new IOException(new CertificateException("Pin verification failed")), true, "certificate pin check");
        check(new IOException(new CertificateException("Certificate blocklisted by public key: " + detail)),
                true, "blocked certificate");
        check(new IOException(new CertificateException("Unacceptable certificate: " + detail)),
                true, "unacceptable certificate");
        check(new IOException(new CertificateException("Trust anchor for certification path not found.")),
                true, "no trust anchor");
        check(new IOException(new CertificateExpiredException(detail)), true, "expired certificate");
        check(new IOException(new CertificateNotYetValidException(detail)), true, "early certificate");
        SSLHandshakeException outer = new SSLHandshakeException(detail);
        outer.initCause(new CertificateException(new CertPathValidatorException(
                detail, null, null, -1, PKIXReason.NO_TRUST_ANCHOR)));
        check(outer, true, "no trust anchor");
        for (String result : new String[]{"dual TLS ok", "IPv4 TLS ok", "IPv6 TLS ok"})
            if (!TlsReport.passed(result) || TlsReport.passed(result + " extra")) throw new AssertionError();
        System.out.println("Android TLS result filtering passed");
    }
}
