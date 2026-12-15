# ViaReflection 的支持范围

## 第三阶段来源和边界

类名只在直接传给 `Class.forName(String)` 或 `ClassLoader.loadClass(String)` 的独占常量处改写。普通日志文本不参与改写。公共查找可以沿父类和接口匹配，冲突、隐藏或重复声明保守拒绝，声明式查找只看当前类。新增 `findVarHandle` 和 `findStaticVarHandle`，保留 JVM 的访问与写入限制。未生成进世界的展示框通过继承的 `tickCount` 验证了 Field 写 17、VarHandle 读 17，再反向写读 23 并恢复。详见 [实测记录](STAGE3.md)。

目标为 Paper 26.1.2 build 74。Agent 沿用 `agent.rewrite-reflective-class-names` 开关（默认开启），关闭会同时禁用类名和成员名字符串改写。变更后重启服务器。离线 `remap-check` 与 `remap` 默认启用相同的验证逻辑。请使用配套的 `vpm-3` 数据，旧数据缺少访问标志。

## 能验证的查找

| 调用 | 要求 |
|---|---|
| `Class.getMethod`、`getDeclaredMethod` | 已知接收类、直接方法名常量、完整的内联 `Class[]`。按参数消除重载，仅返回类型不同则拒绝 |
| `Class.getField`、`getDeclaredField` | 已知接收类和直接字段名常量。字段名必须唯一 |
| `Lookup.findVirtual`、`findStatic` | 已知接收类、直接方法名常量、完整 `MethodType`（含返回值），静态性一致 |
| `Lookup.findGetter`、`findStaticGetter`、`findSetter`、`findStaticSetter` | 已知接收类、直接字段名常量、精确字段类型和静态性。拒绝写 final 字段 |

成员改写限于 NMS 和 CraftBukkit，要求源和目标均能验证成员。公共查找和上述 Lookup 只接受两端 public 成员。`getDeclared*` 可查询非公开声明，访问检查仍由 JVM 执行。插件模块可见性、Lookup 权限、实际调用行为仍须实测。

`ReflectionCall` 从调用点回看字节码，识别类字面量、包装类的 `TYPE`、直接 `Class.forName(String)`、方法类型常量和常用 `MethodType.methodType` 工厂形式。不可变的 Class 和 MethodType 支持沿唯一入口路径回溯一层局部变量（最多 128 条指令）。遇到跳转目标、异常处理入口或不明确的来源即停止。成员名必须是独占该调用的 LDC，不改写共享局部变量、其他相同文本或插件自有成员。

`MappingEngine` 在 ASM ClassRemapper 处理符号前检查原始 owner 和参数。类内明确的 CraftBukkit 包版本优先，Agent 在类内无版本时还可用插件级提示。离线 CLI 与 Agent 共享来源绑定。未锁定时要求所有候选一致。比如 `ItemStack.M()I` 在两版分别对应 `getCount`、`getPopTime`，无版本信息时拒绝转换。

支持形态内的缺失、歧义或签名/访问不符会使整类 `UNSUPPORTED`，返回原字节和 issue（成员验证失败为 `UNSUPPORTED_REFLECTION`）。Agent 不缓存部分结果，离线 CLI 退出码 2。动态参数、共享名称、间接包装、`findSpecial` 等未覆盖形式不会自动改名。扫描器保留风险提示，`UNCHANGED` 不证明动态调用成功。

## 早期五项实测与复现

`gradlew --offline integrationTest` 会编译 `test-plugins/legacy-members` 到 `build/fixtures/legacy-members.jar`，部署到三个隔离目录。五个探针独立查找并调用真实的 `ItemStack` 成员，输出见 `build/test-results/integration/logs/paper-*.log`。

| 探针 | Spigot → Mojang | 1.21.11 原生 | 26.1.2 无 Agent | 26.1.2 有 Agent |
|---|---|---|---|---|
| member-field | `l` → `EMPTY`，两种字段查找得到同一实例 | ok | NoSuchFieldException | ok |
| member-method | `f()` → `isEmpty()`，两种方法查找返回 true | ok | NoSuchMethodException | ok |
| handle-field | `findStaticGetter` 读取 EMPTY 并比较实例 | ok | NoSuchFieldException | ok |
| handle-virtual | `findVirtual` 调用 isEmpty | ok | NoSuchMethodException | ok |
| handle-static | `a(ItemStack, ItemStack)` → `matches` 并实际调用 | ok | NoSuchMethodException | ok |

实例 getter/setter 的字节码测试和新增 VarHandle 读写分别验证。

TAB 5.0.7 的两个异常点和双客户端证据见 [第三阶段实测](STAGE3.md)。
