# Scalar math kernels

This directory contains the scalar Rust math code used by selected krs math overloads. The source is adapted from `rust-lang/libm` 0.2.16 in the locally installed Rust 1.99.1 source component, under `library/compiler-builtins/libm/src/math`.

The modules are named after their upstream files. krs retains the scalar implementations, uses checked indexing, supplies small helpers for word assembly and exponent scaling, and omits architecture dispatch, the no-panic macro and upstream unit tests. The generated module has no dependency on Cargo or a JDK.

The license and the upstream notices are preserved in [LICENSE.txt](LICENSE.txt) and [scalar.rs](scalar.rs). The Kotlin/JVM comparison uses the exact bit patterns observed on the tested toolchain. This is a finite differential test, with no claim of identical rounding for every input or architecture.
