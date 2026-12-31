package dev.evilkt.krs.backend

import dev.evilkt.krs.ownership.Families

/** Each execution owns its storage. Construction order spans all the types
 * in one component. A slot is used once and never recycled while a cursor lives. */
internal fun StringBuilder.regionStorage(families: Families) {
    for ((family, records) in families.members) {
        val name = "KrsRegion$family"
        appendLine("struct $name<const N: usize> {")
        appendLine("    used: usize,")
        for (r in records) appendLine("    n${r.id}: [Option<KrsObject${r.id}>; N],")
        appendLine("}")
        appendLine("impl<const N: usize> $name<N> {")
        appendLine("    fn new() -> Self { Self { used: 0,")
        for (r in records) appendLine("        n${r.id}: std::array::from_fn(|_| None),")
        appendLine("    } }")
        for (r in records) {
            appendLine("    fn add${r.id}(&mut self, value: KrsObject${r.id}) -> usize {")
            appendLine("        let i = self.used;")
            appendLine("        self.n${r.id}[i] = Some(value);")
            appendLine("        self.used += 1;")
            appendLine("        i")
            appendLine("    }")
        }
        appendLine("}")
        appendLine("impl<const N: usize> Drop for $name<N> {")
        appendLine("    fn drop(&mut self) {")
        appendLine("        while self.used > 0 {")
        appendLine("            self.used -= 1;")
        for (r in records) appendLine("            drop(self.n${r.id}[self.used].take());")
        appendLine("        }")
        appendLine("    }")
        appendLine("}")
    }
}
