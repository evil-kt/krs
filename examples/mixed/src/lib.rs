#![forbid(unsafe_code)]

pub mod catalog;

pub mod kt {
    include!(concat!(env!("OUT_DIR"), "/krs.rs"));
}
