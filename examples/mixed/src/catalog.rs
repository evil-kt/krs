pub struct Book {
    pub name: String,
    pub pages: i32,
}

impl Book {
    pub fn advance(&mut self, delta: i32) -> i32 {
        self.pages += crate::kt::adjust(delta);
        self.pages
    }

    pub fn title(&self) -> &str {
        &self.name
    }
}

pub fn label(book: &Book) -> String {
    format!("{} / {}", book.name, book.pages)
}

pub fn consume(text: String) -> i32 {
    text.len() as i32
}

pub fn identity<T: Copy>(x: T) -> T {
    x
}

#[cfg(any(target_pointer_width = "64", target_pointer_width = "32"))]
pub fn samples(n: i32) -> Vec<i32> {
    vec![n, n + 2]
}

#[cfg(target_pointer_width = "16")]
pub fn samples(_: i64) -> i32 {
    0
}

pub fn maybe(flag: bool) -> Option<i32> {
    flag.then_some(42)
}

pub fn audit(text: &str) {
    assert!(!text.is_empty());
}

pub fn copy_handle(book: &std::rc::Rc<Book>) -> std::rc::Rc<Book> {
    std::rc::Rc::clone(book)
}
