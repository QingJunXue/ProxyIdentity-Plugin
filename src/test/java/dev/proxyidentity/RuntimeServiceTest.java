package dev.proxyidentity;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.*;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.*;
import java.util.logging.Logger;
import static org.junit.jupiter.api.Assertions.*;

class RuntimeServiceTest {
    @TempDir Path folder;
    private EventLoopGroup group;
    private Channel server;
    private AutoCloseable runtime;
    private final BlockingQueue<SocketAddress> active = new LinkedBlockingQueue<>();
    private final BlockingQueue<Integer> bytes = new LinkedBlockingQueue<>();
    private final BlockingQueue<String> events = new LinkedBlockingQueue<>();
    private volatile BlockingQueue<SocketAddress> velocityActive;
    private final Logger logger = Logger.getAnonymousLogger();
    private final BlockingQueue<String> logs = new LinkedBlockingQueue<>();

    @BeforeEach void start() throws Exception {
        Class<?> type = assertDoesNotThrow(() -> Class.forName("dev.proxyidentity.RuntimeService"), "缺少插件网络入口");
        logger.setFilter(record -> logs.add(record.getMessage()));
        runtime = (AutoCloseable) type.getConstructor(Path.class, Logger.class).newInstance(folder, logger);
        group = new NioEventLoopGroup(1);
        server = new ServerBootstrap().group(group).channel(NioServerSocketChannel.class)
            .childOption(ChannelOption.RCVBUF_ALLOCATOR, new FixedRecvByteBufAllocator(16384))
            .childHandler(new ChannelInitializer<Channel>() {
                protected void initChannel(Channel ch) {
                    if (velocityActive != null) {
                        ch.pipeline().addLast(new com.velocitypowered.proxy.connection.MinecraftConnection(ch, velocityActive::add));
                    }
                    ch.pipeline().addLast(new SimpleChannelInboundHandler<ByteBuf>() {
                        public void channelActive(ChannelHandlerContext ctx) {
                            events.add("active");
                            active.add(ctx.channel().remoteAddress());
                        }
                        protected void channelRead0(ChannelHandlerContext ctx, ByteBuf input) {
                            events.add("read");
                            while (input.isReadable()) bytes.add((int) input.readUnsignedByte());
                        }
                    });
                }
            }).bind("127.0.0.1", 0).sync().channel();
        for (int i=0; i<2; i++) type.getMethod("watch", Object.class).invoke(runtime, server);
    }

    @AfterEach void stop() throws Exception {
        if (runtime != null) runtime.close();
        if (server != null) server.close().sync();
        if (group != null) group.shutdownGracefully(0, 2, TimeUnit.SECONDS).sync();
    }

    private Socket connect() throws IOException {
        Socket socket = new Socket();
        socket.connect(server.localAddress(), 2000);
        socket.setSoTimeout(5000);
        return socket;
    }

    @Test void fragmentedProxyIsConsumedBeforeGameReceivesActive() throws Exception {
        try (Socket s = connect()) {
            s.getOutputStream().write('P');
            assertNull(active.poll(100, TimeUnit.MILLISECONDS));
            s.getOutputStream().write("ROXY TCP4 192.0.2.7 127.0.0.1 111 25565\r\nAB".getBytes(StandardCharsets.US_ASCII));
            assertEquals(new InetSocketAddress("192.0.2.7",111), active.poll(2,TimeUnit.SECONDS));
            assertEquals(65, bytes.poll(2,TimeUnit.SECONDS));
            assertEquals(66, bytes.poll(2,TimeUnit.SECONDS));
            assertEquals("active", events.poll());
            assertEquals("read", events.poll());
        }
    }

    @Test void directLoginIsRejected() throws Exception {
        try (Socket s = connect()) {
            s.getOutputStream().write(new byte[]{7,0,47,1,97,99,99,2});
            assertEquals(-1, s.getInputStream().read());
            assertTrue(active.isEmpty());
        }
    }

    @Test void fragmentedStatusReplayedExactlyOnce() throws Exception {
        try (Socket s = connect()) {
            byte[] input = {7,0,47,1,97,99,99,1,1,0};
            s.getOutputStream().write(input,0,3);
            assertNull(active.poll(100, TimeUnit.MILLISECONDS));
            s.getOutputStream().write(input,3,input.length-3);
            assertEquals(s.getLocalSocketAddress(), active.poll(2, TimeUnit.SECONDS));
            for(byte b:input) assertEquals((int)b, bytes.poll(2,TimeUnit.SECONDS));
            assertTrue(bytes.isEmpty());
        }
    }

    private void configure(String text) throws Exception {
        java.nio.file.Files.write(folder.resolve("config.yml"), text.getBytes(StandardCharsets.UTF_8));
        runtime.getClass().getMethod("reload").invoke(runtime);
    }

    @Test void blockedClientAndDirectStatusObserveReload() throws Exception {
        configure("blocked-ips: [192.0.2.0/24]\nallow-status: false\n");
        try (Socket s = connect()) {
            s.getOutputStream().write("PROXY TCP4 192.0.2.1 127.0.0.1 123 25565\r\n".getBytes(StandardCharsets.US_ASCII));
            assertEquals(-1, s.getInputStream().read());
        }
        try (Socket s = connect()) {
            s.getOutputStream().write(new byte[]{7,0,47,1,97,99,99,1});
            assertEquals(-1, s.getInputStream().read());
        }
        assertTrue(active.isEmpty());
    }

    @Test void optionalHeaderStillTimesOutAndListenerSurvives() throws Exception {
        configure("require-header: false\ntimeout-millis: 150\n");
        try (Socket s = connect()) {
            s.getOutputStream().write('P');
            assertEquals(-1, s.getInputStream().read());
        }
        try (Socket s = connect()) {
            s.getOutputStream().write('X');
            assertEquals(s.getLocalSocketAddress(), active.poll(2, TimeUnit.SECONDS));
            assertEquals(88, bytes.poll(2, TimeUnit.SECONDS));
        }
    }

    @Test void velocityCacheIsUpdatedBeforeActivation() throws Exception {
        velocityActive = new LinkedBlockingQueue<>();
        try (Socket s = connect()) {
            byte[] header = {13,10,13,10,0,13,10,81,85,73,84,10,33,17,0,12,10,1,1,1,127,0,0,1,0,42,99,99};
            s.getOutputStream().write(header);
            InetSocketAddress expected = new InetSocketAddress("10.1.1.1", 42);
            assertEquals(expected, active.poll(2, TimeUnit.SECONDS));
            assertEquals(expected, velocityActive.poll(2, TimeUnit.SECONDS));
        }
    }

    @Test void binaryHeaderFollowedByLargeGamePacket() throws Exception {
        try (Socket s = connect()) {
            byte[] data = new byte[28 + 8192];
            byte[] header = {13,10,13,10,0,13,10,81,85,73,84,10,33,17,0,12,10,1,1,1,127,0,0,1,0,42,99,99};
            System.arraycopy(header,0,data,0,28);
            data[data.length - 1] = 42;
            s.getOutputStream().write(data);
            assertEquals(new InetSocketAddress("10.1.1.1",42), active.poll(2,TimeUnit.SECONDS));
            for (int i=28; i<data.length; ++i) assertEquals((int)data[i], bytes.poll(2,TimeUnit.SECONDS));
        }
    }

    @Test void listenerReportsActualAttachmentAndReattachment() throws Exception {
        server.eventLoop().submit(() -> {}).sync();
        assertEquals(1, logs.stream().filter(s -> s.contains("已接入监听通道")).count());
        server.eventLoop().submit(() -> server.pipeline().remove("proxyidentity")).sync();
        ((RuntimeService) runtime).watch(server);
        server.eventLoop().submit(() -> {}).sync();
        assertNotNull(server.pipeline().get("proxyidentity"));
        assertEquals(2, logs.stream().filter(s -> s.contains("已接入监听通道")).count());
    }

    @Test void oldNettySchedulesTimeoutOnlyAfterRegistration() throws Exception {
        configure("timeout-millis: 150\n");
        EarlyChild child = new EarlyChild();
        ((RuntimeService) runtime).watch(child);
        assertEquals(0, child.executorCalls);
        child.registered = true;
        child.handler.channelRegistered(child.context);
        assertEquals(1, child.executorCalls);
        assertTrue(child.forwarded);
        assertTrue(child.closed.await(2, TimeUnit.SECONDS));
    }

    @Test void watchAndRegistrationAreIdempotentAcrossEventOrders() throws Exception {
        configure("timeout-millis: 60000\n");
        for (int mask = 0; mask < 32; mask++) {
            EarlyChild child = new EarlyChild();
            child.registered = (mask & 1) != 0;
            RuntimeService service = (RuntimeService) runtime;
            service.watch(child);
            for (int bit = 2; bit <= 16; bit <<= 1) {
                if ((mask & bit) == 0) service.watch(child);
                else {
                    child.registered = true;
                    child.handler.channelRegistered(child.context);
                }
                assertEquals(child.registered ? 1 : 0, child.executorCalls, "事件序列 " + mask);
            }
            child.remove(child.handler);
            service.watch(child);
            assertEquals(child.registered ? 2 : 0, child.executorCalls);
            child.remove(child.handler);
        }
    }

    @Test void listenerAlwaysReattachesOnceAfterRemoval() throws Exception {
        RuntimeService service = (RuntimeService) runtime;
        for (int cycle = 0; cycle < 10; cycle++) {
            for (int repeat = 0; repeat <= cycle; repeat++) service.watch(server);
            server.eventLoop().submit(() -> {}).sync();
            assertEquals(cycle + 1, logs.stream().filter(s -> s.contains("已接入监听通道")).count());
            server.eventLoop().submit(() -> server.pipeline().remove("proxyidentity")).sync();
        }
    }

    @Test void lateRemovalCannotForgetReplacementAndClosedScanDoesNothing() throws Exception {
        EarlyChild child = new EarlyChild();
        java.util.concurrent.atomic.AtomicInteger scans = new java.util.concurrent.atomic.AtomicInteger();
        RuntimeService service = new RuntimeService(folder.resolve("scan"), logger, () -> {
            scans.incrementAndGet();
            return java.util.Arrays.asList(child, child);
        });
        try {
            service.scan();
            for (int i = 1; i <= 16; i++) {
                ChannelInboundHandler previous = child.handler;
                child.remove(previous);
                service.scan();
                previous.handlerRemoved(child.context);
                service.scan();
                assertEquals(i + 1, child.attempts);
            }
        } finally { service.close(); }
        service.scan();
        assertEquals(33, scans.get());
    }

    @Test void synchronousRemovalOrFailedAttachmentNeverBlocksRetry() throws Exception {
        RuntimeService service = (RuntimeService) runtime;
        for (int mask = 0; mask < 16; mask++) {
            EarlyChild child = new EarlyChild();
            for (int i = 0; i < 4; i++) {
                child.fail = (mask & (1 << i)) != 0;
                child.removeOnAdd = !child.fail;
                if (child.fail) assertThrows(ReflectiveOperationException.class, () -> service.watch(child));
                else service.watch(child);
            }
            child.fail = child.removeOnAdd = false;
            service.watch(child);
            service.watch(child);
            assertEquals(5, child.attempts, "事件序列 " + mask);
            child.remove(child.handler);
        }
    }

    // 旧版 Netty 在分配事件循环之前同步回调 handlerAdded。
    private final class EarlyChild {
        final CountDownLatch closed = new CountDownLatch(1);
        boolean registered, forwarded;
        boolean removeOnAdd, fail;
        int attempts;
        int executorCalls;
        ChannelInboundHandler handler;
        final ChannelHandlerContext context = (ChannelHandlerContext) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{ChannelHandlerContext.class}, (proxy, method, args) -> {
                    if (method.getName().equals("executor")) {
                        executorCalls++;
                        if (!registered) throw new IllegalStateException("通道尚未注册");
                        return group.next();
                    }
                    if (method.getName().equals("fireChannelRegistered")) { forwarded = true; return proxy; }
                    throw new AssertionError(method);
                });
        public Object pipeline() { return this; }
        public boolean isRegistered() { return registered; }
        public boolean isActive() { return true; }
        public void close() { closed.countDown(); }
        public void addFirst(String name, ChannelHandler value) throws Exception {
            attempts++;
            if (fail) throw new IllegalStateException("模拟挂载失败");
            handler = (ChannelInboundHandler) value;
            handler.handlerAdded(context);
            if (removeOnAdd) remove(handler);
        }
        int removals;
        boolean removedUnderLock;
        public void remove(ChannelHandler value) throws Exception {
            removals++;
            removedUnderLock |= Thread.holdsLock(runtime);
            handler.handlerRemoved(context);
        }
    }

    @Test void closeDetachesEachChannelOnceOutsideRuntimeLock() throws Exception {
        RuntimeService service = (RuntimeService) runtime;
        EarlyChild[] children = new EarlyChild[16];
        for (int i = 0; i < children.length; i++) {
            EarlyChild child = children[i] = new EarlyChild();
            child.registered = (i & 1) == 1;
            for (int j = 0; j <= i; j++) service.watch(child);
        }
        service.close();
        service.close();
        for (EarlyChild child : children) {
            assertFalse(child.removedUnderLock);
            assertEquals(1, child.removals);
        }
    }

    @Test void closeRemovesListener() throws Exception {
        runtime.close();
        try (Socket s = connect()) {
            assertEquals(s.getLocalSocketAddress(), active.poll(2, TimeUnit.SECONDS));
        }
    }
}
