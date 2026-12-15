# ViaPatch 本地补丁开发者接口

ViaPatch 允许在不修改 ViaPlugin 代码的情况下，为特定插件/版本/构建提供**本地**声明式映射补丁。补丁只包含名称/描述符映射数据，不包含可执行代码；ViaPlugin **不会**自动下载补丁或远程执行代码。要支持新插件，请把 JSON 文件放入服务端的 `plugins/ViaPlugin/patches/` 目录（启动时加载，路径/文件大小有限制）。

## 1. 补丁文件格式（schema 1）

```json
{
  "schema": 1,
  "id": "example-plugin-12111-r7",
  "description": "Example plugin 2.0 built for 1.21.11: map legacy NMS symbol removed in 26.1.2",
  "plugin": {
    "name": "ExamplePlugin",
    "version": "2.0.*",
    "sha256": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
  },
  "serverVersions": ["26.1.2"],
  "priority": 100,
  "enabled": true,
  "rules": [
    {
      "kind": "class",
      "owner": "net/minecraft/old/Thing",
      "to": "net/minecraft/new/Thing"
    },
    {
      "kind": "method",
      "owner": "net/minecraft/old/Thing",
      "name": "a",
      "desc": "()V",
      "toName": "doThing"
    },
    {
      "kind": "field",
      "owner": "net/minecraft/old/Thing",
      "name": "field",
      "to": "other/Target"
    }
  ]
}
```

字段说明：

- `schema`：固定 `1`。
- `id`：全局唯一、便于诊断/启停的标识；重复 ID 会使补丁无效。
- `plugin.name`：插件 `plugin.yml`/`paper-plugin.yml` 的 `name`，支持 `*`/`?` glob。
- `plugin.version`：插件版本，支持精确值或 `*`/`?` glob；`*` 匹配任意版本（谨慎使用）。
- `plugin.sha256`：可选；非空时必须与插件 JAR 实际 SHA-256 完全一致（推荐用于固定第三方构建）。
- `serverVersions`：允许应用的目标服务端版本列表；精确值或 `*`/`?` glob；当前目标为 `26.1.2`。
- `priority`：整数，数值越大越优先；相同优先级且同一源符号有重叠/矛盾目标时报告冲突；低优先级规则被高优先级覆盖。
- `enabled`：默认启用；`patches/disabled.json`（由 `PatchManager.setEnabled` 持久化）可本地覆盖启停。
- `rules`：
  - `kind: "class"`：`owner` 为旧内部类名，`to` 为目标内部类名；不允许 `name/desc/toOwner/toName/toDesc`。
  - `kind: "method"` / `"field"`：源符号 `owner#name`，`desc` 可省略（通配）或给 JVM 描述符。目标 owner 为 `toOwner`（若给出）否则 `to`（若给出）否则源 owner；目标名为 `toName` 否则源名；目标描述符为 `toDesc` 否则源描述符；`to` 与 `toOwner` 同时给出时必须相等。至少给出一个目标字段。
- 名称均为 **JVM 内部名**（斜杠分隔，如 `org/bukkit/craftbukkit/v1_21_R5/CraftServer`）；描述符为 JVM 描述符（如 `(Lorg/bukkit/World;)Lorg/bukkit/entity/Player;`）。

## 2. 匹配与冲突

- `PatchManager.load(Path)` 读取 `patchDir/*.json`；畸形/非法规则不崩溃，进入验证错误列表，不会被执行。
- `matching(PluginIdentity, targetServerVersion)` 按名称/版本 glob、SHA-256、服务端版本、enabled 过滤，按 `priority` 降序排列。
- 冲突检测：两个已启用补丁在同一优先级对同一源符号给出不同目标，或重叠映射，会记录 `PatchConflict`；高优先级优先。正式使用前建议运行诊断/测试。

## 3. Agent 运行期应用范围（v0.1）

Agent 在通用 ViaNMS 映射**之前**对匹配补丁做 ASM 重映射，然后交给通用映射引擎按 26.1.2 目标索引校验。当前支持：

- class 规则：在类名、描述符、签名、注解、invokedynamic 等引用中改名（ASM ClassRemapper）。
- method/field 规则：同 owner（或与 class 规则一起映射到同一目标 owner）的名称改名 + 描述符中类型经 class 规则映射。
- 补丁输出会做 ASM 结构性校验；补丁文件参与转换缓存摘要，修改补丁会失效旧缓存。

当前**不支持**（补丁会整体跳过并在 `agent.log` 记录原因，基础映射照常执行，不会强行修改）：

- `toDesc` 非空（成员描述符变更）。
- 显式将成员 owner 改为与源 owner（经 class 规则映射后）不同的目标 owner。
- 通配 `desc` 与变更描述符的组合等复杂形态。

需要上述能力时，应扩展 `viaplugin.agent.PatchSupport` 并增加目标存在性校验与字节码测试；在扩展前不要依赖这些形态生效。

## 4. 示例：为真实移除的符号提供语义等价替代（需人工证明）

假设经源码/行为确认旧类 `net/minecraft/old/RemovedThing` 等价于 26.1.2 的 `net/minecraft/new/ExistingThing`：

```json
{
  "schema": 1,
  "id": "myplugin-1.4.2-removedthing",
  "description": "Map RemovedThing to verified semantic equivalent ExistingThing",
  "plugin": { "name": "MyPlugin", "version": "1.4.2", "sha256": "<actual sha256>" },
  "serverVersions": ["26.1.2"],
  "priority": 100,
  "enabled": true,
  "rules": [
    { "kind": "class", "owner": "net/minecraft/old/RemovedThing", "to": "net/minecraft/new/ExistingThing" }
  ]
}
```

**警告**：补丁不能证明语义等价。只有基于真实源码/字节码/行为测试确认的映射才应写入正式补丁库；不确认时保留 `UNSUPPORTED` 并报告。禁止用空实现/假返回值“修复”缺失行为。

## 5. 第三方扩展接口与安全

- 补丁是纯数据；不需要也不支持加载第三方 Java 类。规划中的扩展接口将在保持本地数据模型的前提下提供（例如外部补丁目录/规则版本），当前请直接使用 `plugins/ViaPlugin/patches/*.json`。
- 不要从不受信任来源自动复制补丁；ViaPlugin 不会联网获取补丁。服务端管理员应审查每个补丁的来源、SHA-256 与规则。
- 补丁只能影响 ViaPlugin 的类内转换，不能绕过插件授权/付费验证/反盗版检查。

## 6. 相关源码

- `src/main/java/viaplugin/patch/PatchManager.java`、`PatchDefinition.java`、`PatchRule.java`、`PatchPlugin.java`、`PatchConflict.java`、`PatchValidationError.java`
- `src/main/java/viaplugin/agent/PatchSupport.java`、`PluginClassTransformer.java`
- 测试：`src/test/java/viaplugin/patch/PatchManagerTest.java`、`src/test/java/viaplugin/agent/PatchSupportTest.java`
