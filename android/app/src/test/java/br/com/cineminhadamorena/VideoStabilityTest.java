package br.com.cineminhadamorena;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

public final class VideoStabilityTest {
    @Test
    public void ignoresAnIsolatedDrop() {
        VideoStability stability = new VideoStability(60);
        assertEquals(0, stability.observe(20, 60, "bandwidth"), 0);
        assertEquals(0, stability.observe(60, 60, "none"), 0);
        assertEquals(0, stability.observe(60, 60, "none"), 0);
        assertEquals(0, stability.observe(20, 60, "cpu"), 0);
    }

    @Test
    public void reducesResolutionForRepeatedOscillation() {
        VideoStability stability = new VideoStability(60);
        for (int sample = 0; sample < 3; sample++) {
            assertEquals(0, stability.observe(20, 60, "none"), 0);
            assertEquals(0, stability.observe(60, 60, "none"), 0);
        }
        assertEquals(4.0 / 3.0, stability.observe(20, 60, "none"), 0);
        assertEquals(0, stability.observe(60, 60, "none"), 0);
    }

    @Test
    public void preservesResolutionForFilmWithLowerNativeFrameRate() {
        VideoStability stability = new VideoStability(60);
        for (int sample = 0; sample < 12; sample++) {
            assertEquals(0, stability.observe(24, 24, "bandwidth"), 0);
        }
    }

    @Test
    public void limitsTheNumberOfReductions() {
        VideoStability stability = new VideoStability(60);
        assertEquals(0, stability.observe(20, 30, "cpu"), 0);
        assertEquals(0, stability.observe(20, 30, "cpu"), 0);
        assertEquals(4.0 / 3.0, stability.observe(20, 30, "cpu"), 0);
        assertEquals(0, stability.observe(20, 30, "bandwidth"), 0);
        assertEquals(0, stability.observe(20, 30, "bandwidth"), 0);
        assertEquals(5.0 / 3.0, stability.observe(20, 30, "bandwidth"), 0);
        assertFalse(stability.canReduce());
    }
}
