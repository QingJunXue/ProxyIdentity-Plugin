package dev.proxyidentity.config;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;

/** IPv4 或 IPv6 地址范围，支持按位数比较的 CIDR 匹配。 */
class Cidr {
    private final byte[] network;
    private final int prefix;

    private Cidr(byte[] network, int prefix) {
        this.network = network.clone();
        this.prefix = prefix;
    }

    static Cidr parse(String value, boolean resolveDomain) throws Exception {
        if (value == null || value.trim().isEmpty()) throw new IllegalArgumentException("IP 范围不能为空");
        String text = value.trim();
        int slash = text.indexOf('/');
        String host = slash < 0 ? text : text.substring(0, slash);
        if (host.isEmpty() || (slash >= 0 && text.indexOf('/', slash + 1) >= 0)) throw new IllegalArgumentException("IP 范围格式无效: " + value);
        byte[] address;
        if (host.indexOf(':') >= 0) {
            address = InetAddress.getByName(host).getAddress();
            if (address.length != 16) throw new IllegalArgumentException("IPv6 地址无效: " + value);
        } else if (isIpv4(host)) {
            address = parseIpv4(host);
        } else if (resolveDomain && slash < 0 && !host.matches("[0-9.]+") && host.matches("(?i)[a-z0-9](?:[a-z0-9.-]*[a-z0-9])?")) {
            InetAddress[] resolved = InetAddress.getAllByName(host);
            if (resolved.length == 0) throw new UnknownHostException(host);
            return new MultiAddressCidr(resolved);
        } else {
            throw new IllegalArgumentException("IP 地址无效: " + value);
        }
        int bits = address.length * 8;
        int mask = bits;
        if (slash >= 0) {
            String part = text.substring(slash + 1);
            if (!part.matches("[0-9]+")) throw new IllegalArgumentException("CIDR 前缀无效: " + value);
            try { mask = Integer.parseInt(part); }
            catch (NumberFormatException ex) { throw new IllegalArgumentException("CIDR 前缀过大: " + value, ex); }
            if (mask < 0 || mask > bits) throw new IllegalArgumentException("CIDR 前缀超出范围: " + value);
        }
        return new Cidr(address, mask);
    }

    boolean contains(InetAddress address) {
        byte[] candidate = address.getAddress();
        if (candidate.length != network.length) return false;
        int full = prefix / 8;
        for (int i = 0; i < full; i++) if (network[i] != candidate[i]) return false;
        int remaining = prefix % 8;
        if (remaining == 0) return true;
        int mask = 0xff << (8 - remaining);
        return (network[full] & mask) == (candidate[full] & mask);
    }

    private static boolean isIpv4(String host) {
        return host.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}");
    }

    private static byte[] parseIpv4(String host) {
        String[] octets = host.split("\\.");
        byte[] result = new byte[4];
        for (int i = 0; i < octets.length; i++) {
            int value = Integer.parseInt(octets[i]);
            if (value > 255) throw new IllegalArgumentException("IPv4 地址无效: " + host);
            result[i] = (byte) value;
        }
        return result;
    }

    private static final class MultiAddressCidr extends Cidr {
        private final InetAddress[] addresses;
        MultiAddressCidr(InetAddress[] addresses) {
            super(new byte[4], 0);
            this.addresses = addresses.clone();
        }
        @Override boolean contains(InetAddress address) {
            for (InetAddress resolved : addresses) if (Arrays.equals(resolved.getAddress(), address.getAddress())) return true;
            return false;
        }
    }
}
