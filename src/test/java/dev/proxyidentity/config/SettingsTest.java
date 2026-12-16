package dev.proxyidentity.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.Logger;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class SettingsTest {
    @TempDir Path dir;
    private final Logger log = Logger.getAnonymousLogger();

    private Path write(String text) throws Exception {
        return Files.write(dir.resolve("config.yml"), text.getBytes(UTF_8));
    }

    private static InetAddress ip(String text) throws Exception {
        return InetAddress.getByName(text);
    }

    @Test void createsDefaultsAndClosesIdempotently() throws Exception {
        Settings settings = new Settings(dir.resolve("new"), log);
        try (Settings ignored = settings) {
            Policy p = settings.current();
            assertTrue(Files.exists(dir.resolve("new/config.yml")));
            assertTrue(p.enabled && p.requireHeader && p.acceptV1 && p.acceptV2 && p.allowStatus);
            assertFalse(p.debug);
            assertEquals(3000, p.timeoutMillis);
            assertEquals(0, p.bstatsId);
            assertTrue(p.trusts(ip("127.0.0.1")));
            assertTrue(p.trusts(ip("::1")));
            assertFalse(p.trusts(ip("10.0.0.1")));
            assertTrue(p.permits(ip("10.0.0.1")));
        }
        settings.close();
        assertThrows(IllegalStateException.class, settings::reload);
    }

    @Test void upgradesConfigWithoutTrailingNewline() throws Exception {
        write("config-version: 1\ndebug: true");
        try (Settings settings = new Settings(dir, log)) {
            settings.reload();
            assertTrue(settings.current().debug);
        }
    }

    @Test void upgradesOnlyAfterValidationAndKeepsOriginalBackup() throws Exception {
        String original = "# 自定义配置\ndebug: true\nbstats-id: 17\ntrusted-proxies: []\nextra: keep\n";
        Path config = write(original);
        try (Settings settings = new Settings(dir, log)) {
            assertArrayEquals(original.getBytes(UTF_8), Files.readAllBytes(dir.resolve("config.yml.bak")));
            String upgraded = new String(Files.readAllBytes(config), UTF_8);
            assertTrue(upgraded.contains("config-version: 1"));
            assertTrue(upgraded.contains("extra: keep"));
            assertTrue(upgraded.contains("timeout-millis: 3000"));
            settings.reload();
            assertEquals(upgraded, new String(Files.readAllBytes(config), UTF_8));
            assertTrue(settings.current().debug);
            assertEquals(17, settings.current().bstatsId);
            assertFalse(settings.current().trusts(ip("127.0.0.1")));
        }
    }

    @Test void everyPrefixMatchesExactlyUntilTheFirstDifferentBit() throws Exception {
        java.util.Random random = new java.util.Random(200);
        for (int width : new int[]{32, 128}) {
            byte[] base = new byte[width / 8];
            random.nextBytes(base);
            InetAddress original = InetAddress.getByAddress(base);
            for (int prefix = 0; prefix <= width; prefix++) {
                Cidr range = Cidr.parse(original.getHostAddress() + "/" + prefix, false);
                assertTrue(range.contains(original));
                for (int bit = 0; bit < width; bit++) {
                    byte[] other = base.clone();
                    other[bit / 8] ^= 128 >>> (bit % 8);
                    assertEquals(bit >= prefix, range.contains(InetAddress.getByAddress(other)), width + "/" + prefix + " bit=" + bit);
                }
            }
        }
    }

    @Test void matchesPartialBytesDomainsAndSeparateAddressFamilies() throws Exception {
        write("trusted-proxies: [localhost, 192.0.2.129/25, '2001:db8:1::/47']\n"
            + "blocked-ips: [192.0.2.1, 10.0.0.0/9, '2001:db8::/33']\n");
        try (Settings settings = new Settings(dir, log)) {
            Policy p = settings.current();
            for (InetAddress address : InetAddress.getAllByName("localhost")) assertTrue(p.trusts(address));
            assertTrue(p.trusts(ip("192.0.2.255")));
            assertFalse(p.trusts(ip("192.0.2.127")));
            assertTrue(p.trusts(ip("2001:db8::1")));
            assertFalse(p.trusts(ip("2001:db8:2::1")));
            assertFalse(p.permits(ip("192.0.2.1")));
            assertTrue(p.permits(ip("192.0.2.2")));
            assertFalse(p.permits(ip("10.127.0.1")));
            assertTrue(p.permits(ip("10.128.0.1")));
            assertFalse(p.permits(ip("2001:db8:7fff::1")));
            assertTrue(p.permits(ip("2001:db8:8000::1")));
            write("trusted-proxies: [0.0.0.0/0]\nrequire-header: false\naccept-v1: false\nallow-status: false\ntimeout-millis: 200\n");
            settings.reload();
            Policy next = settings.current();
            assertNotSame(p, next);
            assertTrue(next.trusts(ip("10.0.0.1")));
            assertFalse(next.trusts(ip("::1")));
            assertFalse(next.acceptV1 || next.requireHeader || next.allowStatus);
            assertEquals(200, next.timeoutMillis);
            assertFalse(p.trusts(ip("10.0.0.1")));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "[]", "config-version: 2", "timeout-millis: 0", "bstats-id: -1",
        "enabled: 'false'", "debug: true\ndebug: false", "accept-v1: false\naccept-v2: false",
        "blocked-ips: localhost", "blocked-ips: [localhost]", "trusted-proxies: [127.1]",
        "trusted-proxies: [127.0.0.1/33]", "trusted-proxies: ['::1/-1']", "trusted-proxies: ['']",
        "blocked-countries: [ZZ]", "geoip-url: http://example.org/raw.mmdb",
        "geoip-url: https://user:pass@example.org/raw.mmdb", "geoip-update-hours: 0"})
    void invalidReloadPreservesFileAndPolicy(String text) throws Exception {
        try (Settings settings = new Settings(dir, log)) {
            Policy before = settings.current();
            Path config = write(text);
            assertThrows(Exception.class, settings::reload);
            assertSame(before, settings.current());
            assertArrayEquals(text.getBytes(UTF_8), Files.readAllBytes(config));
            assertFalse(Files.exists(dir.resolve("config.yml.bak")));
        }
    }
}
