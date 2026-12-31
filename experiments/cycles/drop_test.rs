// Test instrumentation only. The production layout has no counter or custom Drop.
std::thread_local! {
    static DROPPED: std::cell::Cell<usize> = const { std::cell::Cell::new(0) };
}
impl Drop for KrsObject0 {
    fn drop(&mut self) {
        DROPPED.with(|n| n.set(n.get() + 1))
    }
}
fn drops() -> usize {
    DROPPED.with(|n| n.get())
}

#[test]
fn returned_either_end() {
    for second in [true, false] {
        let before = drops();
        let graph = f_makeRing(second);
        assert_eq!(drops(), before);
        let first = graph.1;
        let other = graph.0.n0[first].as_ref().unwrap().f1.unwrap();
        assert_eq!(graph.0.n0[other].as_ref().unwrap().f1, Some(first));
        assert_ne!(first, other);
        drop(graph);
        assert_eq!(drops(), before + 2);
    }
}

#[test]
fn self_three_and_rewire() {
    let before = drops();
    f_localLoops();
    assert_eq!(drops(), before + 4);
    let before = drops();
    main();
    assert_eq!(drops(), before + 12);
}

#[test]
fn repeated_returns() {
    let before = drops();
    for i in 0..100_000 {
        let mut graph = f_makeRing(i % 2 == 0);
        if i % 3 == 0 {
            graph.0.n0[graph.1].as_mut().unwrap().f1 = None;
        }
        drop(graph);
        assert_eq!(drops(), before + (i + 1) * 2);
    }
}
