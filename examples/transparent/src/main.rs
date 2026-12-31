#![forbid(unsafe_code)]

mod book;

fn main() {
    let mut book = book::open(40);
    println!("{}", kotlin::progress(&mut book, 1));
    println!("{} / {}", kotlin::heading(&book), book.pages);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn round_trip() {
        let mut book = kotlin::create(40);
        let score = kotlin::progress(&mut book, 1);
        assert_eq!(score, if cfg!(feature = "bonus") { 52 } else { 42 });
        assert_eq!(book.pages, 42);
        assert!(std::ptr::eq(kotlin::heading(&book), book.title()));
        assert_eq!(kotlin::adjust(21), 42);
    }
}
