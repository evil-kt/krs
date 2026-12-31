use std::cell::Cell;
use std::rc::Rc;

struct Counter(Cell<i32>);

fn share(initial: i32) -> Rc<Counter> {
    Rc::new(Counter(Cell::new(initial)))
}

fn clone_shared(counter: &Rc<Counter>) -> Rc<Counter> {
    Rc::clone(counter)
}

fn increment(counter: &Rc<Counter>, by: i32) {
    counter.0.set(counter.0.get().wrapping_add(by));
}

fn pages(counter: &Rc<Counter>) -> i32 {
    counter.0.get()
}
