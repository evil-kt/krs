# Kotlin API 来源

`../kotlin-2.5.0.tsv` 由 krs 的 `stdlib catalog` 命令从 `org.jetbrains.kotlin:kotlin-stdlib:2.5.0` 的 `common-sources` 包生成。输入摘要见清单首行。只提取 commonMain 中可见的顶层声明、源类型拼写和位置。无显式结果类型的条目记为下划线。统计不含类内成员或平台专有扩展。这里保留 Kotlin 的版权、许可与通知文件。

仓库保留未改动的 `kotlin-stdlib-2.5.0-common-sources.jar`，便于离线试编译和校对。许可证、版权与通知文件和源包同目录。公共 API 目录不含函数体。

`Numbers.kt` 与 `Math.kt` 是 krs 的可替换目标实现。内置索引标注 `kotlin` 的条目由上游声明经 krs 编译得到，保留输入声明的摘要与位置。标注 `rust` 的条目来自目标实现模板。随机数适配源自 Kotlin 2.5.0 的 Random 与 XorWowRandom 实现。生成步骤和具体范围见[验证说明](../../docs/stdlib.md)。
