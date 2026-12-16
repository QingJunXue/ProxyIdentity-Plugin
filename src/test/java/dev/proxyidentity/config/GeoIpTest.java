package dev.proxyidentity.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class GeoIpTest {
    @TempDir Path dir;
    private final Logger log = Logger.getAnonymousLogger();

    // 自制单节点 IPv4 库：两个分支都指向同一条国家记录。
    static byte[] database(String code) {
        String tree = "\0\0\021\0\0\021" + new String(new char[16]);
        String record = "\u00e1Gcountry\u00e1Hiso_codeB" + code;
        String metadata = "\u00ab\u00cd\u00efMaxMind.com\u00e9"
            + "[binary_format_major_version\u00a1\2[binary_format_minor_version\u00a0"
            + "Kbuild_epoch\1\2\1Mdatabase_typePGeoLite2-Country"
            + "Ilanguages\0\4Kdescription\u00e0Jip_version\u00a1\4"
            + "Jnode_count\u00c1\1Krecord_size\u00a1\030";
        return (tree + record + metadata).getBytes(ISO_8859_1);
    }

    @Test void onePeriodicTaskPerConfigAndNoStalePublication() throws Exception {
        class ManualTimer extends ScheduledThreadPoolExecutor {
            ManualTimer() { super(1); }
            Runnable tick;
            long hours;
            @Override public ScheduledFuture<?> scheduleWithFixedDelay(Runnable run, long start, long delay, TimeUnit unit) {
                assertEquals(0, start);
                tick = run;
                hours = unit.toHours(delay);
                return super.scheduleWithFixedDelay(run, 1, 1, TimeUnit.DAYS);
            }
        }
        ManualTimer timer = new ManualTimer();
        AtomicInteger applied = new AtomicInteger();
        String url = "https://example.org/db.mmdb";
        Path db = dir.resolve("GeoIP.mmdb");
        try (GeoIpUpdater updater = new GeoIpUpdater(db, log, (u, path) -> Files.write(path, database("NO")), timer)) {
            for (int hours : new int[]{24, 168, 1}) {
                updater.update(url, hours, applied::incrementAndGet);
                Runnable tick = timer.tick;
                updater.update(url, hours, applied::incrementAndGet);
                assertSame(tick, timer.tick);
                assertEquals(hours, timer.hours);
                assertEquals(1, timer.getQueue().size());
                tick.run();
                tick.run();
                assertEquals(2, applied.getAndSet(0));
                updater.update("", hours, applied::incrementAndGet);
                assertTrue(timer.getQueue().isEmpty());
                Files.write(db, database("US"));
                tick.run();
                assertEquals(0, applied.get());
                assertArrayEquals(database("US"), Files.readAllBytes(db));
            }
        }
        assertTrue(timer.isShutdown());
    }

    @Test void retainedPolicyKeepsItsOriginalDatabase() throws Exception {
        Files.write(dir.resolve("config.yml"), "blocked-countries: [NO]\n".getBytes(UTF_8));
        Path file = Files.write(dir.resolve("GeoIP.mmdb"), database("NO"));
        InetAddress client = InetAddress.getByName("192.0.2.11");
        try (Settings settings = new Settings(dir, log)) {
            for (String next : new String[]{"JP", "NO", "US", "NO"}) {
                Policy snapshot = settings.current();
                boolean original = snapshot.permits(client);
                Files.write(file, database(next));
                settings.reload();
                assertEquals(!next.equals("NO"), settings.current().permits(client));
                assertEquals(original, snapshot.permits(client));
            }
        }
    }

    @Test void emptyCountrySetNeverInvokesLookup() throws Exception {
        Policy policy = new Policy(true, false, true, true, true, true, 1000, 0, false,
                java.util.Collections.emptyList(), java.util.Collections.emptyList(), java.util.Collections.emptyList(),
                address -> { throw new AssertionError("空国家列表不应查询数据库"); });
        assertTrue(policy.permits(InetAddress.getLoopbackAddress()));
    }

    @Test void enablingCountryRulesStartsUpdatesWithUnchangedUrlAndExistingDatabase() throws Exception {
        CountDownLatch called = new CountDownLatch(1);
        String config = "geoip-url: https://example.org/db.mmdb\nblocked-countries: [NO]\ngeoip-enabled: ";
        Path file = Files.write(dir.resolve("config.yml"), (config + "false\n").getBytes(UTF_8));
        Files.write(dir.resolve("GeoIP.mmdb"), database("US"));
        try (Settings settings = new Settings(dir, log, (url, path) -> {
            Files.write(path, database("NO"));
            called.countDown();
        })) {
            Files.write(file, (config + "true\n").getBytes(UTF_8));
            settings.reload();
            assertTrue(called.await(3, TimeUnit.SECONDS));
        }
    }

    private static final String LEGACY = "config-version: 3\nproxy-protocol:\n  enabled: true\n"
            + "security:\n  trusted-proxies: [127.0.0.1]\n  blocked-countries: [NO]\n"
            + "geoip:\n  enabled: true\n  database-path: GeoLite2-Country.mmdb\n  auto-update: false\n  update-days: 3\n";

    @Test void copiesValidatedLegacyDatabaseAndKeepsCountryRules() throws Exception {
        Path file = Files.write(dir.resolve("config.yml"), LEGACY.getBytes(UTF_8));
        Path old = Files.write(dir.resolve("GeoLite2-Country.mmdb"), database("NO"));
        try (Settings settings = new Settings(dir, log)) {
            assertArrayEquals(database("NO"), Files.readAllBytes(old));
            assertArrayEquals(database("NO"), Files.readAllBytes(dir.resolve("GeoIP.mmdb")));
            assertTrue(new String(Files.readAllBytes(file), UTF_8).contains("geoip-update-hours: 72"));
            settings.reload();
            assertFalse(settings.current().permits(InetAddress.getByName("192.0.2.1")));
        }
    }

    @Test void disabledLegacyGeoIpPreservesRulesWithoutApplyingThem() throws Exception {
        Path file = Files.write(dir.resolve("config.yml"), LEGACY.replace("geoip:\n  enabled: true", "geoip:\n  enabled: false").getBytes(UTF_8));
        Files.write(dir.resolve("GeoIP.mmdb"), database("NO"));
        try (Settings settings = new Settings(dir, log)) {
            assertTrue(settings.current().blockedCountries.isEmpty());
            String converted = new String(Files.readAllBytes(file), UTF_8);
            assertTrue(converted.contains("geoip-enabled: false"));
            Files.write(file, converted.replace("geoip-enabled: false", "geoip-enabled: true").getBytes(UTF_8));
            settings.reload();
            assertFalse(settings.current().permits(InetAddress.getByName("192.0.2.1")));
        }
    }

    @Test void missingOrBrokenLegacyDatabaseDoesNotRewriteFiles() throws Exception {
        try (Settings settings = new Settings(dir, log)) {
            Policy before = settings.current();
            Path file = Files.write(dir.resolve("config.yml"), LEGACY.getBytes(UTF_8));
            assertThrows(java.io.IOException.class, settings::reload);
            Path old = Files.write(dir.resolve("GeoLite2-Country.mmdb"), new byte[]{1});
            assertThrows(java.io.IOException.class, settings::reload);
            assertSame(before, settings.current());
            assertArrayEquals(new byte[]{1}, Files.readAllBytes(old));
            assertArrayEquals(LEGACY.getBytes(UTF_8), Files.readAllBytes(file));
            assertFalse(Files.exists(dir.resolve("config.yml.bak")));
            assertFalse(Files.exists(dir.resolve("GeoIP.mmdb")));
        }
    }

    @Test void checksCountriesAndRejectsBrokenReplacement() throws Exception {
        Files.write(dir.resolve("config.yml"), "blocked-countries: [no, cn]\n".getBytes(UTF_8));
        Path db = Files.write(dir.resolve("GeoIP.mmdb"), database("NO"));
        InetAddress address = InetAddress.getByName("8.8.8.8");
        try (Settings settings = new Settings(dir, log)) {
            assertFalse(settings.current().permits(address));
            Files.write(db, new byte[]{1, 2, 3});
            Policy before = settings.current();
            assertThrows(Exception.class, settings::reload);
            assertSame(before, settings.current());
            assertFalse(before.permits(address));
            Files.write(db, database("JP"));
            settings.reload();
            assertTrue(settings.current().permits(address));
        }
    }

    @Test void enablesDownloadsOnReload() throws Exception {
        CountDownLatch downloaded = new CountDownLatch(1);
        try (Settings settings = new Settings(dir, log, (url, file) -> {
            Files.write(file, database("CN"));
            downloaded.countDown();
        })) {
            Files.write(dir.resolve("config.yml"), ("blocked-countries: [CN]\n"
                + "geoip-url: https://example.org/db.mmdb\n").getBytes(UTF_8));
            settings.reload();
            assertTrue(downloaded.await(3, TimeUnit.SECONDS));
        }
    }

    @Test void asynchronousUpdateValidatesBeforeReplacingFile() throws Exception {
        Path db = Files.write(dir.resolve("GeoIP.mmdb"), database("US"));
        InetAddress address = InetAddress.getByName("8.8.8.8");
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Files.write(dir.resolve("config.yml"), ("blocked-countries: [CN]\n"
            + "geoip-url: https://example.org/db.mmdb\n").getBytes(UTF_8));
        try (Settings settings = new Settings(dir, log, (url, file) -> {
            start.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError();
            Files.write(file, database("CN"));
        })) {
            assertTrue(start.await(5, TimeUnit.SECONDS));
            assertTrue(settings.current().permits(address));
            release.countDown();
            for (int i = 0; i < 200 && settings.current().permits(address); i++) Thread.sleep(10);
            assertFalse(settings.current().permits(address));
            assertArrayEquals(database("CN"), Files.readAllBytes(db));
        } finally {
            release.countDown();
        }
    }
}
