package dev.proxyidentity.config;

import dev.proxyidentity.RuntimeService;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.embedded.EmbeddedChannel;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.logging.Logger;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 独立运行，避免把时钟断言放进普通单元测试。每个样本使用一个新通道。 */
public final class ConnectionBenchmark {
    static final InetSocketAddress PEER = new InetSocketAddress("127.0.0.1", 1234);
    private static final InetSocketAddress SOURCE = new InetSocketAddress("192.0.2.1", 42);
    static final byte[] PACKET = {13,10,13,10,0,13,10,81,85,73,84,10,33,17,0,12,
            (byte)192,0,2,1,127,0,0,1,0,42,99,99,7,0,47,1,97,99,99,2};

    static final class Client extends EmbeddedChannel {
        @Override protected SocketAddress remoteAddress0() { return PEER; }
    }

    private static final class Host extends SimpleChannelInboundHandler<ByteBuf> {
        long received;
        @Override protected void channelRead0(ChannelHandlerContext ctx, ByteBuf input) {
            if (received != 0) throw new AssertionError("重复交付");
            received = System.nanoTime();
            if (!SOURCE.equals(ctx.channel().remoteAddress()) || input.readableBytes() != PACKET.length - 28)
                throw new AssertionError("来源或长度错误");
            for (int i = 28; i < PACKET.length; i++) if (input.readByte() != PACKET[i]) throw new AssertionError("内容变化");
        }
    }

    private static long sample(RuntimeService service, boolean split) throws Exception {
        Client client = new Client();
        Host host = new Host();
        client.pipeline().addLast(host);
        service.watch(client);
        ByteBuf first = Unpooled.wrappedBuffer(PACKET, 0, split ? 13 : PACKET.length);
        ByteBuf second = split ? Unpooled.wrappedBuffer(PACKET, 13, PACKET.length - 13) : null;
        long start = System.nanoTime();
        client.pipeline().fireChannelRead(first);
        if (split) client.pipeline().fireChannelRead(second);
        client.checkException();
        if (host.received == 0 || client.finishAndReleaseAll()) throw new AssertionError("未正确交付");
        return host.received - start;
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("proxyidentity-bench-");
        Path config = dir.resolve("config.yml"), db = dir.resolve("GeoIP.mmdb");
        try (RuntimeService service = new RuntimeService(dir, Logger.getAnonymousLogger())) {
            for (String scenario : new String[]{"default", "split", "geoip"}) {
                boolean geo = scenario.equals("geoip"), split = scenario.equals("split");
                if (geo) {
                    // 在记录和元数据之间填充 1 MiB，不改变单节点数据库的解析结果。
                    byte[] tiny = GeoIpTest.database("US"), padded = Arrays.copyOf(tiny, tiny.length + (1 << 20));
                    int marker = 0;
                    while (tiny[marker] != (byte) 0xab) marker++;
                    Arrays.fill(padded, marker, padded.length, (byte) 0);
                    System.arraycopy(tiny, marker, padded, marker + (1 << 20), tiny.length - marker);
                    Files.write(db, padded);
                    String defaults = new String(Files.readAllBytes(config), UTF_8);
                    Files.write(config, defaults.replace("blocked-countries: []", "blocked-countries: [NO]").getBytes(UTF_8));
                    service.reload();
                }
                int count = geo ? 1500 : 20000;
                long[] times = new long[count];
                for (int i = -count; i < count; i++) {
                    long elapsed = sample(service, split);
                    if (i >= 0) times[i] = elapsed;
                }
                Arrays.sort(times);
                System.out.printf("%s n=%d p50_ns=%d p95_ns=%d%n", scenario, count, times[count / 2 - 1], times[count * 95 / 100 - 1]);
            }
        } finally {
            Files.deleteIfExists(db);
            Files.deleteIfExists(config);
            Files.deleteIfExists(dir);
        }
    }
}
