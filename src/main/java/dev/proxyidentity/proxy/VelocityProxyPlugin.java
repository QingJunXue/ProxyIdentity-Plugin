package dev.proxyidentity.proxy;

import com.google.inject.Inject;
import com.velocitypowered.api.command.CommandSource;
import com.velocitypowered.api.command.SimpleCommand;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.proxy.ListenerBoundEvent;
import dev.proxyidentity.update.UpdateChecker;
import com.velocitypowered.api.event.connection.PostLoginEvent;
import com.velocitypowered.api.event.proxy.ProxyReloadEvent;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.plugin.annotation.DataDirectory;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.scheduler.ScheduledTask;
import org.bstats.velocity.Metrics;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.file.Path;
import dev.proxyidentity.RuntimeService;

/** Velocity 代理端入口。 */
@Plugin(id = "proxyidentity", name = "ProxyIdentity", version = UpdateChecker.VERSION, authors = {"ACJ_DragonDream"}, description = "Proxy protocol 代理身份与访问控制")
public final class VelocityProxyPlugin {
    private final ProxyServer proxy;
    private final Logger velocityLogger;
    private final Metrics.Factory metricsFactory;
    private final Path dataDirectory;
    private volatile RuntimeService runtime;
    private Metrics metrics;
    private ScheduledTask scanTask;

    @Inject
    public VelocityProxyPlugin(ProxyServer proxy, Logger logger, Metrics.Factory metricsFactory,
                               @DataDirectory Path dataDirectory) {
        this.proxy = proxy;
        this.velocityLogger = logger;
        this.metricsFactory = metricsFactory;
        this.dataDirectory = dataDirectory;
    }

    @Subscribe public void onInitialize(com.velocitypowered.api.event.proxy.ProxyInitializeEvent event) {
        try {
            runtime = new RuntimeService(dataDirectory, java.util.logging.Logger.getLogger("ProxyIdentity"),
                    () -> ListenerDiscovery.velocity(proxy));
            if (hasNativeProxyProtocol()) {
                runtime.close();
                throw new IllegalStateException("检测到原生 PROXY protocol 配置，请关闭代理原生解析后再启用 ProxyIdentity");
            }
            proxy.getEventManager().register(this, ListenerBoundEvent.class, bound -> scan());
            proxy.getEventManager().register(this, ProxyReloadEvent.class, reloaded -> scan());
            runtime.scan();
            scanTask = proxy.getScheduler().buildTask(this, this::scan)
                    .delay(1, java.util.concurrent.TimeUnit.SECONDS)
                    .repeat(2, java.util.concurrent.TimeUnit.SECONDS).schedule();
            proxy.getCommandManager().register(proxy.getCommandManager().metaBuilder("proxyidentity")
                    .plugin(this).build(), new ReloadCommand());
            int id = runtime.bstatsId();
            if (id > 0) metrics = metricsFactory.make(this, id);
            runtime.startUpdates();
            velocityLogger.info("ProxyIdentity " + UpdateChecker.VERSION + " Velocity 代理端已启用");
        } catch (IOException | RuntimeException e) {
            velocityLogger.error("ProxyIdentity Velocity 代理端启动失败，检查配置及监听器", e);
            stopResources();
        }
    }

    private void scan() {
        RuntimeService current = runtime;
        if (current == null) return;
        if (hasNativeProxyProtocol()) {
            velocityLogger.error("检测到原生 PROXY protocol 配置，ProxyIdentity 网络服务已关闭，请关闭其中一方的解析配置");
            stopRuntime();
        } else current.scan();
    }

    private boolean hasNativeProxyProtocol() {
        try { return Boolean.TRUE.equals(ListenerDiscovery.nativeProtocol(proxy.getConfiguration())); }
        catch (ReflectiveOperationException e) { throw new IllegalStateException("无法检查 Velocity PROXY protocol 配置", e); }
    }

    @Subscribe public void onLogin(PostLoginEvent event) {
        RuntimeService current = runtime;
        if (current == null) return;
        String message = current.updateNotice(event.getPlayer().hasPermission(UpdateChecker.PERMISSION));
        if (message != null) event.getPlayer().sendMessage(net.kyori.adventure.text.Component.text(message));
    }

    @Subscribe public void onShutdown(com.velocitypowered.api.event.proxy.ProxyShutdownEvent event) { stopResources(); }

    private void stopRuntime() {
        if (runtime != null) { runtime.close(); runtime = null; }
    }

    private void stopResources() {
        proxy.getEventManager().unregisterListeners(this);
        if (scanTask != null) { scanTask.cancel(); scanTask = null; }
        proxy.getCommandManager().unregister("proxyidentity");
        if (metrics != null) { metrics.shutdown(); metrics = null; }
        stopRuntime();
    }

    private final class ReloadCommand implements SimpleCommand {
        @Override public boolean hasPermission(Invocation invocation) {
            return invocation.source().hasPermission("proxyidentity.reload");
        }
        @Override public void execute(Invocation invocation) {
            CommandSource source = invocation.source();
            if (!hasPermission(invocation)) {
                source.sendMessage(net.kyori.adventure.text.Component.text("你没有权限执行此命令"));
                return;
            }
            String[] args = invocation.arguments();
            if (args.length != 1 || !"reload".equalsIgnoreCase(args[0])) {
                source.sendMessage(net.kyori.adventure.text.Component.text("用法: /proxyidentity reload"));
                return;
            }
            try {
                runtime.reload();
                source.sendMessage(net.kyori.adventure.text.Component.text("ProxyIdentity 配置已重载"));
            } catch (IOException | RuntimeException e) {
                velocityLogger.error("重载 ProxyIdentity 配置失败，已保留现有配置", e);
                source.sendMessage(net.kyori.adventure.text.Component.text("ProxyIdentity 配置重载失败，请查看控制台日志"));
            }
        }
    }
}
