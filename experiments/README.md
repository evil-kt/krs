# 所有权与生命周期实验

[项目目标](../README.md) · [所有权规则](../docs/ownership.md) · [区域证明](../docs/regions.md) · [后续实施](../TODO.md)

E1 使用正式编译器。E2 是已弃用的自动共享方案，只保留历史对照。E3 已改用正式编译器。E1 从手写 Rust 接口出发，E2 从 Kotlin 对象的实际用途出发，E3 验证共同寿命可以覆盖循环引用。每组的约束都比完整 Kotlin 窄。测试中的输出匹配和拒绝结果只对列出的输入负责。

## 运行

在 krs 根目录执行。默认使用相邻 kCore，传入 `-PkcoreDir=/path/to/kCore` 可更换位置。Gradle 使用 Kotlin 2.5.0、JDK 21 和 kCore 组合构建，Rust 工具从 PATH 读取。无需另装 kotlinc，也不需要 Cargo 依赖。默认测试不会调用 kZig。

```sh
./gradlew check
./gradlew :experiments:test --tests '*InteropTest'
./gradlew :experiments:test --tests '*InferenceTest'
./gradlew :experiments:test --tests '*CycleTest'
./gradlew :experiments:test --tests '*LifecycleExperimentTest'
```

首条命令运行全部实验。后四条各自只运行一组。可用 `--offline` 复用本机缓存。测试按用例在 `experiments/build/results/krs/` 下重建工作目录，保留生成源码和诊断便于核查。JVM 和 Rust 的对照程序各自独立执行。[测试工具](src/test/kotlin/dev/evilkt/krs/Harness.kt) 先检查预期行，再比对两个程序的输出。

| 测试类 | 核对内容 | 结果目录 |
|---|---|---|
| [InteropTest](src/test/kotlin/dev/evilkt/krs/interop/InteropTest.kt) | 原生调用、错误定位和 5 个独立 Rust 模型 | `interop/calls`、`interop/models` |
| [InferenceTest](src/test/kotlin/dev/evilkt/krs/inference/InferenceTest.kt) | JVM 输出、别名交换、符号改名、表示选择 | `inference/books`、`inference/swapped`、`inference/renamed` |
| [CycleTest](src/test/kotlin/dev/evilkt/krs/cycles/CycleTest.kt) | 图身份、区域转移、析构和编译期拒绝 | `cycles/rings`、`cycles/negative` |
| [LifecycleExperimentTest](src/test/kotlin/dev/evilkt/krs/lifetimes/LifecycleExperimentTest.kt) | JVM 协程差分、显式句柄、峰值 RSS 和诊断位置，见 [M6](../docs/m6.md) | `lifetimes/stress`、`lifetimes/negative` |

## E1 · 根据 Rust 入口插入借用

[Cases.kt](interop/Cases.kt) 中没有借用符号。[契约 v1](interop/shelf.json) 描述 [api.rs](interop/api.rs) 的 13 个入口。[正式编译器](../docs/m1.md) 通过 kCore 会话绑定其声明，在发射前检查移动和借用。别名 `publish` 最终绑定到 `finish`。每个函数分别编译，非法程序在发射前失败。

| 输入函数 | 预期 | 检查点 |
|---|---|---|
| last_use | 运行成功 | 最后一次读之后可以修改，最后一次借用之后可以移动 |
| two_books | 运行成功 | 两个不同对象同时可写借用 |
| shared_position | 运行成功 | 两个句柄看到同一对象的进度依次变为 44、42 |
| after_move | KRS-MOVED | 消费 b 后继续读取 |
| read_across_write | KRS-BORROW | 标题仍被使用时试图修改整本书 |
| duplicate_mut | KRS-BORROW | 同一对象同时充当两个排他参数 |
| mut_result_live | KRS-BORROW | 返回的排他借用尚未结束就读取原对象 |
| escaping | KRS-LIFETIME | 局部借用无法满足静态寿命 |

测试仅遮盖同一文件中其他函数的文本，保留源偏移，再追加 main 调用目标用例。负例核对 krs 错误码、Kotlin 主位置、没有生成 Rust 和未发布可执行文件。正例保留 Rust 源码与字节映射，负例写入 diagnostics.txt。[独立差分测试](../compiler/src/test/kotlin/dev/evilkt/krs/OwnershipTest.kt) 核对五种错误的 rustc 判定。箭头标明相关位置。实参级精度另见 [Unicode 回归](../compiler/src/test/kotlin/dev/evilkt/krs/ContractTest.kt)。

E1 通过外部 share 创建共享句柄，并显式调用 cloneShared 复制。直接赋值会移动句柄。

[models.rs](interop/models.rs) 是单独手写的 Rust 测试。它们验证 kgo 嵌套写回的可观察结果、kjs 列表和元素身份、kDart 局部属性引用与逃逸属性引用、RefCell 跨回调的重入冲突。Weak 只用于观察测试对象是否已释放。以上测试均没有翻译相邻项目的完整应用。

### 可选的 kZig 对照

把 kDart 书架里的 advance 函数体放进 [Effects.kt](interop/Effects.kt)。已构建同级 kZig CLI 时，可另行执行以下命令。

```sh
mkdir -p experiments/build/results/krs/zig
../kZig/tools/cli/build/install/kzig/bin/kzig compile experiments/interop/Effects.kt \
  -o experiments/build/results/krs/zig/effects.zig --emit-index
```

检查同目录 `effects.kzig.json` 的 hints。advance 应给出 `read=[0] write=[0] return=[0] publish=[] store=[]`，peek 应给出 `read=[0] write=[] return=[]`。这些事实可用于规划后续分析，当前未作为 krs 的输入。返回来源是参数 0，仍需进一步证明返回的是该对象本身。

## E2 · 历史对照，已弃用的自动共享推导

以下行为只在独立实验中重现。正式 krs 按值移动，拒绝以自动共享方式延长寿命。[M3](../docs/m3.md) 用原版输入验证拒绝行为，并提供[独立持有](../examples/closures/Main.kt)和[显式共享](../examples/shared/Main.kt)两个可运行版本。

[Books.kt](inference/Books.kt) 在原版 Kotlin/JVM 上可运行。[Infer.kt](src/test/kotlin/dev/evilkt/krs/inference/Infer.kt) 以 K2 的调用目标定位辅助函数，识别单字段读取和修改后精确返回原参数的函数体。它按分配点收集别名及独立带走对象的闭包，再生成私有实现。这里的 owners 只统计示例内独立逃逸的持有者。

| 函数 | 应选择的表示 |
|---|---|
| localAlias | book、other、returned 指向同一对象，调用时短暂借用 |
| deliver | 返回值直接移动 |
| reader | 唯一闭包带走对象 |
| controls | 两个闭包持有一个 Rc，可变进度用 Cell |
| independent | 两个对象分别移入闭包，写回调仍可使用 Cell |
| observers | 两个只读闭包共享 Rc，不需要 Cell |

原始输入依次输出 `42 42 42 42 40 42 44 40 7 7`，每个值一行。交换 controls 与 independent 的别名关系后，输出变为 `42 42 42 42 40 40 40 42 7 7`，共享的函数也必须交换。独立更改类、字段和辅助函数名时，原始结果应保持。检查 `books.rs`、`decisions.txt`、`jvm.txt` 和 `rust.txt`。

范围限于一个含可变 Int 的具体类、局部 val、单个无参闭包或由两个闭包构成的 Pair 等样例结构。未覆盖一般的分支合流、跨线程捕获和可重入任意回调。

## E3 · 整组持有循环对象

[Node.kt](cycles/Node.kt) 与 [Rings.kt](cycles/Rings.kt) 测试自环、双节点环、三节点环、运行时决定的边与返回入口，以及跨实例的身份判断。断边后保留的旧引用仍可读写，重新连接后身份保持。[正式区域分析](../docs/regions.md)使用固定容量存储和组内编号。输出 `Rings.rs` 无需引用计数、弱边、GC 或 unsafe。

两端预期输出 16 行，依次为 `true true false 17 10 20 10 true false true 42 10 true true false 5`。另用 [drop_test.rs](cycles/drop_test.rs) 验证返回时未提前析构、退出时正常析构，并重复构造和销毁 100,000 组双节点环。每轮检查累计析构数，最终为 200,000。计数器只在 Rust 测试构建中存在。

三个反例先通过 K2，再由正式所有权检查器在生成前拒绝。核对 `cycles/negative/diagnostics.txt` 和对应 Rust 文件缺失。

| 输入 | 诊断与位置 | 触发条件 |
|---|---|---|
| [BadStore](cycles/BadStore.kt) | KRS-CYCLE-01，第 3 行第 5 列 | 局部 child 可能通过外部 parent 逃逸 |
| [BadLink](cycles/BadLink.kt) | KRS-CYCLE-02，第 2 行第 5 列 | 两个输入的所有者关系未知 |
| [BadGrowth](cycles/BadGrowth.kt) | KRS-CYCLE-03，第 5 行第 9 列 | 跨迭代保存且无法证明容量或逐轮释放 |

[CycleTest](src/test/kotlin/dev/evilkt/krs/cycles/CycleTest.kt) 直接调用 KrsCompiler。生产源码与带析构计数的测试源码分别保存在 Rings.rs 和 lifetime.rs 中。额外的跨函数、容量、回调和资源用例见 [RegionTest](../compiler/src/test/kotlin/dev/evilkt/krs/RegionTest.kt)。
