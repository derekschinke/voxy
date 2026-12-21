package me.cortex.voxy.client.core.vk;

/** Render-thread scope for extra Sodium terrain updates within a single Flawless Frames capture. */
public final class VkCapturePreparation {
    private static boolean repeated;

    private VkCapturePreparation() {}

    public static boolean isRepeated() {
        return repeated;
    }

    public static void repeat(Runnable prepare) {
        boolean previous = repeated;
        repeated = true;
        try {
            prepare.run();
        } finally {
            repeated = previous;
        }
    }
}
