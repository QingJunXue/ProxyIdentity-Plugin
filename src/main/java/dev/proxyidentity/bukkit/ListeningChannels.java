package dev.proxyidentity.bukkit;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/** 通过 Bukkit 服务端对象发现实际监听通道，不依赖具体 Netty 版本。 */
final class ListeningChannels {
    private ListeningChannels() { }

    static List<Object> find(Object craftServer) throws ReflectiveOperationException {
        Object minecraftServer = invokeNoArg(craftServer, "getServer");
        if (minecraftServer == null) throw new ReflectiveOperationException("Bukkit 服务端未提供 MinecraftServer 实例");
        List<Object> result = new ArrayList<>();
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        boolean supported = false;
        for (Class<?> type = minecraftServer.getClass(); type != null; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (!looksLikeServerConnection(field.getType().getName()) && !looksLikeServerConnection(field.getName())) continue;
                supported = true;
                Object value = readField(field, minecraftServer);
                if (value != null) collectChannels(value, result, seen);
            }
        }
        if (!supported) throw new ReflectiveOperationException("无法识别 Bukkit 服务端监听连接结构: " + minecraftServer.getClass().getName());
        return result;
    }

    private static void collectChannels(Object connection, List<Object> result, Set<Object> seen)
            throws ReflectiveOperationException {
        for (Class<?> type = connection.getClass(); type != null; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                Object value = readField(field, connection);
                if (!(value instanceof Iterable<?>)) continue;
                for (Object entry : (Iterable<?>) value) {
                    Object channel = unwrapChannel(entry);
                    if (channel != null && isServerChannel(channel) && seen.add(channel)
                            && Boolean.TRUE.equals(invokeNoArg(channel, "isActive"))) result.add(channel);
                }
            }
        }
    }

    private static Object unwrapChannel(Object entry) throws ReflectiveOperationException {
        if (entry == null) return null;
        return hasType(entry.getClass(), "io.netty.channel.ChannelFuture") ? invokeNoArg(entry, "channel") : entry;
    }

    private static boolean isServerChannel(Object value) { return hasType(value.getClass(), "io.netty.channel.ServerChannel"); }

    private static boolean hasType(Class<?> type, String wantedName) {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            String name = current.getName();
            if (wantedName.equals(name) || ("net.minecraft.util." + wantedName).equals(name)) return true;
            for (Class<?> iface : current.getInterfaces()) if (hasType(iface, wantedName)) return true;
        }
        return false;
    }

    private static boolean looksLikeServerConnection(String name) { return name != null && name.toLowerCase(java.util.Locale.ROOT).contains("serverconnection"); }

    private static Object readField(Field field, Object owner) throws ReflectiveOperationException {
        field.setAccessible(true);
        return field.get(owner);
    }

    private static Object invokeNoArg(Object owner, String name) throws ReflectiveOperationException {
        Method method = owner.getClass().getMethod(name);
        method.setAccessible(true);
        return method.invoke(owner);
    }
}
