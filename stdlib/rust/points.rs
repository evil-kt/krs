// A single owner of UTF-16 storage. Bounds and public positions are absolute
// code-unit offsets. A pair never crosses the requested slice boundary.
#[derive(Debug)]
struct __KrsPoints {
    units: Vec<u16>,
    pos: usize,
    lo: usize,
    hi: usize,
}
impl __KrsPoints {
    fn new(units: Vec<u16>, pos: i32, lo: i32, hi: i32) -> Result<Self, ()> {
        if lo < 0 || pos < lo || hi < pos || hi as usize > units.len() {
            return Err(());
        }
        Ok(Self {
            units,
            pos: pos as usize,
            lo: lo as usize,
            hi: hi as usize,
        })
    }
    fn pair(&self, i: usize) -> bool {
        i + 1 < self.hi
            && (0xd800..=0xdbff).contains(&self.units[i])
            && (0xdc00..=0xdfff).contains(&self.units[i + 1])
    }
    fn value(&self, i: usize, paired: bool) -> i32 {
        let a = self.units[i] as i32;
        if paired {
            0x10000 + (a - 0xd800) * 1024 + self.units[i + 1] as i32 - 0xdc00
        } else {
            a
        }
    }
    fn previous_index(&self) -> i32 {
        if self.pos == self.lo {
            return -1;
        }
        if self.pos >= self.lo + 2 && self.pair(self.pos - 2) {
            self.pos as i32 - 2
        } else {
            self.pos as i32 - 1
        }
    }
    fn previous(&mut self) -> Option<i32> {
        let i = usize::try_from(self.previous_index()).ok()?;
        let paired = self.pos - i == 2;
        self.pos = i;
        Some(self.value(i, paired))
    }
    fn advance(&mut self, n: i32) -> Result<(), ()> {
        let initial = self.pos;
        for _ in 0..n.unsigned_abs() {
            if (if n < 0 { self.previous() } else { self.next() }).is_none() {
                self.pos = initial;
                return Err(());
            }
        }
        Ok(())
    }
}
impl Iterator for __KrsPoints {
    type Item = i32;
    fn next(&mut self) -> Option<i32> {
        if self.pos >= self.hi {
            return None;
        }
        let i = self.pos;
        let paired = self.pair(i);
        self.pos += if paired { 2 } else { 1 };
        Some(self.value(i, paired))
    }
}
