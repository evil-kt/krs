// UTF-8 fixture for the source map. Each shelf owns two separate books.
struct Book(i32);
struct Shelf(Vec<Book>);

impl Shelf {
    fn at(&mut self, index: i32) -> &mut Book {
        &mut self.0[index as usize]
    }

    fn append(&mut self) {
        self.0.push(Book(0));
    }
}

impl Book {
    fn advance(&mut self, n: i32) {
        self.0 += n;
    }
    fn pages(&self) -> i32 {
        self.0
    }
}

fn library() -> Shelf {
    Shelf(vec![Book(11), Book(40)])
}

#[derive(Clone, Copy)]
struct Ticket(i32);
fn stamp() -> Ticket {
    Ticket(7)
}
fn number(t: Ticket) -> i32 {
    t.0
}
