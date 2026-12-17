package com.vulkanneoforge.sync;

/**
 * Tracks the memory touched by transfer commands recorded since the last pipeline barrier, so
 * consecutive transfers that do not overlap can share one barrier.
 *
 * <p>Vanilla records a full {@code ALL_COMMANDS -> ALL_COMMANDS} barrier after every copy. With
 * this tracker the barrier after a transfer is deferred; the next transfer only forces it out if
 * it would read what a pending transfer wrote (RAW), write what one wrote (WAW) or write what one
 * read (WAR). Anything that is not a tracked transfer (render passes, clears, ending the command
 * buffer) flushes unconditionally, which keeps every other ordering exactly as vanilla has it.
 *
 * <p>Buffers are tracked as byte ranges, images as whole images. Not thread-safe: owned by the
 * command encoder, which is only used from the render thread.
 */
public final class TransferHazardTracker {
    /** Beyond this many tracked accesses, flush rather than scan a long list. */
    private static final int MAX_ENTRIES = 256;
    public static final long WHOLE = Long.MAX_VALUE;

    // Parallel arrays: handle, start, end (exclusive) for each pending access.
    private final long[] bufWriteHandle = new long[MAX_ENTRIES];
    private final long[] bufWriteStart = new long[MAX_ENTRIES];
    private final long[] bufWriteEnd = new long[MAX_ENTRIES];
    private int bufWrites;
    private final long[] bufReadHandle = new long[MAX_ENTRIES];
    private final long[] bufReadStart = new long[MAX_ENTRIES];
    private final long[] bufReadEnd = new long[MAX_ENTRIES];
    private int bufReads;
    private final long[] imgWrite = new long[MAX_ENTRIES];
    private int imgWrites;
    private final long[] imgRead = new long[MAX_ENTRIES];
    private int imgReads;

    private boolean pending;

    public boolean hasPending() {
        return this.pending;
    }

    public void clear() {
        this.bufWrites = this.bufReads = this.imgWrites = this.imgReads = 0;
        this.pending = false;
    }

    /** Marks the accesses registered since the last clear as recorded and awaiting a barrier. */
    public void markPending() {
        this.pending = true;
    }

    public boolean isFull() {
        return this.bufWrites >= MAX_ENTRIES || this.bufReads >= MAX_ENTRIES || this.imgWrites >= MAX_ENTRIES || this.imgReads >= MAX_ENTRIES;
    }

    // ---- conflict checks against pending accesses ----

    public boolean conflictsBufferRead(long handle, long start, long end) {
        return overlaps(this.bufWriteHandle, this.bufWriteStart, this.bufWriteEnd, this.bufWrites, handle, start, end);
    }

    public boolean conflictsBufferWrite(long handle, long start, long end) {
        return overlaps(this.bufWriteHandle, this.bufWriteStart, this.bufWriteEnd, this.bufWrites, handle, start, end)
            || overlaps(this.bufReadHandle, this.bufReadStart, this.bufReadEnd, this.bufReads, handle, start, end);
    }

    public boolean conflictsImageRead(long image) {
        return contains(this.imgWrite, this.imgWrites, image);
    }

    public boolean conflictsImageWrite(long image) {
        return contains(this.imgWrite, this.imgWrites, image) || contains(this.imgRead, this.imgReads, image);
    }

    // ---- registration (call after any needed flush, before recording the command) ----

    public void addBufferRead(long handle, long start, long end) {
        this.bufReadHandle[this.bufReads] = handle;
        this.bufReadStart[this.bufReads] = start;
        this.bufReadEnd[this.bufReads] = end;
        this.bufReads++;
    }

    public void addBufferWrite(long handle, long start, long end) {
        this.bufWriteHandle[this.bufWrites] = handle;
        this.bufWriteStart[this.bufWrites] = start;
        this.bufWriteEnd[this.bufWrites] = end;
        this.bufWrites++;
    }

    public void addImageRead(long image) {
        this.imgRead[this.imgReads++] = image;
    }

    public void addImageWrite(long image) {
        this.imgWrite[this.imgWrites++] = image;
    }

    public static long end(long start, long length) {
        return length < 0 || start > WHOLE - length ? WHOLE : start + length;
    }

    private static boolean overlaps(long[] handles, long[] starts, long[] ends, int n, long handle, long start, long end) {
        for (int i = 0; i < n; i++) {
            if (handles[i] == handle && start < ends[i] && starts[i] < end) {
                return true;
            }
        }
        return false;
    }

    private static boolean contains(long[] values, int n, long value) {
        for (int i = 0; i < n; i++) {
            if (values[i] == value) {
                return true;
            }
        }
        return false;
    }
}
