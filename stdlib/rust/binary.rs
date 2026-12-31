// Uuid uses network byte order. Base64 uses the low two bits for its
// alphabet/line policy and the next two bits for the padding option.
#[allow(dead_code)]
mod __krs_binary {
    pub fn uuid_text(value: u128) -> String {
        format!(
            "{:08x}-{:04x}-{:04x}-{:04x}-{:012x}",
            value >> 96,
            (value >> 80) as u16,
            (value >> 64) as u16,
            (value >> 48) as u16,
            value & 0xffffffffffff
        )
    }
    pub fn parse_uuid(s: &str, style: u8) -> Option<u128> {
        let hyphens = s.len() == 36;
        if (style == 1 && !hyphens) || (style == 2 && hyphens) || (!hyphens && s.len() != 32) {
            return None;
        }
        let mut out = 0u128;
        for (i, b) in s.bytes().enumerate() {
            if hyphens && matches!(i, 8 | 13 | 18 | 23) {
                if b != b'-' {
                    return None;
                }
            } else {
                out = (out << 4) | char::from(b).to_digit(16)? as u128;
            }
        }
        Some(out)
    }
    pub fn generate(version: u8, millis: Option<i64>) -> Result<u128, ()> {
        use std::io::Read;
        use std::sync::atomic::{AtomicU64, Ordering};
        static LAST: AtomicU64 = AtomicU64::new(0);
        let mut bytes = [0u8; 16];
        std::fs::File::open("/dev/urandom")
            .and_then(|mut f| f.read_exact(&mut bytes))
            .map_err(|_| ())?;
        let mut bits = u128::from_be_bytes(bytes);
        if version == 7 {
            let ms = match millis {
                Some(m) => m as u64,
                None => std::time::SystemTime::now()
                    .duration_since(std::time::UNIX_EPOCH)
                    .map_err(|_| ())?
                    .as_millis() as u64,
            } & 0xffffffffffff;
            let mut stamp = (ms << 12) | ((bits >> 64) as u64 & 4095);
            if millis.is_none() {
                let mut old = LAST.load(Ordering::Relaxed);
                loop {
                    stamp = stamp.max(old + 1);
                    match LAST.compare_exchange_weak(
                        old,
                        stamp,
                        Ordering::Relaxed,
                        Ordering::Relaxed,
                    ) {
                        Ok(_) => break,
                        Err(observed) => old = observed,
                    }
                }
            }
            bits = (((stamp >> 12) as u128) << 80)
                | (((stamp & 4095) as u128) << 64)
                | (bits as u64 as u128);
        }
        Ok((bits & !(15u128 << 76) & !(3u128 << 62)) | ((version as u128) << 76) | (2u128 << 62))
    }
    fn alphabet(policy: u8) -> &'static [u8; 64] {
        if policy & 3 == 1 {
            b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        } else {
            b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        }
    }
    pub fn encode(data: &[i8], policy: u8) -> String {
        let symbols = alphabet(policy);
        let width = match policy & 3 {
            2 => 76,
            3 => 64,
            _ => usize::MAX,
        };
        let mut out = String::new();
        let padded = policy & 4 == 0;
        for (i, triple) in data.chunks(3).enumerate() {
            if i > 0 && i * 4 % width == 0 {
                out.push_str("\r\n");
            }
            let word = triple.iter().fold(0u32, |x, &b| (x << 8) | b as u8 as u32)
                << (8 * (3 - triple.len()));
            for j in 0..4 {
                if j <= triple.len() {
                    out.push(symbols[(word >> (18 - 6 * j) & 63) as usize] as char);
                } else if padded {
                    out.push('=');
                }
            }
        }
        out
    }
    pub fn decode(data: &[u8], policy: u8) -> Result<Vec<i8>, ()> {
        let mut map = [255u8; 256];
        for (i, &b) in alphabet(policy).iter().enumerate() {
            map[b as usize] = i as u8;
        }
        let mut bits = 0u16;
        let mut n = 0;
        let mut padding = 0;
        let mut out = Vec::new();
        for &b in data {
            if b == b'=' {
                padding += 1;
                continue;
            }
            let value = map[b as usize];
            if value > 63 {
                if policy & 3 >= 2 {
                    continue;
                }
                return Err(());
            }
            if padding != 0 {
                return Err(());
            }
            bits = (bits << 6) | value as u16;
            n += 6;
            if n >= 8 {
                n -= 8;
                out.push((bits >> n) as i8);
                bits &= (1 << n) - 1;
            }
        }
        let expected = match n {
            0 => 0,
            2 => 1,
            4 => 2,
            _ => return Err(()),
        };
        if bits != 0
            || (padding != 0 && padding != expected)
            || (policy >> 2 == 0 && padding != expected)
            || (policy >> 2 == 1 && padding != 0)
        {
            return Err(());
        }
        Ok(out)
    }
    pub fn copy(data: &[i8], out: &mut [i8], offset: i32) -> Result<i32, ()> {
        let start = usize::try_from(offset).map_err(|_| ())?;
        out.get_mut(start..start + data.len())
            .ok_or(())?
            .copy_from_slice(data);
        Ok(data.len() as i32)
    }
}
