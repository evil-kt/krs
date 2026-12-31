// Seeded Kotlin Random(Int) compatibility. Port of the state transition and
// bounded draw in commonMain/kotlin/random/{XorWowRandom,Random}.kt, 2.5.0.
// Copyright 2010-2018 JetBrains s.r.o. and Kotlin Programming Language contributors.
// Apache-2.0, see ../upstream/LICENSE.txt. Rust port for krs.
fn __krs_word(state: &mut [u32; 6]) -> u32 {
    let [x, y, z, w, v, addend] = *state;
    let a = x ^ (x >> 2);
    let next = a ^ (a << 1) ^ v ^ (v << 4);
    let addend = addend.wrapping_add(362437);
    *state = [y, z, w, v, next, addend];
    next.wrapping_add(addend)
}

fn __krs_seed(value: i64) -> [u32; 6] {
    let lo = value as u32;
    let hi = (value >> 32) as u32;
    let mut state = [lo, hi, 0, 0, !lo, (lo << 10) ^ (hi >> 4)];
    for _ in 0..64 {
        __krs_word(&mut state);
    }
    state
}

fn __krs_draw(state: &mut [u32; 6], n: usize) -> usize {
    debug_assert!(n > 0 && n <= i32::MAX as usize);
    if n.is_power_of_two() {
        let word = __krs_word(state);
        return word.checked_shr(32 - n.ilog2()).unwrap_or(0) as usize;
    }
    loop {
        let bits = (__krs_word(state) >> 1) as usize;
        let rest = bits % n;
        if bits - rest + n - 1 <= i32::MAX as usize {
            return rest;
        }
    }
}

// Offsets for inclusive signed and unsigned ranges. Keep the width wide
// enough for the complete u64 domain (2^64 choices).
fn __krs_draw_range(state: &mut [u32; 6], width: u128, wide: bool) -> u64 {
    if !wide && width <= i32::MAX as u128 {
        return __krs_draw(state, width as usize) as u64;
    }
    let word64 = |s: &mut [u32; 6]| {
        ((__krs_word(s) as u64) << 32).wrapping_add(__krs_word(s) as i32 as u64)
    };
    if width == 1u128 << 64 {
        return word64(state);
    }
    if width.is_power_of_two() {
        let bits = width.ilog2();
        if bits <= 32 {
            return __krs_word(state).checked_shr(32 - bits).unwrap_or(0) as u64;
        }
        return (((__krs_word(state) as u64) >> (64 - bits)) << 32) | __krs_word(state) as u64;
    }
    let domain = if wide { 1u128 << 64 } else { 1u128 << 32 };
    let limit = if width < domain / 2 { domain / 2 } else { domain };
    loop {
        let word = if wide { word64(state) } else { __krs_word(state) as u64 };
        let value = (word as u128) >> u32::from(limit != domain);
        if value < limit - limit % width {
            return (value % width) as u64;
        }
    }
}
