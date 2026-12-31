use std::rc::Rc;
use std::sync::atomic::{AtomicI32, Ordering};

struct Handle(i32);
static COPIES: AtomicI32 = AtomicI32::new(0);

fn share(n: i32) -> Rc<Handle> {
    Rc::new(Handle(n))
}
fn duplicate(h: &Rc<Handle>) -> Rc<Handle> {
    COPIES.fetch_add(1, Ordering::Relaxed);
    Rc::clone(h)
}
fn value(h: &Rc<Handle>) -> i32 {
    h.0
}
fn copies(seed: &Rc<Handle>) -> i32 {
    assert_eq!(Rc::strong_count(seed), 1);
    COPIES.load(Ordering::Relaxed)
}
