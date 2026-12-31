#![forbid(unsafe_code)]
use kotlin::Price;

pub struct Adjustment {
    pub delta: i32,
}

thread_local! {
    static OBSERVED: std::cell::Cell<usize> = const { std::cell::Cell::new(0) };
    static DROPS: std::cell::Cell<i32> = const { std::cell::Cell::new(0) };
}

impl Drop for Price {
    fn drop(&mut self) {
        DROPS.set(DROPS.get() + 1);
    }
}

pub fn charge(price: &mut Price, adjustment: Adjustment) {
    OBSERVED.set(std::ptr::from_ref(price).addr());
    price.cents += adjustment.delta;
}

pub fn unused<T>(v: T) -> T {
    v
}

fn main() {
    let mut p = Price::new(39);
    p.reward(1);
    kotlin::applyFee(&mut p);
    println!("{}", p.cents);
    assert_eq!(kotlin::roundtrip(p).cents, 42);
}

#[test]
fn identity() {
    let mut p = Price::new(40);
    let address = std::ptr::addr_of!(p);
    kotlin::applyFee(&mut p);
    assert_eq!(address.addr(), OBSERVED.get());
    assert_eq!(p.cents, 42);
}

pub fn batch() -> Vec<Price> {
    vec![Price::new(38), Price::new(40)]
}
pub fn numbers() -> Vec<i32> {
    vec![40, 42]
}
pub fn maybe(n: i32) -> Option<i32> {
    Some(n)
}
pub fn read_slice(xs: &[i32]) -> i32 {
    xs[1]
}
pub fn boxed() -> Box<i32> {
    Box::new(2)
}
pub fn result(ok: bool) -> Result<i32, i64> {
    if ok { Ok(42) } else { Err(7) }
}
pub fn values() -> std::collections::HashMap<i32, i32> {
    [(1, 42)].into_iter().collect()
}
pub fn identity_copy<T: Copy>(v: T) -> T {
    v
}
#[test]
fn generics_and_containers() {
    assert_eq!(kotlin::inventory(), 42);
    assert_eq!(kotlin::echo::<i32>(42), 42);
    assert_eq!(kotlin::model::echo::<i32>(42), 42);
    let mut p = kotlin::echo(Price::new(40));
    kotlin::applyFee(&mut p);
    assert_eq!(p.cents, 42);
    assert_eq!(kotlin::choose(), Some(42));
    assert_eq!(kotlin::list(), vec![40, 42]);
    assert_eq!(kotlin::fault(), 7);
    assert_eq!(kotlin::converted().unwrap_err().message, "invalid price");
    assert_eq!(kotlin::lookup(), 42);
}

pub trait Measure {
    type Output;
    fn total(&self) -> Self::Output;
}

#[test]
fn both_traits() {
    fn generic<T: Measure<Output = i32>>(x: &T) -> i32 {
        x.total()
    }
    let price = Price::new(42);
    assert_eq!(generic(&price), 42);
    let printable: &dyn kotlin::Printable = &price;
    assert_eq!(printable.number(), 42);
}

#[test]
fn dependencies() {
    assert!(kotlin::validInitial());
    assert_eq!(
        kotlin::priceFor(40),
        if cfg!(feature = "bonus") { 42 } else { 40 }
    );
}

use std::sync::atomic::{AtomicI32, Ordering};

static CLEANUPS: AtomicI32 = AtomicI32::new(0);
static NATIVE_DROP: AtomicI32 = AtomicI32::new(0);
struct Guard;
impl Drop for Guard {
    fn drop(&mut self) {
        NATIVE_DROP.fetch_add(1, Ordering::SeqCst);
    }
}
pub async fn fetch(n: i32) -> i32 {
    let _guard = Guard;
    let mut ready = false;
    std::future::poll_fn(|cx| {
        if std::mem::replace(&mut ready, true) {
            std::task::Poll::Ready(n + 2)
        } else {
            cx.waker().wake_by_ref();
            std::task::Poll::Pending
        }
    })
    .await
}
pub fn cleanup() {
    CLEANUPS.fetch_add(1, Ordering::SeqCst);
}
#[test]
fn async_both_ways() {
    use std::future::Future;
    use std::task::{Context, Waker};
    assert_eq!(
        futures_lite::future::block_on(kotlin::load(40)).unwrap(),
        42
    );
    assert_eq!(CLEANUPS.load(Ordering::SeqCst), 1);
    assert_eq!(NATIVE_DROP.load(Ordering::SeqCst), 1);
    {
        let mut job = std::pin::pin!(kotlin::load(40));
        assert!(
            job.as_mut()
                .poll(&mut Context::from_waker(Waker::noop()))
                .is_pending()
        );
    }
    assert_eq!(CLEANUPS.load(Ordering::SeqCst), 2);
    assert_eq!(NATIVE_DROP.load(Ordering::SeqCst), 2);
    let error = futures_lite::future::block_on(kotlin::load(-1)).unwrap_err();
    assert_eq!(error.message, "bad");
    assert_eq!(CLEANUPS.load(Ordering::SeqCst), 3);
    assert_eq!(NATIVE_DROP.load(Ordering::SeqCst), 2);
}

pub fn reduce<F: FnMut(i32) -> i32>(mut transform: F) -> i32 {
    transform(20) + transform(21)
}
pub fn call_once<F: FnOnce(i32) -> i32>(transform: F) -> i32 {
    transform(40)
}

#[test]
fn callbacks() {
    assert_eq!(kotlin::callback(), 42);
    assert_eq!(kotlin::transform(40, |n| n + 2), 42);
    let f = kotlin::increase(2);
    assert_eq!(f(40), 42);
}

#[test]
fn namespaces_and_drop() {
    assert_eq!(kotlin::left::total() + kotlin::right::total(), 42);
    let receipt = kotlin::Receipt::new(Price::new(42));
    assert_eq!(receipt.price.cents, 42);
    let before = DROPS.get();
    let original = kotlin::model::Price::new(40);
    let returned = kotlin::model::roundtrip(original);
    assert_eq!(DROPS.get(), before);
    drop(returned);
    assert_eq!(DROPS.get(), before + 1);
}
