package dev.proxyidentity;

import dev.proxyidentity.config.Policy;
import dev.proxyidentity.config.Settings;
import dev.proxyidentity.update.UpdateChecker;
import dev.proxyidentity.wire.Preamble;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.SocketAddress;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/** 在服务器现有 Netty 管线前检查连接序言，不将 Netty 打入插件包。 */
public final class RuntimeService implements AutoCloseable {
    private final Settings settings;
    private volatile UpdateChecker updates;
    private final Logger logger;
    private final Map<Object, Object> handlers = new IdentityHashMap<Object, Object>();
    private volatile boolean closed;
    public interface Discovery { Iterable<?> find() throws ReflectiveOperationException; }
    private final Discovery discovery;

    public RuntimeService(Path dataDirectory, Logger logger) throws IOException {
        this(dataDirectory, logger, null);
    }

    public RuntimeService(Path dataDirectory, Logger logger, Discovery discovery) throws IOException {
        this.discovery = discovery;
        this.logger = logger;
        this.settings = new Settings(dataDirectory, logger);
    }

    public void scan() {
        if (closed || discovery == null) return;
        try {
            for (Object channel : discovery.find()) watch(channel);
        } catch (ReflectiveOperationException | RuntimeException e) {
            logger.log(Level.SEVERE, "无法识别代理监听通道，网络保护未能完整启用", e);
        }
    }

    public synchronized void watch(Object channel) throws ReflectiveOperationException {
        if (closed) throw new IllegalStateException("网络服务已关闭");
        if (channel == null || handlers.containsKey(channel)) return;
        Object pipeline = invoke(channel, "pipeline");
        ClassLoader loader = channel.getClass().getClassLoader();
        Class<?> handlerInterface = load(loader, channel.getClass().getName(), "io.netty.channel.ChannelInboundHandler");
        Class<?> handlerType = load(loader, channel.getClass().getName(), "io.netty.channel.ChannelHandler");
        ConnectionHandler state = new ConnectionHandler(channel, isServerChannel(channel));
        Object handler = Proxy.newProxyInstance(handlerInterface.getClassLoader(), new Class<?>[]{handlerInterface}, state);
        // addFirst 可能同步回调 handlerRemoved，返回后不能再把已移除的处理器写回。
        handlers.put(channel, handler);
        try {
            invoke(pipeline, "addFirst", new Class<?>[]{String.class, handlerType}, "proxyidentity", handler);
        } catch (ReflectiveOperationException | RuntimeException | Error failure) {
            handlers.remove(channel, handler);
            throw failure;
        }
    }

    public synchronized void reload() throws IOException {
        if (closed) throw new IllegalStateException("网络服务已关闭");
        settings.reload();
        if (updates != null) updates.configure(settings.current().checkUpdates);
    }

    public int bstatsId() { return settings.current().bstatsId; }

    public synchronized void startUpdates() {
        if (closed || updates != null) return;
        updates = new UpdateChecker(UpdateChecker.VERSION, logger);
        updates.configure(settings.current().checkUpdates);
    }

    public String updateNotice(boolean permitted) {
        return updates == null ? null : updates.notice(permitted);
    }

    @Override public void close() {
        Map<Object, Object> attached;
        synchronized (this) {
            if (closed) return;
            closed = true;
            attached = new IdentityHashMap<>(handlers);
            handlers.clear();
        }
        // 旧版 Netty 会等待事件循环执行 handlerRemoved，移除时不能占用运行时锁。
        for (Map.Entry<Object, Object> entry : attached.entrySet()) {
            try { invoke(invoke(entry.getKey(), "pipeline"), "remove", new Class<?>[]{load(entry.getKey().getClass().getClassLoader(), entry.getKey().getClass().getName(), "io.netty.channel.ChannelHandler")}, entry.getValue()); }
            catch (ReflectiveOperationException | RuntimeException error) { logger.log(Level.FINE, "清理连接检测器失败", error); }
        }
        if (updates != null) updates.close();
        settings.close();
    }

    private final class ConnectionHandler implements InvocationHandler {
        private final Object channel;
        private byte[] prefix = new byte[0];
        private int buffered;
        private final boolean listenerMode;
        private Object context;
        private boolean active;
        private boolean complete;
        private ScheduledFuture<?> timeout;

        ConnectionHandler(Object channel, boolean listenerMode) { this.channel = channel; this.listenerMode = listenerMode; }

        @Override public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            if (name.equals("handlerAdded")) {
                context = args[0];
                active = Boolean.TRUE.equals(RuntimeService.invoke(channel, "isActive"));
                if (listenerMode) {
                    logger.info("已接入监听通道 " + channel);
                } else if (Boolean.TRUE.equals(RuntimeService.invoke(channel, "isRegistered"))) {
                    startTimeout();
                }
            } else if (name.equals("handlerRemoved")) {
                cancelTimeout();
                synchronized (RuntimeService.this) { handlers.remove(channel, proxy); }
            } else if (name.equals("channelInactive")) {
                cancelTimeout();
                fire("fireChannelInactive");
            } else if (name.equals("channelRegistered")) {
                startTimeout();
                fire("fireChannelRegistered");
            } else if (name.equals("channelUnregistered")) {
                fire("fireChannelUnregistered");
            } else if (name.equals("channelWritabilityChanged")) {
                fire("fireChannelWritabilityChanged");
            } else if (name.equals("userEventTriggered")) {
                fire("fireUserEventTriggered", new Class<?>[]{Object.class}, args[1]);
            } else if (name.equals("channelActive")) {
                active = true;
                if (listenerMode || complete) fire("fireChannelActive");
            } else if (name.equals("channelRead")) {
                if (listenerMode && settings.current().enabled) watch(args[1]);
                if (listenerMode || complete) fire("fireChannelRead", OBJECT, args[1]);
                else try { read(args[1]); }
                catch (Exception error) { logger.log(Level.WARNING, "处理客户端连接序言失败", error); reject(); }
            } else if (name.equals("channelReadComplete")) {
                if (listenerMode || complete) fire("fireChannelReadComplete");
            } else if (name.equals("exceptionCaught")) {
                fire("fireExceptionCaught", new Class<?>[]{Throwable.class}, args[1]);
            } else if (name.equals("equals")) return proxy == args[0];
            else if (name.equals("hashCode")) return System.identityHashCode(proxy);
            else if (name.equals("toString")) return "ProxyIdentityConnectionHandler";
            return null;
        }

        // 旧版 Netty 可能在子通道注册前调用 handlerAdded，此时还没有事件循环。
        private void startTimeout() throws ReflectiveOperationException {
            if (listenerMode || complete || timeout != null) return;
            Policy policy = settings.current();
            if (!policy.enabled) { complete = true; return; }
            ScheduledExecutorService executor = (ScheduledExecutorService) RuntimeService.invoke(context, "executor");
            timeout = executor.schedule(this::reject, policy.timeoutMillis, TimeUnit.MILLISECONDS);
        }

        private void read(Object input) throws Exception {
            try {
                int size = (int) RuntimeService.invoke(input, "readableBytes");
                int reader = (int) RuntimeService.invoke(input, "readerIndex");
                int available = buffered + Math.min(size, Preamble.LIMIT - buffered);
                int total = buffered;
                Policy policy = settings.current();
                int consumed = 0;
                if (policy.enabled) {
                    // 常见头只需短前缀；长 TLV 和状态握手才继续读本片剩余部分。
                    Preamble result;
                    do {
                        int end = total < 128 ? Math.min(128, available) : available;
                        if (end > prefix.length) prefix = Arrays.copyOf(prefix, Math.min(Preamble.LIMIT, Math.max(end, 2 * prefix.length)));
                        RuntimeService.invoke(input, "getBytes", GET_BYTES, reader + (total - buffered), prefix, total, end - total);
                        total = end;
                        result = Preamble.inspect(prefix, total, policy.requireHeader && policy.allowStatus);
                    } while (result.kind == Preamble.Kind.MORE && total < available);
                    if (result.kind == Preamble.Kind.MORE) {
                        buffered = total;
                        if (total == Preamble.LIMIT) reject();
                        return;
                    }
                    if (result.kind == Preamble.Kind.INVALID || result.kind == Preamble.Kind.DIRECT
                            && (policy.requireHeader || size > Preamble.LIMIT - buffered)) { reject(); return; }
                    if (!authorize(policy, result)) { reject(); return; }
                    consumed = result.consumed;
                }
                cancelTimeout();
                complete = true;
                if (active) fire("fireChannelActive");
                if (consumed == 0 && buffered > 0) {
                    // 状态查询或中途禁用：先前分片也属于游戏数据，合为一次交付。
                    byte[] all = Arrays.copyOf(prefix, buffered + size);
                    if (all.length > total) RuntimeService.invoke(input, "getBytes", GET_BYTES,
                            reader + (total - buffered), all, total, all.length - total);
                    Class<?> buffers = load(channel.getClass().getClassLoader(), channel.getClass().getName(), "io.netty.buffer.Unpooled");
                    fire("fireChannelRead", OBJECT, buffers.getMethod("wrappedBuffer", byte[].class).invoke(null, (Object) all));
                } else if (size > consumed - buffered) {
                    if (consumed > buffered) RuntimeService.invoke(input, "skipBytes", INT, consumed - buffered);
                    fire("fireChannelRead", OBJECT, input);
                    input = null; // 所有权已转交下游。
                }
                RuntimeService.invoke(RuntimeService.invoke(channel, "pipeline"), "remove", new Class<?>[]{String.class}, "proxyidentity");
            } finally {
                if (input != null) RuntimeService.invoke(input, "release");
            }
        }

        private boolean authorize(Policy policy, Preamble result) throws Exception {
            if (result.kind == Preamble.Kind.V1 && !policy.acceptV1 || result.kind == Preamble.Kind.V2 && !policy.acceptV2) return false;
            SocketAddress remote = (SocketAddress) RuntimeService.invoke(channel, "remoteAddress");
            InetAddress transport = address(remote);
            if (transport == null || result.client != null && !policy.trusts(transport)) return false;
            InetAddress client = result.client == null ? transport : result.client.getAddress();
            if (!policy.permits(client)) return false;
            if (result.client != null) {
                REMOTE.get(channel.getClass()).set(channel, result.client);
                syncVelocityAddress(result.client);
            }
            return true;
        }

        // Velocity 在初始化管线时已缓存对端地址，必须在激活事件和首包前同步。
        private void syncVelocityAddress(SocketAddress address) throws ReflectiveOperationException {
            Object pipeline = RuntimeService.invoke(channel, "pipeline");
            if (!(pipeline instanceof Iterable<?>)) return;
            for (Object entry : (Iterable<?>) pipeline) {
                Object handler = ((Map.Entry<?, ?>) entry).getValue();
                Class<?> type = handler.getClass();
                if (!type.getName().equals("com.velocitypowered.proxy.connection.MinecraftConnection")) continue;
                REMOTE.get(type).set(handler, address);
                return;
            }
        }

        private void fire(String method, Class<?>[] signature, Object... args) throws Exception { RuntimeService.invoke(context, method, signature, args); }
        private void fire(String method) throws Exception { RuntimeService.invoke(context, method); }
        private void cancelTimeout() { if (timeout != null) { timeout.cancel(false); timeout = null; } }
        private void reject() { cancelTimeout(); try { RuntimeService.invoke(channel, "close"); } catch (Exception error) { logger.log(Level.FINE, "关闭无效连接失败", error); } }
    }

    // 按实际通道类型缓存字段；ClassValue 不阻止卸载服务器的类加载器。
    private static final ClassValue<Field> REMOTE = new ClassValue<Field>() {
        @Override protected Field computeValue(Class<?> type) {
            for (; type != null; type = type.getSuperclass()) {
                try {
                    Field field = type.getDeclaredField("remoteAddress");
                    if (!SocketAddress.class.isAssignableFrom(field.getType())) continue;
                    field.setAccessible(true);
                    return field;
                } catch (NoSuchFieldException ignored) { }
            }
            throw new IllegalStateException("无法在通道中定位客户端地址");
        }
    };

    private static boolean isServerChannel(Object channel) {
        try { return load(channel.getClass().getClassLoader(), channel.getClass().getName(), "io.netty.channel.ServerChannel").isInstance(channel); }
        catch (ClassNotFoundException error) { return false; }
    }
    private static InetAddress address(SocketAddress address) { return address instanceof java.net.InetSocketAddress ? ((java.net.InetSocketAddress) address).getAddress() : null; }

    private static Class<?> load(ClassLoader loader, String channelName, String api) throws ClassNotFoundException {
        int marker = channelName.indexOf(".channel.");
        if (marker >= 0 && api.startsWith("io.netty.")) {
            String relocated = channelName.substring(0, marker + 1) + api.substring("io.netty.".length());
            try { return Class.forName(relocated, true, loader); }
            catch (ClassNotFoundException ignored) { }
        }
        return Class.forName(api, true, loader);
    }

    private static final Class<?>[] NONE = {}, OBJECT = {Object.class}, INT = {int.class};
    private static final Class<?>[] GET_BYTES = {int.class, byte[].class, int.class, int.class};
    private static final Object[] NO_ARGS = {};
    private static final ClassValue<Map<String, Method>> METHODS = new ClassValue<Map<String, Method>>() {
        @Override protected Map<String, Method> computeValue(Class<?> type) { return new ConcurrentHashMap<>(); }
    };

    private static Object invoke(Object target, String name) throws ReflectiveOperationException { return invoke(target, name, NONE, NO_ARGS); }

    private static Object invoke(Object target, String name, Class<?>[] types, Object... args) throws ReflectiveOperationException {
        Map<String, Method> methods = METHODS.get(target.getClass());
        Method method = methods.get(name);
        if (method == null || !Arrays.equals(method.getParameterTypes(), types)) {
            method = target.getClass().getMethod(name, types);
            method.setAccessible(true);
            methods.put(name, method);
        }
        return method.invoke(target, args);
    }
}
