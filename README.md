# ViaPlugin

**Alpha 版本：`0.1.0-alpha.1`。这是一个实验性预发布版本，不推荐用于生产服务器。** 它只针对 **Paper 26.1.2 build 74 / Java 25**，不能承诺兼容所有旧版本插件；请先在隔离测试服验证并备份世界、插件和配置。本项目与 Mojang/Microsoft、PaperMC、Spigot/Bukkit 或 ViaVersion 团队无关联，也未获其背书。

ViaPlugin 是一个跨版本插件字节码兼容实验：在**不修改原始插件 JAR、不要求插件作者重新编译、不修改 Paper 源码**的前提下，在类加载前把旧版 Spigot/NMS 引用转换为 Paper 26.1.2 可用的 Mojang/非版本化 CraftBukkit 名称，并在无法验证时拒绝转换（fail-closed）。同时提供 ViaDev 版本差异/迁移分析助手和 ViaMapping 映射生成、诊断与验证工具。

> 英文说明见 [README.en.md](README.en.md)。版本变更见 [CHANGELOG.md](CHANGELOG.md)，发布阻塞事项见 [RELEASE_BLOCKERS.md](RELEASE_BLOCKERS.md)。

## 当前状态与范围

| 项目 | 状态 |
|---|---|
| 目标运行时 | Paper **26.1.2 build 74**（启动器 SHA-256 `1d70b1dab9cf4a6de615209a536f3a45a2186240253c428213ce2188ab95e5f7`），Java 25 |
| 支持的源映射 | 1.21.8、1.21.9、1.21.10、1.21.11 → 26.1.2（vpm-3 数据包，格式 3） |
| 映射生成/分析 | ViaMapping 可生成 vpm-3、分析覆盖率/缺失符号/冲突/候选、验证、诊断、26.2/26.3 目标差异分析；**仅 26.1.2 有经验证的运行时映射包** |
| 实际第三方插件“严格修复”数 | **0**：没有为第三方插件编写专用补丁或修复；部分插件因映射/既有兼容逻辑可启动并通过有限探针，不等于已修复其全部功能 |
| 真实 Paper 测试插件恢复 | A/B/C 对照通过：B 组（无 ViaPlugin）旧 NMS 测试插件按预期失败，C 组（加 ViaPlugin）恢复并输出 `=ok`；详见 [COMPATIBILITY.md](COMPATIBILITY.md) |
| 真实第三方插件专项 | **TAB 5.0.7 双客户端页眉专项仍失败**（TB/TC 未观察到页眉包，专项退出非零）；SkinsRestorer 15.11.1 / ViaVersion 5.7.2 的旧版本门禁仍在；详见 [docs/STAGE3.md](docs/STAGE3.md) |
| Alpha 发布状态 | 仅准备源码、构建产物与发行资料；**未推送 GitHub、未公开发布**；许可证、数据来源与名称/商标审查仍未完成，见 [RELEASE_BLOCKERS.md](RELEASE_BLOCKERS.md) |

## 发布产物

公开暂存目录包含：

- **代码 JAR（Apache-2.0，不含映射数据）**：`artifacts/ViaPlugin.jar`（运行时 Agent + 插件 + CLI）、`artifacts/ViaDev.jar`、`artifacts/ViaMapping.jar`
- **映射数据（GPL-3.0 来源，独立分发）**：`artifacts/mapping-data/` 与 `artifacts/ViaPlugin-mapping-data-0.1.0-alpha.1-gpl3.zip`，含 GPL-3.0 全文、来源、SHA-256 与生成工具说明；**不要把映射数据当作 Apache-2.0**
- **安装清单**：`artifacts/installer-manifest-26.1.2.json`（`via-installer-manifest/v1`，含 launcherSha256、目标构建、数据版本、源版本、资源/文件 SHA-256 与安装/回滚说明）
- **校验与源码**：`artifacts/SHA256SUMS.txt`、`artifacts/ViaPlugin-0.1.0-alpha.1-source.tar.gz`、`artifacts/ViaPlugin-0.1.0-alpha.1-source.zip`
- **文档**：`RELEASE_NOTES.md`、`RELEASE_BLOCKERS.md`、`RELEASE_CHECKLIST.md`，以及本仓库内的 README、CHANGELOG、CONTRIBUTING、SECURITY、THIRD_PARTY_NOTICES、LICENSE 与 `docs/`

开发构建 `build/libs/ViaPlugin-0.1.0-alpha.1.jar` 与 `build/libs/ViaPlugin.jar` 为方便本地测试**内嵌 vpm-3 数据**，不是公开分发用的代码包；公开分发请使用 `artifacts/` 中不含数据的 `ViaPlugin.jar` 与独立 `mapping-data/`。

## 安装（Alpha，仅隔离测试服）

先决条件：Paper 26.1.2 build 74 服务端（自行获取，不随本项目分发），Java 25。生产服务器请勿直接使用。

1. 停止服务端并备份 `plugins/`、映射目录和配置。
2. 校验下载文件：在暂存/解压目录执行 `(cd artifacts && sha256sum -c SHA256SUMS.txt)`（Windows 可在 `artifacts` 目录按 `SHA256SUMS.txt` 用 `Get-FileHash` 对照）。
3. 确认 Paper 启动器 SHA-256 与安装清单中 `launcherSha256`（`1d70b1dab9cf4a6de615209a536f3a45a2186240253c428213ce2188ab95e5f7`）一致；不一致不要安装。
4. 将 `ViaPlugin.jar` 放入服务端 `plugins/`。
5. 解压 `mapping-data/` 到 `plugins/ViaPlugin/mappings/`（该目录直接包含 `metadata.json`、`target-index.bin.gz`、`conflicts.json`、`source-1.21.8.bin.gz`、`source-1.21.9.bin.gz`、`source-1.21.10.bin.gz`、`source-1.21.11.bin.gz`，以及 `LICENSE-GPL-3.0.txt`）。也可用 `-Dviaplugin.mappingsDir=<绝对路径>` 或环境变量 `VIAPLUGIN_MAPPINGS_DIR`。
6. 校验映射包与清单（可选但推荐）：
   `java -jar ViaMapping.jar manifest --pack plugins/ViaPlugin/mappings --validate installer-manifest-26.1.2.json`
   必须退出 0 且 `valid: true`。
7. 启动时在 `-jar` 前加 Agent：
   ```bash
   java -Xms2G -Xmx4G -Dviaplugin.mappingsDir=plugins/ViaPlugin/mappings \
     -javaagent:plugins/ViaPlugin.jar -jar paper-26.1.2.jar nogui
   ```
   省略 `-javaagent:` 时插件仍加载，但不会发生任何类转换，日志和 `/viaplugin` 会提示 Agent 未加载。
8. 控制台/游戏内使用 `/viaplugin help`（别名 `/vp`）。在 `plugins/ViaPlugin/reports/` 查看报告；检查日志中的映射/清单 SHA-256 与实际一致。
9. 回滚：停服，恢复旧代码、旧映射目录与清单，整组切回并重启。清单校验失败或启动失败时不要继续使用新组合。当前没有自动安装器或远程更新通道。

**vpm-3 兼容提示**：本版读取 vpm-3（格式 3），并保留 legacy vpm-2（格式 2）读取兼容；旧包只有 1.21.8/1.21.11 两个源。不要仅凭 ZIP 文件名判断数据版本，检查 `metadata.json` 的 `dataVersion`/`formatVersion`。受信任数据包摘要由运行时代码固定校验，更换包不能只改 `metadata.json`。

## 使用命令

服务端管理命令（详见 [docs/COMMANDS.md](docs/COMMANDS.md)）：

```text
/viaplugin help
/viaplugin scan [plugin]
/viaplugin list
/viaplugin info <plugin>
/viaplugin diagnose <plugin>
/viaplugin report
/viaplugin enable|disable|restore <plugin>   # 写入状态/缓存；安全重启后生效，不热重载
/viaplugin cache [clear]
```

离线 CLI（`ViaPlugin.jar`，详见 [docs/COMMANDS.md](docs/COMMANDS.md)）：

```bash
java -jar ViaPlugin.jar remap-check plugins/SomePlugin.jar
java -jar ViaPlugin.jar remap plugins/SomePlugin.jar remapped/SomePlugin.jar
```

ViaDev（版本差异/插件引用/源码定位，详见 [docs/COMMANDS.md](docs/COMMANDS.md)）：

```bash
java -jar ViaDev.jar --from 26.1.2 --to 26.3 --jar plugins/SomePlugin.jar --format all --output build/viadev
java -cp ViaDev.jar viaplugin.viadev.ViaDevMcpMain
```

ViaMapping（版本目录/资源/生成/分析/诊断/验证，详见 [docs/VIAMAPPING.md](docs/VIAMAPPING.md)）：

```bash
java -jar ViaMapping.jar versions --json --workspace .
java -jar ViaMapping.jar coverage --from 1.21.11 --to 26.1.2 --pack src/main/resources/mappings --json
java -jar ViaMapping.jar diagnose --plugin plugins/SomePlugin.jar --to 26.1.2
java -jar ViaMapping.jar verify --from 1.21.9 --to 26.1.2 --pack src/main/resources/mappings
java -jar ViaMapping.jar generate --from 1.21.8,1.21.9,1.21.10,1.21.11 --to 26.1.2 --offline --output build/viamapping/pack
java -jar ViaMapping.jar diff --from 26.1.2 --to 26.3 --offline
java -jar ViaMapping.jar manifest --pack mapping-data --validate installer-manifest-26.1.2.json
```

`ViaMapping fetch --version <v>` 需要网络下载官方 Paper 资源（已缓存则不重下）；`generate --offline` 只使用本地缓存。`verify` 的层 4/6 只有在匹配当前构建的证据存在时才可能为 PASS，否则如实输出 `SKIPPED`；SKIPPED 不等于 PASS。

**来源绑定（Alpha 新特性）**：可通过 `-Dviaplugin.source.<原始插件小写SHA256>=1.21.9` 或 `-Dviaplugin.source.<SHA256>.<带包名的二进制类名>=1.21.10` 声明来源，类绑定覆盖 JAR 绑定。只对来源明确的样本设置；`api-version`、普通字符串或同包类不能单独选定 NMS 来源。详见 [docs/STAGE3.md](docs/STAGE3.md)。

## 工作原理（简述）

- **ViaAgent**：`premain` 安装 `ClassFileTransformer`，只处理 Paper 插件类加载器且代码源位于 `plugins/` 的 JAR；不触碰 JDK、Paper 或无关类库，不使用 retransform，不做运行期持续扫描。它**不是恶意插件沙箱**，拥有 JVM 高权限。
- **ViaNMS/映射引擎**：使用 Paper 真实 `reobf.tiny` 反向生成的 vpm-3 多源映射（1.21.8/1.21.9/1.21.10/1.21.11 到 26.1.2 目标索引）。1.21.9/1.21.10 共用 `v1_21_R6`，冲突成员 `EntityItemFrame.y()I` 在无证据时以 `AMBIGUOUS_MAPPING` 整类拒绝；来源映射不一致不会猜测。目标缺失/未知符号 `UNSUPPORTED`，原类保持并报告，不生成假实现或假返回值。
- **ViaReflection**：仅改写有静态证据的类名/成员名与部分 MethodHandles 常量；声明式查找不继承，公共反射按父类/接口检查，隐藏或多义项保守拒绝，不调整访问检查。详见 [docs/REFLECTION.md](docs/REFLECTION.md)。
- **ViaScanner/ViaPatch/ViaCache**：扫描 `plugin.yml`/`paper-plugin.yml`、字节码引用、反射与版本线索；仅应用本地声明式 JSON 补丁（拒绝不安全规则）；缓存键包含原始插件 SHA-256、目标版本/构建、规则库/转换修订、补丁摘要与类字节哈希，并校验受信任数据包/清单。
- **ViaMapping**：版本资源目录与缓存（离线优先、SHA-256、可恢复下载 + curl 回退、隔离 bootstrap 保持 `eula=false`）、统一映射模型、覆盖/缺失/候选分析、冲突检测、验证层与独立 CLI。
- **安全/信任边界**：清单与摘要只能发现版本错配或意外损坏，**没有独立数字签名**；有本地写权限者可伪造缓存/清单。首次安装应以官方 GitHub Release 发布页的 SHA-256 和代码审阅为准。

## 兼容性矩阵（Alpha 实测摘要）

| 范围 | 实际结果 | 说明 |
|---|---|---|
| A 组：Paper 1.21.11 旧基线 | 通过（测试插件） | 1.21.11 原生重映射基线；1.21.9/1.21.10 源插件未在旧服务端运行 |
| B 组：Paper 26.1.2，无 ViaPlugin | 旧 NMS/反射测试插件按预期失败 | 证明测试探针确实依赖映射转换；现代/纯 API 样本正常 |
| C 组：Paper 26.1.2 + ViaPlugin | **测试插件恢复通过** | `modern-baseline`、`legacy-1.21.8/9/10/11-nms`、`legacy-reflection`、`legacy-api` 探针 `=ok`；`incompatible-missing` 按预期被 UNSUPPORTED |
| 10 个真实第三方插件 | 部分可启动/有限功能探针通过；**严格修复数 0** | 先前 12 项功能检查通过；**TAB 双客户端页眉专项仍失败**；SkinsRestorer/ViaVersion 版本门禁、Skript/Vault 挂钩等限制仍在；完整游戏内功能（GUI/协议/皮肤网络/经济）未验证 |
| 静态映射覆盖（vpm-3，26.1.2） | 符号级覆盖约 84.8% | 1.21.11 重命名类缺失 93、方法缺失 5,733、字段缺失 645；1.21.8 为 538/6,648/1,264；1.21.9 为 509/6,345/1,119；1.21.10 为 507/6,317/1,119；**不是插件兼容率** |
| 冲突/候选 | 8,980 个冲突键（70 类/2,553 方法/6,357 字段）；候选 26,340（B 1,153/C 24,955/F 232）；不支持 4,878（E 4,235/F 643） | 冲突是源数据指向不同，不代表所有符号语义不同；候选仅离线诊断，**不入运行时包**，未逐条证明语义 |
| 第三方静态缺口 | 1,593 个独立位置/27 种符号（WorldEdit 1,584、SkinsRestorer 9、其余 8 款在此集合为 0） | 4,750 个跨版本投影；WorldEdit 缺口位于 reobf 适配器，不能断言旧分支永不执行；静态位置不等于调用失败 |
| 26.2 / 26.3 | 仅目标资源/差异分析（6,609 / 11,404 变更） | **没有运行时映射包，不支持作为运行时目标** |
| 反射/MethodHandles | 常量/部分继承查找 + VarHandle 有测试 | 动态名称、运行时生成名称、完整接口调度、TAB 页眉问题未解决 |
| 离线预转换 | `remap`/`remap-check` 测试通过 | 结果不替代真实服务端验证；跨类原子性未解决 |

更完整的状态定义和证据见 [COMPATIBILITY.md](COMPATIBILITY.md)、[docs/STAGE3.md](docs/STAGE3.md)、[docs/VIAMAPPING.md](docs/VIAMAPPING.md)。**测试插件恢复 ≠ 第三方插件修复；静态映射覆盖 ≠ 运行时兼容；字节码 PASS ≠ 功能等价。**

## 从源码构建与测试

要求：JDK 25（Gradle 配置 toolchain 25）、仓库自带 Gradle Wrapper 9.9.4；首次联网会解析 Maven 依赖（ASM 9.9.1、Gson 2.13.2、SnakeYAML 2.2、JUnit 5.14.5 等）。不需要 Paper 服务端即可完成默认构建/单元测试/发布包构建；真实 Paper 集成/E2E/第三方运行需要自行准备 Paper 资源和隔离测试环境，并且**必须由操作者自行接受 Minecraft EULA**。

```bash
# Linux / macOS
./gradlew --no-daemon --console=plain clean build test
./gradlew --no-daemon --console=plain verifyBytecode agentTest benchmark
./gradlew --no-daemon --console=plain release
# Windows
gradlew.bat --no-daemon --console=plain clean build test
gradlew.bat --no-daemon --console=plain verifyBytecode agentTest benchmark
gradlew.bat --no-daemon --console=plain release
```

- `build` 产出 `build/libs/ViaPlugin-0.1.0-alpha.1.jar`、`ViaPlugin.jar`、`ViaDev.jar`、`ViaMapping.jar`；`release` 产出 `build/release/`（代码 JAR 不含 `mappings/**`，独立 `mapping-data/`、GPL-3.0 数据 ZIP、安装清单、`SHA256SUMS.txt`、许可证与文档）。
- 离线缓存构建（可选）：设置 `GRADLE_USER_HOME` 指向已缓存目录并使用 `--offline`。脚本 `scripts/check-offline.ps1|sh`、`build-offline.ps1|sh`、`test-offline.ps1|sh` 提供包装；Windows PowerShell 可用 `powershell -NoProfile -ExecutionPolicy Bypass -File scripts/<name>.ps1`。
- 真实服务端测试（仅隔离环境、预先由操作者配置 `eula.txt`）：`gradlew integrationTest -PviaGroup=ALL`、`gradlew thirdPartyTest -PtpGroup=TA|TB|TC`、`gradlew e2eTest`；测试 harness 不会创建/修改 `eula.txt`。`e2eTest` 额外需要 Node.js（`VIAPLUGIN_NODE` 或 PATH 中的 `node`）和 `.cache/tools/vitaminmcp/node_modules/mineflayer`（不随发行包分发）。
- 测试夹具：`test-plugins/` 是可读源码；`test-fixtures/plugins-built/` 包含项目自建的测试夹具 JAR（供单元/字节码/集成测试使用，非第三方插件；其来源与许可边界见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)）。重新生成夹具需要先获取对应 Paper 版本的缓存资源并运行 `scripts/build-test-plugins.ps1`；**第三方插件样本 JAR 不随公开仓库分发**，见 `test-fixtures/plugins-thirdparty/README.md`。
- CI：`.github/workflows/ci.yml` 面向 GitHub 托管 runner（JDK 25、Gradle 缓存、构建/单元/字节码/agent/基准/release 布局；不自动接受 EULA，不运行真实服务器）。**该 workflow 尚未在 GitHub 上实际执行**；本地干净副本验证记录见 [RELEASE_CHECKLIST.md](RELEASE_CHECKLIST.md)。真实 ViaDev 差异仅在存在本地 Paper 缓存时运行，否则明确打印 SKIPPED。

## 已知限制与未验证范围

- **Alpha 预发布**：API、数据格式、命令和配置可能变化；不保证向后兼容或生产稳定性。
- **仅目标 26.1.2**：26.2/26.3 仅做目标差异/资源分析；1.20.x 等更早版本只有目录/资源管理条目，没有验证过的映射。
- **不是所有旧插件都兼容**：缺失符号、版本门禁、反射/动态名称、跨插件调用、注册表/枚举差异、元数据预校验、Folia 等仍不支持；TAB 5.0.7 页眉专项仍失败。完整游戏内功能未验证。
- **性能仅初步快照**：短时双机器人样本，不能推断净开销或长期 TPS/MSPT；`benchmark` 只测字节码路径。
- **无独立数字签名/安装器**：清单/缓存完整性检查不等同于可信发布签名；ViaInstaller 工程不存在，仅提供清单/校验接口。
- **许可证/名称阻塞**：映射数据的 GPL-3.0 来源义务、代码与数据边界、第三方测试样本的再分发、项目名称与 Minecraft/Paper/Via* 商标冲突均**未完成法律/商标审查**；详见 [RELEASE_BLOCKERS.md](RELEASE_BLOCKERS.md)。Alpha 暂存目录不代表已获公开分发法律许可。

## 文档与许可证

- [CHANGELOG.md](CHANGELOG.md)、[CONTRIBUTING.md](CONTRIBUTING.md)、[SECURITY.md](SECURITY.md)、[RELEASE_BLOCKERS.md](RELEASE_BLOCKERS.md)
- [COMPATIBILITY.md](COMPATIBILITY.md)、[docs/STAGE3.md](docs/STAGE3.md)、[docs/TESTING.md](docs/TESTING.md)
- [ARCHITECTURE.md](ARCHITECTURE.md)、[docs/REFLECTION.md](docs/REFLECTION.md)、[docs/COMMANDS.md](docs/COMMANDS.md)、[docs/PATCHES.md](docs/PATCHES.md)
- [docs/VIAMAPPING.md](docs/VIAMAPPING.md)、[docs/MAPPING_PROVENANCE.md](docs/MAPPING_PROVENANCE.md)、[docs/RELEASE.md](docs/RELEASE.md)
- [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)

项目代码按 **Apache License 2.0**（[LICENSE](LICENSE)）提供；映射数据为 **GPL-3.0 来源**，按独立数据包分发（见 `docs/RELEASE.md` 与 `docs/MAPPING_PROVENANCE.md`）。第三方依赖/测试依赖见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) 与 `LICENSES/`。**以上均不构成法律意见，公开分发前必须完成人工法律审查；在阻塞项解除前不得视为已完成合规。**
