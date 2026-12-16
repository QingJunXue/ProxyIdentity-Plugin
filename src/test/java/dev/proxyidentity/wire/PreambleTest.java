package dev.proxyidentity.wire;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static dev.proxyidentity.wire.Preamble.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

class PreambleTest {
    private static final byte[] MAGIC = ascii("\r\n\r\n\0\r\nQUIT\n");
    private static final byte[] ADDR4 = {(byte) 192, 0, 2, 1, (byte) 203, 0, 113, 9,
            (byte) 0xc3, 0x50, 0x63, (byte) 0xdd};
    private static final byte[] STATUS = handshake(765, ascii("example.org"), 1);

    @Test
    void waitsOnlyForPossiblePrefixes() {
        for (boolean allow : new boolean[]{false, true}) {
            check(MORE, new byte[0], allow);
            check(MORE, ascii("PROX"), allow);
            check(MORE, MAGIC, allow);
            check(DIRECT, ascii("POST /"), allow);
            check(DIRECT, ascii("\r\nX"), allow);
            check(DIRECT, new byte[]{1, 0}, allow);
        }
        check(DIRECT, new byte[]{12, 1}, true);
        check(DIRECT, new byte[]{(byte) 0x80, (byte) 0x80, (byte) 0x80}, true);
        check(DIRECT, new byte[]{(byte) 0xff, 0x7f}, true);
    }

    @Test
    void v1ConsumesExactlyOneLineAcrossAllSplits() {
        byte[] header = ascii("PROXY TCP4 192.0.2.1 203.0.113.9 50000 25565\r\n");
        proxy(header, V1, Arrays.copyOf(ADDR4, 4), 50000);
        byte[] v6 = {0x20, 1, 0x0d, (byte) 0xb8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1};
        proxy(ascii("PROXY TCP6 2001:DB8::1 ::ffff:192.0.2.9 65535 0\r\n"), V1, v6, 65535);
        proxy(ascii("PROXY TCP6 2001:db8:0:0:0:0:0:1 :: 0 1\r\n"), V1, v6, 0);
    }

    @Test
    void v1RequiresTwoStrictAddressesOfTheDeclaredFamily() {
        for (String bad : new String[]{"localhost", "127.1", "1.2.3.4.", "1..2.3", "010.0.0.1",
                "-1.0.0.0", "+1.2.3.4", "1.2.3.256", "0x7f000001", "::1"}) {
            invalidLine("TCP4 " + bad + " 192.0.2.1 1 2");
            invalidLine("TCP4 192.0.2.1 " + bad + " 1 2");
        }
        for (String bad : new String[]{"localhost", "192.0.2.1", "[::]", "fe80::1%eth0", "::g",
                "1::2::3", ":::1", "1:2:3:4:5:6:7", "1:2:3:4:5:6:7:8::", "12345::",
                "::ffff:192.0.2.300", "192.0.2.1::", "::1:", ":1:2:3:4:5:6:7"}) {
            invalidLine("TCP6 " + bad + " ::1 1 2");
            invalidLine("TCP6 ::1 " + bad + " 1 2");
        }
    }

    @Test
    void v1RejectsUnsupportedOrMalformedLinesWithinTheLineLimit() {
        String fields = "TCP4 192.0.2.1 203.0.113.9 ";
        for (String bad : new String[]{"UNKNOWN", "UDP4 192.0.2.1 203.0.113.9 1 2", fields + "1",
                fields + "65536 1", fields + "1 65536", fields + "-1 1", fields + "1 +2",
                fields + "1  2", fields + "1 2 ", fields + "1 2 3", fields + "1\t2"}) {
            invalidLine(bad);
        }
        check(INVALID, ascii("PROXY " + fields + "1 2\n"), false);
        check(INVALID, ascii("PROXY " + fields + "1 2\rX"), false);
        check(INVALID, ascii("PROXY " + repeat('a', 101)), false);
        String full = "ffff:ffff:ffff:ffff:ffff:ffff:ffff:ffff";
        String longest = "PROXY TCP6 " + full + " " + full + " 65535 65535\r\n";
        assertEquals(V1, Preamble.inspect(ascii(longest), true).kind);
    }

    @Test
    void v2PreservesFollowingPacketsAndSkipsCompleteTlvs() {
        proxy(v2(0x11, ADDR4), V2, Arrays.copyOf(ADDR4, 4), 50000);
        byte[] tlvs = {(byte) 0xee, 0, 2, 0, 42, 4, 0, 0};
        proxy(v2(0x11, join(ADDR4, tlvs)), V2, Arrays.copyOf(ADDR4, 4), 50000);
        byte[] addr = new byte[36];
        addr[15] = 1;
        addr[31] = 2;
        addr[32] = addr[33] = (byte) 0xff;
        proxy(v2(0x21, join(addr, tlvs)), V2, Arrays.copyOf(addr, 16), 65535);
    }

    @Test
    void v2ValidatesCommandFamilyPayloadAndTlvBoundaries() {
        for (int cmd : new int[]{0x11, 0x20, 0x22, 0x31}) {
            byte[] bad = v2(0x11, ADDR4);
            bad[12] = (byte) cmd;
            check(INVALID, bad, false);
        }
        for (int family : new int[]{0, 0x12, 0x22, 0x31, 0x41}) {
            check(INVALID, v2(family, ADDR4), true);
        }
        check(INVALID, v2(0x11, new byte[11]), true);
        check(INVALID, v2(0x21, new byte[35]), true);
        for (byte[] bad : new byte[][]{{1}, {2, 0}, {3, 0, 2, 4}, {1, -1, -1}}) {
            check(INVALID, join(v2(0x11, join(ADDR4, bad)), STATUS), true);
        }
    }

    @Test
    void boundsOnlyTheHeaderEvenWithLargeCoalescedInput() {
        byte[] value = new byte[Preamble.LIMIT - 16 - 12 - 3];
        byte[] tlv = {4, (byte) (value.length >>> 8), (byte) value.length};
        byte[] max = v2(0x11, join(ADDR4, join(tlv, value)));
        check(MORE, Arrays.copyOf(max, max.length - 1), false);
        Preamble result = Preamble.inspect(join(max, new byte[2 * Preamble.LIMIT]), true);
        assertEquals(V2, result.kind);
        assertEquals(Preamble.LIMIT, result.consumed);
        byte[] oversized = v2(0x11, new byte[Preamble.LIMIT - 15]);
        check(INVALID, Arrays.copyOf(oversized, 16), true);
    }

    @Test
    void statusNeedsTheWholeHandshakeButConsumesNothing() {
        for (byte[] packet : new byte[][]{STATUS, handshake(-1, ascii("localhost"), 1),
                handshake(47, repeat('界', 255).getBytes(StandardCharsets.UTF_8), 1),
                handshake(47, ascii(repeat('a', 7)), 1), handshake(47, ascii(repeat('b', 74)), 1)}) {
            // 后两种包长的首字节与 PROXY 签名相同。
            allSplits(packet, true);
            check(Preamble.Kind.STATUS, packet, true);
            check(Preamble.Kind.STATUS, join(packet, new byte[]{1, 0}), true);
            check(DIRECT, packet, false);
        }
        check(DIRECT, Arrays.copyOf(STATUS, 3), false);
        for (int state : new int[]{2, 3}) {
            byte[] packet = handshake(765, ascii("server"), state);
            allSplits(packet, true);
            check(DIRECT, join(packet, STATUS), true);
        }
    }

    @Test
    void malformedMinecraftDataIsDirect() {
        check(DIRECT, handshake(47, ascii(repeat('x', 256)), 1), true);
        check(DIRECT, handshake(47, new byte[]{(byte) 0xc0, (byte) 0x80}, 1), true);
        for (int index : new int[]{0, 1, 4}) {
            byte[] bad = STATUS.clone();
            bad[index]++;
            check(DIRECT, join(bad, new byte[]{1, 0}), true);
        }
        check(DIRECT, new byte[]{10, 0, -1, -1, -1, -1, 16, 0, 0, 0, 1}, true);
        check(DIRECT, new byte[]{6, 0, 47, 1, 97, 0, 1, 1}, true);
    }

    private static void proxy(byte[] header, Preamble.Kind kind, byte[] ip, int port) {
        for (boolean allow : new boolean[]{false, true}) {
            allSplits(header, allow);
            for (byte[] bytes : new byte[][]{header, join(header, STATUS)}) {
                Preamble result = Preamble.inspect(bytes, allow);
                assertEquals(kind, result.kind);
                assertEquals(header.length, result.consumed);
                assertArrayEquals(ip, result.client.getAddress().getAddress());
                assertEquals(port, result.client.getPort());
            }
        }
    }

    private static void allSplits(byte[] packet, boolean allow) {
        for (int i = 0; i < packet.length; i++) {
            check(MORE, Arrays.copyOf(packet, i), allow);
        }
    }

    private static void check(Preamble.Kind kind, byte[] bytes, boolean allow) {
        Preamble result = Preamble.inspect(bytes, allow);
        assertEquals(kind, result.kind, () -> "输入长度为 " + bytes.length + "，允许状态查询为 " + allow);
        assertEquals(0, result.consumed);
        assertNull(result.client);
    }

    private static void invalidLine(String line) {
        check(INVALID, ascii("PROXY " + line + "\r\n"), true);
    }

    private static byte[] v2(int family, byte[] payload) {
        byte[] fields = {0x21, (byte) family, (byte) (payload.length >>> 8), (byte) payload.length};
        return join(join(MAGIC, fields), payload);
    }

    private static byte[] handshake(int version, byte[] host, int state) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(0);
        varInt(body, version);
        varInt(body, host.length);
        body.write(host, 0, host.length);
        body.write(0x63);
        body.write(0xdd);
        varInt(body, state);
        ByteArrayOutputStream length = new ByteArrayOutputStream();
        varInt(length, body.size());
        return join(length.toByteArray(), body.toByteArray());
    }

    private static void varInt(ByteArrayOutputStream out, int value) {
        while ((value & ~127) != 0) {
            out.write(value | 128);
            value >>>= 7;
        }
        out.write(value);
    }

    private static String repeat(char c, int count) {
        char[] chars = new char[count];
        Arrays.fill(chars, c);
        return new String(chars);
    }

    private static byte[] ascii(String value) {
        return value.getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] join(byte[] first, byte[] second) {
        byte[] result = Arrays.copyOf(first, first.length + second.length);
        System.arraycopy(second, 0, result, first.length, second.length);
        return result;
    }
}
