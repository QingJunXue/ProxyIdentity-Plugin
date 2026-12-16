package dev.proxyidentity.config;

import com.maxmind.db.Reader;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/** 每份配置只保留一个定时任务，旧任务完成时不得覆盖新数据库。 */
public final class GeoIpUpdater implements AutoCloseable {
    public interface Downloader { void download(URL url, Path file) throws Exception; }
    private final Path database;
    private final Logger logger;
    private final Downloader downloader;
    private final ScheduledThreadPoolExecutor timer;
    private ScheduledFuture<?> task;
    private String address = "";
    private long period, generation;

    public GeoIpUpdater(Path database, Logger logger) { this(database, logger, null); }
    public GeoIpUpdater(Path database, Logger logger, Downloader downloader) {
        this(database, logger, downloader, new ScheduledThreadPoolExecutor(1, r -> {
            Thread thread = new Thread(r, "ProxyIdentity-GeoIP");
            thread.setDaemon(true);
            return thread;
        }));
    }

    GeoIpUpdater(Path database, Logger logger, Downloader downloader, ScheduledThreadPoolExecutor timer) {
        this.database = database;
        this.logger = logger;
        this.downloader = downloader == null ? GeoIpUpdater::download : downloader;
        this.timer = timer;
        timer.setRemoveOnCancelPolicy(true);
    }

    public synchronized void update(String url, long hours, Runnable onSuccess) {
        if (timer.isShutdown() || address.equals(url) && period == hours) return;
        if (task != null) task.cancel(true);
        long revision = ++generation;
        address = url == null ? "" : url.trim();
        period = hours;
        task = address.isEmpty() ? null : timer.scheduleWithFixedDelay(
                () -> refresh(url, revision, onSuccess), 0, hours, TimeUnit.HOURS);
    }

    private void refresh(String address, long revision, Runnable onSuccess) {
        Path temporary = database.resolveSibling(database.getFileName() + ".download");
        try {
            URL url = new URL(address);
            if (!"https".equalsIgnoreCase(url.getProtocol()) || url.getUserInfo() != null)
                throw new IOException("GeoIP 下载地址必须是无凭据的 HTTPS 地址");
            Files.createDirectories(database.getParent());
            Files.deleteIfExists(temporary);
            downloader.download(url, temporary);
            open(temporary).close();
            synchronized (this) {
                if (generation != revision) return;
                Settings.move(temporary, database);
            }
            onSuccess.run();
            logger.info("GeoIP 数据库更新完成");
        } catch (Exception ex) {
            synchronized (this) {
                if (generation == revision) logger.log(Level.WARNING, "GeoIP 数据库更新失败，保留现有数据库", ex);
            }
        } finally { try { Files.deleteIfExists(temporary); } catch (IOException ignored) { } }
    }

    static Reader open(Path file) throws IOException {
        try {
            Reader reader = new Reader(file.toFile(), Reader.FileMode.MEMORY);
            if (reader.getMetadata().getBinaryFormatMajorVersion() != 2) throw new IOException("GeoIP 数据库格式版本不受支持");
            reader.get(java.net.InetAddress.getByAddress(new byte[]{8, 8, 8, 8}), java.util.Map.class);
            return reader;
        } catch (RuntimeException ex) { throw new IOException("GeoIP 数据库损坏", ex); }
    }

    @Override public synchronized void close() {
        generation++;
        if (task != null) task.cancel(true);
        timer.shutdownNow();
    }

    private static void download(URL url, Path file) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setConnectTimeout(10000);
        connection.setReadTimeout(30000);
        try {
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) throw new IOException("GeoIP 下载返回 HTTP " + status);
            try (InputStream input = connection.getInputStream()) { Files.copy(input, file, StandardCopyOption.REPLACE_EXISTING); }
        } finally { connection.disconnect(); }
    }
}
