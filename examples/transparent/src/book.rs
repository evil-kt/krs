use crate::kotlin::adjust;

type Pages = i32;

pub struct Book {
    pub pages: Pages,
    name: String,
}

macro_rules! define_title {
    ($name:ident) => {
        pub fn $name(&self) -> &str {
            &self.name
        }
    };
}

impl Book {
    pub fn advance(&mut self, n: Pages) {
        self.pages += adjust(n);
    }

    define_title!(title);
}

pub fn open(pages: Pages) -> Book {
    Book {
        pages,
        name: "海风".into(),
    }
}

#[cfg(feature = "bonus")]
pub fn score(pages: Pages) -> Pages {
    pages + 10
}

#[cfg(not(feature = "bonus"))]
pub fn score(pages: Pages) -> Pages {
    pages
}
