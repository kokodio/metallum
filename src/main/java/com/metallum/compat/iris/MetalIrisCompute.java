package com.metallum.compat.iris;

import com.metallum.render.MetalCrossShaderCompiler;
import com.metallum.render.MetalDevice;
import com.metallum.render.MetalGpuBuffer;
import com.metallum.render.MetalGpuSampler;
import com.metallum.render.MetalGpuTextureView;
import com.metallum.render.MetalUtilities;

import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Map;

import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.util.TextureViewAndSampler;
import io.github.kokodio.metaljvm.metal.*;
import net.irisshaders.iris.backend.ComputePipeline;
import net.irisshaders.iris.pipeline.transform.PatchedShader;
import net.irisshaders.iris.pipeline.transform.PatchShaderType;
import net.irisshaders.iris.samplers.ProgramSamplers;
import net.irisshaders.iris.shaderpack.FilledIndirectPointer;
import net.irisshaders.iris.uniforms.buffer.DrawUniforms;
import net.irisshaders.iris.vulkan.VulkanShaderCompiler;
import org.joml.Vector3i;
import org.lwjgl.system.MemoryUtil;

final class MetalIrisCompute implements ComputePipeline {
    private final MetalDevice device;
    private final MetalIrisBindings bindings;
    private final MetalCrossShaderCompiler.MetalIndices indices;
    private final MTLComputePipelineState pipeline;
    private final Vector3i localSize;
    private final boolean pushConstants;
    private boolean closed;

    MetalIrisCompute(MetalDevice device, String name, PatchedShader source, ProgramSamplers samplers, DrawUniforms uniforms) {
        this.device = device;
        this.bindings = new MetalIrisBindings(device, source.layout(), samplers, uniforms);
        this.indices = MetalCrossShaderCompiler.MetalIndices.of(this.bindings.descriptions());
        try (var compiler = new VulkanShaderCompiler()) {
            ByteBuffer spirv = compiler.compile(name, PatchShaderType.COMPUTE, source.sources().get(PatchShaderType.COMPUTE));
            try {
                this.localSize = readLocalSize(spirv);
                this.bindings.remap(spirv);
                var msl = MetalCrossShaderCompiler.spirvToMsl(spirv, this.indices, Map.of(), true);
                this.pushConstants = msl.hasPushConstants();
                var match = java.util.regex.Pattern.compile("\\bkernel\\s+\\w+\\s+(\\w+)\\s*\\(").matcher(msl.source());
                String entry = match.find() ? match.group(1) : "main0";
                MTLFunction function = MetalUtilities.nonNil(this.device.getOrCompileFunction(msl.source(), entry, name), "Iris compute function");
                this.pipeline = MetalUtilities.nonNil(this.device.metalDevice().newComputePipelineStateWithFunction(function), "Iris compute pipeline");
            } finally {
                MemoryUtil.memFree(spirv);
            }
        } catch (com.mojang.renderpearl.util.ShaderCompileException e) {
            this.bindings.close();
            throw new IllegalStateException("Iris Metal compute shader " + name, e);
        } catch (RuntimeException | Error e) {
            this.bindings.close();
            throw e;
        }
    }

    private static Vector3i readLocalSize(ByteBuffer spirv) {
        var words = spirv.duplicate().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
        for (int i = 5; i < words.limit();) {
            int instruction = words.get(i);
            int count = instruction >>> 16;
            if (count == 0 || i + count > words.limit()) {
                throw new IllegalArgumentException("Invalid SPIR-V instruction");
            }
            if ((instruction & 0xffff) == 16 && count >= 6 && words.get(i + 2) == 17) {
                return new Vector3i(words.get(i + 3), words.get(i + 4), words.get(i + 5));
            }
            i += count;
        }
        throw new UnsupportedOperationException("Iris Metal compute requires a literal local workgroup size");
    }

    @Override
    public Vector3i localSize() {
        return new Vector3i(this.localSize);
    }

    @Override
    public void dispatch(Vector3i groups, FilledIndirectPointer indirect) {
        var encoder = this.device.createCommandEncoder();
        // Resolve all resources before opening the compute encoder; a pending clear may use a render encoder.
        Map<Integer, Object> resources = new java.util.LinkedHashMap<>();
        this.bindings.bind(resources::put);
        MTLComputeCommandEncoder command = encoder.computeCommandEncoder();
        try {
            command.setComputePipelineState(this.pipeline);
            resources.forEach((index, value) -> {
                int slot = this.indices.byBinding()[index];
                if (value instanceof GpuBufferSlice slice) {
                    command.setBuffer(((MetalGpuBuffer) slice.buffer()).metalBuffer(), slice.offset(), slot);
                } else if (value instanceof TextureViewAndSampler pair) {
                    command.setTexture(((MetalGpuTextureView) pair.view()).metalTexture(), slot);
                    command.setSamplerState(((MetalGpuSampler) pair.sampler()).metalSampler(), slot);
                } else if (value instanceof MTLTexture texture) {
                    command.setTexture(texture, slot);
                }
            });
            ByteBuffer constants = this.bindings.pushConstants();
            if (this.pushConstants && constants != null && constants.hasRemaining()) {
                command.setBytes(MemorySegment.ofBuffer(constants), constants.remaining(), this.indices.pushConstants());
            }
            MTLSize threads = new MTLSize(this.localSize.x, this.localSize.y, this.localSize.z);
            if (indirect != null) {
                command.dispatchThreadgroupsWithIndirectBuffer(((MetalGpuBuffer) indirect.buffer()).metalBuffer(), indirect.offset(), threads);
            } else {
                command.dispatchThreadgroups(new MTLSize(groups.x, groups.y, groups.z), threads);
            }
        } finally {
            encoder.endEncoder();
        }
    }

    @Override
    public void close() {
        if (!this.closed) {
            this.closed = true;
            this.bindings.close();
            this.device.queueResourceRelease(this.pipeline);
        }
    }
}
