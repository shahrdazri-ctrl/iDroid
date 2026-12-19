// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

// Run with the built app classes and the platform android.jar on the classpath.
public final class InstallHistoryTest {
    private static void check(String receipt, int expected) {
        if (InstallHistory.executableProblem(receipt) != expected) throw new AssertionError(receipt);
    }

    public static void main(String[] args) {
        check("Its executable is missing.", R.string.ipa_bad_executable);
        check("Its executable is cut short.", R.string.ipa_bad_executable);
        check("It has no 64-bit ARM code.", R.string.ipa_no_arm64);
        check("It is encrypted by the App Store. Only decrypted IPA files can be installed.",
                R.string.ipa_store_encrypted);
        check("It has no 64-bit ARM code. Extra diagnostic", 0);
        check("This app requires App Store authorization. Choose an unencrypted iOS device build from the developer.",
                R.string.ipa_store_encrypted);
        check("It is encrypted by the App Store. Extra diagnostic", 0);
        check("A required library is invalid.", R.string.ipa_invalid_library);
        check("A required embedded framework is missing.", R.string.ipa_missing_framework);
        check("The installer could not finish checking the required libraries.", R.string.ipa_library_limit);
        check("Unexpected error", 0);
    }
}
