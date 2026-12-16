package dev.proxyidentity.config;
import com.maxmind.db.Reader;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.nodes.Tag;
import org.yaml.snakeyaml.representer.Representer;
import org.yaml.snakeyaml.resolver.Resolver;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/** 配置文件、不可变策略快照及 GeoIP 生命周期管理。 */
public final class Settings implements AutoCloseable {
    public interface Downloader { void download(java.net.URL url, Path file) throws Exception; }
    private static final String DEFAULTS = "# ProxyIdentity 配置\nconfig-version: 1\nenabled: true\ndebug: false\nrequire-header: true\naccept-v1: true\naccept-v2: true\nallow-status: true\ntimeout-millis: 3000\ntrusted-proxies: [127.0.0.1, '::1']\nblocked-ips: []\nblocked-countries: []\ngeoip-enabled: true\ngeoip-url: ''\ngeoip-update-hours: 24\ncheck-updates: true\nbstats-id: 0\n";
    private final Path directory;
    private final Path file;
    private final Path database;
    private final Logger logger;
    private final GeoIpUpdater updater;
    private volatile Policy policy;
    private boolean closed;

    public Settings(Path directory, Logger logger) throws IOException { this(directory, logger, null); }
    public Settings(Path directory, Logger logger, Downloader downloader) throws IOException {
        this.directory = directory;
        this.file = directory.resolve("config.yml");
        this.database = directory.resolve("GeoIP.mmdb");
        this.logger = logger;
        this.updater = new GeoIpUpdater(database, logger, downloader == null ? null : downloader::download);
        Files.createDirectories(directory);
        if (!Files.exists(file)) Files.write(file, DEFAULTS.getBytes(StandardCharsets.UTF_8));
        reload();
    }

    public Policy current() { return policy; }

    public synchronized void reload() throws IOException {
        if (closed) throw new IllegalStateException("配置已关闭");
        byte[] original = Files.readAllBytes(file);
        Map<String, Object> values = parse(original);
        Map<String, Object> upgraded = new LinkedHashMap<String, Object>(values);
        boolean legacy = LegacyConfig.convert(upgraded);
        completeDefaults(upgraded);
        Policy next;
        Path source = database;
        try {
            validateValues(upgraded);
            if (legacy && bool(upgraded, "geoip-enabled") && !Files.exists(database)) {
                Path previous = directory.resolve("GeoLite2-Country.mmdb");
                if (Files.isRegularFile(previous)) source = previous;
                else if (!list(upgraded, "blocked-countries").isEmpty() && string(upgraded, "geoip-url").isEmpty())
                    throw new IOException("旧版国家封禁已启用，请先把国家数据库复制到 GeoIP.mmdb");
            }
            // MEMORY 模式只保留堆数据，文件通道在构造时已关闭。旧快照读完前不能使其失效。
            Reader reader = Files.exists(source) ? GeoIpUpdater.open(source) : null;
            next = buildPolicy(upgraded, reader);
        } catch (Exception ex) {
            throw asIOException("配置校验失败", ex);
        }
        List<String> required = Arrays.asList("config-version", "timeout-millis", "check-updates");
        if (legacy || !values.keySet().containsAll(required)) {
            Path backup = file.resolveSibling("config.yml.bak");
            if (legacy && Files.exists(backup)) backup = Files.createTempFile(directory, "config-legacy-", ".bak");
            if (legacy || !Files.exists(backup)) Files.write(backup, original);
            if (!source.equals(database)) Files.copy(source, database);
            String text = new String(original, StandardCharsets.UTF_8);
            if (legacy) text = yaml(new LoaderOptions()).dump(upgraded);
            else {
                if (!text.endsWith("\n") && !text.endsWith("\r")) text += '\n';
                for (String key : required) if (!values.containsKey(key)) text += key + ": " + upgraded.get(key) + '\n';
            }
            Path temp = file.resolveSibling("config.yml.tmp");
            Files.write(temp, text.getBytes(StandardCharsets.UTF_8));
            move(temp, file);
            if (legacy) logger.info("旧版配置已迁移，原文件保存在 " + backup.getFileName());
        }
        policy = next;
        String url = next.blockedCountries.isEmpty() ? "" : string(upgraded, "geoip-url");
        updater.update(url, integer(upgraded, "geoip-update-hours"), this::reloadDatabase);
    }

    private synchronized void reloadDatabase() {
        if (closed) return;
        try { reload(); }
        catch (IOException ex) { logger.log(Level.WARNING, "GeoIP 数据库重载失败", ex); }
    }

    private static Map<String, Object> parse(byte[] source) throws IOException {
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        Object loaded;
        try { loaded = yaml(options).load(new String(source, StandardCharsets.UTF_8)); }
        catch (RuntimeException ex) { throw asIOException("YAML 配置格式无效", ex); }
        if (!(loaded instanceof Map)) throw new IOException("配置必须是 YAML 键值表");
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        for (Map.Entry<?, ?> entry : ((Map<?, ?>) loaded).entrySet()) {
            if (!(entry.getKey() instanceof String)) throw new IOException("配置键必须是文本");
            result.put((String) entry.getKey(), entry.getValue());
        }
        return result;
    }

    private static void completeDefaults(Map<String, Object> values) throws IOException {
        for (Map.Entry<String, Object> entry : parse(DEFAULTS.getBytes(StandardCharsets.UTF_8)).entrySet()) {
            if (!values.containsKey(entry.getKey())) values.put(entry.getKey(), entry.getValue());
        }
    }
    private static Yaml yaml(LoaderOptions options) {
        Resolver resolver = new Resolver() {
            { yamlImplicitResolvers.clear();
                addImplicitResolver(Tag.BOOL, Pattern.compile("^(?:true|True|TRUE|false|False|FALSE)$"), "tTfF");
                addImplicitResolver(Tag.INT, Resolver.INT, "-+0123456789");
                addImplicitResolver(Tag.NULL, Resolver.NULL, "~nN"); }
        };
        DumperOptions dump = new DumperOptions();
        return new Yaml(new SafeConstructor(options), new Representer(dump), dump, options, resolver);
    }

    private static void validateValues(Map<String, Object> map) throws Exception {
        if (integer(map, "config-version") != 1) throw new IllegalArgumentException("配置版本不受支持");
        if (integer(map, "timeout-millis") <= 0 || integer(map, "bstats-id") < 0 || integer(map, "geoip-update-hours") <= 0) throw new IllegalArgumentException("数值配置超出范围");
        if (!bool(map, "accept-v1") && !bool(map, "accept-v2")) throw new IllegalArgumentException("至少启用一种 PROXY 协议");
        String url = string(map, "geoip-url");
        if (!url.isEmpty()) {
            java.net.URL parsed = new java.net.URL(url);
            if (!"https".equalsIgnoreCase(parsed.getProtocol()) || parsed.getUserInfo() != null) throw new IllegalArgumentException("GeoIP 地址必须使用 HTTPS 且不包含凭据");
        }
        for (String code : list(map, "blocked-countries")) if (!code.matches("(?i)[a-z]{2}") || "ZZ".equalsIgnoreCase(code)) throw new IllegalArgumentException("国家代码必须为有效的两位字母");
    }

    private Policy buildPolicy(Map<String, Object> map, Reader reader) throws Exception {
        List<Cidr> trusts = new ArrayList<Cidr>(), blocks = new ArrayList<Cidr>();
        for (String value : list(map, "trusted-proxies")) trusts.add(Cidr.parse(value, true));
        for (String value : list(map, "blocked-ips")) blocks.add(Cidr.parse(value, false));
        List<String> countries = new ArrayList<String>();
        for (String value : list(map, "blocked-countries")) countries.add(value.toUpperCase(Locale.ROOT));
        if (!bool(map, "geoip-enabled")) countries.clear();
        return new Policy(bool(map,"enabled"), bool(map,"debug"), bool(map,"require-header"), bool(map,"accept-v1"), bool(map,"accept-v2"), bool(map,"allow-status"), integer(map,"timeout-millis"), integer(map,"bstats-id"), bool(map,"check-updates"), trusts, blocks, countries,
                reader == null || countries.isEmpty() ? null : address -> country(reader, address));
    }

    private static String country(Reader reader, InetAddress address) {
        try {
            Map<?, ?> record = reader.get(address, Map.class);
            if (record == null) return null;
            Object country = record.get("country");
            if (!(country instanceof Map)) country = record.get("registered_country");
            Object code = country instanceof Map ? ((Map<?, ?>) country).get("iso_code") : null;
            return code instanceof String ? (String) code : null;
        } catch (Exception ex) { return null; }
    }

    @Override public synchronized void close() { closed = true; updater.close(); }

    private static boolean bool(Map<String,Object> map, String key) { Object value=map.get(key); if (!(value instanceof Boolean)) throw new IllegalArgumentException(key+" 必须为布尔值"); return (Boolean)value; }
    private static int integer(Map<String,Object> map, String key) { Object value=map.get(key); if (!(value instanceof Number)) throw new IllegalArgumentException(key+" 必须为整数"); long number=((Number)value).longValue(); if (number<Integer.MIN_VALUE || number>Integer.MAX_VALUE || ((Number)value).doubleValue()!=number) throw new IllegalArgumentException(key+" 必须为整数"); return (int)number; }
    private static String string(Map<String,Object> map, String key) { Object value=map.get(key); if (!(value instanceof String)) throw new IllegalArgumentException(key+" 必须为文本"); return ((String)value).trim(); }
    private static List<String> list(Map<String,Object> map, String key) { Object value=map.get(key); if (!(value instanceof List)) throw new IllegalArgumentException(key+" 必须为列表"); List<String> result=new ArrayList<String>(); for(Object item:(List<?>)value) { if (!(item instanceof String) || ((String)item).trim().isEmpty()) throw new IllegalArgumentException(key+" 包含无效项目"); result.add(((String)item).trim()); } return result; }
    private static IOException asIOException(String message, Exception ex) { return ex instanceof IOException ? (IOException)ex : new IOException(message + "：" + ex.getMessage(), ex); }
    static void move(Path source, Path target) throws IOException {
        try { Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
        catch (AtomicMoveNotSupportedException ex) { Files.move(source, target, StandardCopyOption.REPLACE_EXISTING); }
    }
}
