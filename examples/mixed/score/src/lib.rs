#[cfg(not(feature = "bonus"))]
pub fn score(n: i32) -> i32 {
    n
}

#[cfg(feature = "bonus")]
pub fn score(n: i32) -> i32 {
    n + 10
}
