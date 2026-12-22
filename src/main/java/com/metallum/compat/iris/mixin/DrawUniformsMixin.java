package com.metallum.compat.iris.mixin;

import com.mojang.blaze3d.systems.RenderSystem;
import net.irisshaders.iris.pipeline.GraphicsBackend;
import net.irisshaders.iris.uniforms.buffer.DrawUniforms;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(value = DrawUniforms.class, remap = false)
public class DrawUniformsMixin {
    @Redirect(
        method = {"resolveLayout", "uniformSize"},
        at = @At(value = "INVOKE", target = "Lnet/irisshaders/iris/pipeline/GraphicsBackend;isVulkan()Z")
    )
    private boolean metallum$useExplicitUniformLayout() {
        // Match the explicit GLSL-to-SPIR-V layout, without selecting the Vulkan backend.
        return GraphicsBackend.isVulkan()
                || "Metal".equalsIgnoreCase(RenderSystem.getDevice().getDeviceInfo().backendName());
    }
}
