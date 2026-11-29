package br.com.cineminhadamorena;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public final class AudioFramePacerTest {
    private static final long MILLISECOND = 1_000_000L;

    @Test
    public void pacesBackToBackCallbacksWithoutADriver() {
        long[] now = {0};
        AudioFramePacer pacer = new AudioFramePacer(() -> now[0], duration -> now[0] += duration);

        for (int frame = 0; frame <= 100; frame++) {
            assertEquals(frame * 10 * MILLISECOND, pacer.awaitFrame());
        }
    }

    @Test
    public void resumesAtARegularCadenceAfterAStall() {
        long[] now = {0};
        AudioFramePacer pacer = new AudioFramePacer(() -> now[0], duration -> now[0] += duration);

        pacer.awaitFrame();
        now[0] = 220 * MILLISECOND;

        assertEquals(220 * MILLISECOND, pacer.awaitFrame());
        assertEquals(230 * MILLISECOND, pacer.awaitFrame());
    }

    @Test
    public void waitsAgainIfTheWaitFinishesEarly() {
        long[] now = {0};
        AudioFramePacer pacer = new AudioFramePacer(() -> now[0],
                duration -> now[0] += Math.min(MILLISECOND, duration));

        pacer.awaitFrame();

        assertEquals(10 * MILLISECOND, pacer.awaitFrame());
    }
}
