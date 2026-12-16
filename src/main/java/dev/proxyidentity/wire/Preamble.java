package dev.proxyidentity.wire;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** 仅识别流开头的一个 PROXY 头或 Minecraft 状态握手，不保存输入。 */
public final class Preamble {
    /** 等待识别所需的最大总字节数，不限制同批到达的后续数据。 */
    public static final int LIMIT = 4096;
    public enum Kind { MORE, DIRECT, STATUS, V1, V2, INVALID }

    public final Kind kind;
    /** 仅 V1 和 V2 需要剥离头部，状态握手原样交给服务端。 */
    public final int consumed;
    /** 仅 V1 和 V2 提供来源地址。 */
    public final InetSocketAddress client;

    private static final Preamble MORE = new Preamble(Kind.MORE, 0, null);
    private static final Preamble DIRECT = new Preamble(Kind.DIRECT, 0, null);
    private static final Preamble STATUS = new Preamble(Kind.STATUS, 0, null);
    private static final Preamble INVALID = new Preamble(Kind.INVALID, 0, null);
    private static final byte[] TEXT = "PROXY ".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] BINARY = "\r\n\r\n\0\r\nQUIT\n".getBytes(StandardCharsets.US_ASCII);
    private static final int LINE_LIMIT = 107;

    private Preamble(Kind kind, int consumed, InetSocketAddress client) {
        this.kind = kind;
        this.consumed = consumed;
        this.client = client;
    }

    /** 输入为从流起点累计的有效字节。返回 MORE 时保留全部字节，收到新数据后重试。 */
    public static Preamble inspect(byte[] bytes, boolean allowStatus) {
        return inspect(bytes, bytes.length, allowStatus);
    }

    /** 累积缓冲区可能有未写入的容量，解析仅限前 length 个字节。 */
    public static Preamble inspect(byte[] bytes, int length, boolean allowStatus) {
        if (length < 0 || length > bytes.length) throw new IllegalArgumentException("序言长度无效");
        if (matches(bytes, length, TEXT)) return length < TEXT.length ? MORE : v1(bytes, length);
        if (matches(bytes, length, BINARY)) return length < BINARY.length ? MORE : v2(bytes, length);
        return allowStatus ? new Handshake(bytes, length).inspect() : DIRECT;
    }

    private static boolean matches(byte[] bytes, int available, byte[] signature) {
        int length = Math.min(available, signature.length);
        for (int i = 0; i < length; i++) {
            if (bytes[i] != signature[i]) return false;
        }
        return true;
    }

    private static Preamble v1(byte[] bytes, int length) {
        for (int i = TEXT.length; i < length && i <= LINE_LIMIT - 2; i++) {
            if (bytes[i] == '\r') {
                if (i + 1 == length) return MORE;
                if (bytes[i + 1] != '\n') return INVALID;
                String line = new String(bytes, TEXT.length, i - TEXT.length, StandardCharsets.US_ASCII);
                String[] fields = line.split(" ", -1);
                if (fields.length != 5) return INVALID;
                boolean ipv6 = fields[0].equals("TCP6");
                if (!ipv6 && !fields[0].equals("TCP4")) return INVALID;
                byte[] source = literal(fields[1], ipv6);
                int port = decimal(fields[3], 65535);
                if (source == null || literal(fields[2], ipv6) == null
                        || port < 0 || decimal(fields[4], 65535) < 0) return INVALID;
                return proxy(Kind.V1, i + 2, source, port);
            }
            if (bytes[i] < 32 || bytes[i] > 126) return INVALID;
        }
        return length > LINE_LIMIT - 2 ? INVALID : MORE;
    }

    private static int decimal(String text, int max) {
        if (text.isEmpty() || text.length() > 5 || (text.length() > 1 && text.charAt(0) == '0')) return -1;
        int value = 0;
        for (int i = 0; i < text.length(); i++) {
            int digit = text.charAt(i) - '0';
            if (digit < 0 || digit > 9) return -1;
            value = value * 10 + digit;
        }
        return value <= max ? value : -1;
    }

    private static byte[] ipv4(String text) {
        String[] parts = text.split("\\.", -1);
        if (parts.length != 4) return null;
        byte[] address = new byte[4];
        for (int i = 0; i < 4; i++) {
            int value = decimal(parts[i], 255);
            if (value < 0) return null;
            address[i] = (byte) value;
        }
        return address;
    }

    private static byte[] literal(String text, boolean ipv6) {
        if (!ipv6) return ipv4(text);
        // 点分十进制只允许出现在 IPv6 末尾，占两个分组。
        if (text.indexOf('.') >= 0) {
            int tail = text.lastIndexOf(':') + 1;
            byte[] v4 = ipv4(text.substring(tail));
            if (tail == 0 || v4 == null) return null;
            text = text.substring(0, tail) + Integer.toHexString(u16(v4, 0)) + ':' + Integer.toHexString(u16(v4, 2));
        }
        int gap = text.indexOf("::");
        String left = gap < 0 ? text : text.substring(0, gap);
        String right = gap < 0 ? "" : text.substring(gap + 2);
        String[] start = groups(left);
        String[] end = groups(right);
        int count = start.length + end.length;
        // 双冒号必须至少补一个零分组，其他位置的空分组均非法。
        if (gap < 0 ? count != 8 : count >= 8) return null;
        byte[] address = new byte[16];
        if (!writeGroups(address, 0, start) || !writeGroups(address, 16 - 2 * end.length, end)) return null;
        return address;
    }

    private static String[] groups(String part) {
        return part.isEmpty() ? new String[0] : part.split(":", -1);
    }

    private static boolean writeGroups(byte[] address, int offset, String[] groups) {
        for (String group : groups) {
            if (group.isEmpty() || group.length() > 4) return false;
            int value = 0;
            for (int i = 0; i < group.length(); i++) {
                int digit = Character.digit(group.charAt(i), 16);
                if (digit < 0) return false;
                value = (value << 4) | digit;
            }
            address[offset++] = (byte) (value >>> 8);
            address[offset++] = (byte) value;
        }
        return true;
    }

    private static Preamble v2(byte[] bytes, int length) {
        if (length < 13) return MORE;
        if (bytes[12] != 0x21) return INVALID;
        if (length < 14) return MORE;
        int width;
        if (bytes[13] == 0x11) width = 4;
        else if (bytes[13] == 0x21) width = 16;
        else return INVALID;
        if (length < 16) return MORE;
        int total = 16 + u16(bytes, 14);
        int ports = 16 + width * 2;
        int pos = ports + 4;
        if (total < pos || total > LIMIT) return INVALID;
        // TLV 值按原始字节跳过，长度不能越过本头部边界。
        while (pos < total) {
            if (total - pos < 3) return INVALID;
            if (length < pos + 3) return MORE;
            pos += 3 + u16(bytes, pos + 1);
            if (pos > total) return INVALID;
        }
        if (length < total) return MORE;
        return proxy(Kind.V2, total, Arrays.copyOfRange(bytes, 16, 16 + width), u16(bytes, ports));
    }

    private static int u16(byte[] bytes, int offset) {
        return ((bytes[offset] & 255) << 8) | (bytes[offset + 1] & 255);
    }

    private static Preamble proxy(Kind kind, int length, byte[] source, int port) {
        try {
            // 仅按字节构造地址，保留映射地址的 IPv6 类型，不触发 DNS 查询。
            InetAddress address = source.length == 16 ? Inet6Address.getByAddress(null, source, -1)
                    : InetAddress.getByAddress(source);
            return new Preamble(kind, length, new InetSocketAddress(address, port));
        } catch (UnknownHostException impossible) {
            throw new AssertionError("内部地址长度错误", impossible);
        }
    }

    private static final class Handshake {
        private static final int MAX_HOST = 255;
        // 四个 VarInt、UTF-8 主机名和两字节端口。
        private static final int MAX_BODY = 4 * 5 + MAX_HOST * 3 + 2;
        private final byte[] bytes;
        private final int length;
        private int pos;
        private int value;
        private Preamble failure = DIRECT;

        Handshake(byte[] bytes, int length) {
            this.length = length;
            this.bytes = bytes;
        }

        Preamble inspect() {
            if (!readVarInt(3)) return failure;
            if (value < 6 || value > MAX_BODY) return DIRECT;
            int end = pos + value;
            // 读取每个字段时为后续必需字段预留空间，避免借用下一个包的字节。
            if (!readVarInt(end - pos - 5)) return failure;
            if (value != 0) return DIRECT;
            if (!readVarInt(end - pos - 4)) return failure; // 协议版本可为负数
            if (!readVarInt(end - pos - 3)) return failure;
            if (value < 0 || value > MAX_HOST * 3) return DIRECT;
            int hostLength = value;
            int state = pos + hostLength + 2;
            if (end - state < 1 || end - state > 5) return DIRECT;
            if (length < state) return MORE;
            try {
                ByteBuffer host = ByteBuffer.wrap(bytes, pos, hostLength);
                if (StandardCharsets.UTF_8.newDecoder().decode(host).length() > MAX_HOST) return DIRECT;
            } catch (CharacterCodingException malformed) {
                return DIRECT;
            }
            pos = state;
            if (!readVarInt(end - pos)) return failure;
            return value == 1 && pos == end ? STATUS : DIRECT;
        }

        /** 只在仍可补齐字段时等待。第五字节最多提供四位有效数据。 */
        private boolean readVarInt(int remaining) {
            value = 0;
            for (int i = 0; i < Math.min(5, remaining); i++) {
                if (pos == length) {
                    failure = MORE;
                    return false;
                }
                int b = bytes[pos++] & 255;
                if (i == 4 && b > 15) return false;
                value |= (b & 127) << (i * 7);
                if (b < 128) return true;
            }
            return false;
        }
    }
}
