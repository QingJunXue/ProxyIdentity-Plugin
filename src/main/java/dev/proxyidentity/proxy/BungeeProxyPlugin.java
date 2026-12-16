package dev.proxyidentity.proxy;

import net.md_5.bungee.api.ProxyServer;
import net.md_5.bungee.api.config.ListenerInfo;
import net.md_5.bungee.api.plugin.Command;
import net.md_5.bungee.api.plugin.Plugin;
import dev.proxyidentity.update.UpdateChecker;
import net.md_5.bungee.api.event.PostLoginEvent;
import net.md_5.bungee.api.plugin.Listener;
import net.md_5.bungee.event.EventHandler;
import net.md_5.bungee.api.scheduler.ScheduledTask;
import org.bstats.bungeecord.Metrics;

import java.io.IOException;
import dev.proxyidentity.RuntimeService;
import java.util.Collection;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

/** BungeeCord 代理端入口。 */
public final class BungeeProxyPlugin extends Plugin implements Listener {
    private volatile RuntimeService runtime;
    private ScheduledTask scanTask;
    private Metrics metrics;
    private Command command;

    @Override public void onEnable() {
        try {
            final ProxyServer proxy = getProxy();
            runtime = new RuntimeService(getDataFolder().toPath(), getLogger(), () -> ListenerDiscovery.bungee(proxy));
            if (hasNativeProxyProtocol(proxy)) {
                runtime.close();
                throw new IllegalStateException("检测到原生 PROXY protocol 配置，请关闭代理原生解析后再启用 ProxyIdentity");
            }
            runtime.scan();
            scanTask = proxy.getScheduler().schedule(this, runtime::scan, 1, 2, TimeUnit.SECONDS);
            command = new ReloadCommand();
            proxy.getPluginManager().registerCommand(this, command);
            int id = runtime.bstatsId();
            if (id > 0) metrics = new Metrics(this, id);
            proxy.getPluginManager().registerListener(this, this);
            runtime.startUpdates();
            getLogger().info("ProxyIdentity " + UpdateChecker.VERSION + " BungeeCord 代理端已启用");
        } catch (IOException | RuntimeException e) {
            getLogger().log(Level.SEVERE, "ProxyIdentity BungeeCord 代理端启动失败，检查配置及监听器", e);
            stopResources();
        }
    }

    private boolean hasNativeProxyProtocol(ProxyServer proxy) {
        Collection<ListenerInfo> listeners = proxy.getConfig().getListeners();
        for (ListenerInfo listener : listeners) {
            Boolean enabled;
            try { enabled = ListenerDiscovery.nativeProtocol(listener); }
            catch (ReflectiveOperationException e) { throw new IllegalStateException("无法检查 BungeeCord PROXY protocol 配置", e); }
            if (Boolean.TRUE.equals(enabled)) return true;
        }
        return false;
    }

    @EventHandler public void onLogin(PostLoginEvent event) {
        RuntimeService current = runtime;
        if (current == null) return;
        String message = current.updateNotice(event.getPlayer().hasPermission(UpdateChecker.PERMISSION));
        if (message != null) event.getPlayer().sendMessage(message);
    }

    @Override public void onDisable() { stopResources(); }

    private void stopResources() {
        getProxy().getPluginManager().unregisterListeners(this);
        if (scanTask != null) { scanTask.cancel(); scanTask = null; }
        if (command != null) { getProxy().getPluginManager().unregisterCommands(this); command = null; }
        if (metrics != null) { metrics.shutdown(); metrics = null; }
        if (runtime != null) { runtime.close(); runtime = null; }
    }

    private final class ReloadCommand extends Command {
        ReloadCommand() { super("proxyidentity", "proxyidentity.reload"); }
        @Override public void execute(net.md_5.bungee.api.CommandSender sender, String[] args) {
            if (args.length != 1 || !"reload".equalsIgnoreCase(args[0])) {
                sender.sendMessage("用法: /proxyidentity reload");
                return;
            }
            try {
                runtime.reload();
                sender.sendMessage("ProxyIdentity 配置已重载");
            } catch (IOException | RuntimeException e) {
                getLogger().log(Level.WARNING, "重载 ProxyIdentity 配置失败，已保留现有配置", e);
                sender.sendMessage("ProxyIdentity 配置重载失败，请查看控制台日志");
            }
        }
    }
}
