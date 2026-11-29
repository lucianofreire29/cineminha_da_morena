package br.com.cineminhadamorena;

import java.util.function.LongConsumer;
import java.util.function.LongSupplier;

final class AudioFramePacer {
    private static final long FRAME_NANOS = 10_000_000L;
    private final LongSupplier clock;
    private final LongConsumer waitNanos;
    private boolean started;
    private long deadline;

    AudioFramePacer(LongSupplier clock, LongConsumer waitNanos) {
        this.clock = clock;
        this.waitNanos = waitNanos;
    }

    long awaitFrame() {
        long now = clock.getAsLong();
        // Skip missed intervals so a stalled thread never sends a backlog of frames.
        if (!started || now - deadline >= FRAME_NANOS) {
            started = true;
            deadline = now;
        }
        while (deadline - now > 0) {
            waitNanos.accept(deadline - now);
            now = clock.getAsLong();
        }
        deadline += FRAME_NANOS;
        return now;
    }
}
