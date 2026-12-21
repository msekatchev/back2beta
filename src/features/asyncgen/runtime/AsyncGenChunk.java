/**
 * Implemented by the patched Chunk (lm). b2bperf_asyncgenFinish() is a verbatim clone of the tail of
 * lm.c() (generateSkylightMap): for x, z: this.c(x, z) (neighbour-height sky light scheduling, touches World);
 * this.o = true. A worker skips that tail (AsyncGen.deferLight()), the main thread runs it at hand-over.
 */
public interface AsyncGenChunk {
    void b2bperf_asyncgenFinish();
}
