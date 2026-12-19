// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;

public class AppCryptexTest {
    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("account-component");
        File app = dir.resolve("App").toFile(), old = dir.resolve("App.old").toFile();
        File staging = dir.resolve("App.new").toFile();
        try {
            if (!old.mkdir() || !AppCryptex.recover(app, old) || !app.isDirectory())
                throw new AssertionError("interrupted move");
            Path file = staging.toPath().resolve("usr/libexec/AuthenticationServicesAgent");
            Files.createDirectories(file.getParent());
            Files.createFile(file);
            if (AppCryptex.replace(app, staging, old) || !app.isDirectory())
                throw new AssertionError("empty agent");
            Files.write(file, new byte[]{1});
            if (!AppCryptex.replace(app, staging, old) || !AppCryptex.present(app) || !old.isDirectory())
                throw new AssertionError("replacement");
            if (!AppCryptex.recover(app, old) || !AppCryptex.present(app))
                throw new AssertionError("lost completed installation");
        } finally {
            try (java.util.stream.Stream<Path> paths = Files.walk(dir)) {
                for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toArray(Path[]::new))
                    Files.delete(path);
            }
        }
        System.out.println("AppCryptexTest OK");
    }
}
