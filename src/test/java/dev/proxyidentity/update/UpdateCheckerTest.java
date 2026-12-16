package dev.proxyidentity.update;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;
import static org.junit.jupiter.api.Assertions.*;

class UpdateCheckerTest {
    private final Logger logger = Logger.getAnonymousLogger();
    private final LinkedBlockingQueue<String> messages = new LinkedBlockingQueue<>();
    UpdateCheckerTest() {
        logger.setUseParentHandlers(false);
        logger.setFilter(record -> messages.add(record.getMessage()));
    }

    @Test void onlyMainPluginEntrypointsAreCompiled() {
        for (String platform : new String[]{"Bukkit", "Bungee", "Velocity"}) {
            String path = "/dev/proxyidentity/update/legacy/" + platform + "Notifier.class";
            assertNull(UpdateChecker.class.getResource(path), path);
        }
    }

    @ParameterizedTest @ValueSource(strings = {"2.0.1", "v2.1.0", "3.0.0"})
    void mainPluginNotifiesAdminsOfNewStableRelease(String latest) throws Exception {
        try (UpdateChecker checks = new UpdateChecker(UpdateChecker.VERSION, logger, () -> latest)) {
            checks.configure(true);
            String message = messages.poll(3, TimeUnit.SECONDS);
            assertNotNull(message);
            assertTrue(message.contains(UpdateChecker.VERSION) && message.contains("/releases/tag/" + latest));
            assertEquals(message, checks.notice(true));
            assertNull(checks.notice(false));
            checks.configure(false);
            assertNull(checks.notice(true));
        }
    }

    @Test void onlyNewerStableVersionsAndOfficialRedirects() throws Exception {
        assertTrue(UpdateChecker.newer("2.9.9", "v2.10.0"));
        assertTrue(UpdateChecker.newer("2.0.0", "2.0.1"));
        for (String tag : new String[]{null, "2.0.0", "v1.9.9", "2.1.0-rc1", "3.0", "latest", "2.0.2\nbad", "3.1.0/link"})
            assertFalse(UpdateChecker.newer("2.0.0", tag));
        assertEquals("v2.1.0", UpdateChecker.tagFromRedirect("https://github.com/QingJunXue/ProxyIdentity-Plugin/releases/tag/v2.1.0"));
        assertThrows(IOException.class, () -> UpdateChecker.tagFromRedirect("https://example.org/releases/tag/9.0.0"));
        assertThrows(IOException.class, () -> UpdateChecker.tagFromRedirect(null));
    }

    @Test void numericOrderAgreesWithBaseOneBillionEncoding() {
        java.util.Random gen = new java.util.Random(200);
        java.math.BigInteger base = java.math.BigInteger.TEN.pow(9);
        for (int i = 0; i < 1000; i++) {
            int[] current = {gen.nextInt(1000000000), gen.nextInt(1000000000), gen.nextInt(1000000000)};
            int[] next = current.clone();
            for (int j = i % 4; j < 3; j++) next[j] = gen.nextInt(1000000000);
            java.math.BigInteger difference = java.math.BigInteger.ZERO;
            for (int j = 0; j < 3; j++) difference = difference.multiply(base).add(java.math.BigInteger.valueOf(next[j] - current[j]));
            String a = current[0] + "." + current[1] + "." + current[2];
            String b = next[0] + "." + next[1] + "." + next[2];
            assertEquals(difference.signum() > 0, UpdateChecker.newer(a, "v" + b), a + " → " + b);
            assertEquals(difference.signum() < 0, UpdateChecker.newer("v" + b, a), b + " → " + a);
        }
    }

    @Test void unchangedReleaseIsLoggedOnceAndErrorKeepsCache() {
        AtomicInteger calls = new AtomicInteger();
        try (UpdateChecker checks = new UpdateChecker("2.0.0", logger, () -> {
            if (calls.incrementAndGet() == 3) throw new IOException("暂时离线");
            return "2.1.0";
        })) {
            checks.check();
            String message = checks.notice(true);
            assertNotNull(message);
            checks.check();
            checks.check();
            assertEquals(message, checks.notice(true));
            assertEquals(1, messages.stream().filter(message::equals).count());
        }
    }

    @Test void disablingOrClosingDiscardsInFlightResponse() throws Exception {
        CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1), finished = new CountDownLatch(1);
        UpdateChecker checks = new UpdateChecker("2.0.0", logger, () -> {
            started.countDown();
            try { release.await(3, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
            finished.countDown();
            return "3.0.0";
        });
        try {
            checks.configure(false);
            assertEquals(1, started.getCount());
            checks.configure(true);
            assertTrue(started.await(3, TimeUnit.SECONDS));
            checks.configure(false);
            release.countDown();
            assertTrue(finished.await(3, TimeUnit.SECONDS));
        } finally { checks.close(); }
        checks.close();
        assertNull(checks.notice(true));
        assertTrue(messages.isEmpty());
    }
}
