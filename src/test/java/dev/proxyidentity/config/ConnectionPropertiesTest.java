package dev.proxyidentity.config;

import com.velocitypowered.proxy.connection.MinecraftConnection;
import dev.proxyidentity.RuntimeService;
import dev.proxyidentity.wire.Preamble;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.logging.Logger;
import static dev.proxyidentity.config.ConnectionBenchmark.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class ConnectionPropertiesTest {
    @TempDir Path dir;

    @Test void largePayloadDoesNotFillTheWholePrefixBuffer() throws Exception {
        class MeasuredBuffer extends io.netty.buffer.UnpooledHeapByteBuf {
            int copied;
            MeasuredBuffer() { super(io.netty.buffer.UnpooledByteBufAllocator.DEFAULT, 16384, 16384); }
            @Override public ByteBuf getBytes(int index, byte[] dest, int offset, int length) {
                copied += length;
                return super.getBytes(index, dest, offset, length);
            }
        }
        try (RuntimeService service = new RuntimeService(dir, Logger.getAnonymousLogger())) {
            for (int cut = 0; cut < 28; cut++) {
                Client client = new Client();
                service.watch(client);
                if (cut != 0) client.writeInbound(Unpooled.wrappedBuffer(PACKET, 0, cut));
                MeasuredBuffer tail = new MeasuredBuffer();
                tail.writeBytes(PACKET, cut, PACKET.length - cut).writeZero(8192);
                client.writeInbound(tail);
                ByteBuf out = client.readInbound();
                try {
                    assertSame(tail, out);
                    assertEquals(8200, out.readableBytes());
                    assertTrue(tail.copied + cut <= 128, "复制字节数 " + tail.copied);
                } finally { out.release(); client.finishAndReleaseAll(); }
            }
        }
    }

    @Test void longPreamblesPreservePayloadAcrossProbeBoundary() throws Exception {
        try (RuntimeService service = new RuntimeService(dir, Logger.getAnonymousLogger())) {
            for (int length : new int[]{127, 128, 129, 255, 4096}) {
                for (int cut : new int[]{0, 1, 126, 127, 128, 129, length - 1}) {
                    if (cut >= length) continue;
                    byte[] packet = Arrays.copyOf(PACKET, length + 1);
                    packet[14] = (byte)((length - 16) >>> 8);
                    packet[15] = (byte)(length - 16);
                    packet[28] = 4;
                    packet[29] = (byte)((length - 31) >>> 8);
                    packet[30] = (byte)(length - 31);
                    packet[length] = 42;
                    Client client = new Client();
                    service.watch(client);
                    if (cut > 0) assertFalse(client.writeInbound(Unpooled.wrappedBuffer(packet, 0, cut)));
                    assertTrue(client.writeInbound(Unpooled.wrappedBuffer(packet, cut, packet.length - cut)));
                    ByteBuf out = client.readInbound();
                    try {
                        assertEquals(1, out.readableBytes());
                        assertEquals(42, out.readByte());
                    } finally { out.release(); client.finishAndReleaseAll(); }
                }
            }
        }
    }

    @Test void velocitySeesSourceBeforePayloadAtEveryHeaderSplit() throws Exception {
        Random gen = new Random(200);
        try (RuntimeService service = new RuntimeService(dir, Logger.getAnonymousLogger())) {
            for (int i = 0; i < 8 * 28; i++) {
                int cut = i % 28;
                byte[] packet = Arrays.copyOf(PACKET, 29 + gen.nextInt(8192));
                int port = i == 0 ? 0 : i == 1 ? 65535 : gen.nextInt(65536);
                packet[24] = (byte)(port >>> 8);
                packet[25] = (byte)port;
                packet[19] = (byte)gen.nextInt(256);
                for (int j = 28; j < packet.length; j++) packet[j] = (byte) gen.nextInt();
                SocketAddress expected = new InetSocketAddress(InetAddress.getByAddress(Arrays.copyOfRange(packet, 16, 20)), port);
                Client client = new Client();
                List<SocketAddress> events = new ArrayList<>();
                client.pipeline().addLast(new MinecraftConnection(client, events::add));
                service.watch(client);
                if (cut > 0) {
                    assertFalse(client.writeInbound(Unpooled.wrappedBuffer(packet, 0, cut)));
                    assertTrue(events.isEmpty());
                }
                ByteBuf tail = (i % 2 == 0 ? Unpooled.buffer() : Unpooled.directBuffer());
                tail.writeByte(0).writeBytes(packet, cut, packet.length - cut).skipBytes(1);
                assertTrue(client.writeInbound(tail), "样本 " + i);
                assertEquals(Collections.singletonList(expected), events);
                assertEquals(expected, client.remoteAddress());
                ByteBuf delivered = client.readInbound();
                byte[] payload = new byte[delivered.readableBytes()];
                delivered.readBytes(payload).release();
                assertArrayEquals(Arrays.copyOfRange(packet, 28, packet.length), payload);
                assertEquals(0, tail.refCnt());
                assertFalse(client.finishAndReleaseAll());
            }
        }
    }

    @Test void unwrittenCapacityIsNeverParsed() {
        for (byte[] input : new byte[][]{PACKET, "PROXY TCP4 192.0.2.7 127.0.0.1 10 20\r\nabc".getBytes(UTF_8),
                new byte[]{7,0,47,1,97,99,99,1,1,0}}) {
            for (int length = 0; length <= input.length; length++) {
                Preamble expected = Preamble.inspect(Arrays.copyOf(input, length), true);
                Preamble actual = Preamble.inspect(input, length, true);
                assertEquals(expected.kind, actual.kind);
                assertEquals(expected.consumed, actual.consumed);
                assertEquals(expected.client, actual.client);
            }
        }
    }

    @Test void acceptedPacketTransfersOriginalBufferWithoutCopy() throws Exception {
        try (RuntimeService service = new RuntimeService(dir, Logger.getAnonymousLogger())) {
            for (int cut = 0; cut < 28; cut++) {
                Client client = new Client();
                service.watch(client);
                if (cut > 0) client.writeInbound(Unpooled.wrappedBuffer(PACKET, 0, cut));
                ByteBuf tail = Unpooled.wrappedBuffer(PACKET, cut, PACKET.length - cut);
                client.writeInbound(tail);
                ByteBuf out = client.readInbound();
                try { assertSame(tail, out, "切分点 " + cut); }
                finally { out.release(); client.finishAndReleaseAll(); }
            }
        }
    }

    @Test void disablingDuringAssemblyPreservesAllPendingBytes() throws Exception {
        try (RuntimeService service = new RuntimeService(dir, Logger.getAnonymousLogger())) {
            for (int cut = 1; cut < 28; cut++) {
                Client client = new Client();
                service.watch(client);
                assertFalse(client.writeInbound(Unpooled.wrappedBuffer(PACKET, 0, cut)));
                Files.write(dir.resolve("config.yml"), "enabled: false\n".getBytes(UTF_8));
                service.reload();
                client.writeInbound(Unpooled.wrappedBuffer(PACKET, cut, PACKET.length - cut));
                ByteBuf out = client.readInbound();
                byte[] received = new byte[out.readableBytes()];
                out.readBytes(received).release();
                assertFalse(client.finishAndReleaseAll());
                assertArrayEquals(PACKET, received, "切分点 " + cut);
                Files.write(dir.resolve("config.yml"), "enabled: true\n".getBytes(UTF_8));
                service.reload();
            }
        }
    }
}
