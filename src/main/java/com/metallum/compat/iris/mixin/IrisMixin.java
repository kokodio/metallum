package com.metallum.compat.iris.mixin;

import com.metallum.compat.iris.MetalRenderBackend;
import com.mojang.blaze3d.systems.RenderSystem;

import net.irisshaders.iris.Iris;
import net.irisshaders.iris.backend.RenderBackend;
import net.irisshaders.iris.pipeline.GraphicsBackend;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = Iris.class, remap = false)
public class IrisMixin {
    @Shadow
    private static RenderBackend renderBackend;

    @Inject(
        method = "initializeRenderBackend",
        at = @At("HEAD"),
        cancellable = true
    )
    private static void metallum$initializeMetalBackend(CallbackInfo ci) {
        var device = RenderSystem.getDevice();

        if ("Metal".equalsIgnoreCase(device.getDeviceInfo().backendName())) {
            GraphicsBackend.initialize(device);
            renderBackend = new MetalRenderBackend();
            ci.cancel();
        }
    }
}
