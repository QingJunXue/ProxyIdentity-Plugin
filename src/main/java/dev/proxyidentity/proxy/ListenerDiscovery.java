package dev.proxyidentity.proxy;

import io.netty.channel.Channel;
import io.netty.channel.ServerChannel;

import java.lang.reflect.Array;
import java.lang.reflect.AccessibleObject;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** 兼容多代代理端监听器和连接管理器的反射发现。 */
public final class ListenerDiscovery {
    private ListenerDiscovery() { }

    public static List<Channel> bungee(Object proxy) throws ReflectiveOperationException {
        Object listeners = findValue(proxy, new String[] {"listeners", "getListeners"},
                new String[] {"listeners"});
        return channels(listeners, false);
    }

    public static List<Channel> velocity(Object proxy) throws ReflectiveOperationException {
        Object manager = findValue(proxy, new String[] {"getConnectionManager"},
                new String[] {"cm", "connectionManager"});
        Object root = manager == Missing.VALUE ? proxy : manager;
        Object endpoints = findValue(root, new String[] {"getEndpoints", "getListeners"},
                new String[] {"endpoints", "listeners"});
        return channels(endpoints, true);
    }

    private static List<Channel> channels(Object root, boolean velocity) throws ReflectiveOperationException {
        if (root == null || root == Missing.VALUE || !isContainer(root))
            throw new NoSuchFieldException("未识别 " + (velocity ? "Velocity" : "BungeeCord") + " 监听器结构");
        List<Channel> result = new ArrayList<>();
        collect(root, result, new IdentityHashMap<>(), 0, velocity);
        return result;
    }

    /** 返回原生 PROXY 协议设置，未知结构返回 null。 */
    public static Boolean nativeProtocol(Object listener) throws ReflectiveOperationException {
        String[] names = {"isProxyProtocol", "isHaproxyProtocol", "proxyProtocol", "haproxyProtocol"};
        Object value = findValue(listener, names, names);
        if (Boolean.TRUE.equals(value)) return true;
        String[] section = {"advanced"};
        Object advanced = findValue(listener, section, section);
        Object nested = advanced == Missing.VALUE ? null : findValue(advanced, names, names);
        if (nested instanceof Boolean) return (Boolean) nested;
        return value instanceof Boolean ? (Boolean) value : null;
    }

    private static void collect(Object value, List<Channel> result,
                                IdentityHashMap<Object, Boolean> seen, int depth, boolean velocity)
            throws ReflectiveOperationException {
        if (value == null || depth > 6 || seen.put(value, Boolean.TRUE) != null) return;
        if (value instanceof Channel) {
            Channel channel = (Channel) value;
            if (channel instanceof ServerChannel && channel.isActive()) result.add(channel);
            return;
        }
        if (value instanceof Map<?, ?>) {
            for (Object item : ((Map<?, ?>) value).values()) collect(item, result, seen, depth + 1, velocity);
            return;
        }
        Object mapped = findValueSilently(value, "asMap");
        if (mapped != Missing.VALUE && mapped != value) {
            collect(mapped, result, seen, depth + 1, velocity);
            return;
        }
        if (value instanceof Iterable<?>) {
            for (Object item : (Iterable<?>) value) collect(item, result, seen, depth + 1, velocity);
            return;
        }
        if (value.getClass().isArray()) {
            for (int i = 0; i < Array.getLength(value); i++) collect(Array.get(value, i), result, seen, depth + 1, velocity);
            return;
        }
        if (velocity) {
            Object type = findValue(value, new String[] {"getType", "type", "getListenerType", "listenerType"},
                    new String[] {"type", "listenerType"});
            if (type != Missing.VALUE && type != null && !String.valueOf(type).toUpperCase().contains("MINECRAFT")) return;
        }
        Object nested = findValue(value, new String[] {"getChannel", "channel", "getServerChannel"},
                new String[] {"channel", "serverChannel"});
        if (nested != Missing.VALUE && nested != value) collect(nested, result, seen, depth + 1, velocity);
    }

    private static boolean isContainer(Object value) {
        if (value instanceof Iterable<?> || value instanceof Map<?, ?> || value.getClass().isArray()) return true;
        return findValueSilently(value, "asMap") != Missing.VALUE;
    }

    private static Object findValueSilently(Object value, String method) {
        try { return findValue(value, new String[] {method}, new String[0]); }
        catch (ReflectiveOperationException ignored) { return Missing.VALUE; }
    }

    private static Object findValue(Object target, String[] methods, String[] fields) throws ReflectiveOperationException {
        if (target == null) return Missing.VALUE;
        Object value = read(target, methods, true);
        return value == Missing.VALUE ? read(target, fields, false) : value;
    }

    private static Object read(Object target, String[] names, boolean method) throws ReflectiveOperationException {
        for (String name : names) {
            for (Class<?> type = target.getClass(); type != null; type = type.getSuperclass()) {
                try {
                    AccessibleObject member = method ? type.getDeclaredMethod(name) : type.getDeclaredField(name);
                    member.setAccessible(true);
                    return method ? ((Method) member).invoke(target) : ((Field) member).get(target);
                } catch (NoSuchMethodException | NoSuchFieldException absent) {
                    // 同名成员可能定义在父类。
                } catch (ReflectiveOperationException | RuntimeException e) {
                    throw new ReflectiveOperationException("读取代理成员失败: " + name, e);
                }
            }
        }
        return Missing.VALUE;
    }

    private enum Missing { VALUE }
}
