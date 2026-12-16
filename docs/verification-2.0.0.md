# 2.0.0 发布前验证：首包耗时、属性和反例

## 测量范围

基线 A 是优化前的本地通用版 2.0.0（主包 SHA-256 `05275931E6B79390FA684419ACEBBD086F415A5BE6E68652771C1B772AD8779B`），不是 GitHub 的 1.0.0。B 为上轮 88 项测试版，C 为本轮 92 项测试版。三组使用各自未重定位的生产类和相同测试类及依赖。Windows、Zulu 17.0.19、Netty 4.1.79.Final；每轮每版单独启动 JVM，按 ABC、BCA、CAB 轮换。分别取三轮 P50 和 P95 的中位数，倍数为 A 除以 C。

计时起于将首片交给 Netty 管线，止于测试宿主的 `channelRead0` 收到游戏数据。每样本新建 `EmbeddedChannel`，另校验交付次数、客户端地址和数据内容。建连、挂载、读盘、网络等待、下游处理及交付后的清理不计时。单包和分片各预热 20,000 次，实测 20,000 次；GeoIP 各 1,500 次。使用同一 28 字节 PROXY v2 头和 8 字节游戏数据，分片点为 13。GeoIP 使用自制单节点库，记录和元数据之间填充 1 MiB，固定查询地址；不是实际国家库的延迟预测。

| 场景 | 旧 P50 → 新 P50（μs） | 倍数 | 旧 P95 → 新 P95（μs） | 倍数 |
| --- | ---: | ---: | ---: | ---: |
| 默认单包 | 19.7 → 1.3 | 15.15× | 39.7 → 3.5 | 11.34× |
| 两片 | 38.1 → 1.2 | 31.75× | 74.3 → 2.9 | 25.62× |
| 单包 + 合成 GeoIP | 731.3 → 2.7 | 270.85× | 1,624.9 → 7.8 | 208.32× |

相对上轮 B，本轮 C 的单包 P50 持平，分片 P50 从 1.1 升至 1.2 μs，GeoIP P50 从 2.9 降至 2.7 μs。P95 分别从 3.8、4.1、10.0 降到 3.5、2.9、7.8 μs。样本仅三轮，不能断言 0.1 μs 差异具有统计显著性。另对 8,200 字节负载的短头场景计数，前缀读取由最多 4,096 降至 128 字节；这不是耗时倍数。

原始记录，单位 ns，每格为 P50/P95：

| 轮次 | 单包 | 两片 | GeoIP |
| --- | ---: | ---: | ---: |
| A1 | 19500/39700 | 37400/73000 | 690700/1534300 |
| B1 | 1500/4600 | 2000/4400 | 2400/6800 |
| C1 | 1400/3800 | 1900/4800 | 2500/6000 |
| B2 | 1200/2500 | 900/4100 | 2900/10000 |
| C2 | 1200/3200 | 1000/2100 | 2900/7800 |
| A2 | 19700/39400 | 38100/75300 | 731300/1624900 |
| C3 | 1300/3500 | 1200/2900 | 2700/8400 |
| A3 | 23500/45700 | 38100/74300 | 939500/2129200 |
| B3 | 1300/3800 | 1100/3000 | 3100/10700 |

场景顺序固定，后面的场景可能受 JIT 进一步预热影响。只比较同一行场景的新旧结果，不能据此说分片比单包更快，也不能推断整服登录提升 100 倍。

复跑当前版本（PowerShell，通用版根目录，先运行 `mvn -o test`）：

```powershell
$report = [xml](Get-Content -Raw .\target\surefire-reports\TEST-dev.proxyidentity.RuntimeServiceTest.xml)
$cp = ($report.testsuite.properties.property | Where-Object name -eq 'java.class.path').value
java -Xms512m -Xmx512m -XX:ActiveProcessorCount=4 -XX:+UseG1GC '-Dfile.encoding=UTF-8' -cp $cp dev.proxyidentity.config.ConnectionBenchmark
```

复跑旧版需将对应旧 `target/classes` 的绝对路径和分号放在 `$cp` 最前面。不能混用已重定位的发布 JAR。统计 `src/main/java/**/*.java`，跳过空行和去除行首空白后以 `//`、`/*` 或 `*` 开头的行。A/B/C 的生产 Java 为 1,730 / 1,628 / 1,597（累计 −133，−7.69%，距 865 行还差 732），测试与基准为 1,089 / 1,479 / 1,573。Java 总量由 2,819 增至 3,170。移除了代理转发层，未删平台、校验、旧配置支持或测试。

## 修复与可复跑的属性

范围限通用版开发日志、既有回归记录及本次复现。`mvn -o test` 执行全部属性，使用 JUnit 有限域枚举或固定种子 200，无额外依赖。下面列的是方法名，不是对全部历史和所有宿主版本的完备性声明。

| 缺陷或行为 | 属性与域 |
| --- | --- |
| Velocity 缓存初始地址 | `velocitySeesSourceBeforePayloadAtEveryHeaderSplit`：224 组样本，0–27 切分点，地址、端口、负载变化；激活时缓存和通道一致，内容不变，尾缓冲释放。另有完整头单独到达的套接字回归。 |
| PaperSpigot 旧命名空间、延迟绑定 | `activeListenersAreUniqueAcrossBothNettyNamespaces`：直接对象和 Future 的 16 个子集 × 4 次活动切换，按身份只返回一次。 |
| 子通道注册前调度、重复注册 | `watchAndRegistrationAreIdempotentAcrossEventOrders`：32 种初始状态和事件序列，未注册零次，注册后每次挂载一次。 |
| 实际挂载、移除后重接 | `listenerAlwaysReattachesOnceAfterRemoval`：10 轮重复扫描、移除和重新接入，每轮一次挂载日志。 |
| 同步移除、失败后重试和迟到回调 | `synchronousRemovalOrFailedAttachmentNeverBlocksRetry` 枚举 16 组四事件序列，`lateRemovalCannotForgetReplacementAndClosedScanDoesNothing` 连续替换 16 次并验证关闭后不再扫描。 |
| 大负载和跨 128 字节探测边界 | `largePayloadDoesNotFillTheWholePrefixBuffer` 覆盖 28 个切分点；`longPreamblesPreservePayloadAcrossProbeBoundary` 检查 127、128、129、255、4096 字节头的多种切分与尾字节交付。 |
| 关闭时持锁移除旧 Netty 处理器 | `closeDetachesEachChannelOnceOutsideRuntimeLock`：16 个通道，注册状态与重复挂载次数变化，关闭两次，每个回调一次且当前线程不持运行时锁。 |
| 省略旧 GeoIP 自动下载选项导致误开启 | `migrationPreservesExplicitConsentAcrossLegacyVersions`：4 种版本格式 × 9 种显式或缺省取值，校验授权与第二次加载的文件不变性。 |
| 本轮分片和读取边界 | `disablingDuringAssemblyPreservesAllPendingBytes`、`acceptedPacketTransfersOriginalBufferWithoutCopy`、`unwrittenCapacityIsNeverParsed`：检查中途禁用、转移所有权和有效前缀。 |
| 本轮快照和周期更新 | `retainedPolicyKeepsItsOriginalDatabase`、`emptyCountrySetNeverInvokesLookup`、`enablingCountryRulesStartsUpdatesWithUnchangedUrlAndExistingDatabase`、`onePeriodicTaskPerConfigAndNoStalePublication`：切换数据库、启停与 24/168/1 小时间隔；用可控调度器触发，不等待真实小时。 |
| 代理配置嵌套差异 | `nestedAndDirectFlagsAreBothConsidered`：顶层和 `advanced()` 中的布尔值四种组合。 |

## 形式化边界与推导

在独立 Python 环境中安装 `z3-solver==4.15.4.0`，从通用版根目录运行 `python -B scripts/prove_invariants.py`。脚本先检查前提可满足，再求解命题的否定。本轮 16 项返回 `unsat`（模型内没有反例），3 项针对旧版的命题按预期返回 `sat`（丢前缀、挂载记录滞留、快照漂移）。`unknown`、超时或非预期结果均报错退出。Z3 不进入插件或 Maven 依赖。模型是手写的，不验证模型与 Java 的自动等价性，也不覆盖实际线程的所有交错。

以下是针对指定模型的数学论证，并非整个 Java 程序或 JVM 的机器验证。前提包括：同一通道按序回调、宿主正常履行引用计数和反射 API 契约，除显式讨论外不考虑任务取消、外部改写文件、时钟异常或进程崩溃。

1. **前缀容量和字节守恒。** 设已保留 `b` 字节，当前可读 `n≥0`，`L=4096`，`a=min(b+n,L)`。当 `b<128` 时首次探测到 `min(a,128)`，否则直接到 `a`。若首次未读完且仍需数据，位置必为 128，第二次到 `a`。禁用时跳过探测。设本次实际探测终点为 `t`，则 `b≤t≤a`；每次扩容后 `min(L,max(t,2c))≥t`，未扩容时 `c≥t`。初态 `b=0`，只有 MORE 会更新 `b`，且 `t=L` 即结束等待。由归纳，等待缓冲不超过 L。首次完成合法头时 `b<h≤t`。当前片跳过 `h−b`，余长 `n−(h−b)=b+n−h`。无头且已缓存时先复制 `t` 个有效字节，再补 `b+n−t` 个字节，共 `b+n`。假定总长度可由 Java 数组表示。
2. **身份去重。** 对扫描中的有序序列取前 k 项，`seen` 包含遍历到的对象身份。第 k+1 项已出现则不重复加入，未出现则先记入再判断资格；按 k 归纳，每个活动监听器至多加入一次。只保证搜索边界内的结果，不保证发现未知布局。移除时从运行时表删除，下一次扫描可重新挂载。
3. **注册时序与关闭。** 在单次挂载、启用、未终止的区间中，定时器初值为空。添加时仅注册态尝试调度；注册事件也尝试调度，但非空立即返回。第一次调度成功后不再重建。关闭在锁内设 `closed` 并复制、清空映射；其后调用看见 `closed` 直接返回。原调用在同步块外遍历副本，所以同一身份最多发起一次移除；不保证宿主一定执行成功。
4. **国家查询与快照。** 记 IP 匹配为 I，国家集合为 C，查询结果为 q。放行条件为 `¬I ∧ (q∉C)`，未知国家按不命中处理。`C=∅ ⇒ ∀q,q∉C`，故可直接返回 `¬I`。每次加载将只读内存 Reader 捕获在当前策略中，一次 volatile 写发布策略；旧策略没有到可替换的 Reader 字段的引用。以相同地址查询旧策略不受后来替换数据库影响，前提是读取成功且 Reader 内容不被外部写入。
5. **GeoIP 发布世代。** 设任务创建时令牌为 g，当前令牌为 G，换配置和关闭使 G 递增。提交文件与 `g=G` 的判定在同一互斥区内，故一旦切换先取得锁，旧任务不得再替换数据库。前提是令牌不回绕、仅一个更新器写该路径。调度器使用固定延迟，不能保证网络下载成功或精确到点执行。
6. **CIDR。** 对长度 W 为 32 或 128 的同族地址，令前缀 `p=8k+r, 0≤r<8`。前 k 个字节相等且第 k 个字节的高 r 位相等，当且仅当前 p 位相等。r 为 0 时不读取第 k 个字节，故包含 `/0` 与全宽前缀。异族按长度不等提前返回。`everyPrefixMatchesExactlyUntilTheFirstDifferentBit` 对两个固定基址合计枚举 17,568 个单比特翻转，再检查原址。
7. **正式版本比较。** 去掉可选 v 后，每段属于 `[0,B)`，`B=10⁹`。以 `aB²+bB+c` 表示三元组。最高不同位权为 `B^k` 时，低位差的绝对值最多 `B^k−1`，不能抵消最高不同位，因此数值排序等价于按段比较。`numericOrderAgreesWithBaseOneBillionEncoding` 用 BigInteger 对照 1,000 组双向比较。非正式标签在比较前排除。

## 反例与尚未证明的范围

- 若管线添加过程中同步移除处理器，旧实现返回后仍写入挂载记录，测试中的 5 次应有挂载实际只发生 1 次。现改为先登记，挂载失败或回调移除只撤销对应实例。模型假设挂载失败时宿主不保留该实例。
- 旧实现收到 1 字节、重载为禁用、再收到 35 字节，宿主只收到 35 而非 36。现已保留待交付片段。单包旧实现还会释放原缓冲再复制，违反新的缓冲区复用目标，这不是原先的功能承诺。
- 旧策略拦截 NO，数据库由 NO 换为 JP 后，同一个旧策略的判定随之变化。另有空国家集合仍调用查询的反例。两者已修复。
- 旧 GeoIP 更新器接收 hours 却只启动一次线程；数据库已存在、URL 不变时从停用切到启用也没有下载。现按激活状态、地址和周期安排任务。这与 GitHub 正式版检查是两个独立任务。
- 旧公共配置探测在顶层 false、嵌套 true 时返回 false；现在任一启用即报告冲突。Velocity 停用后的同一次扫描不再调用已置空的运行时。
- 未穷举并发、反射宿主布局、所有外部故障和 JIT 行为。未重跑历史 12 组公网 FRP 登录矩阵。单包版分别在 PaperSpigot 1.7.10、Velocity 3.5.1 和 BungeeCord 构建 2118 上验证本机启动、重载、分片 PROXY v2 状态查询与停服。上方性能数据来自单包调整前的 92 项测试构建，不是重新测速结果。测试通过不能推出零回归。
