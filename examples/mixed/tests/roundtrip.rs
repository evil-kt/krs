use mixed_shelf::{catalog::Book, kt};

#[test]
fn same_book_and_borrowed_result() {
    let mut book = Book {
        name: "海风".to_owned(),
        pages: 40,
    };
    let score = kt::progress(&mut book, 1);
    assert_eq!(book.pages, 42);
    assert_eq!(score, if cfg!(feature = "bonus") { 52 } else { 42 });
    let heading = kt::heading(&book);
    assert!(std::ptr::eq(heading, book.name.as_str()));
    assert_eq!(kt::owned(&book), "海风 / 42");
    let kt::Report { pages, bytes } = kt::report(&book);
    assert_eq!((pages, bytes), (42, 11));
    let handle = std::rc::Rc::new(book);
    let other = kt::duplicate(&handle);
    assert!(std::rc::Rc::ptr_eq(&handle, &other));
}

#[test]
fn generic_and_optional_values() {
    assert_eq!(kt::adjust(21), 42);
    assert_eq!(kt::chosen(true), Some(42));
    assert_eq!(kt::chosen(false), None);
}
