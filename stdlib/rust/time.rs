// The krs Duration projection uses nanoseconds, with the two extrema reserved
// for infinities. Instant is normalized to floor seconds and a positive fraction.
#[allow(dead_code)]
mod __krs_time {
    pub const UNITS: [i64; 7] = [
        1,
        1_000,
        1_000_000,
        1_000_000_000,
        60_000_000_000,
        3_600_000_000_000,
        86_400_000_000_000,
    ];
    pub const NAMES: [&str; 7] = ["ns", "us", "ms", "s", "m", "h", "d"];
    pub fn nanos(x: f64) -> i64 {
        if x.fract() == -0.5 {
            x.trunc() as i64
        } else {
            x.round() as i64
        }
    }
    pub fn parse_duration(raw: &str, iso_only: bool) -> Option<i64> {
        let negative = raw.starts_with('-');
        let mut s = raw.strip_prefix(['-', '+']).unwrap_or(raw);
        let iso = s.starts_with('P');
        if iso_only && !iso {
            return None;
        }
        if !iso && s.eq_ignore_ascii_case("Infinity") {
            return Some(if negative { i64::MIN } else { i64::MAX });
        }
        if iso {
            s = &s[1..];
        }
        let mut sum = 0i128;
        let mut fields = 0;
        let mut time = false;
        let mut previous = 7;
        while !s.is_empty() {
            if iso && !time && s.starts_with('T') {
                s = &s[1..];
                time = true;
                if s.is_empty() {
                    return None;
                }
            }
            let n = s.find(|c: char| !c.is_ascii_digit() && c != '.')?;
            let value = s[..n].parse::<f64>().ok()?;
            s = &s[n..];
            let unit = if iso {
                match (time, s.chars().next()?) {
                    (false, 'D') => 6,
                    (true, 'H') => 5,
                    (true, 'M') => 4,
                    (true, 'S') => 3,
                    _ => return None,
                }
            } else {
                (0..7).find(|&i| s.starts_with(NAMES[i]))?
            };
            if unit >= previous {
                return None;
            }
            previous = unit;
            sum += nanos(value * UNITS[unit] as f64) as i128;
            fields += 1;
            s = &s[if iso { 1 } else { NAMES[unit].len() }..];
            if !iso {
                s = s.trim_start();
            }
        }
        if fields == 0 {
            return None;
        }
        i64::try_from(if negative { -sum } else { sum }).ok()
    }
    fn fraction(n: u64, iso: bool) -> String {
        if n == 0 {
            return String::new();
        }
        let digits = format!("{n:09}");
        let k = digits.trim_end_matches('0').len();
        let k = if iso || k > 2 { k.div_ceil(3) * 3 } else { k };
        format!(".{}", &digits[..k])
    }
    pub fn duration(x: i64, iso: bool) -> String {
        if x == 0 {
            return (if iso { "PT0S" } else { "0s" }).into();
        }
        let sign = if x < 0 { "-" } else { "" };
        if x == i64::MAX || x == i64::MIN {
            return format!(
                "{sign}{}",
                if iso { "PT9999999999999H" } else { "Infinity" }
            );
        }
        let n = x.unsigned_abs();
        let secs = n / 1_000_000_000;
        let d = secs / 86400;
        let h = if iso { secs / 3600 } else { secs / 3600 % 24 };
        let m = secs / 60 % 60;
        let s = secs % 60;
        let f = n % 1_000_000_000;
        let mut parts = Vec::new();
        if !iso && d != 0 {
            parts.push(format!("{d}d"));
        }
        if h != 0 || !iso && d != 0 && (m + s + f) != 0 {
            parts.push(format!("{h}{}", if iso { "H" } else { "h" }));
        }
        if m != 0 || h != 0 && (s + f) != 0 {
            parts.push(format!("{m}{}", if iso { "M" } else { "m" }));
        }
        if s + f != 0 {
            if !iso && secs == 0 && n < 1_000_000_000 {
                let (scale, suffix) = if n >= 1_000_000 {
                    (1_000_000, "ms")
                } else if n >= 1_000 {
                    (1_000, "us")
                } else {
                    (1, "ns")
                };
                parts.push(format!(
                    "{}{}{suffix}",
                    n / scale,
                    fraction((n % scale) * (1_000_000_000 / scale), false)
                ));
            } else {
                parts.push(format!(
                    "{s}{}{}",
                    fraction(f, iso),
                    if iso { "S" } else { "s" }
                ));
            }
        }
        if iso {
            format!("{sign}PT{}", parts.join(""))
        } else if x < 0 && parts.len() > 1 {
            format!("-({})", parts.join(" "))
        } else {
            format!("{sign}{}", parts.join(" "))
        }
    }
    pub fn instant(secs: i64, nanos: i64) -> (i64, i32) {
        (
            secs.saturating_add(nanos.div_euclid(1_000_000_000)),
            nanos.rem_euclid(1_000_000_000) as i32,
        )
    }
    pub fn now() -> (i64, i32) {
        let delta = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH);
        match delta {
            Ok(t) => (t.as_secs() as i64, t.subsec_nanos() as i32),
            Err(e) => instant(
                -(e.duration().as_secs() as i64),
                -(e.duration().subsec_nanos() as i64),
            ),
        }
    }
    fn leap(y: i64) -> bool {
        y % 4 == 0 && (y % 100 != 0 || y % 400 == 0)
    }
    fn jan(y: i64) -> i64 {
        let n = y - 1;
        365 * n + n.div_euclid(4) - n.div_euclid(100) + n.div_euclid(400) - 719162
    }
    fn months(y: i64) -> [i64; 12] {
        [
            31,
            28 + i64::from(leap(y)),
            31,
            30,
            31,
            30,
            31,
            31,
            30,
            31,
            30,
            31,
        ]
    }
    pub fn parse_instant(raw: &str) -> Option<(i64, i32)> {
        let (ymd, time) = raw.split_once(['T', 't'])?;
        let (ym, dd) = ymd.rsplit_once('-')?;
        let (yy, mm) = ym.rsplit_once('-')?;
        let y = yy.parse::<i32>().ok()? as i64;
        if !(-1_000_000..=1_000_000).contains(&y) {
            return None;
        }
        let m = mm.parse::<usize>().ok()?.checked_sub(1)?;
        let d = dd.parse::<i64>().ok()?;
        let days = months(y);
        if d < 1 || d > *days.get(m)? {
            return None;
        }
        let i = time.find(['Z', 'z', '+', '-'])?;
        let zone = &time[i..];
        let offset = if zone.eq_ignore_ascii_case("Z") {
            0
        } else {
            let (h, m) = zone[1..].split_once(':')?;
            let hm = h.parse::<u32>().ok()?;
            let min = m.parse::<u32>().ok()?;
            if hm > 18 || min > 59 || hm == 18 && min != 0 {
                return None;
            }
            (hm * 3600 + min * 60) as i64 * if zone.starts_with('-') { -1 } else { 1 }
        };
        let (h, rest) = time[..i].split_once(':')?;
        let (min, second) = rest.split_once(':')?;
        let (sec, f) = second.split_once('.').unwrap_or((second, ""));
        if f.len() > 9 {
            return None;
        }
        let nanos = if f.is_empty() {
            0
        } else {
            f.parse::<i32>().ok()? * 10i32.pow(9 - f.len() as u32)
        };
        let h = h.parse::<u32>().ok()?;
        let min = min.parse::<u32>().ok()?;
        let sec = sec.parse::<u32>().ok()?;
        if h > 23 || min > 59 || sec > 59 {
            return None;
        }
        Some((
            (jan(y) + days[..m].iter().sum::<i64>() + d - 1) * 86400
                + (h * 3600 + min * 60 + sec) as i64
                - offset,
            nanos,
        ))
    }
    pub fn format_instant((s, f): (i64, i32)) -> String {
        let day = s.div_euclid(86400);
        let rest = s.rem_euclid(86400);
        let mut y = 1970 + day * 400 / 146097;
        while jan(y) > day {
            y -= 1;
        }
        while jan(y + 1) <= day {
            y += 1;
        }
        let mut d = day - jan(y);
        let mut m = 1;
        for n in months(y) {
            if d < n {
                break;
            }
            d -= n;
            m += 1;
        }
        let year = if y > 9999 {
            format!("+{y}")
        } else if y < 0 {
            format!("-{:04}", -y)
        } else {
            format!("{y:04}")
        };
        format!(
            "{year}-{m:02}-{:02}T{:02}:{:02}:{:02}{}Z",
            d + 1,
            rest / 3600,
            rest / 60 % 60,
            rest % 60,
            fraction(f as u64, true)
        )
    }
    pub fn ticks() -> i128 {
        static BASE: std::sync::OnceLock<std::time::Instant> = std::sync::OnceLock::new();
        BASE.get_or_init(std::time::Instant::now)
            .elapsed()
            .as_nanos() as i128
    }
}
