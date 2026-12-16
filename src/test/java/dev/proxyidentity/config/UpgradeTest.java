package dev.proxyidentity.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.Logger;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class UpgradeTest {
    @TempDir Path dir;
    private final Logger logger = Logger.getAnonymousLogger();
    private static final String OLD = "config-version: 3\nproxy-protocol:\n  require-header: true\n  accept-v1: false\n  handshake-timeout-ms: 1800\n"
            + "security:\n  trusted-proxies: [192.0.2.5]\n  blocked-ips: [198.51.100.0/24]\n  blocked-countries:\ngeoip:\n  enabled: false\n  update-days: 7\n";

    @Test void originalUnversionedConfigKeepsTrustAndExistingBackup() throws Exception {
        String original = "debug: yes\nproxy-protocol:\n  enabled: on\n  accept-v1: 0\n  accept-v2: 1\n"
                + "security:\n  trusted-proxies:\n    - 127.0.0.1\n    - '::1'\n    - 10.0.0.0/8\n    - 172.16.0.0/12\n    - 192.168.0.0/16\n";
        Files.write(dir.resolve("config.yml"), original.getBytes(UTF_8));
        Path backup = Files.write(dir.resolve("config.yml.bak"), new byte[]{42});
        try (Settings settings = new Settings(dir, logger)) {
            settings.reload();
            Policy p = settings.current();
            assertTrue(p.enabled && p.debug && p.requireHeader && p.acceptV2);
            assertFalse(p.acceptV1);
            for (String address : new String[]{"127.0.0.1", "::1", "10.1.1.1", "172.16.1.2", "192.168.1.1"})
                assertTrue(p.trusts(InetAddress.getByName(address)), address);
            assertFalse(p.trusts(InetAddress.getByName("192.0.2.1")));
            assertArrayEquals(new byte[]{42}, Files.readAllBytes(backup));
            try (java.nio.file.DirectoryStream<Path> backups = Files.newDirectoryStream(dir, "config-legacy-*.bak")) {
                java.util.Iterator<Path> files = backups.iterator();
                assertArrayEquals(original.getBytes(UTF_8), Files.readAllBytes(files.next()));
                assertFalse(files.hasNext());
            }
        }
    }

    @Test void legacyGeoIpDownloadsRequireExplicitOptIn() throws Exception {
        Path file = dir.resolve("config.yml");
        String enabled = OLD.replace("enabled: false\n  update-days: 7", "enabled: true");
        for (String option : new String[]{"", "  auto-update: off\n", "  auto-update: on\n"}) {
            Files.write(file, (enabled + option).getBytes(UTF_8));
            try (Settings settings = new Settings(dir, logger)) {
                String migrated = new String(Files.readAllBytes(file), UTF_8);
                assertEquals(option.contains(": on"), migrated.contains("https://"));
                assertTrue(migrated.contains("geoip-update-hours: 168"));
            }
        }
    }

    @Test void migrationPreservesExplicitConsentAcrossLegacyVersions() throws Exception {
        Path file = dir.resolve("config.yml");
        for (int version = 0; version <= 3; version++) {
            String header = version == 0 ? "" : "config-version: " + version + "\n";
            for (String option : new String[]{"", "no", "off", "false", "0", "yes", "on", "true", "1"}) {
                String config = header + OLD.substring(OLD.indexOf("proxy-protocol:"))
                        .replace("enabled: false", "enabled: true");
                if (!option.isEmpty()) config += "  auto-update: " + option + "\n";
                Files.write(file, config.getBytes(UTF_8));
                try (Settings settings = new Settings(dir, logger)) {
                    byte[] once = Files.readAllBytes(file);
                    boolean optedIn = java.util.Arrays.asList("yes", "on", "true", "1").contains(option);
                    assertEquals(optedIn, new String(once, UTF_8).contains("https://"), header + option);
                    settings.reload();
                    assertArrayEquals(once, Files.readAllBytes(file));
                }
            }
        }
    }

    @Test void legacySettingsAreBackedUpAndMigratedOnce() throws Exception {
        Path file = Files.write(dir.resolve("config.yml"), OLD.getBytes(UTF_8));
        try (Settings settings = new Settings(dir, logger)) {
            byte[] converted = Files.readAllBytes(file);
            assertArrayEquals(OLD.getBytes(UTF_8), Files.readAllBytes(dir.resolve("config.yml.bak")));
            settings.reload();
            assertArrayEquals(converted, Files.readAllBytes(file));
            Policy p = settings.current();
            assertTrue(p.trusts(InetAddress.getByName("192.0.2.5")));
            assertFalse(p.trusts(InetAddress.getByName("127.0.0.1")));
            assertFalse(p.permits(InetAddress.getByName("198.51.100.5")));
            assertFalse(p.acceptV1);
            assertEquals(1800, p.timeoutMillis);
            assertTrue(p.checkUpdates);
        }
    }

    @Test void invalidMigrationDoesNotChangePolicyOrFiles() throws Exception {
        try (Settings settings = new Settings(dir, logger)) {
            Policy before = settings.current();
            for (String contents : new String[]{OLD.replace("192.0.2.5", "192.0.2.5/40"), OLD + "trusted-proxies: []\n",
                    OLD.replace("enabled: false", "enabled: true\n  database-path: custom.mmdb"),
                    OLD.replace("enabled: false", "enabled: true\n  auto-update: invalid"),
                    "geoip-enabled: invalid\n", "check-updates: invalid\n", "config-version: 3\n"}) {
                Path file = Files.write(dir.resolve("config.yml"), contents.getBytes(UTF_8));
                assertThrows(IOException.class, settings::reload);
                assertSame(before, settings.current());
                assertArrayEquals(contents.getBytes(UTF_8), Files.readAllBytes(file));
                assertFalse(Files.exists(dir.resolve("config.yml.bak")));
            }
        }
    }

    @Test void updateCheckCanBeDisabledIndependentlyOfMetrics() throws Exception {
        Files.write(dir.resolve("config.yml"), "config-version: 1\ncheck-updates: false\nbstats-id: 0\n".getBytes(UTF_8));
        try (Settings settings = new Settings(dir, logger)) {
            assertFalse(settings.current().checkUpdates);
            assertEquals(0, settings.current().bstatsId);
        }
    }
}
