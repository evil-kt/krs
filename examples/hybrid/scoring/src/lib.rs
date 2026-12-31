mod pricing {
    pub fn compute(n: i32) -> i32 {
        n + if cfg!(feature = "bonus") { 2 } else { 0 }
    }
}
pub use pricing::compute as score;
#[allow(dead_code)]
fn hidden(n: i32) -> i32 {
    n
}
