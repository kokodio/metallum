package com.metallum.compat.iris.mixin;

import java.util.Arrays;

import net.irisshaders.iris.pipeline.GraphicsBackend;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.gen.Invoker;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = GraphicsBackend.class, remap = false)
public class GraphicsBackendMixin {
    @Shadow
    @Final
    @Mutable
    private static GraphicsBackend[] $VALUES;

    @Unique
    private static GraphicsBackend metallum$metal;

    @Invoker("<init>")
    private static GraphicsBackend metallum$createBackend(String name, int ordinal) {
        throw new AssertionError();
    }

    @Inject(
        method = "<clinit>",
        at = @At("TAIL")
    )
    private static void metallum$registerMetalBackend(CallbackInfo ci) {
        metallum$metal = metallum$createBackend("METAL", $VALUES.length);

        $VALUES = Arrays.copyOf($VALUES, $VALUES.length + 1);
        $VALUES[$VALUES.length - 1] = metallum$metal;
    }

    @Inject(
        method = "fromName",
        at = @At("HEAD"),
        cancellable = true
    )
    private static void metallum$resolveMetalBackend(String name, CallbackInfoReturnable<GraphicsBackend> cir) {
        if ("Metal".equalsIgnoreCase(name)) {
            cir.setReturnValue(metallum$metal);
        }
    }
}
