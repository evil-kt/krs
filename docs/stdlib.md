# krs 标准库与双向互操作路线

[项目首页](../README.md) · [编译器设计](design.md) · [M7 至 M12 实施清单](../TODO.md#m7) · [所有权规则](ownership.md)

M7 至 M12 的首批实现已接入正式驱动。下表按阶段列出方向，各入口实际支持的签名、验证方式和限制见[互操作说明](m7-m12.md)。

| 阶段 | 编译器先解决什么 | 这一阶段能交付的库能力 |
|---|---|---|
| [M7](../TODO.md#m7) | 双向类型声明、按需解析、稳定符号身份 | 最小标准库构建、数值比较、区间、输出和前置条件检查 |
| [M8](../TODO.md#m8) | 泛型实例、元素所有权、返回借用 | 文本、数组、列表、基础映射与集合，Rust 容器、切片和可空值 |
| [M9](../TODO.md#m9) | Trait、扩展函数、内联与闭包调用权限 | 作用域函数、集合算法、惰性序列、迭代器、自定义键 |
| [M10](../TODO.md#m10) | 依赖 crate 的按需绑定与目标能力 | 编码、控制台、时间、随机数、数学与平台 I/O |
| [M11](../TODO.md#m11) | Future、续体、错误和取消协议 | 协程基础库、Result 操作、资源清理与可选执行器适配 |
| [M12](../TODO.md#m12) | 多 crate、增量、发布、IDE | 可离线安装的标准库、版本检查、文档与覆盖报告 |

## 构建与复现

```sh
./krs stdlib -o build/krs/bundled.json
./krs stdlib stdlib -o build/krs/stdlib.json
./krs compile examples/stdlib --stdlib build/krs/stdlib.json -o build/krs/numbers
./build/krs/numbers
./gradlew :compiler:test --tests '*StandardLibraryTest'
```

省略源码目录时从编译器内置资源构建。指定源码目录时读取其中的 Kotlin 文件和 `builtins.tsv`。独立构建会检查所有目标函数体，验证声明和返回类型属于公共目录，再原子写入带摘要的索引。应用可以通过 `--stdlib` 或 `KRS_STDLIB` 选择它。索引保留源码和签名，应用分析时由 K2 重新处理，只把被选择的函数及其依赖发射到 Rust。它不是机器码缓存。

单独导出的源文件索引控制 `Numbers.kt` 和 `Math.kt` 的 10 个比较与数学重载。它们保留替换和 IDE 跳转能力，先于下述内置实现解析。显式移除声明会触发 `KRS-STDLIB`。这些重载可能和逐项验证表重叠，计数不能相加。

## 官方源码复用与逐项验证

查看[按包汇总](stdlib-2.5.0/README.md)、[全部 4,831 行](stdlib-2.5.0/status.tsv)、[逐输入结果](stdlib-2.5.0/cases.tsv)、[类型证据](stdlib-2.5.0/types.tsv)、[平台核对](stdlib-2.5.0/platform.tsv)和[普通 Kotlin 调用示例](../examples/verified/Main.kt)。结果以顶层声明为单位。只安装已通过的具体类型组合，泛型的一种实例通过并不保证其他实例也可用。

1. [目录提取](../compiler/src/main/kotlin/dev/evilkt/krs/stdlib/Catalog.kt)校验固定源码包的 SHA-256，再核对声明顺序、源码路径与 UTF-16 位置。[源码试编译](../compiler/src/main/kotlin/dev/evilkt/krs/stdlib/Probe.kt)保留原声明、包和导入。每个有源码体的声明单独经过目标转换、所有权分析和 rustc 类型检查。没有 JVM 平台实现的 `expect` 声明不能直接从 commonMain 取得函数体。
2. [样例生成器](../tools/stdlib/cases.py)向 JVM 传入明确类型的接收者、参数和回调。原文编译产物若执行失败或与 JVM 行为不同，再尝试 [Rust 实现](../tools/stdlib/adapters.py)。无法对照、调用错误和结果不一致都会留在表里。没有样例的条目保留 `missing-witness`。
3. [调用验证](../tools/stdlib/publish.py)把候选索引放到独立类路径，重新编译普通 Kotlin 调用者，核对实际选中的源码 ID，再编译运行生成的 Rust。非确定性算法检查结果性质。测试程序中的 `Cell` 仅用于观察回调次数。常规编译不引用测试运行时。[独立应用测试](../tools/stdlib/intrinsics.py)运行控制台、可空区间、异常与 Result 及数学常量样例。
4. [调用签名检查](../tools/stdlib/signatures.py)为其余函数与属性生成转发调用。记录第一次失败的阶段、诊断和消息，生成的示例在 `build/stdlib/remaining/sources.jsonl`。这一步不计入运行覆盖率。
5. [发布步骤](../tools/stdlib/report.py)校对源码、实现、结果、签名和去重条件，写出[内置索引](../stdlib/verified/entries.jsonl)。编译器只从随包资源读取 Rust 片段，按需发射。外部 `--stdlib` 文件不能注入 Rust。编译器指纹包含索引摘要，更新索引会使增量缓存失效。

在 JDK 21、Python 3.12 以上及 Rust 2024 工具链下，从仓库根目录运行。设置 `JAVA_HOME` 指向 JDK 21。普通用户构建无需重新生成这些文件。

```sh
./gradlew --offline :compiler:installDist
python3 tools/verify-stdlib.py
```

默认验证仓库中的顶层索引和报告。开发标准库时运行 `python3 tools/verify-stdlib.py --publish`，检查变更，然后运行 `./gradlew --offline :compiler:installDist :compiler:test`。批次、生成的调用者、JVM 输出和 rustc 错误保存在 `build/stdlib`。每个阶段都可单独执行，顺序见[验证脚本](../tools/verify-stdlib.py)。完整构建会重新检查 JVM 样例的批次摘要，开发时也可单独运行 `python3 tools/stdlib/oracle.py --changed`。

### 类型与成员

[成员表](stdlib-2.5.0/members/members.tsv)用顶层类型的序号关联到[类型汇总](stdlib-2.5.0/members/by-type.tsv)。291 个类型里有 273 个声明了成员，另外 18 个用公开接口、契约表达式或编译诊断验证。每个直接成员都保留[源程序和 K2 调用记录](stdlib-2.5.0/members/probes.jsonl)。成员合计 1,986 项，独立于顶层的 4,831 项。

1. [提取器](../compiler/src/main/kotlin/dev/evilkt/krs/stdlib/Members.kt)重新核对固定 commonMain 源码，区分实例、对象、伴生对象和枚举成员，记录参数、扩展接收者和合成来源。
2. [正式编译器](../compiler/src/main/kotlin/dev/evilkt/krs/frontend/Members.kt)根据 K2 解析的声明和具体接收者选择实现，生成携带参数传递方式、借用来源和异常边的中间表示。后端按需引入[时间](../stdlib/rust/time.rs)、[二进制编码](../stdlib/rust/binary.rs)和[异常对象](../stdlib/rust/exception.rs)实现。目标二进制不依赖验证脚本和 JVM。
3. [验证器](../tools/members/verify.py)对每项执行 Kotlin/JVM 和 krs。只有输出一致、调用记录符合类型和重载，或者符合预期的不可见诊断时才发布结果。语法、常量和抽象基类构造路径另作标记。详见[结果及统计口径](stdlib-2.5.0/members/README.md)。

```sh
./gradlew --offline :compiler:installDist
python3 tools/verify-stdlib.py --members
python3 tools/members/verify.py --check
python3 tools/members/verify.py ArrayDeque AtomicBoolean Uuid
```

第一条 Python 命令一起验证顶层和成员，第二条只比对成员归档，最后一条只复跑指定类型。更新成员报告可用 `python3 tools/members/verify.py --publish`。如果更改了顶层内置索引，先重新执行 `:compiler:installDist`，确保成员使用最新索引。

### 所有权与平台边界

- 参数的复制、只读借用、独占借用和移动记录在索引中。数组转列表通过移动复用存储，保留原数组继续写入会被拒绝。返回同一构建器的操作受接收者的独占借用约束。
- 惰性序列采用 Rust 迭代器，限编译器能证明安全的连续表达式。终端操作前保留源容器及闭包捕获的借用。序列保存、返回和跨线程传递仍有限制。
- 种子随机数使用 [Rust 实现](../stdlib/rust/random.rs)。原子整数使用目标平台的显式原子类型。[Unicode 区间生成器](../tools/stdlib/UnicodeData.java)从 JDK 21 读取字符属性。[全码元测试](../tools/stdlib/Characters.kt)在两个目标上逐一比较 65,536 个 UTF-16 码元的 12 个谓词及 3 个单字符映射，这组额外检查不重复计入声明级用例数。Rust 字符串不能表示孤立 UTF-16 代理项。并发调度、浮点超越函数的所有舍入情形及完整 Unicode 字符串算法均未获全面验证。

## 当前实验的支持边界

这轮实验核对 Kotlin 2.5.0 commonMain 公开顶层声明以及 291 个顶层类型的直接成员。一次执行只能证明该类型组合在所列输入上的结果。单独嵌套的类型、平台 actual 额外提供的成员、未验证的泛型实例和完整 JVM 行为都超出这组证据的范围。

| 领域 | 当前能验证的行为 | 约束 |
|---|---|---|
| 非 Copy 元素 | 构建器接管元素，列表独占所有权，Rust 析构恰好一次 | 构建后继续读取原所有者或持有元素借用时修改列表都会报错 |
| 数组视图 | `asList` 等操作转移原存储，符号位转换按位解释数值 | 不允许同时保留新旧容器的可写别名 |
| 集合成员 | 双端队列、集合、映射、读写游标，列表区间原地清除 | 元素以具体标量为主。抽象集合仅接受构造参数、字段与调用都可证明直接转发的适配器。可变游标存活时独占借用原列表 |
| UUID 和编码 | 按网络字节序构造、解析、比较 UUID，Base64 字节数组、文本及目标缓冲区操作 | UUID 随机生成依赖宿主的 `/dev/urandom`，只验证格式、版本和变体等性质。未验证全部非法编码和错误恢复路径 |
| 序列与分组 | 临时容器交给迭代器，具名可复制元素的容器可以借用，分组终端操作按输入顺序执行 | 主要验证单次消费。`sequence` 和 `iterator` 的构建器限线性、不可变的 Copy 值，`requireNoNulls` 验证直接按列表消费的路径 |
| 文本 | UTF-16 索引，分块、窗口、匹配、替换、码点前后移动 | Rust 字符串不能存储孤立代理项。十六进制格式支持默认布局和大小写。正则限编译期字面量，支持字符类、连接、锚点、单项量词和覆盖整个模式的单个命名组。零宽、反向引用、复杂分组和动态模式会报错 |
| 枚举、时间与数值 | 标准库 9 个公开枚举的枚举项和合成接口，单调时钟、测试时钟、时间戳解析、浮点位模式 | 时间单位用固定序号，时长使用有符号 64 位纳秒并保留两个极值表示无穷。超出范围、任意用户枚举和全量浮点输入尚无等价保证 |
| 原子与惰性 | 原子整数受显式原子操作保护，枚举引用通过单例序号做顺序一致的 CAS，惰性值初始化一次 | 引用限可证明身份的 `DurationUnit`。普通对象和装箱数字报 `KRS-ATOMIC-REFERENCE`。惰性值限局部 Int，外部锁和跨线程迁移不受支持 |
| 比较与反射 | Int 键排序、空值顺序、多级选择器、封闭类型的 `typeOf` 与 `KClass` 转换、静态属性键 | 动态类加载、任意反射调用和泛型类型擦除不受支持。`lateinit` 只验证可局部化的单入口字符串属性 |
| 协程与异常 | 空上下文、静态上下文键、本地一次性恢复、同步完成与取消异常、资源清理及错误抑制 | 不支持任意保存或迁移续体。带原因的取消异常需要额外的所有权证明。栈帧来自原生程序，只验证消息及栈输出的存在。深递归限 Int 尾调用和返回后加常量，使用显式帧栈 |

[组合程序](../tools/stdlib/programs.py)和[边界样例](../tools/stdlib/boundary_cases.py)由 K2 处理，再经所有权检查和 Rust 后端执行。测试保留调用目标，用于发现别名、默认参数、成员遮蔽等问题。诊断不会作为正向执行结果。类型表的 memberCall 是程序中的调用记录之一，完整源程序可由 [member_cases.py](../tools/stdlib/member_cases.py) 复现。

数值内核使用本地 Rust 源码包中 [libm 0.2.16 的标量实现](../stdlib/rust/libm/README.md)。字符属性按 JDK 21 生成。升级 Kotlin、JDK 或 Rust 时应重新跑完整套件，并检查诊断与结果差异。

## 从已有实现起步

[K2Host](../compiler/src/main/kotlin/dev/evilkt/krs/frontend/K2Host.kt) 关闭默认标准库发现，再显式加载宿主 Kotlin 标准库供 K2 分析。[类型转换](../compiler/src/main/kotlin/dev/evilkt/krs/frontend/Records.kt)和[调用转换](../compiler/src/main/kotlin/dev/evilkt/krs/frontend/Lowering.kt)只处理其中一部分。K2 解析成功后，还要找到 krs 可执行的实现。目标程序不依赖 JVM。

保留当前能运行的整数回绕、基础数组和下标、受限 Pair、输出与异常检查，先为它们补上可查询的实现记录。[M5](m5.md) 已有部分显式泛型特化、String、Vec 和 Option 契约。[M5.5](m5.5.md) 能查询真实 Rust 类型，自动投影的范围仍较小。两条路径共用同一套表示与所有权测试，分别标记支持状态。[M6](m6.md) 的任务入口继续放在 `krs.concurrent`。

## 实现分工

| 位置 | 实现内容 | 例子 |
|---|---|---|
| Kotlin 公共源码 | 优先复用能通过 krs 检查的公共函数体。缺少目标实现的声明按签名配对，必要时写等价的 Kotlin 实现 | 比较、区间、集合遍历、高阶组合 |
| Rust 目标实现 | 用安全 Rust 和已有库实现存储、系统访问及明确的表示转换 | 容器缓冲区、编码、文件、时钟 |
| 编译器内建 | 保留需要类型、控制流或位置证明的操作。每个内建绑定具体声明和签名 | 整数回绕、短路、下标借用、挂起与清理 |

首版以项目使用的 Kotlin 2.5.0 公共 API 为基线。[公共目录](../stdlib/kotlin-2.5.0.tsv)来自锁定摘要的 common-sources 包，共 4,831 个经 PSI 筛选的顶层声明。记录来源、接收者和签名，排除 private、internal、protected 以及类内成员。[来源与许可](../stdlib/upstream/README.md)随库保留。按 K2 确定的目标符号和参数类型选择实现。应用不需要获得声明 `kotlin.*` 包的权限。

最小构建顺序为基础类型与内建 → 无外部依赖的公共函数 → 引用这些函数的库模块 → 应用。构建期间区分宿主分析依赖和目标库实现，避免同一符号同时从宿主和目标声明两次。独立 check 使用本地索引，缺少契约时在使用点报错。单文件后端按需带入实现，Cargo 后端按公共类型身份组织共享定义。

Kotlin 标准 API、Rust 原生 API、krs 扩展分别保留各自的命名空间。Rust 的 `core`、`alloc`、`std` 可用性记入每个实现的目标要求。混编测试用 futures-lite 驱动公开 Future。序列化框架与 `kotlinx.coroutines` 暂未接入。M7 的能力标记本身不代表已经能构建完整的 `no_std` 程序。

## 第一个可复跑用例

M7.1 选择 `kotlin.comparisons.maxOf(Int, Int)`。它只需已有的整数、条件与返回能力，可以独立验证库的构建和符号解析。

```kotlin
import kotlin.comparisons.maxOf as larger

fun maxOf(a: Int, b: Int) = a

fun main() {
    println(larger(40, 42))
    println(maxOf(40, 42))
}
```

M6 基线下，Kotlin/JVM 输出 `42` 和 `40`，krs 在第六行的 `larger` 处报告 `KRS-UNSUPPORTED`。当前实现输出 42 和 40。[StandardLibraryTest](../compiler/src/test/kotlin/dev/evilkt/krs/StandardLibraryTest.kt) 及混编测试覆盖以下四项验证。

1. 从库输入构建声明及实现索引，重新加载后能按包、接收者和参数类型选中准确重载。库函数与用户函数具有不同的 kCore 符号身份。
2. 从普通 `check`、独立编译和两条 Cargo 路径运行相应测试。可执行结果与 JVM 一致，覆盖负数、相等值以及 Int 两端边界。
3. 移除目标实现时，只使用用户函数的程序仍可构建。调用 `larger` 时在 Kotlin 使用点报错，不能回退到 JVM 实现。
4. 替换函数体后校验重新生成或重新链接的结果。改动签名、借用或留存契约时重查受影响的调用方。增量结果与干净构建一致。

## 先约定容易出错的语义

| API 或操作 | 所有权与行为契约 | 必须验证的边界 |
|---|---|---|
| Kotlin String、Char 与 Rust String、&str | 分别记录拥有者、借用来源和编码。Kotlin 长度与下标按 UTF-16 代码单元实现，原生 UTF-8 操作保留自身单位 | `"A😀"` 的 Kotlin 长度为 3，UTF-8 为 5 字节。无法表达的代理项转换要显式失败或按选定 API 的替换规则处理 |
| `list[i]`、`getOrNull`、`removeAt` | 对非 Copy 元素，查询借用容器，删除移出元素。结构修改需要排他访问 | 视图最后一次使用前拒绝扩容，删除后不重复析构。索引和接收者只求值一次 |
| `List`、`MutableList`、`Map`、`Set` | 区分只读访问和拥有存储。明确每个构造器的顺序、相等性、可变视图与失效条件 | 验证迭代顺序、重复键替换和借用期间修改，不能悄悄复制整个集合 |
| `filter`、`map`、`Sequence` | 记录是否立即求值、每个回调的调用权限和返回值能否借自输入。保留源集合又返回非 Copy 元素时，需要可证明的借用视图或显式复制 | 惰性迭代器不能活过来源。需要消费的场景使用明确的消费式 API，不能偷偷插入 clone |
| `Option<T>`、`T?` | 仅在状态一一对应时投影为 Kotlin 可空类型，借用元素保留来源 | `None` 与 `Some(None)` 必须可区分 |
| 两种 Result 与协程 | Rust 错误类型随结果保留，转换成 Kotlin 异常需要明确策略。取消与普通失败分开处理 | 失败、取消、提前丢弃和线程移交后，资源恰好释放一次 |

共享仍由调用者显式选择。禁止为保持别名、延长视图寿命或让回调通过检查而自动引入 GC、Rc、Arc、内部可变性、锁或深复制。预期语义无法证明时拒绝调用，并说明缺失的所有权或生命周期条件。

## 每个阶段怎样判断完成

[Kotlin 函数体](../stdlib/Numbers.kt)与[内建操作](../stdlib/builtins.tsv)分别登记。新的库重载须记录来源、目标、实现方式、所需语言能力、参数与返回契约、测试和限制。分开统计已收录的声明、已绑定的实现和经目标程序运行验证的重载。明确拒绝的项目单列，不能算进已实现数量。

复用 kCore 的符号、外部绑定和增量依赖记录。SDK 版本和内容、目标、功能开关与编译器版本参与失效。库整体变化时保守重查，按调用边复用未受影响的私有函数。更细的候选集合和内联依赖失效仍可继续优化。

每组 API 至少有一个目标可执行用例和一个边界用例。可比的 Kotlin 行为与 JVM 对照，原生类型与 Rust 对照，移动、析构、借用冲突和显式共享次数按 krs 的规则独立验证。仅能在某个后端工作的 API 应标明入口和工具链要求。
