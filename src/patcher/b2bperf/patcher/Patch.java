package b2bperf.patcher;

import org.objectweb.asm.tree.ClassNode;

/**
 * One optimization. Implementations live in perf/patches/*.java (default package or any package),
 * have a public no-arg constructor, and are discovered automatically by the Patcher.
 * transform() is called once for EVERY class in the merged (vanilla b1.7.3 + Back2Beta) jar,
 * in a stable order of patches (sorted by name()). Mutate cn in place and return true if changed.
 * Patches must be idempotent per class and must FAIL LOUDLY (throw IllegalStateException) if an
 * expected bytecode pattern is not found, never silently skip.
 */
public interface Patch {
    String name();

    boolean transform(String internalName, ClassNode cn);

    /** Called after all classes were visited: throw if a required hook site was never found. */
    default void verifyComplete() {}
}
