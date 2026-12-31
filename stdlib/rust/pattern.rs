// Index-based matching of the regular subset accepted by patternLiteral.
// Each atom is evaluated once at each scalar boundary. No recursive search.
#[derive(Debug)]
struct __KrsPattern {
    source: &'static str,
    literal: bool,
    atoms: &'static [(&'static [(u32, u32)], bool, char)],
    start: bool,
    end: bool,
    fold_case: bool,
    group: Option<&'static str>,
}
impl __KrsPattern {
    fn spans(&self, text: &str, full: bool) -> Vec<(usize, usize)> {
        let chars: Vec<_> = text.char_indices().collect();
        let n = chars.len();
        let mut tail: Vec<_> = (0..=n)
            .map(|k| (!self.end || k == n).then_some(k))
            .collect();
        let mut next = vec![None; n + 1];
        for &(ranges, invert, count) in self.atoms.iter().rev() {
            let optional = count == '*' || count == '?';
            let repeat = count == '*' || count == '+';
            next[n] = if optional { tail[n] } else { None };
            for i in (0..n).rev() {
                let c = chars[i].1;
                let includes = |ch: char| {
                    ranges
                        .iter()
                        .any(|&(lo, hi)| lo <= ch as u32 && (ch as u32) <= hi)
                };
                let hit = includes(c)
                    || self.fold_case
                        && (c.to_uppercase().any(includes) || c.to_lowercase().any(includes));
                let accepted = if hit != invert {
                    if repeat {
                        next[i + 1].or(tail[i + 1])
                    } else {
                        tail[i + 1]
                    }
                } else {
                    None
                };
                next[i] = if optional {
                    accepted.or(tail[i])
                } else {
                    accepted
                };
            }
            std::mem::swap(&mut next, &mut tail);
        }
        let offset = |i: usize| chars.get(i).map_or(text.len(), |it| it.0);
        let mut spans = Vec::new();
        let mut i = 0;
        while i < n {
            if let Some(j) = tail[i] {
                if !full || i == 0 && j == n {
                    spans.push((offset(i), offset(j)));
                }
                i = j;
            } else {
                i += 1;
            }
            if full || self.start {
                break;
            }
        }
        spans
    }
    fn replace(&self, text: &str, once: bool, mut f: impl FnMut(&str) -> String) -> String {
        let mut result = String::new();
        let mut start = 0;
        for (a, b) in self.spans(text, false) {
            result.push_str(&text[start..a]);
            result.push_str(&f(&text[a..b]));
            start = b;
            if once {
                break;
            }
        }
        result.push_str(&text[start..]);
        result
    }
    fn parts(&self, text: &str, limit: i32) -> Result<Vec<String>, ()> {
        if limit < 0 {
            return Err(());
        }
        let mut result = Vec::new();
        let mut start = 0;
        for (a, b) in self.spans(text, false) {
            if limit != 0 && result.len() + 1 >= limit as usize {
                break;
            }
            result.push(text[start..a].to_owned());
            start = b;
        }
        result.push(text[start..].to_owned());
        Ok(result)
    }
}

#[derive(Debug)]
struct __KrsMatch {
    group: Option<&'static str>,
    value: String,
    range: (i32, i32),
    rest: std::vec::IntoIter<(String, i32)>,
}
impl __KrsMatch {
    fn item(group: Option<&'static str>, value: String, start: i32) -> Self {
        let end = start + value.encode_utf16().count() as i32 - 1;
        Self {
            group,
            value,
            range: (start, end),
            rest: Vec::new().into_iter(),
        }
    }
    fn next_match(mut self) -> Option<Self> {
        let (s, i) = self.rest.next()?;
        let mut next = Self::item(self.group, s, i);
        next.rest = self.rest;
        Some(next)
    }
    fn group_item(&self) -> Self {
        Self::item(None, self.value.to_owned(), self.range.0)
    }
}
impl __KrsPattern {
    fn results(
        &self,
        text: &str,
        offset: i32,
        at: bool,
        entire: bool,
    ) -> Result<Vec<(String, i32)>, ()> {
        if offset < 0 {
            return Err(());
        }
        let mut units = 0;
        let mut byte = 0;
        for c in text.chars() {
            if units == offset {
                break;
            }
            units += c.len_utf16() as i32;
            byte += c.len_utf8();
        }
        if units != offset {
            return Err(());
        }
        if self.start && byte != 0 {
            return Ok(Vec::new());
        }
        let mut found = vec![];
        let mut last = byte;
        for (a, b) in self.spans(&text[byte..], entire) {
            if at && a != 0 {
                break;
            }
            units += text[last..byte + a].encode_utf16().count() as i32;
            found.push((text[byte + a..byte + b].to_owned(), units));
            last = byte + a;
        }
        Ok(found)
    }
    fn find_match(
        &self,
        text: &str,
        offset: i32,
        at: bool,
        entire: bool,
    ) -> Result<Option<__KrsMatch>, ()> {
        let mut rest = self.results(text, offset, at, entire)?.into_iter();
        Ok(rest.next().map(|(s, i)| {
            let mut m = __KrsMatch::item(self.group, s, i);
            m.rest = rest;
            m
        }))
    }
}
fn __krs_escape(s: &str, replacement: bool) -> String {
    if replacement {
        return s.replace('\\', "\\\\").replace('$', "\\$");
    }
    format!("\\Q{}\\E", s.replace("\\E", "\\E\\\\E\\Q"))
}
