package dev.proxyidentity.config;

import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;

/** 识别原版 1.x 的分组配置，通用版 1.0.0 使用的平铺配置无需转换。 */
final class LegacyConfig {
    private LegacyConfig() { }

    static boolean convert(Map<String, Object> values) throws IOException {
        if (!values.containsKey("proxy-protocol") && !values.containsKey("security") && !values.containsKey("geoip")) return false;
        Object version = values.getOrDefault("config-version", 1);
        if (!Arrays.asList(1, 2, 3).contains(version)) throw new IOException("无法迁移该旧版配置版本");
        Map<?, ?> protocol = section(values, "proxy-protocol");
        Map<?, ?> security = section(values, "security");
        Map<?, ?> geo = values.containsKey("geoip") ? section(values, "geoip") : Collections.emptyMap();
        if (!security.containsKey("trusted-proxies")) throw new IOException("请先确认旧配置中的 security.trusted-proxies");
        for (String key : Arrays.asList("enabled", "require-header", "accept-v1", "accept-v2", "allow-status")) {
            if (protocol.containsKey(key)) put(values, key, flag(protocol.get(key)));
        }
        if (values.containsKey("debug")) values.put("debug", flag(values.get("debug")));
        if (protocol.containsKey("handshake-timeout-ms")) put(values, "timeout-millis", protocol.get("handshake-timeout-ms"));
        for (String key : Arrays.asList("trusted-proxies", "blocked-ips", "blocked-countries")) {
            Object list = security.get(key);
            put(values, key, list == null || "".equals(list) ? Collections.emptyList() : list);
        }
        boolean enabled = geo.containsKey("enabled") && flag(geo.get("enabled"));
        put(values, "geoip-enabled", enabled);
        if (enabled && geo.containsKey("auto-update") && flag(geo.get("auto-update"))) {
            put(values, "geoip-url", "https://raw.githubusercontent.com/QingJunXue/GeoLite.mmdb/download/GeoLite2-Country.mmdb");
        }
        if (!geo.isEmpty()) {
            Object days = geo.containsKey("update-days") ? geo.get("update-days") : 7;
            try { put(values, "geoip-update-hours", Math.multiplyExact(24, Integer.parseInt(days.toString()))); }
            catch (RuntimeException error) { throw new IOException("旧配置 geoip.update-days 无效", error); }
        }
        if (enabled && geo.containsKey("database-path") && !"GeoIP.mmdb".equals(geo.get("database-path"))
                && !"GeoLite2-Country.mmdb".equals(geo.get("database-path")))
            throw new IOException("请将自定义国家数据库复制到插件目录的 GeoIP.mmdb，并把 geoip.database-path 改为 GeoIP.mmdb");
        values.put("config-version", 1);
        return true;
    }

    private static Map<?, ?> section(Map<String, Object> values, String key) throws IOException {
        Object section = values.remove(key);
        if (!(section instanceof Map)) throw new IOException("缺少或无法识别旧配置分组 " + key);
        return (Map<?, ?>) section;
    }

    private static void put(Map<String, Object> values, String key, Object value) throws IOException {
        if (values.containsKey(key)) throw new IOException("新旧配置项冲突，请检查 " + key);
        values.put(key, value);
    }

    private static boolean flag(Object value) throws IOException {
        String text = String.valueOf(value).toLowerCase(java.util.Locale.ROOT);
        if (Arrays.asList("true", "yes", "on", "1").contains(text)) return true;
        if (Arrays.asList("false", "no", "off", "0").contains(text)) return false;
        throw new IOException("旧版配置包含无效的布尔值");
    }
}
