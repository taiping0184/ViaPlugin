# ViaPlugin 兼容性记录（COMPATIBILITY）

## 2026-12-15 第三阶段实测矩阵

| 范围 | 结果 | 边界 |
|---|---|---|
| 1.21.8、9、10、11 的重混淆 NMS 样本 → Paper 26.1.2-74 | C 组四个样本通过 | A 仅 1.21.11，B 是预期失败对照 |
| R6 同一 JAR 内两个适配器 | 1.21.9 的 y() 返回 0，1.21.10 返回 3 | 按类绑定，未锁定时拒绝 |
| 反射、Lookup、VarHandle | 静态 final 只读，继承字段在未生成进世界的实体上交叉读写 | 未知名称、动态包装和完整 Java 调度语义未验证 |
| 十个真实插件 | TA/TB/TC 各 12 个基础探针通过，静态检查 PARTIAL | 严格 A 正常、B 失败、C 恢复为 **0 款** |
| TAB 5.0.7 双机器人 | TA PASS，TB 和 TC FAIL | 两端均见计分板、排序、前后缀和离线同步，26.1.2 均未收到页眉页脚包。TA 超出该插件自报支持范围 |
| Paper 26.2、26.3 | 离线目标差异已复核 | 运行时 UNTESTED，无可用兼容包 |

[本轮证据、样本和统计口径](docs/STAGE3.md) 优先于下方历史结果。

最后更新：2026-12-15（真实 Paper 26.1.2/1.21.11 测试执行后）。

## 1. 状态定义

- **PASS / 已实测**：在真实 Paper 服务端或机器人客户端上实际执行，日志/探针可复核。
- **PARTIAL / 部分验证**：真实服务端上命令/部分功能通过，但存在已知限制或尚未覆盖的路径。
- **SKIPPED / UNTESTED**：未执行或环境/授权不满足；**跳过不等于通过**。
- **UNSUPPORTED**：ViaPlugin 明确无法安全转换，保留原字节并报告；不是兼容成功。

Minecraft EULA 授权范围：用户于 2026-12-15 明确授权在本项目的**隔离测试环境**中把 `eula=true`
写入隔离测试目录并启动真实测试服务端。仅 `test-fixtures/servers/` 下的隔离目录被设置；
`.cache/paper-bootstrap-*/eula.txt` 保持 `eula=false`（26.3 仅用于下载/补丁生成，未进入游戏）。

## 2. 真实服务端结果总览

- 目标：Paper 26.1.2 build 74（Java 25，协议 775）。
- 三组对照：**A** = 原生 Paper 1.21.11；**B** = Paper 26.1.2 不装 ViaPlugin；**C** = Paper 26.1.2 + ViaPlugin（`-javaagent:ViaPlugin.jar` + 插件）。
- 最近执行结果文件：`build/test-results/integration/summary.json`、`logs/paper-*.log`；第三方插件：`build/test-results/thirdparty/summary-{TA,TB,TC}.json`；机器人 E2E：`build/test-results/e2e/summary.json`。

### 2.1 Fixtures A/B/C（核心兼容证据）

| 测试插件 | A：1.21.11 原生 | B：26.1.2 无 ViaPlugin | C：26.1.2 + ViaPlugin |
|---|---|---|---|
| `modern-baseline.jar`（纯现代 API） | 未在 A 部署 | probe `ok`；0 转换 | probe `ok`；未错误转换 |
| `legacy-api.jar`（旧 `api-version` 的 Bukkit API 插件） | `ok` | `ok` | `ok` |
| `legacy-1.21.11-nms.jar`（1.21.11 Spigot 映射 NMS） | `ok` | 加载/链接失败（预期） | **`ok`**（真实 ItemStack/NBT 映射） |
| `legacy-1.21.8-nms.jar`（1.21.8 映射，`ItemStack.M()` 等） | 未在 A 部署 | 加载/链接失败（预期） | **`ok`**（按插件/类版本锁定 1.21.8 映射） |
| `legacy-reflection.jar`（反射 `NBTTagCompound` 类名） | `ok` | `fail ClassNotFoundException: net.minecraft.nbt.NBTTagCompound` | **`ok`**（类名字符串改写） |
| `legacy-members.jar`（成员反射 2 项，MethodHandles 3 项） | 5/5 ok | 字段 2 项 NoSuchFieldException，方法 3 项 NoSuchMethodException | **5/5 ok**，实际读取 EMPTY，调用 isEmpty 和 matches |
| `incompatible-missing.jar`（目标不存在的符号） | 原生 1.21.11 意外可运行（`unexpectedly-ok`，证明 26.1.2 确有破坏） | 失败 | 被 ViaPlugin 识别为 `UNSUPPORTED` / 拒绝，不静默假成功 |

C 组 `probe_expectations`：`probeOk=10, probeFail=0, probeUnexpectedlyOk=0`，实际控制台联动报错行 0
（`incompatible-missing` 被过滤的 2 行不计为主联动错误）；`modern-baseline` 与 `legacy-api` 未被错误改写。
C 组曾修复的真实问题：真实 legacy 插件由 `org.bukkit.plugin.java.PluginClassLoader` 加载（最初漏判导致不转换）；
相对 CodeSource URL 解析；1.21.8 `ItemStack.M()I` 被错误按 1.21.11 解析为 `getPopTime`（现按类/插件代际锁定）；
旧 `build/libs/ViaPlugin.jar` 不是最新构建（测试任务现依赖 `build`）。

### 2.2 十款真实开源插件（A=1.21.11；B=26.1.2 无 ViaPlugin；C=26.1.2 + ViaPlugin）

样本：ViaVersion 5.7.2、ViaBackwards 5.7.2、ViaRewind 4.1.0、WorldEdit 7.4.2、PlaceholderAPI 2.12.2、
Chunky 1.5.3、TAB 5.0.7、Skript 2.17.2、VaultUnlocked 2.17.0、SkinsRestorer 15.11.1（原 JAR 未修改）。
每个环境都真实启动隔离服务端 `Done (...)` 后通过控制台/玩家命令实际操作：

| 功能探针（TA/TB/TC 均为 PASS） | 说明 |
|---|---|
| ViaVersion 命令与 `viaversion list` | 实际输出 `ViaVersion 5.7.2`、命令列表与 `No players found!` |
| ViaBackwards / ViaRewind 协议注册 | 启用日志确认 `Registering protocols...`（未做客户端协议翻译测试） |
| PlaceholderAPI `papi version` | 实际输出版本 |
| Chunky 实际生成 | 控制台命令 `chunky world/center/radius/start`，真实完成 `25 chunks (100.00%)` |
| Skript 脚本命令 | 写入真实 `viaprobe.sk`，控制台 `/viaprobe` 触发 `[VIAPLUGIN-PROBE] skript-probe=ok` |
| TAB 命令 | `/tab` 输出帮助 |
| VaultUnlocked `vault-info` | 输出 Vault v2.17.0 信息 |
| WorldEdit 版本 + 真实方块编辑 | `worldedit version` 输出 7.4.2；API 探针通过 BukkitWorld/EditSession 把真实世界方块改为 STONE 并读回（`worldedit-probe=ok`） |
| SkinsRestorer 命令帮助 | `/sr` 命令列表输出（皮肤网络功能未测） |

**已知问题（TA/TB/TC 对照结论）**：

- `SkinsRestorer 15.11.1`：在 Paper 26.1.2（B、C）明确打印 “Your Minecraft version (26.1.2) is not supported by
  this version”；TA（1.21.11）无此错误。ViaPlugin 不伪造服务端版本来绕过插件的版本门禁；`UNSUPPORTED` 建议升级
  SkinsRestorer（新版本原生支持 26.x）。
- `ViaVersion 5.7.2`：在 B、C 打印 `Server version has not been loaded yet, cannot register additional listeners`；
  TA 无此错误。该版本发布早于 26.1，属于插件自身服务端版本支持范围问题；ViaPlugin 不替它伪造版本，建议升级
  ViaVersion（当前最新 5.13.0 支持 26.x）。命令与协议注册仍可运行，但协议翻译能力在 26.1.2 上未验证 → **PARTIAL**。
- `TAB 5.0.7`：在 TA 亦出现 “Failed to initialize minecraft fields for Scoreboards/tablist ... Using fallback”；
  B、C 均回退到 Paper/Bukkit API。TeamPacketData、PacketTabList1193 使用候选类名和按类型筛选字段的辅助函数，
  无法仅靠常量改名覆盖。没有证据表明此次改写修复了 TAB。**PARTIAL**，见 [查找范围和实测](docs/REFLECTION.md)。
- `Skript 2.17.2` 与 `VaultUnlocked 2.17.0`：`Could not hook into Vault` 在 TA/TB/TC 均出现；Vault 兼容性未验证 →
  与 ViaPlugin 无关的已有插件兼容问题。
- `WorldEdit 7.4.2`：三组均打印 “not tested with the current Minecraft version” 的提示，但真实方块编辑探针在
  TA/TB/TC 均通过；ViaPlugin 在 C 转换了 WorldEdit 的 189 个旧适配器类且未破坏功能。没有证据表明 B 组失败，
  因此不得宣称 ViaPlugin “修复了 WorldEdit”。
- **B 与 C 对照**：这十款样本在当前命令/探针层面**没有观察到 B 失败、C 修复的差异**；ViaPlugin 未引入新的
  加载/命令/探针回归。真正体现“旧 NMS/反射破坏被修复”的是第 2.1 节的 fixtures（26.1.2 上 B 失败、C 通过）。
- 未验证范围：完整游戏内 GUI/计分板/皮肤网络/协议转换/经济服务；这些插件不在 ViaPlugin 的目标内做版本伪造。

### 2.3 机器人端到端（mineflayer 4.39.1 / minecraft-data 3.120.0，协议 775）

研究结论：VitaminMCP 3.2.3（MIT）官方 `versions.yaml` 标注 Paper 26.1.2 build 74 受支持；其 MCP server 入口未在
测试环境中挂载。实际采用其依赖集中的 mineflayer 4.39.1 直连隔离服务端，未使用 VitaminMCP 插件本体；完整证据与
许可证记录见 THIRD_PARTY_NOTICES。

真实机器人测试在 Paper 26.1.2 + ViaPlugin + fixtures + ViaProbeBot 上执行并 **PASS（15/15 检查）**：

- 隔离服务端启动（约 9.4s）→ 机器人登录（协议握手/生成）→ 聊天（`bot-chat=ok`）→ 执行 `/botprobe` 命令
  （`bot-command=ok`）→ 真实行走移动（`bot-move=ok`，位置从 (-7.5,-60,0.5) 到 z≈6.1）→ 放置泥土方块
  （`bot-place=ok`）→ 挖掘（`bot-break=ok`）→ 退出（`bot-quit=ok`）。
- 写入插件数据 `state.yml`（`bot-remember=ok`）→ 服务端重启 → 读取到 `bot-persist=e2e-persist-1`（数据保存/恢复）。
- 详细日志：`build/test-results/e2e/logs/run1-server.log`、`run1-bot.log`、`run2-server.log`。

## 3. ViaDev（26.1.2 → 26.3，真实版本差异）

实际输入：`.cache/paper-bootstrap-26.1.2` 与 `.cache/paper-bootstrap-26.3` 的真实 server jar + paper-api jar；
对十款第三方插件 JAR 与迁移示例源码执行离线分析。输出：`build/viadev/26.1.2-to-26.3.{json,md,sarif,patch}`。

- 索引：26.1.2 12,089 类 → 26.3 12,751 类。
- 差异：11,404 项；移除类 556、新增类 1,218；公共类上移除方法 4,700/新增方法 6,727；移除字段 2,043/新增字段 4,004；
  方法签名变化 3,183；字段类型变化 348；类层次变化 574。
- 分类：NMS 7,435、CRAFTBUKKIT 2,590、OTHER 1,053、API 326。
- 插件受影响引用（直接常量池匹配）：WorldEdit 56（NMS 51、CRAFTBUKKIT 5，均位于旧 `v1_21_*` 适配器类，
  例如 `EntityType#loadEntityRecursive`、`CraftItemStack#asCraftMirror`）；Skript 4（API：`org.bukkit.entity.Slime#getSize`）；
  其余 8 款 0。无证据的移除符号不生成假替换建议（显示 `none`）；同名候选用 `MEDIUM`/`REVIEW` 证据标注。
- 源码示例 `test-fixtures/viadev-source/sample/DurationMigrationSample.java`：5 条启发式源码定位；
  唯一安全补丁为 `io.papermc.paper.configuration.type.Duration` → `...type.time.Duration` 的 import 行替换，
  patch 预览 `applied=false`，未修改源文件。SARIF 2.1.0 生成并包含 60+ 结果；JSON/Markdown/patch 均已生成。
- 限制：直接引用匹配不覆盖反射/MethodHandles/继承调用；替换建议是证据启发式而非语义等价证明；
  传递库类未纳入索引；源码定位是文本启发式；补丁预览仅覆盖同简单名包移动。无任何硬编码的目标版本。

## 4. 映射覆盖度与许可

- 目标索引：12,729 类 / 116,066 方法 / 61,108 字段；源映射（vpm-3）1.21.8/1.21.9/1.21.10/1.21.11 的覆盖/漂移见
  `src/main/resources/mappings/metadata.json`、`docs/MAPPING_PROVENANCE.md` 与 `docs/VIAMAPPING.md`。
- 1.21.9/1.21.10 已生成并通过真实 Paper 26.1.2 C 组加载/功能探针（`legacy-1.21.9-nms=ok`、`legacy-1.21.10-nms=ok`）；B 组（无 ViaPlugin）按预期失败。两者共享 `v1_21_R6`，唯一分歧 `EntityItemFrame.y()I`（1.21.9→`getAnalogOutput`，1.21.10→`getRotation`）在无版本证据时 `AMBIGUOUS_MAPPING` fail-closed；其余 R6 符号需两源一致才转换。
- 缺失统计（重命名类/方法/字段，历史口径）：1.21.8 538/6,648/1,264；1.21.9 509/6,345/1,119；1.21.10 507/6,317/1,119；1.21.11 93/5,733/645。包含非重命名类的缺失类总数为 674/619/617/118；owner 类缺失的成员数单列（见 `docs/VIAMAPPING.md` §6）。候选/不支持符号不进入运行时映射包，不能被当作兼容成功。
- 真实验证：`gradlew test`、`test verifyBytecode agentTest`、`integrationTest -PviaGroup=A/B/C` 均 PASS；`ViaMapping verify` 四源均 `PASS_WITH_SKIPPED`（层 4/6 SKIPPED；层 3 真实 fixture transformed=1/asmErrors=0；层 5 真实 summary 观察到探针）。26.3 差异 11,404 项；26.2 资源已抓取/bootstrap，目标差异 6,609 项（仅目标资源分析，未生成 26.2 运行时映射包）。
- 映射数据来自 Paper/Spigot `reobf.tiny`（GPL-3.0 系来源），**不得**按 Apache-2.0 单独重新授权。
- 合规发行布局：`gradlew release` 生成 `build/release/ViaPlugin.jar`（Apache-2.0 代码，**不含**映射数据）、
  `ViaDev.jar`（Apache-2.0，无映射数据）、`mapping-data/` 与 `ViaPlugin-mapping-data-0.1.0-alpha.1-gpl3.zip`
  （独立 GPL-3.0 数据包，附 GPL-3.0 全文、来源、SHA-256、再生成脚本说明）。安装时把数据放入
  `plugins/ViaPlugin/mappings/`（本版读取 `vpm-3`；仍兼容 legacy `vpm-2`）或设置 `-Dviaplugin.mappingsDir`；缺失时 fail-closed。
  发行布局还包含 `ViaMapping.jar` 与 `installer-manifest-26.1.2.json`（ViaInstaller 接口）。
  仓库内开发构建 `build/libs/ViaPlugin.jar` 为本地测试方便仍内嵌映射数据，不作为正式发行包。
- 此布局是工程合规措施，不构成法律意见；正式发布前仍需人工法律复核。

## 5. 仍未验证/限制

1. ViaReflection 限可证明的常量成员查找；动态包装、继承改名、findSpecial 和 VarHandle 等未覆盖。实例 getter/setter 只做字节码验证，静态 setter 尚未验证成功写入。
2. 不伪造服务端版本；版本门禁不兼容（SkinsRestorer 15.11.1、ViaVersion 5.7.2）只能升级插件。
3. 跨插件调用、动态注册表/枚举常量、API/NMS 签名变化仅扫描/报错，未自动修复；补丁不支持 `toDesc` 和跨 owner 成员规则。
4. 插件元数据（`plugin.yml`/`paper-plugin.yml`）校验发生在类加载前，未做预转换。
5. 第三方插件的完整游戏内功能、协议翻译、GUI、皮肤网络/经济集成未验证；机器人的 GUI/容器点击未覆盖。
6. GitHub Actions 仅为草案，未推送/未在托管环境执行；本地已通过脚本验证。
7. 性能数字仅微基准（约数千类/秒、堆约百 MB 级），不是游戏 MSPT/TPS 基准。
8. ViaMapping 限制：映射候选仅为诊断证据（26,340 候选/4,878 不支持；2,529 处真实插件静态引用缺口），不等于运行时功能通过；`verify` 层 4/6 为 SKIPPED（分别由 `verifyBytecode/agentTest` 与 `thirdPartyTest/e2eTest` 支撑）；26.2 已完成目标资源/差异分析（6,609 变更）但未生成运行时映射包；P3 旧版本仅目录；当前仅 26.1.2 有验证过的运行时映射包，`update` 不为新目标猜测映射；ViaInstaller 仅提供接口，未实现安装器。
