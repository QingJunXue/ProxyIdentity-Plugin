<p align="center">
  <img src="docs/brand/twilight-violet-cover.png" alt="ProxyIdentity · 紫晶传送门与暮色山林" width="100%">
</p>

<p align="center"><strong>让 Minecraft 服务端看到玩家的真实 IP，而不是代理的地址。</strong></p>

<p align="center">
  <a href="https://github.com/QingJunXue/ProxyIdentity-Plugin/releases"><img alt="GitHub 最新正式版" src="https://img.shields.io/github/v/release/QingJunXue/ProxyIdentity-Plugin?label=Release&amp;color=2563eb"></a>
  <a href="https://github.com/QingJunXue/ProxyIdentity-Plugin/releases"><img alt="GitHub 累计下载量" src="https://img.shields.io/github/downloads/QingJunXue/ProxyIdentity-Plugin/total?label=Downloads&amp;color=0d9488"></a>
  <img alt="PROXY protocol v1 和 v2" src="https://img.shields.io/badge/PROXY_protocol-v1_%2F_v2-475569">
  <a href="LICENSE"><img alt="GNU LGPL v3" src="https://img.shields.io/badge/License-LGPL_v3-64748b"></a>
</p>

<p align="center">
  <a href="https://github.com/QingJunXue/ProxyIdentity-Plugin/releases"><strong>下载插件</strong></a> ·
  <a href="#快速开始">快速开始</a> ·
  <a href="#配置示例">配置示例</a> ·
  <a href="#升级指南">从 1.x 升级</a> ·
  <a href="#常见问题">常见问题</a> ·
  <a href="docs/brand/twilight-violet-logo.png">Logo 原图</a> ·
  <a href="https://github.com/QingJunXue/ProxyIdentity-Plugin/issues">反馈问题</a>
</p>

当玩家通过 FRP、HAProxy 等 TCP 代理进服时，服务器通常只看到代理的 IP。ProxyIdentity 读取上游发送的 **PROXY protocol v1/v2**，校验代理来源，在玩家连接交给服务端前还原客户端 IP 和端口。

同一个 JAR 可用于 **Bukkit、Spigot、Paper、BungeeCord 和 Velocity**。你可以按真实 IP、CIDR 网段或国家与地区限制访问，也可以保留 Minecraft 服务器列表的状态查询。

> 本页对应 **2.0.0**。已发布的版本和附件以 [GitHub Releases](https://github.com/QingJunXue/ProxyIdentity-Plugin/releases) 为准。若使用 1.x，请先看[升级指南](#升级指南)。

## 快速开始

### 1. 确认装在哪一层

把插件装在**直接接收 PROXY 头的 Minecraft 入口**。下面两种架构只需选一种：

```text
单服    玩家 → FRP / HAProxy → Paper、Spigot 或 Bukkit（安装插件）
群组服  玩家 → FRP / HAProxy → Velocity 或 BungeeCord（安装插件）→ 后端服
```

> [!IMPORTANT]
> 上游必须发送 PROXY 头。普通 TCP 转发不会携带原始地址，插件无法凭空还原。若入口已经启用宿主原生 PROXY 解析，请先关闭它，避免同一份头被解析两次。群组服从代理到后端的玩家信息转发仍由代理和后端配置负责。

### 2. 安装主插件

停服后，将 [ProxyIdentity-2.0.0.jar](https://github.com/QingJunXue/ProxyIdentity-Plugin/releases/download/2.0.0/ProxyIdentity-2.0.0.jar) 放入入口的 `plugins/` 目录并启动。**所有平台只需这一个 JAR**，更新检查已内置。首次启动后编辑对应的配置文件：

| 入口平台 | 配置文件 |
| --- | --- |
| Bukkit、Spigot、Paper | `plugins/ProxyIdentity/config.yml` |
| BungeeCord | `plugins/ProxyIdentity/config.yml` |
| Velocity | `plugins/proxyidentity/config.yml` |

插件使用 Java 8 目标字节码，运行服务器时仍须满足对应平台的 Java 版本要求。

### 3. 设置可信代理

`trusted-proxies` 填写的是**服务器实际看到的上一跳地址**，不是玩家 IP，也不一定是玩家连接的公网地址。

例如，`frpc` 与 Paper 在同一台机器上，且 `frpc` 连接的是 `127.0.0.1:25565`，则可直接使用默认配置。若 HAProxy 从另一台机器连接，改为那台机器的实际出口地址。

```yaml
# 示例：只信任从本机回环地址连接的代理
trusted-proxies:
  - 127.0.0.1
  - '::1'
```

仅信任自己控制的代理。不要为方便排错而信任所有网段。建议同时通过防火墙限制入口端口的来源。

### 4. 确认生效

1. 执行 `/proxyidentity reload`，确认控制台提示 `配置已重载`。
2. 检查启动日志中是否有 `已接入监听通道`，并核对监听端口。仅出现 `已启用` 不代表已经接入。
3. 请一位外网玩家通过代理进服，在入口的连接日志中核对来源地址。正常情况下应显示玩家的公网出口 IP，而不是代理 IP。

## 配置示例

下例适用于**上游只发送 PROXY v2**、入口只接受代理登录的服务器。将 `192.0.2.10` 替换为实际代理地址，再修改配置文件中的同名项。若还需要兼容 v1，请保留 `accept-v1: true`。

```yaml
require-header: true
accept-v1: false
accept-v2: true
allow-status: true
timeout-millis: 3000
trusted-proxies:
  - 192.0.2.10
```

| 配置项 | 默认值 | 作用 |
| --- | --- | --- |
| `require-header` | `true` | 登录必须携带 PROXY 头。关闭后也允许普通直连。 |
| `accept-v1` / `accept-v2` | 均为 `true` | 接受文本或二进制格式，至少保留一种。 |
| `allow-status` | `true` | 强制头部时，仍允许无头的 Minecraft 服务器列表查询。 |
| `timeout-millis` | `3000` | 等待连接前导数据的超时时间，单位为毫秒。 |
| `trusted-proxies` | `127.0.0.1`、`::1` | 支持 IPv4、IPv6、CIDR 和域名。域名在加载配置时解析，空列表不信任任何代理。 |

### 按玩家地址限制访问

`blocked-ips` 匹配还原后的玩家地址，和 `trusted-proxies` 的用途不同。以下地址均为文档示例：

```yaml
blocked-ips:
  - 198.51.100.42
  - 203.0.113.0/24
  - '2001:db8:1234::/48'
```

<details>
<summary><strong>可选：按国家或地区限制访问（GeoIP）</strong></summary>

将 MaxMind 格式的国家或城市数据库命名为 `GeoIP.mmdb`，放在 `config.yml` 同一目录。`blocked-countries` 使用 ISO 3166-1 两位字母代码，默认为空。下面以 `NO` 为例：

```yaml
geoip-enabled: true
blocked-countries: ['NO']
geoip-url: ''
geoip-update-hours: 24
```

`geoip-url` 留空时仅读取本地库。需要自动更新时，填写直接返回未压缩 MMDB 文件的 HTTPS 地址。启用国家过滤并配置地址后，插件会在后台下载并校验数据库，更新失败时保留已有数据库。

首次下载完成前或归属地未知时，只执行 IP 规则。将 `geoip-enabled` 设为 `false` 可停用国家过滤，已填写的国家代码会保留。

</details>

查看[带中文注释的完整配置](src/main/resources/config.yml)。

## 命令与权限

| 操作 | 权限节点 | 说明 |
| --- | --- | --- |
| `/proxyidentity reload` | `proxyidentity.reload` | 重载配置；校验失败时继续使用原策略。控制台执行时可省略 `/`。 |
| 登录时接收更新提醒 | `proxyidentity.update` | 发现更高正式版时，向有权限的管理员显示缓存的提醒。 |

Bukkit 系列默认将两项权限授予 OP。BungeeCord 和 Velocity 请在代理端授权。

默认开启 `check-updates`。插件在启动后及每隔 24 小时异步检查 GitHub 正式版，发现更新时提示控制台，**不会自动下载或替换插件**。设为 `false` 后重载即可关闭检查并清空提示。

## 升级指南

**从 1.x 升级**：1.x 主插件没有内置更新检查，需手动下载 2.0.0。停服、备份数据目录，移除旧 JAR 后再安装新版。若曾安装独立的 `ProxyIdentityNotifier`，请一并移除。

**已安装 2.0.0**：本次改为单包发布，版本号不变，不会触发同版本更新提醒。原主插件已有更新检查功能，可继续使用；如需换成当前构建，请停服后手动替换主 JAR。

<details>
<summary><strong>从 1.x 迁移配置和 GeoIP 数据库</strong></summary>

1. 停服并备份整个插件数据目录，再移除旧插件文件。
2. 早期 Velocity 版使用 `plugins/proxy-identity/`。请核对并将旧数据迁至 `plugins/proxyidentity/`，两个目录都存在时不要直接覆盖。
3. 如果旧版使用自定义 GeoIP 路径，先将数据库复制到插件目录并命名为 `GeoIP.mmdb`，同时把旧配置的 `geoip.database-path` 改为 `GeoIP.mmdb`。
4. 放入新版主插件并启动，核对监听地址、可信代理范围和过滤规则。早期配置可能信任整个内网网段。

**配置备份：** 通用版 1.0.0 的平铺配置可继续使用。旧版分组配置通过校验后会自动备份并转换，保留协议开关、握手超时、可信代理、IP 封禁、国家代码和 GeoIP 开关。若已有 `config.yml.bak`，额外备份使用 `config-legacy-*.bak`。

**数据库迁移：** 已启用 GeoIP 且没有 `GeoIP.mmdb` 时，插件会校验并复制同目录下的 `GeoLite2-Country.mmdb`，保留原文件。只有旧配置启用 GeoIP 并明确开启 `auto-update` 时才沿用旧下载地址。

`update-days` 换算为小时，省略时按 7 天处理。旧下载超时不迁移，新版连接超时为 10 秒，读取超时为 30 秒。

</details>

## 常见问题

**服务器列表能刷新，为什么进不去？**

默认允许无头状态查询，但登录仍要求 PROXY 头。先检查上游是否发送 v1 或 v2，再核对 `accept-v1`、`accept-v2` 和 `trusted-proxies`。列表可见并不代表登录链路配置正确。

**为什么日志里仍然是 `127.0.0.1` 或代理地址？**

先确认查看的是接收 PROXY 头的入口日志。若入口地址正确、仅后端显示代理 IP，请检查 Velocity 或 BungeeCord 到后端的玩家信息转发设置，不要在后端重复解析同一份头。

**启动时提示等待监听通道，需要重启吗？**

Bukkit 可能在插件启动后才绑定端口，插件会继续检查。待服务端启动完成后再找 `已接入监听通道`。若仍未出现，请在 [Issues](https://github.com/QingJunXue/ProxyIdentity-Plugin/issues) 附上平台构建号、Java 版本、代理拓扑和脱敏日志，不要上传密钥或完整代理配置。

## 兼容性与验证

2.0.0 在 Windows 本机的 **PaperSpigot 1.7.10、BungeeCord 构建 2118、Velocity 3.5.1** 上通过了启动、监听接入、重载、停服和分片 PROXY v2 状态查询。

[查看性能对照、属性测试和验证边界](docs/verification-2.0.0.md)

<details>
<summary>历史兼容性记录：1.0.0 定版前的 12 组公网 FRP PROXY v2 测试</summary>

以下构建通过了状态查询、离线登录、进入世界、来源 IP 与端口核对。**2.0.0 尚未重跑这组公网测试。**

| 平台 | 已验证的历史构建 |
| --- | --- |
| PaperSpigot | 1.7.10（构建 2025，Java 8）、1.8.8（构建 445，Java 8） |
| Paper | 1.12.2（构建 1620，Java 8）、1.16.5（构建 794，Java 11）、1.20.6（构建 151，Java 21）、1.21.4、26.4（协议 778） |
| Spigot、CraftBukkit | 各 1.21.4 |
| BungeeCord | 26.1-R0.1-SNAPSHOT（构建 2118） |
| Velocity | 3.5.1、4.4.0 |

Paper 26.4 使用支持协议 778 的客户端分支。未列出的版本、正版在线认证和 Linux 实服不在这组验证范围内。

</details>

## bStats

| 平台 · bStats ID | 上报实例 | 在线玩家 |
| --- | :---: | :---: |
| [Bukkit · 32098](https://bstats.org/plugin/bukkit/ProxyIdentity%20Bukkit/32098) | ![Bukkit 上报实例](https://img.shields.io/bstats/servers/32098?label=%E5%AE%9E%E4%BE%8B&color=2563eb) | ![Bukkit 在线玩家](https://img.shields.io/bstats/players/32098?label=%E5%9C%A8%E7%BA%BF&color=0d9488) |
| [BungeeCord · 32099](https://bstats.org/plugin/bungeecord/ProxyIdentity%20BungeeCord/32099) | ![BungeeCord 上报实例](https://img.shields.io/bstats/servers/32099?label=%E5%AE%9E%E4%BE%8B&color=2563eb) | ![BungeeCord 在线玩家](https://img.shields.io/bstats/players/32099?label=%E5%9C%A8%E7%BA%BF&color=0d9488) |
| [Velocity · 32100](https://bstats.org/plugin/velocity/ProxyIdentity%20Velocity/32100) | ![Velocity 上报实例](https://img.shields.io/bstats/servers/32100?label=%E5%AE%9E%E4%BE%8B&color=2563eb) | ![Velocity 在线玩家](https://img.shields.io/bstats/players/32100?label=%E5%9C%A8%E7%BA%BF&color=0d9488) |

徽章随 bStats 采样自动更新，包含已开启统计的历史版本。采样和图片缓存会带来延迟。点击平台名称可查看趋势；代理与后端可能重复上报，因此不跨平台合计。

**默认不参与统计。** 如需启用，将 `bstats-id` 设为对应平台编号，确保 bStats 全局设置允许上报，然后重启。设为 `0` 并重启即可关闭，不影响更新检查。

## 从源码构建

使用 **JDK 17** 和 Maven，在仓库根目录执行：

```shell
mvn clean package
```

仅需分发 `target/ProxyIdentity-2.0.0.jar`。运行时使用宿主提供的 Netty。SnakeYAML、MaxMind DB 和 bStats 会重定位后打入插件。

## 许可证

本项目采用 [GNU LGPL v3](LICENSE)。
