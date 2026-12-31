package dev.evilkt.krs.backend

import dev.evilkt.krs.ir.Fault
import dev.evilkt.krs.ir.TaskKind
import dev.evilkt.krs.ownership.Effects

/** All stack-owned, with no external executor. Only the explicit yield primitive can
 * return Pending. No polling loop here is valid for arbitrary third-party futures. */
internal fun StringBuilder.taskRuntime(effects: Effects) {
    if (!effects.needsExit && !effects.needsAsync) return
    appendLine("""
        #[allow(dead_code, non_camel_case_types)]
        #[derive(Debug, PartialEq, Eq, Copy, Clone)]
        pub enum __KrsKind { ${Fault.entries.joinToString()} }
        #[allow(dead_code)]
        #[derive(Debug, Copy, Clone)]
        pub struct __KrsFault { pub kind: __KrsKind, pub message: &'static str }
        #[allow(dead_code)]
        enum __KrsExit<V, R> { Value(V), Return(R), Fail(__KrsFault) }
    """.trimIndent())
    if (!effects.needsAsync) return
    if (effects.program.bindings?.cargo?.inferred == true) appendLine(futureBridge)
    appendLine("""
        type __KrsCancel = std::sync::atomic::AtomicBool;
        #[allow(dead_code)]
        async fn __krs_pause(cancel: &__KrsCancel) -> Result<(), __KrsFault> {
            if cancel.load(std::sync::atomic::Ordering::Acquire) {
                return Err(__KrsFault { kind: __KrsKind::CANCELLED, message: "Cancelled" })
            }
            let mut pending = true;
            std::future::poll_fn(|cx| {
                if std::mem::take(&mut pending) {
                    cx.waker().wake_by_ref();
                    std::task::Poll::Pending
                }
                else { std::task::Poll::Ready(()) }
            }).await;
            if cancel.load(std::sync::atomic::Ordering::Acquire) {
                Err(__KrsFault { kind: __KrsKind::CANCELLED, message: "Cancelled" })
            } else { Ok(()) }
        }
        fn __krs_poll<F: std::future::Future>(f: std::pin::Pin<&mut F>) -> std::task::Poll<F::Output> {
            f.poll(&mut std::task::Context::from_waker(std::task::Waker::noop()))
        }
    """.trimIndent())
    fun scheduler(name: String, migrate: Boolean) {
        val bound = if (migrate) " + Send" else ""
        val poll = if (!migrate) "__krs_poll(f.as_mut())" else """
            if stops % 2 == 0 { __krs_poll(f.as_mut()) }
            else {
                let pinned = f.as_mut();
                std::thread::scope(|s| s.spawn(move || __krs_poll(pinned)).join().expect("worker panic"))
            }
        """.trimIndent()
        appendLine("""
            #[allow(dead_code)]
            fn $name<F: std::future::Future<Output = Result<(), __KrsFault>>$bound>(
                job: F, cancel: &__KrsCancel, limit: i32
            ) -> Result<bool, __KrsFault> {
                let mut f = std::pin::pin!(job);
                if limit == 0 { return Ok(false); }
                let mut stops: i64 = 0;
                loop {
                    let poll = $poll;
                    match poll {
                        std::task::Poll::Ready(Ok(())) => return Ok(true),
                        std::task::Poll::Ready(Err(e)) if e.kind == __KrsKind::CANCELLED => return Ok(false),
                        std::task::Poll::Ready(Err(e)) => return Err(e),
                        std::task::Poll::Pending => {
                            stops += 1;
                            if stops == limit as i64 { cancel.store(true, std::sync::atomic::Ordering::Release); }
                            std::thread::yield_now();
                        }
                    }
                }
            }
        """.trimIndent())
    }
    scheduler("__krs_run", false)
    if (effects.tasks.keys.any { it.kind == TaskKind.MIGRATING }) scheduler("__krs_migrate", true)
}

// A Rust executor owns the public future. Dropping a Pending future explicitly
// drives the cancellation edge once. All supported suspension sites observe
// the flag before polling and M6 disallows suspension in finally.
private val futureBridge = """
    pub use self::__KrsFault as KrsError;
    pub use self::__KrsKind as KrsErrorKind;
    struct __KrsAwait<'a, F: std::future::Future> {
        task: std::pin::Pin<&'a mut F>,
        cancel: &'a __KrsCancel,
        pending: bool,
    }
    impl<F: std::future::Future> std::future::Future for __KrsAwait<'_, F> {
        type Output = F::Output;
        fn poll(self: std::pin::Pin<&mut Self>, cx: &mut std::task::Context<'_>) -> std::task::Poll<F::Output> {
            let this = self.get_mut();
            this.pending = false;
            let result = this.task.as_mut().poll(cx);
            this.pending = result.is_pending();
            result
        }
    }
    impl<F: std::future::Future> Drop for __KrsAwait<'_, F> {
        fn drop(&mut self) {
            if self.pending {
                self.cancel.store(true, std::sync::atomic::Ordering::Release);
                let result = __krs_poll(self.task.as_mut());
                debug_assert!(result.is_ready(), "cancellation did not reach a terminal state");
            }
        }
    }
    async fn __krs_native<F: std::future::Future>(cancel: &__KrsCancel, task: F) -> Result<F::Output,__KrsFault> {
        let mut job = std::pin::pin!(task);
        std::future::poll_fn(|cx| {
            if cancel.load(std::sync::atomic::Ordering::Acquire) {
                return std::task::Poll::Ready(Err(__KrsFault { kind: __KrsKind::CANCELLED, message: "Cancelled" }));
            }
            job.as_mut().poll(cx).map(Ok)
        }).await
    }
""".trimIndent()
