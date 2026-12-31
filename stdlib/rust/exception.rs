// A suppressed exception moves into the parent. No reference back to the
// parent or external runtime error registry is required.
#[derive(Debug)]
struct __KrsException {
    class: &'static str,
    message: Option<&'static str>,
    cause: Option<Box<__KrsException>>,
    trace: std::backtrace::Backtrace,
    suppressed: Vec<__KrsException>,
}
impl __KrsException {
    fn new(class: &'static str, message: Option<&'static str>) -> Self {
        Self {
            class,
            message,
            cause: None,
            trace: std::backtrace::Backtrace::force_capture(),
            suppressed: Vec::new(),
        }
    }
    fn render(&self) -> String {
        use std::fmt::Write as _;
        let mut buf = String::from(self.class);
        if let Some(message) = self.message {
            let _ = write!(buf, ": {}", message);
        }
        let _ = writeln!(buf, "\n{}", self.trace);
        for child in &self.suppressed {
            let _ = write!(buf, "\tSuppressed: {}", child.render());
        }
        if let Some(cause) = self.cause.as_ref() {
            let _ = write!(buf, "Caused by: {}", cause.render());
        }
        buf
    }
}
