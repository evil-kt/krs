# Kotlin 2.5.0 标准库成员对照

[逐项结果](members.tsv) · [291 个类型](by-type.tsv) · [每项 Kotlin 源程序和调用记录](probes.jsonl) · [额外使用场景](supplement.jsonl) · [顶层目录](../README.md)

291 个类型中，273 个有直接成员，18 个没有独立成员。共提取 **1,986 项**，其中 1,877 项来自显式声明，109 项由 Kotlin 隐式提供。229 个类型的 1,921 项有运行时对照，另有 38 项由编译器处理的语法或元数据通过调用方验证。共 1,959 项两端输出一致。其余 27 项两端都拒绝直接调用。

| 类别 | 项数 | 结果对照 | 性质对照 | 抛错对照 | 编译期 | 平台限制 | 受保护 |
|---|---:|---:|---:|---:|---:|---:|---:|
| 构造器 | 243 | 199 | 0 | 0 | 29 | 15 | 0 |
| 属性 | 336 | 326 | 0 | 0 | 0 | 10 | 0 |
| 函数 | 1337 | 1287 | 37 | 2 | 9 | 0 | 2 |
| 枚举项 | 70 | 70 | 0 | 0 | 0 | 0 | 0 |
| 合计 | 1986 | 1882 | 37 | 2 | 38 | 25 | 2 |

## 如何核对

- [目录提取器](../../../compiler/src/main/kotlin/dev/evilkt/krs/stdlib/Members.kt)检查官方 commonMain 源码包 SHA-256 `c6ed1130d346535cc2efc31c329382f87f0af57c7928e57afe17d9fc1e5716fa`，按文件和 UTF-16 偏移关联到顶层目录。提取直接声明、主构造属性、伴生对象成员、枚举项、隐式构造器、枚举合成成员和数据类合成函数。显式 private、internal、protected 成员、仅继承的成员、单独嵌套类型和平台 actual 新增成员不重复计入。覆盖方法可能继承保护级别，保留其编译诊断。
- [对照程序](../../../tools/members/verify.py)为每项生成独立包和入口。相同源码送入 Kotlin/JVM 与 krs。krs 经过 K2、所有权检查和正式 Rust 发射器，再由 rustc 编译运行。程序按批编译，输出按入口分隔。异常、编译失败和缺失用例会阻止发布，只有确认过的受保护或平台诊断可按负例归档。
- `binding` 记录降级时观察到的目标和擦除后的参数。检查调用名、参数个数和参数类型，允许 JVM 实现类、平台集合映射、泛型特化和继承分派。类型参数和空性保留在源码清单。编译期常量、枚举基类和通过具体子类构造的抽象类型另作标记。调用记录不包含 K2 已消去的表达式。
- `value` 比较同一输入下的输出。部分测试观察的是返回对象的字段、长度、消息或集合变化。浮点结果按位比较。`invariant` 检查默认随机源、标识与哈希的一致性、时间先后关系或 UUID 格式。`throws` 用指定异常类型捕获并核对消息，包含已弃用的 `Instant.now()` 和 `DeepRecursiveScope.invoke`。
- `frontend` 包括 29 个选择加入标记或注解用法及 9 个契约 DSL 成员。K2 检查使用方式，再比较调用者输出。没有为这些语法构造虚构运行时函数。
- `platform` 包括 15 个 JS 或 Native 可选注解的构造器及 10 个属性。JVM 拒绝将它们用作普通对象。另用具名参数验证 15 个注解在声明位置的用法，仅在这些用法中抑制非 common 源集诊断。没有验证 JS 或 Native 后端的导出、命名及运行期效果。
- `protected` 包括 `ArrayDeque.removeRange` 和 `TestTimeSource.read`。直接调用必须失败。另通过 `subList(...).clear()` 与 `markNow().elapsedNow()` 验证公开行为。
- [补充记录](supplement.jsonl)共 35 条，单独统计。还包括 18 个无直接成员的类型，涵盖继承调用、静态引用、标记接口和契约表达式。唯一没有可用构造器的注解 `FreezingIsDeprecated` 在两端均得到 expect 类型缺少构造器的诊断。

## 复现

在仓库根目录使用 JDK 21、Python 3 和支持 edition 2024 的 rustc。

```sh
./gradlew --offline :compiler:installDist
python3 tools/members/verify.py --check
python3 tools/members/verify.py ArrayDeque Instant
```

更新证据使用 `--publish`。中间文件保存在 `build/members`。JVM 参考侧使用发行包内的 Kotlin 2.5.0 编译器和标准库，反射用例使用同一发行包的 kotlin-reflect。每次都会重新执行 krs 和 rustc。缓存键覆盖 JVM 工具链、调用者和运行器源码。

单个重载的结论限于归档用例。任意泛型实例、复杂继承、自定义调度器、跨线程恢复、动态反射、全部 Unicode 或极端时间值均未获得完整等价证明。见[实现边界](../../stdlib.md#当前实验的支持边界)。
