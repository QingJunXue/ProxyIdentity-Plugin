package dev.proxyidentity.update;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/** 只检查公开正式版。连接和版本比较均在后台完成，玩家上线只读缓存。 */
public final class UpdateChecker implements AutoCloseable {
    public static final String VERSION = "2.0.0";
    public static final String PERMISSION = "proxyidentity.update";
    private static final String RELEASES = "https://github.com/QingJunXue/ProxyIdentity-Plugin/releases/";
    private static final Pattern STABLE = Pattern.compile("v?[0-9]{1,9}\\.[0-9]{1,9}\\.[0-9]{1,9}");
    private final String installed;
    private final Logger logger;
    private final Callable<String> latest;
    private volatile String message;
    private ScheduledExecutorService worker;
    private boolean closed;

    public UpdateChecker(String installed, Logger logger) {
        this(installed, logger, UpdateChecker::latestTag);
    }

    UpdateChecker(String installed, Logger logger, Callable<String> latest) {
        this.installed = installed;
        this.logger = logger;
        this.latest = latest;
    }

    public synchronized void configure(boolean enabled) {
        if (closed || enabled == (worker != null)) return;
        if (!enabled) {
            worker.shutdownNow();
            worker = null;
            message = null;
            return;
        }
        ScheduledExecutorService task = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "ProxyIdentity-Update");
            thread.setDaemon(true);
            return thread;
        });
        worker = task;
        task.scheduleWithFixedDelay(() -> check(task), 0, 24, TimeUnit.HOURS);
    }

    public String notice(boolean permitted) { return permitted ? message : null; }

    void check() { check(null); }

    private void check(ScheduledExecutorService source) {
        try {
            String tag = latest.call();
            synchronized (this) {
                if (closed || worker != source) return;
                if (!newer(installed, tag)) { message = null; return; }
                String next = "ProxyIdentity 有新版本 " + tag + "，当前版本 " + installed + "。升级说明与下载 " + RELEASES + "tag/" + tag;
                if (!next.equals(message)) {
                    message = next;
                    logger.info(next);
                }
            }
        } catch (Exception ex) {
            synchronized (this) {
                if (!closed && worker == source) logger.warning("ProxyIdentity 更新检查失败，将在下次检查时重试。" + ex.getMessage());
            }
        }
    }

    static boolean newer(String current, String candidate) {
        if (current == null || candidate == null || !STABLE.matcher(current).matches() || !STABLE.matcher(candidate).matches()) return false;
        String[] a = current.replace("v", "").split("\\.");
        String[] b = candidate.replace("v", "").split("\\.");
        for (int i = 0; i < 3; i++) {
            int order = Integer.compare(Integer.parseInt(b[i]), Integer.parseInt(a[i]));
            if (order != 0) return order > 0;
        }
        return false;
    }

    // 只读取 GitHub 最新正式发布的跳转地址，不跟随跳转或下载附件。
    static String latestTag() throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(RELEASES + "latest").openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setUseCaches(false);
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(5000);
        connection.setRequestProperty("User-Agent", "ProxyIdentity-UpdateChecker");
        try {
            int status = connection.getResponseCode();
            if (status != 302 && status != 301 && status != 307 && status != 308)
                throw new IOException("GitHub 返回 HTTP " + status);
            return tagFromRedirect(connection.getHeaderField("Location"));
        } finally { connection.disconnect(); }
    }

    static String tagFromRedirect(String location) throws IOException {
        String prefix = RELEASES + "tag/";
        if (location == null || !location.startsWith(prefix)) throw new IOException("无法识别 GitHub 发布地址");
        return location.substring(prefix.length());
    }

    @Override public synchronized void close() {
        configure(false);
        message = null;
        closed = true;
    }
}
