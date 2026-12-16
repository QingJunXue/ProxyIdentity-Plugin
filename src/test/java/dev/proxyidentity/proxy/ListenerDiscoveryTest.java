package dev.proxyidentity.proxy;

import io.netty.channel.Channel;
import io.netty.channel.ServerChannel;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ListenerDiscoveryTest {
    @Test
    void bungeeFindsLateListenersInSuperclassAndSkipsInactiveAndQueryChannels() throws Exception {
        Bungee proxy = new Bungee() { };
        assertTrue(ListenerDiscovery.bungee(proxy).isEmpty());

        Channel first = channel(ServerChannel.class, true);
        Channel second = channel(ServerChannel.class, true);
        proxy.listeners.add(channel(Channel.class, true));
        proxy.listeners.add(channel(ServerChannel.class, false));
        proxy.listeners.add(first);
        proxy.listeners.add(second);
        assertEquals(Arrays.asList(first, second), ListenerDiscovery.bungee(proxy));

        proxy.listeners.remove(first);
        assertEquals(Collections.singletonList(second), ListenerDiscovery.bungee(proxy));
    }

    @Test
    void velocityUnwrapsEndpointsAndFiltersQueryAndDuplicateChannels() throws Exception {
        Velocity proxy = new Velocity();
        assertTrue(ListenerDiscovery.velocity(proxy).isEmpty());

        Channel minecraft = channel(ServerChannel.class, true);
        proxy.cm.endpoints.put(1, new Endpoint(channel(ServerChannel.class, true), Type.QUERY));
        proxy.cm.endpoints.put(2, new Endpoint(channel(ServerChannel.class, false), Type.MINECRAFT));
        proxy.cm.endpoints.put(3, new Endpoint(minecraft, Type.MINECRAFT));
        proxy.cm.endpoints.put(4, new Endpoint(minecraft, Type.MINECRAFT));
        proxy.cm.endpoints.put(5, new Endpoint(channel(Channel.class, true), Type.MINECRAFT));
        assertEquals(Collections.singletonList(minecraft), ListenerDiscovery.velocity(proxy));
    }

    @Test
    void velocityAcceptsManagerAccessorAndDirectChannels() throws Exception {
        Manager manager = new Manager();
        Object proxy = new Object() {
            public Manager getConnectionManager() {
                return manager;
            }
        };
        Channel minecraft = channel(ServerChannel.class, true);
        manager.endpoints.put(1, minecraft);
        assertEquals(Collections.singletonList(minecraft), ListenerDiscovery.velocity(proxy));
    }

    @Test void velocitySupportsMultipleBindsPerAddress() throws Exception {
        com.google.common.collect.Multimap<Integer, Endpoint> listeners = com.google.common.collect.ArrayListMultimap.create();
        Channel server = channel(ServerChannel.class, true);
        listeners.put(1, new Endpoint(server, Type.MINECRAFT));
        listeners.put(1, new Endpoint(channel(ServerChannel.class, true), Type.QUERY));
        Object manager = new Object() { final Object endpoints = listeners; };
        assertEquals(Collections.singletonList(server), ListenerDiscovery.velocity(manager));
    }

    @Test
    void unsupportedLayoutIsDistinguishableFromAnEmptyListenerSet() {
        assertThrows(ReflectiveOperationException.class, () -> ListenerDiscovery.bungee(new Object()));
        assertThrows(ReflectiveOperationException.class, () -> ListenerDiscovery.velocity(new Object()));
    }

    private static Channel channel(Class<? extends Channel> type, boolean active) {
        return (Channel) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "isActive": return active;
                        case "hashCode": return System.identityHashCode(proxy);
                        case "equals": return proxy == args[0];
                        case "toString": return type.getSimpleName();
                        default: throw new AssertionError(method.getName());
                    }
                });
    }

    private static class Bungee {
        private final Set<Channel> listeners = new LinkedHashSet<>();
    }

    private static class Velocity {
        private final Manager cm = new Manager();
    }

    private static class Manager {
        private final Map<Integer, Object> endpoints = new LinkedHashMap<>();
    }

    private enum Type { MINECRAFT, QUERY }

    private static class Endpoint {
        private final Channel channel;
        private final Type type;

        private Endpoint(Channel channel, Type type) {
            this.channel = channel;
            this.type = type;
        }
    }
}
