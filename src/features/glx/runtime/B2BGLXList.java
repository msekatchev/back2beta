/** One emulated display list (b2bperf.glx). Main thread only. */
final class B2BGLXList {
    /** list contains nothing (generated but never compiled, or compiled empty) */
    boolean empty = true;
    /** fast path: the list is exactly one draw from the arena */
    boolean pure;
    int page, first, count, mode, flags;
    /** general path: command sequence (see B2BGLX.OP_*) */
    int[] code;
    int codeLen;
    /** arena allocation backing this list (one contiguous range) */
    int allocPage = -1, allocOff, allocLen;
}
