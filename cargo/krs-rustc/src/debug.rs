//! Optional source-level debug locations. Rewrite only generated expressions,
//! keeping resolver/hygiene context and all hand-written Rust spans intact.
use rustc_ast::{
    Crate, Expr,
    mut_visit::{MutVisitor, walk_expr},
};
use rustc_span::{BytePos, FileName, Span, source_map::SourceMap};
use serde_json::Value;
use std::{collections::HashMap, path::Path};

struct Remap<'a> {
    sm: &'a SourceMap,
    ranges: Vec<(u32, u32, BytePos, BytePos)>,
}

impl MutVisitor for Remap<'_> {
    fn visit_expr(&mut self, e: &mut Expr) {
        walk_expr(self, e);
        let span = e.span;
        if span.is_dummy() {
            return;
        }
        let file = self.sm.lookup_source_file(span.lo());
        if !matches!(&file.name, FileName::Custom(n) if n=="krs-module") {
            return;
        }
        let (s, t) = (
            (span.lo() - file.start_pos).0,
            (span.hi() - file.start_pos).0,
        );
        if let Some(&(_, _, lo, hi)) = self
            .ranges
            .iter()
            .filter(|(a, b, _, _)| *a <= s && t <= *b)
            .min_by_key(|(a, b, _, _)| b - a)
        {
            e.span = Span::new(lo, hi, span.ctxt(), span.parent());
        }
    }
}

pub fn remap(sm: &SourceMap, krate: &mut Crate, result: &Value) {
    let mut files = HashMap::new();
    let mut inputs: Vec<_> = result["editor"]["inputs"]
        .as_array()
        .unwrap()
        .iter()
        .map(|input| {
            let path = input["path"].as_str().unwrap().to_owned();
            (
                path.clone(),
                path,
                input["text"].as_str().unwrap().to_owned(),
            )
        })
        .collect();
    // Only published SDK links refer to a physical source verified by K2.
    for link in result["editor"]["links"].as_array().unwrap() {
        if !link["declaration"]
            .as_str()
            .is_some_and(|d| d.starts_with("stdlib::"))
        {
            continue;
        }
        let path = link["target"]["path"].as_str().unwrap();
        let Some(name) = Path::new(path).file_name().and_then(|v| v.to_str()) else {
            continue;
        };
        let key = format!("<krs>/stdlib/{name}");
        if inputs.iter().any(|i| i.0 == key) {
            continue;
        }
        if let Ok(text) = std::fs::read_to_string(path) {
            inputs.push((key, path.to_owned(), text));
        }
    }
    for (key, path, original) in inputs {
        let path = path.as_str();
        if !Path::new(path).is_absolute()
            || std::fs::read_to_string(path).ok().as_deref() != Some(original.as_str())
        {
            continue;
        }
        let Ok(file) = sm.load_file(Path::new(path)) else {
            continue;
        };
        let mut offsets = Vec::with_capacity(original.len() + 1);
        for (i, c) in original.char_indices() {
            offsets.push(file.normalized_byte_pos(i as u32));
            if c.len_utf16() == 2 {
                offsets.push(file.normalized_byte_pos(i as u32));
            }
        }
        offsets.push(file.normalized_byte_pos(original.len() as u32));
        files.insert(key, offsets);
    }
    let mut ranges = Vec::new();
    for m in result["rust"]["mappings"].as_array().unwrap() {
        let site = &m["source"];
        let Some(offsets) = files.get(site["path"].as_str().unwrap()) else {
            continue;
        };
        let Some(&lo) = offsets.get(site["start"].as_u64().unwrap() as usize) else {
            continue;
        };
        let Some(&hi) = offsets.get(site["end"].as_u64().unwrap() as usize) else {
            continue;
        };
        ranges.push((
            m["start"].as_u64().unwrap() as u32,
            m["end"].as_u64().unwrap() as u32,
            lo,
            hi,
        ));
    }
    Remap { sm, ranges }.visit_crate(krate);
}
