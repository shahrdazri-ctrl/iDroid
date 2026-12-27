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
            ByteBuffer agent = ByteBuffer.allocate(240).order(ByteOrder.LITTLE_ENDIAN);
            agent.putInt(0xfeedfacf).putInt(0x0100000c).putInt(0).putInt(2).putInt(2).putInt(216);
            Files.write(file, agent.array());
            if (AppCryptex.present(staging)) throw new AssertionError("truncated commands");
            agent.putInt(20, 144);
            agent.putInt(32, 0x19).putInt(36, 72).putLong(80, 192);
            agent.putInt(104, 0x19).putInt(108, 72).putLong(144, 192).putLong(152, 48);
            Files.write(file, java.util.Arrays.copyOf(agent.array(), 239));
            if (AppCryptex.present(staging)) throw new AssertionError("truncated final segment");
            agent.putLong(144, Long.MAX_VALUE);
            Files.write(file, agent.array());
            if (AppCryptex.present(staging)) throw new AssertionError("overflowing segment offset");
            agent.putLong(144, 192).putInt(108, 0);
            Files.write(file, agent.array());
            if (AppCryptex.present(staging)) throw new AssertionError("invalid load command");
            agent.putInt(108, 72);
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
            Files.write(app.toPath().resolve("usr/libexec/AuthenticationServicesAgent"),
                        java.util.Arrays.copyOf(agent.array(), 239));
            if (AppCryptex.plan(directory, "member.dmg", false, false, false) != AppCryptex.Repair.READY)
                throw new AssertionError("missed local backup");
            if (!staging.mkdir() || AppCryptex.restoreBackup(app, staging, old)
                    || !AppCryptex.present(old) || !staging.delete())
                throw new AssertionError("rollback clobbered an existing directory");
            if (!AppCryptex.restoreBackup(app, staging, old) || !AppCryptex.present(app)
                    || old.exists() || AppCryptex.present(staging))
                throw new AssertionError("failed to restore the last working agent");
            for (boolean wide : new boolean[] {false, true}) {
                int second = 8 + (wide ? 32 : 20);
                ByteBuffer fat = ByteBuffer.allocate(128 + agent.capacity());
                fat.putInt(wide ? 0xcafebabf : 0xcafebabe).putInt(Integer.MAX_VALUE);
                Files.write(file, fat.array());
                if (AppCryptex.present(staging)) throw new AssertionError("invalid fat header");
                fat.putInt(4, 2);
                fat.position(128);
                fat.put(agent.array());
                if (wide) fat.putLong(second + 8, 128).putLong(second + 16, 240);
                else fat.putInt(second + 8, 128).putInt(second + 12, 240);
                Files.write(file, fat.array());
                if (AppCryptex.present(staging)) throw new AssertionError("no compatible slice");
                fat.putInt(second, 0x0100000c);
                Files.write(file, java.util.Arrays.copyOf(fat.array(), fat.capacity() - 1));
                if (AppCryptex.present(staging)) throw new AssertionError("truncated universal agent");
                Files.write(file, fat.array());
                if (!AppCryptex.present(staging)) throw new AssertionError("universal agent");
                if (wide) fat.putLong(second + 16, 239);
                else fat.putInt(second + 12, 239);
                Files.write(file, fat.array());
                if (AppCryptex.present(staging)) throw new AssertionError("segment outside selected slice");
            }
        } finally {
            try (java.util.stream.Stream<Path> paths = Files.walk(dir)) {
                for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toArray(Path[]::new))
                    Files.delete(path);
            }
        }
        System.out.println("AppCryptexTest OK");
    }
}
