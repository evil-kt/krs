use std::{cell::Cell, rc::Rc};
struct Book {
    title: String,
    read: i64,
}
fn fresh() -> Book {
    Book {
        title: String::from("海风来信"),
        read: 40,
    }
}
fn title(b: &Book) -> &str {
    &b.title
}
fn advance(b: &mut Book, amount: i64) -> &mut Book {
    b.read += amount;
    b
}
fn check_read(b: &Book, n: i64) {
    assert_eq!(b.read, n)
}
fn check_title(s: &str) {
    assert_eq!(s, "海风来信")
}
fn finish(b: Book) {
    drop(b)
}
fn update_both(a: &mut Book, b: &mut Book) {
    a.read += 1;
    b.read += 1;
}
fn retain(_s: &'static str) {}

struct SharedBook {
    title: String,
    read: Cell<i64>,
}
struct Position(Rc<SharedBook>);
fn share(b: Book) -> Rc<SharedBook> {
    Rc::new(SharedBook {
        title: b.title,
        read: Cell::new(b.read),
    })
}
fn position(b: &Rc<SharedBook>) -> Position {
    Position(Rc::clone(b))
}
fn set_read(p: &Position, n: i64) {
    p.0.read.set(n);
}
fn check_shared(b: &SharedBook, n: i64) {
    assert_eq!(b.read.get(), n);
    check_title(&b.title);
}

fn clone_shared(book: &Rc<SharedBook>) -> Rc<SharedBook> {
    Rc::clone(book)
}
