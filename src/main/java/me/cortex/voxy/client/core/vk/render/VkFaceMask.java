package me.cortex.voxy.client.core.vk.render;

import com.mojang.renderpearl.api.textures.GpuTextureView;

/**
 * The planet-face masking state for one setup pass.
 *
 * <p>Cubism renders the cube planet once per visible face. For face N it passes the
 * face index (1 or more) and the depth of the faces already drawn, so Voxy masks the
 * pixels that an earlier face hides instead of drawing them again. See
 * docs/voxy-vulkan-face-masking.md for the contract.
 *
 * <p>{@link #NONE} is the only state other users hit: face index 0 means "no face
 * masking", and the setup pass then behaves exactly as it did before this existed.
 *
 * @param faceIndex 0 for no masking, 1 and up for the face being drawn
 * @param depthA depth of a face drawn earlier this frame, left in Minecraft's own layout (GENERAL)
 * @param depthB depth of the other face drawn earlier this frame, same layout
 */
public record VkFaceMask(int faceIndex, GpuTextureView depthA, GpuTextureView depthB) {
    public static final VkFaceMask NONE = new VkFaceMask(0, null, null);

    public boolean masksFaces() {
        return this.faceIndex > 0 && this.depthA != null && this.depthB != null;
    }
}
