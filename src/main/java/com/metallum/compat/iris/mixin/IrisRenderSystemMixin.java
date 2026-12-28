package com.metallum.compat.iris.mixin;

import com.mojang.blaze3d.systems.RenderSystem;

import net.irisshaders.iris.gl.IrisRenderSystem;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = IrisRenderSystem.class, remap = false)
public class IrisRenderSystemMixin {
    @Inject(
        method = {
            "supportsSSBO",
            "supportsImageLoadStore",
            "supportsBufferBlending",
            "supportsCompute"
        },
        at = @At("HEAD"),
        cancellable = true
    )
    private static void metallum$checkMetalCapabilities(CallbackInfoReturnable<Boolean> cir) {
        if ("Metal".equalsIgnoreCase(RenderSystem.getDevice().getDeviceInfo().backendName())) {
            cir.setReturnValue(true);
        }
    }

    @Inject(
        method = "supportsTesselation",
        at = @At("HEAD"),
        cancellable = true
    )
    private static void metallum$checkMetalTessellation(CallbackInfoReturnable<Boolean> cir) {
        if ("Metal".equalsIgnoreCase(RenderSystem.getDevice().getDeviceInfo().backendName())) {
            cir.setReturnValue(false);
        }
    }
}
