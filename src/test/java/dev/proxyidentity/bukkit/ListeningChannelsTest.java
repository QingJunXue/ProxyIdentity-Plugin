package dev.proxyidentity.bukkit;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ListeningChannelsTest {
    @Test
    void unwrapsLegacyFuturesAndIgnoresClientsAndUnrelatedLists() throws Exception {
        ServerConnection connection = new ServerConnection();
        Object listener = channel("ServerChannel", new AtomicBoolean(true));
        Object client = channel("Channel", new AtomicBoolean(true));
        connection.f.addAll(Arrays.asList(null, new Object(), future(client), future(listener)));
        connection.g.add(new Object());
        LegacyServer server = new LegacyServer(connection);
        server.unrelated.add(future(channel("ServerChannel", new AtomicBoolean(true))));

        List<Object> found = ListeningChannels.find(new CraftServer(server));
        assertEquals(1, found.size());
        assertSame(listener, found.get(0));
    }

    @Test
    void findsRelocatedPaperSpigotListeners() throws Exception {
        ServerConnection connection = new ServerConnection();
        net.minecraft.util.io.netty.channel.ServerChannel listener = () -> true;
        net.minecraft.util.io.netty.channel.ChannelFuture future = () -> listener;
        connection.f.add(future);
        List<Object> found = ListeningChannels.find(new CraftServer(new LegacyServer(connection)));
        assertEquals(Collections.singletonList(listener), found);
    }

    @Test void activeListenersAreUniqueAcrossBothNettyNamespaces() throws Exception {
        AtomicBoolean live = new AtomicBoolean();
        Object normal = channel("ServerChannel", live);
        net.minecraft.util.io.netty.channel.ServerChannel old = live::get;
        Object[] entries = {normal, future(normal), old, (net.minecraft.util.io.netty.channel.ChannelFuture) () -> old};
        for (int mask = 0; mask < 16; mask++) {
            ServerConnection connection = new ServerConnection();
            for (int i = 0; i < entries.length; i++) if ((mask & (1 << i)) != 0) connection.f.add(entries[i]);
            CraftServer server = new CraftServer(new LegacyServer(connection));
            for (boolean enabled : new boolean[]{false, true, false, true}) {
                live.set(enabled);
                List<Object> expected = new ArrayList<>();
                if (enabled && (mask & 3) != 0) expected.add(normal);
                if (enabled && (mask & 12) != 0) expected.add(old);
                assertEquals(expected, ListeningChannels.find(server), "组合 " + mask);
            }
        }
    }

    @Test
    void rediscoversLateBindingAndSkipsClosedChannels() throws Exception {
        DedicatedServer server = new DedicatedServer();
        CraftServer craft = new CraftServer(server);
        assertTrue(ListeningChannels.find(craft).isEmpty());
        ServerConnectionListener connection = new ServerConnectionListener();
        server.bind(connection);
        assertTrue(ListeningChannels.find(craft).isEmpty());
        AtomicBoolean active = new AtomicBoolean();
        Object listener = channel("ServerChannel", active);
        connection.channels.add(future(listener));
        assertTrue(ListeningChannels.find(craft).isEmpty());
        active.set(true);
        assertSame(listener, ListeningChannels.find(craft).get(0));
        active.set(false);
        assertTrue(ListeningChannels.find(craft).isEmpty());
    }

    @Test
    void returnsAllListenersOnceByIdentityAcrossInheritedFields() throws Exception {
        ServerConnectionListener connection = new ServerConnectionListener();
        Object first = channel("ServerChannel", new AtomicBoolean(true));
        Object second = channel("ServerChannel", new AtomicBoolean(true));
        connection.channels.addAll(Arrays.asList(future(first), future(first), future(second)));
        DedicatedServer server = new DedicatedServer();
        server.bind(connection);
        List<Object> found = ListeningChannels.find(new CraftServer(server));
        assertEquals(2, found.size());
        assertSame(first, found.get(0));
        assertSame(second, found.get(1));
    }

    @Test
    void acceptsDirectListenersAndIgnoresUnrelatedChannelMethods() throws Exception {
        ServerConnection connection = new ServerConnection();
        Object listener = channel("ServerChannel", new AtomicBoolean(true));
        connection.g.add(new Object() {
            public Object channel() {
                throw new AssertionError("不应调用非 ChannelFuture 的方法");
            }
        });
        connection.g.add(listener);
        List<Object> found = ListeningChannels.find(new CraftServer(new LegacyServer(connection)));
        assertEquals(1, found.size());
        assertSame(listener, found.get(0));
    }

    @Test
    void distinguishesUnsupportedServerFromPendingBinding() {
        assertThrows(ReflectiveOperationException.class,
                () -> ListeningChannels.find(new CraftServer(new Object())));
    }

    // 用测试依赖中的真实接口构造替身，无需打开端口或启动 Bukkit。
    private static Object channel(String type, AtomicBoolean active) throws Exception {
        return proxy(type, "isActive", active::get);
    }

    private static Object future(Object channel) throws Exception {
        return proxy("ChannelFuture", "channel", () -> channel);
    }

    private static Object proxy(String type, String methodName, java.util.function.Supplier<?> value)
            throws Exception {
        Class<?> api = Class.forName("io.netty.channel." + type);
        return Proxy.newProxyInstance(api.getClassLoader(), new Class<?>[]{api}, (self, method, args) -> {
            if (method.getName().equals(methodName)) return value.get();
            if (method.getName().equals("hashCode")) return System.identityHashCode(self);
            if (method.getName().equals("equals")) return self == args[0];
            if (method.getName().equals("toString")) return type;
            throw new AssertionError("意外调用 " + method);
        });
    }

    private static final class CraftServer {
        private final Object server;

        CraftServer(Object server) {
            this.server = server;
        }

        public Object getServer() {
            return server;
        }
    }

    private static final class LegacyServer {
        private final ServerConnection p;
        private final List<Object> unrelated = new ArrayList<>();

        LegacyServer(ServerConnection connection) {
            this.p = connection;
        }
    }

    private static final class ServerConnection {
        private final List<Object> f = Collections.synchronizedList(new ArrayList<>());
        private final List<Object> g = new ArrayList<>();
    }

    private static class MinecraftServer {
        private ServerConnectionListener connection;

        void bind(ServerConnectionListener connection) {
            this.connection = connection;
        }
    }

    private static final class DedicatedServer extends MinecraftServer {
    }

    private static final class ServerConnectionListener {
        private final List<Object> channels = new ArrayList<>();
    }
}
