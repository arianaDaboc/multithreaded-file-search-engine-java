package search.bench;

/** The two searches used by both the JMH benchmark and the grep/ripgrep comparison (compare.py). */
final class Queries {
    private Queries() { }

    /** A common identifier in the Linux kernel: many matching files, so result handling is exercised. */
    static final String LITERAL = "EXPORT_SYMBOL_GPL";

    /** Word boundary, character class and repetition: lines like "spin_lock_irqsave(&dev->lock". */
    static final String REGEX = "\\b[a-z_]+_lock_irq(save)?\\(";
}
