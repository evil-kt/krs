use mixed_shelf::{catalog::Book, kt};

fn main() {
    let mut book = Book {
        name: "海风".into(),
        pages: 40,
    };
    println!("{}", kt::progress(&mut book, 1));
    println!("{}", kt::owned(&book));
}
