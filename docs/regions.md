# M4 · 无 GC 的循环引用与区域证明

[所有权规则](ownership.md) · [实施清单](../TODO.md#m4) · [完整示例](../examples/regions/Main.kt) · [正式回归](../compiler/src/test/kotlin/dev/evilkt/krs/RegionTest.kt) · [E3 对照](../experiments/src/test/kotlin/dev/evilkt/krs/cycles/CycleTest.kt)

**节点可以相互引用，整组存储只有一个所有者。** krs 在生成 Rust 之前对独立 IR 做区域分析。编译器必须证明链接的来源、所有者的期限、容量上界和移交路径。无法证明时，check 和 compile 都在 Kotlin 使用处报告错误。目标代码无需 GC、循环收集器、弱引用、引用计数或 unsafe。

## 运行

```sh
./krs check examples/regions --dump-regions
./krs compile examples/regions -o build/krs/regions
./build/krs/regions
./krs compile examples/regions -o build/krs/regions.rs
```

示例输出 `true true 42 44`，每个值一行。前两行验证断边前保存的入口仍然指向原节点。后两行来自带走整个区域的计数器闭包。

```kotlin
class Node(var value: Int) {
    var next: Node? = null
}

fun connect(a: Node, b: Node) {
    a.next = b
    b.next = a
}

fun edges(): Pair<Node, Node> {
    val first = Node(40)
    val second = Node(2)
    connect(first, second)
    return Pair(first, second)
}
```

编译器把两个局部分配放在同一区域。connect 接收一次区域借用和两个编号，写入时排他借用整个区域。edges 返回区域所有者和两个入口编号。调用者解构返回值只取出入口，存储只有一份。

## 哪些操作会移动对象

| 代码 | 所有权行为 |
|---|---|
| `val other = node` | 普通非 Copy 绑定仍然移动。后续使用 node 会得到 KRS-MOVED。 |
| `a.next = b` | 仅对已证明同组的递归字段保存编号。b 仍可用。 |
| `val saved = a.next!!` | 取出当前链接指向的编号。随后将 a.next 置空或改写不会改变 saved。显式断言遇空仍会失败。 |
| `return if (flag) a else b` | 运行时选择入口，整个所有者随返回值转移。 |
| `Pair(a, b)`、`arrayOf(a, b)` | 为同组节点保存多个入口。容器本身的移动与借用仍遵守 M2。 |
| `return { a.value + b.value }` | 当 a 和 b 同组时，闭包带走该区域一次。其他入口随后失效。 |

`===` 同时考虑区域实例和节点编号。两次工厂调用中的 0 号节点互不相同。普通类的 == 与身份一致。data class 可将递归链接放在类体中，结构相等只比较主构造器属性。复制时类体链接重新初始化。参与结构相等的递归主构造器字段尚不支持。

## 编译器如何证明

1. [Regions.kt](../compiler/src/main/kotlin/dev/evilkt/krs/ownership/Regions.kt) 在声明的字段图中求强连通分量。自递归或互递归类型只提供候选布局。检查哪些字段可以改成有类型的可空链接，拒绝未证明的内联递归或跨组字段。
2. [RegionProof.kt](../compiler/src/main/kotlin/dev/evilkt/krs/ownership/RegionProof.kt) 为构造、参数和返回区域的调用分配独立来源。跟踪字段、容器、条件、入口和调用参数，保守合并相关的本地分配。已移交的工厂结果保持独立，不能仅因类型相同就合组。
3. 多入口帮助函数需要在闭合模块里有从 main 到达的调用，且实际参数可以共用一个所有者。读写需求沿调用图传播。没有调用证据的外部参数不能互相保存。递归调用关系本身不会产生节点环。循环依赖的工厂容量若无法求出则拒绝。
4. 直接链接改为编号后，再检查对象保留闭包、闭包持有区域所形成的强边。自回指和多个所有者通过回调形成的强环都拒绝。原生函数不能获得脱离所有者的节点编号。
5. [Flow.kt](../compiler/src/main/kotlin/dev/evilkt/krs/ownership/Flow.kt) 与 [Check.kt](../compiler/src/main/kotlin/dev/evilkt/krs/ownership/Check.kt) 联合检查普通移动和区域转移。通过其他入口修改同一区域时也会检查活跃的捕获借用。一个局部闭包可以一起借用多个入口。两个逃逸闭包不能分别拿走同一个区域。

## 容量、释放与代价

每个无循环的构造点至多贡献一个槽。条件分支可以把互斥路径的容量相加，给出保守上界。循环有两种受支持的情况。

- **逐轮释放。** 只在本轮内部关联的节点在循环体中构造所有者。离开本轮时销毁所有已初始化节点，下一轮使用新区域。迭代次数可以是未知的运行时参数。
- **跨轮保留。** 例如循环前紧邻 `var i = 0`，条件为 `i < 4`，每轮将一个新节点连到外部 root，末尾无条件执行一次 `i++`。编译器验证计数器、常量边界、步长、回绕风险和循环体操作，给出 1 + 4 = 5 个节点的上界。不能证明步数或迭代独立性时拒绝。

[RegionStorage.kt](../compiler/src/main/kotlin/dev/evilkt/krs/backend/RegionStorage.kt) 为每种参与布局的节点生成固定长度的 Option 数组。节点进入下一个未用槽，区域存活期间不复用编号。断边可能让节点比最后一次读取活得更久。析构时依据实际构造次数逆序取出并销毁节点，释放过程不遍历链接。提前返回和 continue 都走 Rust 作用域清理。区域可以拥有不可变的原生 OWNED 资源字段，禁止单独移走这些字段或将其借给要求静态寿命的接口。

CLI 的 `--dump-regions` 和 [CompileResult.regions](../compiler/src/main/kotlin/dev/evilkt/krs/Api.kt) 提供以下信息。

| 字段 | 说明 |
|---|---|
| function、group | 函数和本次分析的局部分组编号 |
| types | 一个布局族中的具体节点类型 |
| capacity | 同一区域内最多构造的节点总数。借入时由调用方提供 |
| slots / storageSlots | 实际预留的数组槽位总数，即 capacity × 类型数 |
| lifetime | scope、iteration、returned、captured 或 borrowed |
| origins、links | 构造或传入位置，以及导致同组约束的来源区间 |

对容量 N 的布局，节点数组的字节上界是 N 乘以各类型 Option 槽大小之和，另有计数器、对齐和可能的移动临时值。报告按节点和槽位计量，不给出任意原生资源内部的堆占用。固定数组可能占用较多栈空间，检查成功不保证目标机器的内存充足。

## 失败诊断和边界

| 代码 | 触发条件 |
|---|---|
| KRS-CYCLE | 无法索引的递归布局，或普通回调直接捕获持有者 |
| [KRS-CYCLE-01](../experiments/cycles/BadStore.kt) | 将局部节点保存进借入区域，缺少所有者移交 |
| [KRS-CYCLE-02](../experiments/cycles/BadLink.kt) | 参数缺少同组证据，或试图连接独立的已返回区域 |
| [KRS-CYCLE-03](../experiments/cycles/BadGrowth.kt) | 无法证明有限容量、逐轮销毁或递归工厂上界 |
| KRS-CYCLE-04 | 裸入口逃逸、重复转移、闭包强环、资源寿命或其他存储证明失败 |

当前只支持单模块、单线程、可空的组内递归字段和可验证的固定布局。每个帮助函数的区域参数要求共用一个区域。独立工厂结果的再合并、复杂循环归纳、循环条件中的区域分配、回调内部新建区域、跨区域属性句柄和未经支持的外部持有会被保守拒绝。不会为通过检查插入弱边、深拷贝、共享堆或动态找环逻辑。

## 验收

```sh
./gradlew :compiler:test --tests '*RegionTest'
./gradlew :experiments:test --tests '*CycleTest'
./gradlew check
```

E3 直接调用正式编译器，将 16 行结果与 JVM 对比。测试在生成的 Rust 上单独挂接 [drop_test.rs](../experiments/cycles/drop_test.rs)，十万次构造并销毁双节点环，每轮检查析构累计数，最终为 200,000。计数器不进入正常构建。三个负例在没有 rustc 的情况下也能得到具体诊断和相关位置，且不产生目标文件。
