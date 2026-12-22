package com.metallum.compat.iris.mixin;

import java.util.Map;

import com.mojang.blaze3d.systems.RenderSystem;
import it.unimi.dsi.fastutil.ints.Int2IntMaps;
import net.irisshaders.iris.pipeline.transform.PatchShaderType;
import net.irisshaders.iris.pipeline.transform.PatchedShader;
import net.irisshaders.iris.pipeline.transform.TransformPatcher;
import net.irisshaders.iris.pipeline.transform.vulkan.VulkanShaderPatcher;
import net.irisshaders.iris.samplers.ProgramSamplers;
import net.irisshaders.iris.targets.ColorAttachmentPlan;
import net.irisshaders.iris.uniforms.buffer.DrawUniforms;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = TransformPatcher.class, remap = false)
public class TransformPatcherMixin {
    @Inject(method = "patchProgram", at = @At("HEAD"), cancellable = true)
    private static void metallum$patchForMetal(String name, Map<PatchShaderType, String> sources,
            ProgramSamplers samplers, DrawUniforms uniforms, ColorAttachmentPlan.Program attachments,
            CallbackInfoReturnable<PatchedShader> cir) {
        if ("Metal".equalsIgnoreCase(RenderSystem.getDevice().getDeviceInfo().backendName())) {
            cir.setReturnValue(VulkanShaderPatcher.patch(sources, null, attachments,
                    uniforms.registeredUniforms()::contains, uniforms.plan(), true, Int2IntMaps.EMPTY_MAP));
        }
    }
}
