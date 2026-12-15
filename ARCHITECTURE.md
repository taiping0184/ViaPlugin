# ViaPlugin 架构（ARCHITECTURE）

## 当前运行时边界（修订 6）

来源筛选先按当前类的类型引用缩小候选。同一 R6 可由精确来源进一步缩小。不同适配器不得互相提供版本证据。若无证据则按全部候选解析，先检查来源一致性、描述符和继承路径，再检查目标存在性。已存在的同名目标不得掩盖候选分歧。改写时保留原始 JDK 查找指令，动态计算或多消费者的字符串不替换。

Agent 启动器以受信任的 Paperclip 哈希核对，未经验证的包装启动器停止转换并记录。映射在缓存命中前校验。缓存键包含包摘要、来源、转换器修订及原有插件、类和补丁摘要。类级失败保留原字节，无法保证已加载插件跨类事务。离线 remap 遇到不支持项不生成半成品。ViaDev 的唯一继承声明匹配和反射查找位置仅供诊断。流程、证据和回滚见 [第三阶段实测](docs/STAGE3.md)。

最后更新：2026-12-15。

## 1. 目标与边界

- 目标服务端：**Paper 26.1.2**（构建 74，`paper-26.1.2-74.jar`，SHA-256 `1d70b1dab9cf4a6de615209a536f3a45a2186240253c428213ce2188ab95e5f7`），Java 25。
- 当前转换来源：**Paper 1.21.11**（`reobf.tiny`，CraftBukkit `v1_21_R7`）与 **Paper 1.21.8**（`v1_21_R5`）的 Spigot 运行时映射。
- 不修改原始插件 JAR；不修改 Paper 源码；不关闭 JVM/Paper 安全检查；不依赖运行时 AI；无正式运行期联网要求。
- 不是恶意插件沙箱，不处理 Folia 多线程语义；不承诺 100% 兼容。
- EULA 仅授权项目隔离目录，测试 harness 只读检查。真实运行证据见 `docs/TESTING.md`。

## 2. 已核实的技术事实（来自真实 jar 与字节码，非推测）

1. Paper 26.1.2 运行服务端 jar（`versions/26.1.2/paper-26.1.2.jar`）使用 **Mojang 类名**（`net.minecraft.server.level.ServerPlayer`、`net.minecraft.nbt.CompoundTag`）与**无版本 CraftBukkit 包**（`org.bukkit.craftbukkit.CraftServer`、`org.bukkit.craftbukkit.entity.CraftPlayer`），不含插件 remapper，也不含 reobf 映射。
2. Paper 1.21.11 运行服务端内部同样是 Mojang 类名 + 无版本 CraftBukkit，但它的插件构建重混淆映射 `META-INF/mappings/reobf.tiny`（`tiny 2 0 mojang spigot`）会把插件引用变成 Spigot 名称：NMS 类保持 Mojang 包路径但改为 Spigot 类名（如 `net/minecraft/server/level/EntityPlayer`、`net/minecraft/nbt/NBTTagCompound`），CraftBukkit 类变成 `org/bukkit/craftbukkit/v1_21_R7/...`；方法/字段名也按 Spigot 名称改写（如 `ServerPlayer.getStats` → `K`）。1.21.8 使用 `v1_21_R5`。
3. 因此，1.21.8/1.21.11 时期由 paperweight `reobfJar` 构建的 NMS 插件在 26.1.2 上会因缺失类/方法链接失败；反向应用真实 `reobf.tiny`（spigot → mojang）即可恢复目标名称，但必须校验目标符号真实存在。
4. Paperclip 启动器使用 `new URLClassLoader(urls, Paperclip.class.getClassLoader().getParent())` 加载服务端，即 Paper 应用类加载器的父加载器是 **platform class loader**，不是 JVM system class loader。Java Agent 的类由 **system class loader** 从 agent JAR 加载。因此：
   - Paper 插件类加载器（`io.papermc.paper.plugin.entrypoint.classloader.PaperPluginClassLoader` / `PaperSimplePluginClassLoader`，继承 `URLClassLoader`，默认 parent-first）无法直接链接到 agent 的类。
   - Agent 与插件之间采用**反射桥**：插件用 `Class.forName("viaplugin.agent.AgentRuntime", true, ClassLoader.getSystemClassLoader())` 访问 agent 运行时，只交换 JSON 字符串与简单布尔结果。该拓扑已在 `agentTest` 的隔离 JVM 子进程中用真实 shaded JAR 与隔离类加载器验证（不含 Minecraft）。
5. Paper 26.1.2 插件类加载器只对插件 JAR 中的类调用 `findClass`；对 `viaplugin.*` 等父加载器可见类走 parent-first。然而由于 Paper 应用加载器看不到 system loader 上的 agent 类，实际插件类是否由插件加载器自行定义不影响 `AgentBridge` 的反射桥。
6. 真实 26.1.2 目标索引包含 12,729 个类、116,066 个方法、61,108 个字段（含 paper-api 与 32 个依赖库中的 269 个外部父类型）。
7. 映射漂移（导致 fail-closed）：1.21.11 映射中 93 个重命名类目标不存在于 26.1.2；5,733/48,886 方法项与 645/31,939 字段项指向不存在的目标成员。1.21.8 漂移更大。真实 `WorldEdit 7.4.2` 的 189 个类可转换、277 个类存在未支持引用（静态结果），说明覆盖仍需继续扩展。

## 3. 总体架构

```text
                     ┌──────────────────────────── JVM 启动 ───────────────────────────┐
                     │ java -javaagent:plugins/ViaPlugin.jar -jar paper-26.1.2.jar      │
                     └─────────────────────────────────────────────────────────────────┘
 premain
   ViaAgent ──► 读取 plugins/ViaPlugin/{config.yml,state.json,patches/*.json}
        │       安装 PluginClassTransformer（不 retransform，仅启动期）
        ▼
 Paper 启动 ──► plugins/ViaPlugin.jar 同时被当作 Paper 插件加载
        │
        ├─ 插件 A 类加载（PaperPluginClassLoader）
        │     └─ PluginClassTransformer
        │           ├─ 范围判断：类加载器名前缀 + 代码源 JAR 位于 plugins/ + 非 ViaPlugin/JDK
        │           ├─ 计算 key → AgentBytecodeCache 命中则直接返回缓存字节
        │           ├─ 匹配本地 ViaPatch 规则（PatchSupport，可选）
        │           ├─ MappingEngine.remapClass(byte[])
        │           │      ├─ UNCHANGED：不改写
        │           │      ├─ UNSUPPORTED：保留原字节并记录 issue（fail-closed）
        │           │      └─ TRANSFORMED：已验证符号和反射常量 → 缓存 → 返回新字节
        │           └─ 任何异常：吞掉并记录日志，返回 null（不破坏类加载）
        │
        └─ ViaPluginPlugin（Paper 插件）
              ├─ AgentBridge（system class loader 反射）读取 AgentRuntime 快照 / 清理缓存
              ├─ ViaCommand（/viaplugin ...，中英文，Tab 补全）
              └─ ViaScanner（静态分析，不加载插件类）
```

### 3.1 单 JAR 设计

`ViaPlugin.jar` 同时包含：

- `META-INF/MANIFEST.MF`：`Premain-Class`/`Agent-Class: viaplugin.agent.ViaAgent`、`Main-Class: viaplugin.cli.ViaCli`。
- `plugin.yml`：Paper 插件入口 `viaplugin.paper.ViaPluginPlugin`，`api-version: '26.1'`，命令与权限。
- 重定位后的运行时库：`viaplugin.lib.asm.*`（ASM 9.9.1）、`viaplugin.lib.gson.*`（Gson 2.13.2）、`viaplugin.lib.yaml.*`（SnakeYAML 2.2），避免与 Paper 自带库发生包冲突。
- 开发包包含映射数据（`mappings/*.bin.gz`、`metadata.json`，约 4.25 MB）。release 代码 JAR 单独加载外部数据。

预期安装：把 `ViaPlugin.jar` 放在 `plugins/` 并用 `-javaagent:plugins/ViaPlugin.jar` 启动。Agent 侧的 `ViaAgent`/`AgentRuntime` 由 system loader 加载；插件侧的 `ViaPluginPlugin` 由 Paper 的插件类加载器加载；两者通过反射桥通信。隔离 JVM 测试验证了该拓扑和 shaded JAR 可执行性。真实 Paper A/B/C 的 C 组已验证同 JAR 双入口。

### 3.2 转换范围与隔离

`PluginClassTransformer` 只处理同时满足以下条件的类：

- 类加载器类名为 `org.bukkit.plugin.java.PluginClassLoader` 或以 `io.papermc.paper.plugin.entrypoint.classloader.` 开头（测试通过 `-Dviaplugin.agent.testLoader=<类名>` 显式允许一个测试加载器，生产默认不启用）；
- 代码源 `ProtectionDomain` 的 JAR 位于配置的 `plugins/` 目录下（规范化路径 `startsWith`），不是 ViaPlugin 自身 JAR，文件名不以 `ViaPlugin-`/`ViaPlugin.jar` 形式命中自身；
- 类名不是 `module-info`/`package-info`，不以 `java/`、`javax/`、`jdk/`、`sun/`、`com/sun/`、`viaplugin/` 开头。

被插件加载器加载的插件自有类及其内嵌库类会被考虑，但只有包含可验证旧版引用的类才会被改写；其他类返回 `null`。每 JAR 只计算一次 SHA-256；插件禁用状态在启动时从 `state.json` 与 `config.yml` 合并。运行期 `enable`/`disable` 不改变已启动 Agent 的转换集合（与命令提示一致）。

### 3.3 转换引擎（ViaNMS / mapping）

`viaplugin.mapping.MappingEngine`：

- 输入一个类文件字节数组；使用 ASM `ClassReader` → `ClassRemapper`（自定义 `Remapper`）→ `ClassWriter`，覆盖类名、方法/字段引用、描述符、泛型签名、注解（类型与类值）、`invokedynamic` 引导方法与参数、内部类、帧等。
- **源映射集合选择**：若类中 CraftBukkit 引用带 `v1_21_R7` 选择 1.21.11 映射；带 `v1_21_R5` 选择 1.21.8；没有类内版本时 Agent 使用唯一的插件级 hint。无提示时直接 NMS 引用先尝试 1.21.11 再尝试 1.21.8，且仅接受目标真实存在的映射。解析出的 owner 与成员必须来自同一源版本集合。
- **目标存在性校验**：目标类/成员必须存在于 26.1.2 索引（含父类/接口链，JDK 类型通过运行中 Java 25 反射校验）。已存在于目标的类/成员不改名。旧类上的继承成员通过旧层级找到声明映射，再在目标层级校验。
- **描述符匹配**：映射表按 Spigot 化后的描述符构建键，支持重载方法/字段；构造器通过描述符映射；数组/基本类型/泛型正常工作。
- **Fail-closed**：任一引用无法解析或映射目标缺失，整类返回 `UNSUPPORTED` + 原始字节 + issues，不产出半转换类；不创建空方法/假返回值。
- **幂等**：对已转换字节再次 remap 返回 `UNCHANGED`。
- **数据**：`src/main/resources/mappings/` 由 `tools/mapping/GenerateMappings.java` 从真实缓存 jar 生成，确定性可重建；provenance 与输入 SHA-256 见 `metadata.json`、`docs/MAPPING_PROVENANCE.md`。

### 3.4 ViaReflection

- Agent 与离线 CLI 共用 MappingEngine。映射包中的 `ReflectionStringRewriter` 在 ClassRemapper 之前逐方法读取原始字节码，`ReflectionCall` 回溯查找参数。独立 API `viaplugin.agent.ReflectionStringRewriter` 保留仅处理字符串的入口。
- `vpm-2` 同时记录源和目标成员的 JVM 访问标志。按原始类、参数或完整签名、访问要求和映射代际校验。未知动态输入不自动改名，已识别但校验失败则整类回滚。缓存转换修订号为 4。
- [支持范围与实测](docs/REFLECTION.md) 列出 Class / Lookup 调用、版本冲突、静态测试边界和 TAB 的限制。

### 3.5 ViaScanner

- `ViaScanner.scan(Path)` 只读 ZIP 中央目录与 class 字节，不加载/执行插件代码、不写原 JAR。解析 `plugin.yml`/`paper-plugin.yml`（SnakeYAML SafeConstructor）、类版本、引用集合、反射/版本判断线索、内嵌 JAR（深度与总字节限制）。
- 安全限制：最大 JAR 大小、ZIP 条目数、声明/实际解压总大小、单类大小、压缩比（≥1024 字节的条目）、内嵌 JAR 深度/大小；拒绝绝对路径、`..`、反斜杠等路径；不落盘解压。畸形输入转为 finding，不崩溃。
- 分类：`CONFIRMED_INCOMPATIBLE / AUTO_TRANSFORMABLE / NEEDS_DEDICATED_PATCH / POTENTIAL_RISK / UNKNOWN / UNSAFE_UNFIXABLE`；状态 `NO_KNOWN_ISSUE_DETECTED` 声明为非证明。目标类索引可用时检查 API/NMS 缺失；无索引时降级为启发式 + `nms.unverified` 风险。
- 运行时在真实 Paper 中，插件启动时把当前服务端 JAR 路径只读写入 `viaplugin.scan.targetJar`，使扫描器可针对真实 26.1.2 服务器类校验。

### 3.6 ViaCache

两套互补实现：

- **AgentBytecodeCache**（实际被 `PluginClassTransformer` 使用，位于 `viaplugin.agent`）：`cache/v1/<hash前2位>/<keyHash>.{bin,meta.json}`。key 字段：原始插件 SHA-256、目标服务端版本 `26.1.2`、服务端 build（默认 `74`，可 `-Dviaplugin.serverBuild` 覆盖）、ViaPlugin 版本、规则库版本、补丁配置摘要（`config.yml`/`state.json`/`patches` 目录文件哈希）、类名、原始类字节 SHA-256。读取时校验元数据全字段、长度、转换后字节 SHA-256；损坏/不匹配条目删除；原子临时文件+移动；目录/文件大小上限（默认 256 MB）与最旧文件驱逐；`deleteByPluginSha` 只删校验元数据匹配的条目；缓存路径只由哈希组成并校验位于 cache 根内。
- **TransformCache**（公共 `viaplugin.cache` API，供管理/测试）：独立实现包含格式版本、内容哈希、过期清理、统计、原子写、最大条目/总字节限制；有 10 项测试。Agent 未直接使用它，因为 Agent 运行在 system class loader，需最小信任面。

### 3.7 ViaPatch

- `PatchManager.load(patchDir)` 加载本地 `*.json`；SafeConstructor 风格的严格 JSON 校验（Gson）、schema=1、字段格式、优先级、目标形式、重复 ID；冲突检测（同优先级重叠/矛盾目标）；`setEnabled` 原子持久化到 `patches/disabled.json`。不联网、不下载、不执行代码。
- 匹配维度：插件 name、version（精确或 `*`/`?` glob）、可选 SHA-256、目标服务端版本（精确/glob）、enabled、优先级（高优先级覆盖；相同优先级冲突报告）。规则：`kind: class|method|field`、`owner/name/desc/to/toOwner/toName/toDesc`。
- Agent 集成（`viaplugin.agent.PatchSupport`）：根据插件 `plugin.yml`/`paper-plugin.yml` 的 name/version 与 JAR SHA-256 匹配规则；在通用映射前应用类/方法/字段改名（同 owner 内），然后由通用引擎校验目标；`toDesc` 非空或显式改变成员 owner 的规则会使该插件的补丁整体跳过并记录原因（不强行修改）。补丁文件参与缓存摘要，修改后缓存自动失效。测试覆盖规则应用、结构性校验、跳过不安全规则。
- 扩展接口：第三方可提交本地补丁文件（见 `docs/PATCHES.md`）；无远程执行接口。

### 3.8 ViaManager（Paper 插件层）

- `ViaPluginPlugin`：`onEnable` 初始化消息、AgentBridge、扫描目标、命令；`onDisable` 明确不做热卸载。
- `AgentBridge`：仅通过 `ClassLoader.getSystemClassLoader()` 反射访问 `AgentRuntime`；不可用时所有命令给出明确提示，不假装 Agent 生效。
- `ViaCommand`：实现 `help/scan/list/info/diagnose/report/enable/disable/restore/cache` 与 Tab 补全；JSON 报告写到 `plugins/ViaPlugin/reports/`；状态变更写入 `state.json` 与 `config.yml`；不热卸载，不修改原始 JAR。
- `Messages`：从 JAR 内 `messages/zh_cn.yml` / `messages/en.yml` 读取；`config.yml` `language` 切换。

### 3.9 离线 CLI

`viaplugin.cli.ViaCli`（`Main-Class`）：

- `scan [--target-jar ...] <jar>...`：调用 `ViaScanner` 输出本地化前的中文/英文混合摘要（`ScanReport.summary()` 为英文），不加载插件。
- `remap-check <jar>`：内存重映射并输出计数/issues；有 UNSUPPORTED 时退出码 2。
- `remap <jar> <output.jar>`：生成转换副本。校验 ZIP 条目名、大小、总解压大小、类大小，流式复制非类资源；对类应用映射 + 反射字符串改写；若存在任何 UNSUPPORTED 引用则整体拒绝且不留下输出；先写临时文件再移动；拒绝覆盖原 JAR。这是实验性备用方案，**不处理嵌套 JAR 内的类**。

### 3.10 配置与状态

- `plugins/ViaPlugin/config.yml`：`language`、`agent.enabled`、`agent.cache`、`agent.cache-max-mb`、`agent.rewrite-reflective-class-names`、`agent.log-changes`、`plugins.disabled`。
- `plugins/ViaPlugin/state.json`：`schema=1`、`updatedAt`、`disabledPlugins`（小写 JAR 文件名）；命令写入，Agent 启动时读取。
- `plugins/ViaPlugin/patches/`：本地补丁；`plugins/ViaPlugin/cache/`：Agent 缓存；`plugins/ViaPlugin/reports/`：报告；`plugins/ViaPlugin/logs/agent.log`。

## 4. 安全模型

- **原始文件只读**：所有转换在内存进行或写入 ViaPlugin 数据目录；离线 CLI 只写显式指定的不同输出路径。
- **范围最小化**：仅 Paper 插件类加载器 + `plugins/` 下 JAR；不修改 JDK/Paper/其他库。
- **默认拒绝**：不可安全映射的引用 no-op + 报告；补丁不安全形态跳过；CLI 有未支持引用时不输出；无空实现/假返回值/吞异常来声称成功（Agent 对转换异常 fail-safe 保留原类并记录，属于错误隔离，不声称兼容）。
- **输入约束**：扫描器与 CLI 的 ZIP/大小/比例/路径限制；缓存路径哈希化并校验范围；补丁仅本地 JSON，无远程下载/执行；配置 YAML 使用 SafeConstructor + 大小/别名限制。
- **无线程/热卸载**：不启动额外线程池做运行期转换；不热卸载插件；不调用 `alert/confirm/prompt`。
- **不绕过授权**：不绕过插件付费/反盗版验证，不自动赋权。
- **不夸大隔离**：ViaPlugin 不能隔离恶意插件；测试第三方插件需受限环境。
- **隔离授权**：测试 harness 不写 `eula.txt`。bootstrap 缓存保持 `eula=false`。

## 5. 对多版本 / Paper 分支 / Folia 的扩展点

- 目标版本与 family 集中在 `ViaConstants`；`MappingEngine` 的资源是版本化压缩数据（`source-<version>.bin.gz`、`target-index.bin.gz`），新增目标服务端可扩展为按目标版本加载不同 target index 与规则集。
- `MappingEngine` 解析逻辑与具体版本数据分离；`tools/mapping` 可从真实映射 jar 重新生成。
- 分类（无版本 CraftBukkit/Spigot 名称）与 Paper 分支差异可扩展独立 `SourceMappings`；`ViaRegistry`/`ViaVersionCheck`/`ViaDependency` 的自动规则尚未实现，当前只保留扫描分类与文档化扩展点。
- Folia 多线程语义未实现；转换引擎基于类加载期单线程安全注册的 transformer，MappingEngine 每次调用独立 `RemapContext`，线程安全，但 Folia 区域线程行为差异不在本期范围。

## 6. 测试架构

- Level 1（`verifyBytecode`）：真实 fixture 类重映射与 `CheckClassAdapter`；映射引擎合成目标类加载执行（含 invokedynamic lambda）；离线 CLI 预转换/幂等/反射字符串/fail-closed。
- Level 2（`agentTest`）：JUnit 启动子 JVM，classpath 仅含极小的 harness JAR，`-javaagent:build/libs/ViaPlugin.jar` 提供 agent 与被重定位库；插件类由 `PluginClassLoader`（parent=模拟 Paper 目标和 platform）隔离加载；验证无 Agent 时旧类名链接失败、有 Agent 时重映射成功、反射类名重写、无关类不改写、并发加载、重复加载缓存命中、原 JAR 哈希不变、日志与快照计数。
- Level 3（`test`）：JUnit 单元测试 75 项覆盖映射、扫描、缓存、补丁、Agent 补丁应用、配置/状态、ViaDev 合成 jar 差异、外部映射目录等。MockBukkit 未采用/未验证：当前环境未核实其与 Paper 26.1.2/Java 25 的兼容性。
- Level 4（`integrationTest`）：`viaplugin.testing.PaperIntegrationMain` 准备隔离服务器目录（复用 `.cache` 中已 patch 的 Paper 26.1.2/1.21.11 文件），部署 fixture、`-javaagent`、执行控制台命令、断言 probe/链接日志、超时清理、写 summary JSON/MD；实测 A/B/C 全部 PASS。
- Level 5（`e2eTest`）：`E2eTestMain` 使用 mineflayer 4.39.1（协议 775）真实机器人连接隔离 Paper 26.1.2 + ViaPlugin；登录/聊天/命令/移动/方块放置与破坏/退出/重启持久化 15/15 PASS。VitaminMCP 仅用于依赖调研（其 npm 包提供 mineflayer），未使用其插件/MCP 本体。
- 真实第三方插件：`CompatibilityTestMain` 静态扫描/重映射/ASM 校验；另有 `ThirdPartyIntegrationMain`（`thirdPartyTest`）在 TA/TB/TC 真实服务端运行 10 个插件并执行 12 项功能探针，三组全 PASS，已知插件版本限制见 COMPATIBILITY。
- ViaDev：`viaplugin.viadev` 包实现真实版本签名索引、差异、插件常量池引用扫描、源码文本定位、证据建议、补丁预览与 JSON/Markdown/SARIF 输出；独立 CLI/MCP/Gradle 集成，合成 jar 单测 + 真实 26.1.2→26.3 运行。
- ViaMapping（2026-12-15 新增）：`viaplugin.viamapping` 包作为与运行时同工程的共享基础设施——`MappingGenerator`（vpm-3：目标索引 + 1.21.8/1.21.9/1.21.10/1.21.11 四源 + 冲突/provenance，确定性输出）、`MappingPack`（只读统一模型）、`MappingAnalyzer`（覆盖率/候选/证据/真实插件使用）、`PaperResources`（版本目录/缓存/离线优先/可恢复下载/隔离 bootstrap）、`ViaMappingVerifier`（6 层验证）、`ViaMappingCli`（9 命令，独立 `ViaMapping.jar`）、`InstallerManifest`（ViaInstaller 清单/校验接口）。运行时 `MappingData`/`MappingResolver`/`MappingEngine`/`PluginClassTransformer` 读取 vpm-3 并按 token/版本多源一致性解析，R6 别名冲突 fail-closed；`ViaDevEngine.resolvePaperInput` 共享版本缓存标签。详见 `docs/VIAMAPPING.md`。

## 7. 关键设计决策与备选方案

| 决策 | 理由 | 备选/后续 |
|---|---|---|
| 运行时 Java Agent + 单 JAR | 在类定义前转换，兼容 Paper 内部类加载，无需改 Paper 或原 JAR；同 JAR 可作 Paper 插件管理入口 | 若真实 Paper 下同 JAR 双入口有生命周期问题，拆分 Agent/Plugin 两个 JAR |
| 映射数据来自真实 `reobf.tiny` 反向 + 真实目标索引 | 与 Paper 1.21.11 自身插件重映射同源，避免猜测；目标不存在时 fail-closed | 研究无 GPL 约束的映射来源/官方 mappings 许可；扩展 26.2/26.3 与更早版本数据 |
| ASM 9.9.1（与 Paper 26.1.2 自带版本一致）+ 重定位 | 成熟、覆盖帧/签名/invokedynamic；重定位避免与 Paper 类路径冲突 | 若引入更复杂补丁 DSL 可评估 TinyRemapper，但当前保持轻量 |
| 缓存放在 Agent 侧独立实现 | Agent 运行在 system loader，不受 Paper 类加载影响；最小信任面 | 与公共 `TransformCache` 统一格式以便离线共享（后续） |
| 本地声明式补丁 + 默认拒绝不安全规则 | 不自动下载/执行远程代码；规则可审计 | 为 toDesc/跨 owner 规则实现专用安全应用器与目标校验 |
| 离线 CLI 备用 | 可在不启动服务端时预转换；用户可先静态审查 | 生成完整离线转换缓存并接入插件加载（当前为实验性） |
| 不实现版本伪造/注册表替换 | 避免用欺骗掩盖真实不兼容 | 基于真实语义映射与游戏行为测试后再接入 ViaRegistry |

## 8. 已知未完成/未验证

见 `TASKS.md`、`PROJECT_STATE.md`、`COMPATIBILITY.md`、`docs/TESTING.md`、`docs/VIAMAPPING.md`。真实 Paper 26.1.2 A/B/C（含 1.21.9/1.21.10 源 fixture）、十款第三方插件真实运行、mineflayer E2E、ViaDev 26.1.2→26.3、vpm-3 四源生成与确定性验证、合规 release 布局均已验证；仍未验证/未实现：Folia、目标 26.2+ 与 1.20.x 运行时兼容（26.2 资源抓取都未完成；P3 旧版本仅目录）、动态反射、继承成员改名、跨插件/注册表自动语义转换、元数据预校验、完整游戏内 GUI/计分板/协议翻译、完整离线二次启动预转换验证、ViaInstaller 实际安装器、GitHub Actions 实际运行、人工法律复核。映射数据 GPL-3.0 来源通过 `gradlew release` 与 Apache-2.0 代码分离（见 `docs/RELEASE.md`）。
