package dev.proxyidentity.proxy;

import io.netty.channel.ServerChannel;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ProxyCompatibilityTest {
    @Test
    void acceptsAccessorEndpointsAndIgnoresQuery() throws Exception {
        ServerChannel channel = (ServerChannel) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {ServerChannel.class}, (proxy, method, args) -> {
                    if (method.getName().equals("isActive")) return true;
                    throw new AssertionError(method.getName());
                });
        class Endpoint {
            private String kind = "QUERY";
            public String listenerType() { return kind; }
            public ServerChannel channel() { return channel; }
        }
        Endpoint endpoint = new Endpoint();
        Object manager = new Object() {
            public Map<Integer, Object> getEndpoints() { return Collections.singletonMap(1, endpoint); }
        };
        Object proxy = new Object() {
            private final Object connectionManager = manager;
        };
        assertTrue(ListenerDiscovery.velocity(proxy).isEmpty());
        endpoint.kind = "MINECRAFT";
        assertSame(channel, ListenerDiscovery.velocity(proxy).get(0));
    }

    @Test
    void detectsNativeProtocolOnBothConfigLayouts() throws Exception {
        Object direct = new Object() {
            public boolean isProxyProtocol() { return true; }
        };
        Object nested = new Object() {
            private final Object advanced = new Object() {
                private final boolean haproxyProtocol = true;
            };
        };
        assertEquals(Boolean.TRUE, ListenerDiscovery.nativeProtocol(direct));
        assertEquals(Boolean.TRUE, ListenerDiscovery.nativeProtocol(nested));
        assertEquals(Boolean.FALSE, ListenerDiscovery.nativeProtocol(new Object() {
            private final boolean proxyProtocol = false;
        }));
        assertNull(ListenerDiscovery.nativeProtocol(new Object()));
    }

    @Test void nestedAndDirectFlagsAreBothConsidered() throws Exception {
        for (int mask = 0; mask < 4; mask++) {
            final int flags = mask;
            Object config = new Object() {
                public boolean isProxyProtocol() { return (flags & 1) != 0; }
                public Object advanced() {
                    return new Object() { public boolean isHaproxyProtocol() { return (flags & 2) != 0; } };
                }
            };
            assertEquals(mask != 0, ListenerDiscovery.nativeProtocol(config), "开关组合 " + mask);
        }
    }

    @Test
    void unsupportedContainerIsNotMistakenForLateBinding() {
        Object proxy = new Object() {
            private final Object listeners = new Object();
        };
        assertThrows(ReflectiveOperationException.class, () -> ListenerDiscovery.bungee(proxy));
    }
}
