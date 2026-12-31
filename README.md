# krs

krs 用 Kotlin 语法编写遵循 Rust 所有权规则的程序。K2 负责名称和类型，krs 自己检查移动、借用和生命周期，Rust 工具链编译目标程序。

**非 Copy 值默认移动。** 调用点可省略借用符号。普通程序不会自动获得 GC、引用计数、内部可变性、克隆或锁。需要共享时通过显式 Rust API 创建和复制句柄。无法证明安全就报告 Kotlin 源码错误。

[所有权规则](docs/ownership.md) · [M5.5 双会话互操作](docs/m5.5.md) · [M5 Cargo 混编](docs/m5.md) · [M4 区域证明](docs/regions.md) · [M3 闭包和显式共享](docs/m3.md) · [M2 实现与验收](docs/m2.md) · [编译器设计](docs/design.md) · [Rust 契约](docs/m1.md) · [实施清单](TODO.md)

**M7 至 M12**　[标准库](docs/stdlib.md) 与[双向互操作、工作区和发行说明](docs/m7-m12.md)记录当前可执行的子集。可以直接查看 [Kotlin 集合](examples/collections/Main.kt)、[Rust 与 Kotlin 互调](examples/hybrid/src/)和[两个混合 crate](examples/workspace/)。

## 第一个程序

从源码构建需要 JDK 21 和独立的 kCore 源码。Gradle 默认从 `../kCore` 加载组合构建。如果两份源码不在同一父目录，可在运行 `./krs` 前设置 `export ORG_GRADLE_PROJECT_kcoreDir=/path/to/kCore`。所需模块见 [settings.gradle.kts](settings.gradle.kts)。

根目录的 `./krs` 使用 Gradle Wrapper 增量构建。独立检查无需 rustc。目标编译需要支持 Rust 2024 edition 的 rustc 和本机链接器。

```kotlin
class Book(var pages: Int)

fun read(book: Book) = book.pages
fun advance(book: Book, by: Int) { book.pages += by }

fun main() {
    val first = Book(40)
    advance(first, 2)
    val second = first
    println(read(second))
    // println(read(first)) 会报 KRS-MOVED
}
```

[完整例子](examples/ownership/Main.kt) 同时演示循环与跨函数转移，执行后输出 42。

```sh
./krs check examples/ownership
./krs check examples/ownership --verify-rust
./krs compile examples/ownership -o build/krs/ownership.rs
./krs compile examples/ownership -o build/krs/ownership
./build/krs/ownership
```

| 命令 | 所做的检查 | 成功结果 |
|---|---|---|
| `check` | K2、支持范围、契约结构与 krs 所有权检查 | 不生成 Rust，不启动 rustc |
| `check --verify-rust` | 再用 rustc 检查生成的 crate 和原生契约实现 | 不发布文件 |
| `compile -o app.rs` | 包含 rustc 验证 | 发布单文件 Rust 源码 |
| `compile -o app` | 包含编译、链接 | 发布本机可执行文件 |

不指定输出路径时，compile 写到 `build/krs/app`。输入可包含多个 Kotlin 文件或目录。失败不替换上次成功的文件。详见[命令与可嵌入 API](docs/m0.md)。

## 在同一个 crate 中混编 Kotlin 与 Rust

### M7 至 M12 · 类型、Trait、依赖与异步

```sh
rustup toolchain install nightly-2026-12-26 --profile minimal --component rustc-dev,llvm-tools,rustfmt,clippy
./krs cargo test examples/hybrid --ast --locked
./krs cargo test examples/hybrid --ast --locked --features bonus
./krs cargo build examples/workspace --workspace --ast --locked
./examples/workspace/target/debug/client
```

Rust 构造 Kotlin 的 `Price`，通过泛型算法和 trait 对象访问它。Kotlin 从 Cargo 依赖导入函数，移动集合元素，并在挂起函数中等待 Rust Future。Rust 测试还验证提前丢弃 Future 时的清理。[测试入口](examples/hybrid/src/main.rs) 和 [Kotlin 实现](examples/hybrid/src/Price.kt) 均为实际编译输入。

### M5.5 · 自动发现声明的 Nightly 实验

[透明书架](examples/transparent/src/) 把 `.kt` 和 `.rs` 放在同一份 `src/` 下。Rust 直接调用 `kotlin::progress(&mut book, 1)`。Kotlin 导入 `rust.Book` 后可以调用 `book.advance(amount)`、读取 `book.pages`。包里无需配置绑定清单、构建脚本或生成文件引用。

```sh
rustup toolchain install nightly-2026-12-26 --profile minimal --component rustc-dev,llvm-tools,rustfmt
./krs cargo run examples/transparent --ast --locked
./krs cargo test examples/transparent --ast --locked --features bonus
./gradlew :compiler:astTest
```

用 `--ast` 选择双会话驱动。第一轮在名称解析后提取 Rust 类型，第二轮注入 Kotlin 实现并执行 Rust 的完整检查。[M5.5 说明](docs/m5.5.md) 记录了支持范围、诊断和缓存规则。

### M5 · 显式声明的 Stable 入口

```sh
./krs cargo build examples/mixed --locked
./krs cargo test examples/mixed --features bonus --locked
./krs cargo run examples/mixed --locked
```

[混合书架](examples/mixed/Cargo.toml) 的 Rust 代码调用 Kotlin 的 `progress`，Kotlin 借用原来的 `Book` 调用 Rust 方法，方法再调用 Kotlin 的 `adjust`。默认运行依次输出 `42` 和 `海风 / 42`。启用 `bonus` 后，原生依赖把返回的分数改成 52，书的页数仍为 42。

构建后也可以直接运行 `cargo test --manifest-path examples/mixed/Cargo.toml --locked`。构建脚本、导入导出、增量复用、失败隔离和编辑器配置见 [M5 说明](docs/m5.md)。

## 对象与原生调用

```sh
./krs compile examples/identity -o build/krs/identity
./build/krs/identity
./krs compile examples/native --contract examples/native/reader.json -o build/krs/reader
./build/krs/reader
```

[对象示例](examples/identity/Main.kt) 区分身份、结构相等与移动。[书架示例](examples/native/Main.kt) 借用并修改一本书，再读另一本书，输出 `42 11 7 7`。原生接口使用[契约 v1](docs/m1.md)。独立检查信任契约描述，只有 Rust 工具链能验证对应的手写实现。

## 闭包与显式共享

```sh
./krs compile examples/closures -o build/krs/closures
./build/krs/closures
./krs compile examples/shared --contract examples/shared/counter.json -o build/krs/shared
./build/krs/shared
```

[普通闭包](examples/closures/Main.kt)演示同步借用、返回计数器、两个独立持有者和绑定属性，输出 `42 43 45 7 42`。[显式共享](examples/shared/Main.kt)通过手写 Rust 的 share 和 cloneShared 接口共享状态，输出 `40 42 44`。直接赋值会移动句柄。闭包调用权限、对象字段中的独占 Box 和当前边界见 [M3 说明](docs/m3.md)。

当前支持受限的 final 类、data class、可空字段、访问器、下标、局部 val/var、分支、while、do…while、提前返回、顶层函数、Lambda 与绑定属性引用。支持可静态分组的递归布局，以及 [M6](docs/m6.md) 描述的异常、协程和跨线程子集。

## 无 GC 的循环引用

```sh
./krs check examples/regions --dump-regions
./krs compile examples/regions -o build/krs/regions
./build/krs/regions
```

[区域示例](examples/regions/Main.kt) 通过 connect 建立双向链接，分别验证两个入口、断边后旧引用和闭包移交，依次输出 `true true 42 44`。节点存储由单个所有者持有，组内链接保存编号。没有 GC、弱引用或隐式共享。无法证明共同寿命、有限容量或完整移交时，直接在 Kotlin 使用处报错。容量、预留槽位与保守拒绝规则见 [M4 说明](docs/regions.md)。

## 异常、挂起和取消

```kotlin
import krs.concurrent.*

suspend fun work() {
    try {
        yieldNow()
        println("resumed")
    } finally {
        println("cleanup")
    }
}

fun main() {
    val completed = runTask(cancelAfter = 1) { work() }
    println(completed)
}
```

第一次真正挂起后请求取消。程序运行清理代码，依次输出 `cleanup` 和 `false`。需要换线程恢复时使用 `runMigrating`。跨线程传递前检查 `Send` 和 `Sync`，借用仍然活跃且无法证明可跨挂起时直接报错。

```sh
./krs check examples/lifetimes
./krs compile examples/lifetimes -o build/krs/lifetimes
./build/krs/lifetimes
```

[完整示例](examples/lifetimes/Main.kt) 还演示异常传播、短借用和对象移交。[M6 说明](docs/m6.md) 列出协作式取消的执行顺序、线程边界、可用的异常类型和拒绝条件。

## 标准库

[4,831 项逐声明验证](docs/stdlib-2.5.0/README.md)分别统计 Kotlin 官方源码复用、Rust 实现、未通过项和类型签名。[混合调用示例](examples/verified/Main.kt)在一个 Kotlin 程序中使用数组、惰性序列、随机数、原子操作和异常处理。

[平台示例](examples/stdlib-platform/Main.kt)展示码点、时长、十六进制格式、带种子的随机数和文本分块。可查看[平台排除项](docs/stdlib-2.5.0/platform.tsv)与[类型签名测试](docs/stdlib-2.5.0/types.tsv)。

[291 个类型的成员对照](docs/stdlib-2.5.0/members/README.md)另外记录 1,986 项构造器、属性、成员函数和枚举项。1,921 项验证了运行行为，38 项验证了编译期用法，27 项验证了两端的拒绝诊断。[组合示例](examples/stdlib-members/Main.kt)在同一程序中使用双端队列、原子变量、测试时钟、UUID 和 Base64。详细限制见[实验范围](docs/stdlib.md#当前实验的支持边界)。

```sh
./krs stdlib stdlib -o build/krs/stdlib.json
./krs compile examples/stdlib --stdlib build/krs/stdlib.json -o build/krs/numbers
./build/krs/numbers
./krs compile examples/verified -o build/krs/verified
./build/krs/verified
./krs compile examples/stdlib-platform -o build/krs/platform-stdlib
./build/krs/platform-stdlib
./krs compile examples/collections -o build/krs/collections
./build/krs/collections
```

第一个程序用别名调用标准库 `maxOf`，再调用同名用户函数，依次输出 42、40。省略 `--stdlib` 使用随发行版提供的实现。可选 `--capability core|alloc|std` 限制可用的目标能力，默认 std。详见[支持范围](docs/m7-m12.md)。

## 构建与测试

```sh
./gradlew check
./gradlew :compiler:test --tests '*OwnershipTest'
./gradlew :compiler:test --tests '*ClosureTest'
./gradlew :compiler:test --tests '*RegionTest'
./gradlew :compiler:test --tests '*CargoTest'
./gradlew :compiler:test --tests '*LifecycleTest'
./gradlew :compiler:test --tests '*StandardLibraryTest'
./gradlew :experiments:test --tests '*LifecycleExperimentTest'
cargo test --manifest-path cargo/krs-build/Cargo.toml --locked
./gradlew :experiments:test --tests '*CycleTest'
./gradlew :experiments:test --tests '*InteropTest'
python3 tools/test-interop.py
```

全套测试需要 Cargo、rustc 和 rustfmt。Gradle 组合构建直接使用相邻 kCore。首次解析依赖需要网络，缓存齐全可加 `--offline`。位置不同可传 `-PkcoreDir=/path/to/kCore`。报告位于 `compiler/build/reports/tests/test/index.html` 和 `experiments/build/reports/tests/test/index.html`。

## 许可证

krs 采用 [Apache License 2.0](LICENSE)。第三方代码保留各自的许可证与版权声明，详见 [Kotlin 标准库](stdlib/upstream/) 和 [libm](stdlib/rust/libm/LICENSE.txt)。
