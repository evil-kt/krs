# Kotlin 2.5.0 commonMain 逐声明验证

固定清单共 4,831 项，含 4,540 个顶层函数或属性，以及 291 个类型声明。
其中 4,034 个可调用声明有源码体，2,119 个通过原文独立编译和 rustc 类型检查。

**4,515 个函数或属性通过目标运行，占 99.4%。** 共完成 17,957 次 JVM 对照。另有 25 项属于版本限制或上游占位实现。所有其余声明均有运行记录。以下各项按源码声明去重。

- 原文路径通过 2,078 个，含 823 个泛型声明的具体实例。每项均有原文和生成代码的摘要。13 项未通过原文执行对照，错误保留在声明表中。
- Rust 实现通过 2,432 个，含索引中 2,199 个实现和 233 个内建实现。前者包括 733 个泛型实例。
- 前端处理 3 个数学常量和 2 个由 K2 消去的语法或契约声明。后两项通过包含 `contract` 和 `suspend` 的 Kotlin 源程序验证，IR 中检查的是调用者或调用表达式，不把它们记作独立 Rust 函数。
- 普通 Kotlin 调用经 K2、所有权检查、SDK 重载匹配及 rustc 编译后，4,277 个具体签名通过 17,712 次对照并进入内置索引。其余 238 个使用[独立应用](../../tools/stdlib/intrinsics.py)与[组合程序](../../tools/stdlib/programs.py)验证。组合程序还核对 K2 选择的函数。stdout 列出 JSON 转义的标准输入，结果保留空行、换行与文件结束行为。
- [平台核对](platform.tsv)列出 24 个隐藏重载的起始版本，以及 1 个直接抛出 NotImplementedError 的声明。JVM 描述符与可见性通过 javap 读取，JAR 版本 2.5.0，SHA-256 为 `6163cdd7e635d01bf9f0329f9b4e7f67bb46454497c235e82d129fee470183a7`。保留的二进制符号不代表 Kotlin 源码仍可调用。

| 包 | 总数 | 原文 | Rust 索引 | Rust 内建 | 前端 | 未通过的函数或属性 | 类型 |
|---|---:|---:|---:|---:|---:|---:|---:|
| 全部 | 4831 | 2078 | 2199 | 233 | 5 | 25 | 291 |
| kotlin | 312 | 30 | 142 | 42 | 1 | 0 | 97 |
| kotlin.annotation | 6 | 0 | 0 | 0 | 0 | 0 | 6 |
| kotlin.collections | 3134 | 1906 | 1123 | 59 | 0 | 6 | 40 |
| kotlin.comparisons | 95 | 3 | 71 | 21 | 0 | 0 | 0 |
| kotlin.concurrent | 1 | 0 | 0 | 0 | 0 | 0 | 1 |
| kotlin.concurrent.atomics | 50 | 2 | 32 | 8 | 0 | 0 | 8 |
| kotlin.contracts | 12 | 0 | 0 | 0 | 1 | 0 | 11 |
| kotlin.coroutines | 19 | 0 | 0 | 11 | 0 | 0 | 8 |
| kotlin.coroutines.cancellation | 3 | 0 | 0 | 2 | 0 | 0 | 1 |
| kotlin.coroutines.debug | 1 | 0 | 0 | 0 | 0 | 0 | 1 |
| kotlin.coroutines.intrinsics | 7 | 0 | 0 | 7 | 0 | 0 | 0 |
| kotlin.enums | 2 | 0 | 0 | 1 | 0 | 0 | 1 |
| kotlin.experimental | 14 | 6 | 2 | 0 | 0 | 0 | 6 |
| kotlin.io | 5 | 0 | 0 | 5 | 0 | 0 | 0 |
| kotlin.io.encoding | 2 | 0 | 0 | 0 | 0 | 0 | 2 |
| kotlin.js | 12 | 0 | 0 | 0 | 0 | 0 | 12 |
| kotlin.jvm | 17 | 0 | 0 | 0 | 0 | 0 | 17 |
| kotlin.math | 99 | 0 | 96 | 0 | 3 | 0 | 0 |
| kotlin.native | 8 | 0 | 0 | 0 | 0 | 0 | 8 |
| kotlin.native.concurrent | 2 | 0 | 0 | 0 | 0 | 0 | 2 |
| kotlin.properties | 5 | 0 | 0 | 0 | 0 | 0 | 5 |
| kotlin.random | 16 | 0 | 15 | 0 | 0 | 0 | 1 |
| kotlin.ranges | 214 | 37 | 139 | 7 | 0 | 18 | 13 |
| kotlin.reflect | 19 | 0 | 0 | 3 | 0 | 0 | 16 |
| kotlin.sequences | 217 | 3 | 191 | 21 | 0 | 0 | 2 |
| kotlin.text | 467 | 89 | 335 | 30 | 0 | 1 | 12 |
| kotlin.text.unicode | 64 | 2 | 46 | 9 | 0 | 0 | 7 |
| kotlin.time | 26 | 0 | 7 | 7 | 0 | 0 | 12 |
| kotlin.uuid | 2 | 0 | 0 | 0 | 0 | 0 | 2 |

## 验证边界

- 对没有运行记录的 25 项，另用[调用签名生成器](../../tools/stdlib/signatures.py)构造 Kotlin 函数，按原类型接收参数并转发给目标重载。最后三列记录编译阶段、错误码和诊断。此项也受转发函数的泛型约束、内联和上下文语法限制，不能用来证明运行时行为。编译结果为 k2 24、ownership 1。
- 默认随机源有 58 个签名做性质对照。member 检查抽样属于输入，permutation 检查洗牌保留元素与重数，二者均检查空输入行为。显式种子按实际值对比。没有验证概率分布。
- [声明表](status.tsv) 以文件和 UTF-16 偏移区分重载，序号从 0 开始。源码体、源码声明分别取 SHA-256。空白的源码体摘要表示没有可独立执行的顶层表达式。
- [执行记录](cases.tsv) 对照返回值、异常类别、回调次数和用例中标明的可变接收者状态。浮点用规范化 NaN 后的位模式，Char 用 UTF-16 码元。每个样例的具体输入见 [生成器](../../tools/stdlib/cases.py) 和 [类型映射](../../tools/stdlib/model.py)。
- 原文路径保留上游包、导入和声明文本，临时文件附加诊断抑制项。K2 解析后按具体类型编译，使用 krs 的底层操作和异常模型。只对通过测试的签名发布 Rust 产物。没有假设泛型的其他实例、平台实现、所有边界输入或副作用都等价。
- [类型表](types.tsv)记录类、接口、枚举、对象和编译期注解，另列 expect 与 common 声明。154 项通过具体参数的恒等函数往返签名检查。71 项另有[构造或成员调用](../../tools/stdlib/member_cases.py)的双目标证据。两组有重叠，均不计入可调用实现。Kotlin/JVM 禁止把部分注解当普通参数类型。
- [成员报告](members/README.md)按 291 个类型另行列出 1,986 个直接或合成成员。构造器、属性、函数与枚举项均有程序和对照结果。这里的 71 个代表性调用保留作早期回归样例。
- 未覆盖常见原因包括缺少类型映射或样例、JVM 隐藏重载、签名无法表达借用、返回值或回调次数不同。未发布条目不走这个索引，原有内建和 SDK 功能独立保留。
- 全量复测见 [标准库说明](../stdlib.md)。函数或属性的最终状态和类型状态分别统计如下。

| 状态 | 数量 |
|---|---:|
| constant | 3 |
| frontend | 2 |
| hidden | 24 |
| kotlin | 2078 |
| rust | 2199 |
| rust-builtin | 233 |
| type-contract | 7 |
| type-k2 | 47 |
| type-lowering | 76 |
| type-ownership | 4 |
| type-rustc | 3 |
| type-signature | 154 |
| upstream-stub | 1 |
