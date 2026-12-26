// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;

public class AppCryptexTest {
    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("account-component");
        File app = dir.resolve("App").toFile(), old = dir.resolve("App.old").toFile();
        File staging = dir.resolve("App.new").toFile();
        try {
            File directory = dir.toFile();
            Path member = dir.resolve(".app-backfill/member.dmg");
            Files.createDirectories(member.getParent());
            Files.write(member.resolveSibling("member.dmg.part"), new byte[8]);
            if (AppCryptex.plan(directory, "member.dmg", false, true, false) != AppCryptex.Repair.NO_NETWORK ||
                    AppCryptex.plan(directory, "member.dmg", false, false, true) != AppCryptex.Repair.NO_SPACE ||
                    AppCryptex.plan(directory, "member.dmg", true, true, true) != AppCryptex.Repair.JOIN ||
                    AppCryptex.plan(directory, "member.dmg", false, true, true) != AppCryptex.Repair.FETCH ||
                    AppCryptex.plan(directory, null, false, true, true) != AppCryptex.Repair.UNAVAILABLE ||
                    AppCryptex.plan(app, "member.dmg", false, true, true) != AppCryptex.Repair.FETCH)
                throw new AssertionError("repair or interrupted download");
            Files.createFile(member);
            if (AppCryptex.plan(directory, "member.dmg", false, true, false) != AppCryptex.Repair.NO_NETWORK)
                throw new AssertionError("empty repair");
            Files.write(member, new byte[]{1});
            if (AppCryptex.plan(directory, "member.dmg", false, true, true) != AppCryptex.Repair.FETCH ||
                    AppCryptex.plan(member.toFile(), "member.dmg", false, true, true) != AppCryptex.Repair.UNAVAILABLE)
                throw new AssertionError("truncated repair or invalid path");
            try (java.io.RandomAccessFile dmg = new java.io.RandomAccessFile(member.toFile(), "rw")) {
                dmg.setLength(16L << 20);
            }
            Path linked = member.resolveSibling("linked.dmg");
            Files.createSymbolicLink(linked, member.getFileName());
            if (AppCryptex.prepared(linked.toFile())) throw new AssertionError("linked repair");
            if (AppCryptex.plan(directory, "member.dmg", false, true, false) != AppCryptex.Repair.READY ||
                    AppCryptex.plan(directory, "member.dmg", false, false, true) != AppCryptex.Repair.NO_SPACE)
                throw new AssertionError("offline repair needs extraction space");
            Files.delete(member);
            if (!old.mkdir() || !AppCryptex.recover(app, old) || !app.isDirectory())
                throw new AssertionError("interrupted move");
            Path file = staging.toPath().resolve("usr/libexec/AuthenticationServicesAgent");
            Files.createDirectories(file.getParent());
            Files.createFile(file);
            if (AppCryptex.replace(app, staging, old) || !app.isDirectory())
                throw new AssertionError("empty agent");
            Files.write(file, new byte[]{1});
            if (AppCryptex.present(staging)) throw new AssertionError("truncated header");
            ByteBuffer agent = ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN);
            agent.putInt(0xfeedfacf).putInt(0x0100000c).putInt(0).putInt(2).putInt(1).putInt(16);
            Files.write(file, agent.array());
            if (AppCryptex.present(staging)) throw new AssertionError("truncated commands");
            agent.putInt(20, 8);
            Files.write(file, agent.array());
            if (!AppCryptex.replace(app, staging, old) || !AppCryptex.present(app) || !old.isDirectory())
                throw new AssertionError("replacement");
            if (!AppCryptex.recover(app, old) || !AppCryptex.present(app))
                throw new AssertionError("lost completed installation");
            Path backup = old.toPath().resolve("usr/libexec/AuthenticationServicesAgent");
            Files.createDirectories(backup.getParent());
            Files.write(backup, agent.array());
            if (!AppCryptex.restoreBackup(app, staging, old) || !old.isDirectory())
                throw new AssertionError("replaced a working agent");
            Files.write(app.toPath().resolve("usr/libexec/AuthenticationServicesAgent"), new byte[40]);
            if (AppCryptex.plan(directory, "member.dmg", false, false, false) != AppCryptex.Repair.READY)
                throw new AssertionError("missed local backup");
            if (!staging.mkdir() || AppCryptex.restoreBackup(app, staging, old)
                    || !AppCryptex.present(old) || !staging.delete())
                throw new AssertionError("rollback clobbered an existing directory");
            if (!AppCryptex.restoreBackup(app, staging, old) || !AppCryptex.present(app)
                    || old.exists() || AppCryptex.present(staging))
                throw new AssertionError("failed to restore the last working agent");
            agent.order(ByteOrder.BIG_ENDIAN).putInt(0, 0xcafebabe).putInt(4, Integer.MAX_VALUE);
            Files.write(file, agent.array());
            if (AppCryptex.present(staging)) throw new AssertionError("invalid fat header");
            agent.putInt(4, 1);
            Files.write(file, agent.array());
            if (!AppCryptex.present(staging)) throw new AssertionError("universal agent header");
        } finally {
            try (java.util.stream.Stream<Path> paths = Files.walk(dir)) {
                for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toArray(Path[]::new))
                    Files.delete(path);
            }
        }
        System.out.println("AppCryptexTest OK");
    }
}
