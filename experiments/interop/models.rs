// Handwritten Rust models of observable behavior from the neighboring projects.
// These are independent of the Kotlin call projection in Probe.kt.
#![forbid(unsafe_code)]
use std::{
    cell::{Cell, RefCell},
    collections::HashMap,
    rc::Rc,
};

#[test]
fn kgo_nested_field_update_needs_no_player_clone() {
    struct Vec2 {
        x: i32,
        y: i32,
        owner: String,
    }
    struct Player {
        position: Vec2,
        name: String,
    }
    let mut players = HashMap::from([(
        1,
        Player {
            position: Vec2 {
                x: 10,
                y: 4,
                owner: "server".into(),
            },
            name: "Ada".into(),
        },
    )]);
    let before_x = players[&1].position.x;
    let calls = Cell::new(0);
    let key = || {
        calls.set(calls.get() + 1);
        1
    };
    let delta = |n| n * 2;
    for amount in [3, 2] {
        let k = key();
        players.get_mut(&k).unwrap().position.x += delta(amount);
    }
    let p = &players[&1];
    assert_eq!(
        (calls.get(), before_x, p.position.x, p.position.y),
        (2, 10, 20, 4)
    );
    assert_eq!((&*p.name, &*p.position.owner), ("Ada", "server"));
}

#[test]
fn kjs_bookstore_shared_list_and_row() {
    struct Row {
        id: i32,
        title: RefCell<String>,
    }
    struct Store<'a>(&'a RefCell<Vec<Rc<Row>>>);
    impl Store<'_> {
        fn find(&self, id: i32) -> Rc<Row> {
            Rc::clone(self.0.borrow().iter().find(|book| book.id == id).unwrap())
        }
        fn rename(&self, id: i32, text: &str) {
            self.find(id).title.replace(text.into());
        }
    }
    let row = |id, title: &str| {
        Rc::new(Row {
            id,
            title: RefCell::new(title.into()),
        })
    };
    let books = RefCell::new(vec![row(1, "Kotlin"), row(2, "JavaScript")]);
    let store = Store(&books);
    let first = store.find(1);
    assert!(Rc::ptr_eq(&first, &books.borrow()[0]));
    store.rename(1, "TS");
    assert_eq!(&*first.title.borrow(), "TS");
    first.title.replace("FIR".into());
    assert_eq!(&*books.borrow()[0].title.borrow(), "FIR");
    books.borrow_mut().clear();
    books.borrow_mut().push(row(4, "kjs"));
    assert!(Rc::ptr_eq(&store.find(4), &books.borrow()[0]));
    assert_eq!(&*first.title.borrow(), "FIR");
}

#[test]
fn kdart_non_escaping_property_can_stay_on_stack() {
    struct Book {
        read: Cell<i64>,
    }
    fn advance(b: &Book, n: i64) -> &Book {
        b.read.set(b.read.get() + n);
        b
    }
    fn position(b: &Book) -> &Cell<i64> {
        &b.read
    }
    let book = Book {
        read: Cell::new(40),
    };
    let returned = advance(&book, 2);
    assert!(std::ptr::eq(&book, returned));
    assert_eq!(book.read.get(), 42);
    let pos = position(returned);
    pos.set(44);
    assert_eq!(book.read.get(), 44);
    pos.set(42);
    assert_eq!(returned.read.get(), 42);
}

#[test]
fn kdart_escaped_position_retains_exact_object_until_last_handle_drops() {
    struct Book {
        read: Cell<i64>,
    }
    let (set, get, weak) = {
        let b = Rc::new(Book {
            read: Cell::new(40),
        });
        let get = Rc::clone(&b);
        let set = Rc::clone(&b);
        (
            move |n| set.read.set(n),
            move || get.read.get(),
            Rc::downgrade(&b),
        )
    };
    set(44);
    assert_eq!(get(), 44);
    assert_eq!(weak.upgrade().unwrap().read.get(), 44);
    drop((get, set));
    assert!(weak.upgrade().is_none());
}

#[test]
fn refcell_cannot_hold_a_write_across_a_reentrant_callback() {
    let book = RefCell::new(40);
    let callback = || book.try_borrow_mut().is_ok();
    let mut guard = book.borrow_mut();
    *guard += 2;
    assert!(!callback());
    drop(guard);
    assert!(callback());
}
