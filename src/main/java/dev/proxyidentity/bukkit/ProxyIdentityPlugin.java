package dev.proxyidentity.bukkit;

import dev.proxyidentity.RuntimeService;
import dev.proxyidentity.update.UpdateChecker;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bstats.bukkit.Metrics;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.util.List;
import java.util.logging.Level;

/** ProxyIdentity 的 Bukkit、Spigot 和 Paper 生命周期适配。 */
public final class ProxyIdentityPlugin extends JavaPlugin implements Listener {
    private RuntimeService runtime;
    private Metrics metrics;
    private int discoveryTask = -1;
    private boolean waitingForListener;

    @Override
    public void onEnable() {
        try {
            runtime = new RuntimeService(getDataFolder().toPath(), getLogger());
            discoverAndWatch();
            discoveryTask = getServer().getScheduler().scheduleSyncRepeatingTask(this,
                    this::discoverAndWatchSafely, 1L, 20L);
            int bstatsId = runtime.bstatsId();
            if (bstatsId > 0) {
                metrics = new Metrics(this, bstatsId);
            }
            getServer().getPluginManager().registerEvents(this, this);
            runtime.startUpdates();
            getLogger().info("ProxyIdentity 已启用");
        } catch (IOException | ReflectiveOperationException | RuntimeException ex) {
            report("ProxyIdentity 启动失败，插件将停用", ex);
            closeRuntime();
            getServer().getPluginManager().disablePlugin(this);
        }
    }

    @Override
    public void onDisable() {
        if (discoveryTask != -1) {
            getServer().getScheduler().cancelTask(discoveryTask);
            discoveryTask = -1;
        }
        if (metrics != null) {
            try {
                metrics.shutdown();
            } catch (RuntimeException ex) {
                report("关闭 bStats 失败", ex);
            }
            metrics = null;
        }
        closeRuntime();
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!"proxyidentity".equalsIgnoreCase(command.getName())) {
            return false;
        }
        if (args.length != 1 || !"reload".equalsIgnoreCase(args[0])) {
            sender.sendMessage("用法: /proxyidentity reload");
            return true;
        }
        if (!sender.hasPermission("proxyidentity.reload")) {
            sender.sendMessage("你没有执行此命令的权限。");
            return true;
        }
        if (runtime == null) {
            sender.sendMessage("ProxyIdentity 尚未成功启动。");
            return true;
        }
        try {
            runtime.reload();
            sender.sendMessage("ProxyIdentity 配置已重载。");
        } catch (IOException ex) {
            report("重载 ProxyIdentity 配置失败", ex);
            sender.sendMessage("ProxyIdentity 配置重载失败，请查看服务器日志。");
        }
        return true;
    }

    private void discoverAndWatchSafely() {
        try {
            discoverAndWatch();
        } catch (ReflectiveOperationException | RuntimeException ex) {
            report("发现 Bukkit 监听通道失败", ex);
        }
    }

    private void discoverAndWatch() throws ReflectiveOperationException {
        if (runtime == null) {
            return;
        }
        List<Object> channels = ListeningChannels.find(getServer());
        if (channels.isEmpty() && !waitingForListener) {
            getLogger().warning("尚未发现活动监听通道，等待服务端绑定并继续检查");
        }
        waitingForListener = channels.isEmpty();
        for (Object channel : channels) {
            runtime.watch(channel);
        }
    }

    @EventHandler public void onJoin(PlayerJoinEvent event) {
        if (runtime == null) return;
        String message = runtime.updateNotice(event.getPlayer().hasPermission(UpdateChecker.PERMISSION));
        if (message != null) event.getPlayer().sendMessage(message);
    }

    private void closeRuntime() {
        if (runtime == null) {
            return;
        }
        try {
            runtime.close();
        } catch (RuntimeException ex) {
            report("关闭 ProxyIdentity 运行时失败", ex);
        } finally {
            runtime = null;
        }
    }

    private void report(String message, Throwable error) {
        getLogger().log(Level.SEVERE, message + ": " + error.getMessage(), error);
    }
}
