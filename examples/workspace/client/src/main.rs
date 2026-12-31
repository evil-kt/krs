fn total() -> i32 {
    let mut value = prices::kotlin::Price::new(prices::initial());
    kotlin::adjust(&mut value);
    value.cents
}

fn main() {
    println!("{}", total());
}

#[test]
fn same_type_across_packages() {
    assert_eq!(total(), 42);
}
