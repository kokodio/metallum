package com.metallum.compat.iris;

import com.metallum.render.MetalCompiledRenderPipeline;
import com.metallum.render.MetalCrossShaderCompiler;
import com.metallum.render.MetalDevice;
import com.metallum.render.MetalRenderPass;

import java.nio.ByteBuffer;
import java.util.*;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.*;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline.CreateInfo;
import net.irisshaders.iris.backend.*;
import net.irisshaders.iris.pipeline.transform.PatchedShader;
import net.irisshaders.iris.pipeline.transform.PatchShaderType;
import net.irisshaders.iris.pipeline.transform.WorldShaderTransformer;
import net.irisshaders.iris.samplers.ProgramSamplers;
import net.irisshaders.iris.uniforms.buffer.DrawUniforms;
import net.irisshaders.iris.vulkan.VulkanShaderCompiler;
import org.lwjgl.system.MemoryUtil;

final class MetalIrisShader implements GraphicsShader {
    private final MetalDevice device;
    private final String name;
    private final PatchedShader source;
    private final MetalIrisBindings bindings;
    private final List<Pipeline> pipelines = new ArrayList<>();
    private ByteBuffer vertex;
    private ByteBuffer fragment;

    MetalIrisShader(MetalDevice device, String name, PatchedShader source, ProgramSamplers samplers, DrawUniforms uniforms) {
        this.device = device;
        this.name = name;
        this.source = source;
        this.bindings = new MetalIrisBindings(device, source.layout(), samplers, uniforms);
        for (var stage : source.sources().keySet()) {
            if (stage != PatchShaderType.VERTEX && stage != PatchShaderType.FRAGMENT && source.sources().get(stage) != null) {
                throw new UnsupportedOperationException("Iris Metal shader stage: " + stage);
            }
        }
        try (var compiler = new VulkanShaderCompiler()) {
            this.vertex = compiler.compile(name, PatchShaderType.VERTEX, source.sources().get(PatchShaderType.VERTEX));
            this.fragment = compiler.compile(name, PatchShaderType.FRAGMENT, source.sources().get(PatchShaderType.FRAGMENT));
            this.bindings.remap(this.vertex);
            this.bindings.remap(this.fragment);
        } catch (RuntimeException | Error e) {
            close();
            throw e;
        }
    }

    @Override
    public PatchedShader getSource() {
        return this.source;
    }

    @Override
    public GraphicsPipeline createPipeline(PipelineState state) {
        List<CreateInfo.VertexBuffer> buffers = vertexBuffers(state);
        List<CreateInfo.AttribBinding> attributes = state.vertexAttributes().stream()
                .map(a -> new CreateInfo.AttribBinding(a.binding(), a.location(), a.offset(), a.format())).toList();
        List<ColorTargetState> colors = new ArrayList<>();
        GpuFormat[] formats = state.colorFormats();
        BitSet writtenAttachments = this.source.writtenAttachments();
        for (int i = 0; i < formats.length; i++) {
            if (formats[i] == null) {
                colors.add(null);
                continue;
            }
            var blend = i < state.blendModes().size() ? state.blendModes().get(i) : null;
            // Iris's second colorMask argument means the shader writes this attachment,
            // not whether the pipeline is rendering a shadow pass.
            int writeMask = PipelineState.colorMask(state.vanillaPipeline(),
                    writtenAttachments == null || writtenAttachments.get(i));
            Optional<BlendFunction> function = writeMask == 0 || blend == null || PipelineState.isInteger(formats[i])
                    ? Optional.empty() : Optional.of(new BlendFunction(factor(blend.srcRgb()), factor(blend.dstRgb()),
                    factor(blend.srcAlpha()), factor(blend.dstAlpha())));
            colors.add(new ColorTargetState(function, formats[i], writeMask));
        }
        var vanilla = state.vanillaPipeline();
        var info = new CreateInfo(this.name, List.of(), buffers, attributes, this.bindings.descriptions(),
                128, state.depthState(), vanilla == null ? PolygonMode.FILL : vanilla.getPolygonMode(),
                vanilla != null && PipelineState.cull(vanilla, state.shadowPass()),
                colors, vanilla == null ? PrimitiveTopology.TRIANGLES : vanilla.getPrimitiveTopology());
        try {
            var crossed = MetalCrossShaderCompiler.compile(info, this.vertex, this.fragment);
            var resources = crossed.resources().stream().map(resource -> {
                var descriptor = this.source.layout().descriptors().get(resource.bindingIndex());
                int stages = 0;
                if (descriptor.stages().contains(PatchShaderType.VERTEX)) {
                    stages |= MetalCompiledRenderPipeline.STAGE_VERTEX;
                }
                if (descriptor.stages().contains(PatchShaderType.FRAGMENT)) {
                    stages |= MetalCompiledRenderPipeline.STAGE_FRAGMENT;
                }
                return new MetalCompiledRenderPipeline.ResourceBinding(resource.kind(), resource.name(),
                        resource.bindingIndex(), resource.metalIndex(), stages == 0 ? resource.stageMask() : stages,
                        resource.texelBufferFormat());
            }).toList();
            var compiled = new MetalCrossShaderCompiler.Compiled(crossed.vertexSource(), crossed.fragmentSource(),
                    crossed.vertexEntryPoint(), crossed.fragmentEntryPoint(), resources, crossed.pushConstants());
            var nativePipeline = new MetalCompiledRenderPipeline(this.device, info, compiled, state.depthFormat());
            if (!nativePipeline.isValid()) {
                nativePipeline.close();
                throw new IllegalStateException("Metal failed to compile Iris pipeline " + this.name);
            }
            Pipeline pipeline = new Pipeline(state.framebuffer(), nativePipeline, this.bindings, state);
            this.pipelines.add(pipeline);
            return pipeline;
        } catch (com.mojang.renderpearl.util.ShaderCompileException e) {
            throw new IllegalStateException("Iris Metal shader " + this.name, e);
        }
    }

    private static List<CreateInfo.VertexBuffer> vertexBuffers(PipelineState state) {
        List<CreateInfo.VertexBuffer> buffers = new ArrayList<>();
        int zeroBinding = state.zeroVertexBuffer() == null ? -1
                : WorldShaderTransformer.fallbackVertexBinding(state.vertexFormats());

        // Iris vertex formats use sparse, fixed binding indices. Null slots are not streams.
        for (int i = 0; i < state.vertexFormats().size(); i++) {
            var format = state.vertexFormats().get(i);
            if (format != null) {
                buffers.add(new CreateInfo.VertexBuffer(i, format.getVertexSize(), format.getStepRate()));
            }
        }
        if (state.vertexFormats().isEmpty() && state.vertexStride() > 0 && zeroBinding != 0) {
            buffers.add(new CreateInfo.VertexBuffer(0, state.vertexStride(), 0));
        }
        if (zeroBinding >= 0) {
            // Metal's Constant step function reads Iris's small zero buffer at a fixed offset.
            buffers.add(new CreateInfo.VertexBuffer(zeroBinding,
                    Math.toIntExact(state.zeroVertexBuffer().size()), MetalCompiledRenderPipeline.CONSTANT_VERTEX_STEP_RATE));
        }

        Set<Integer> slots = new HashSet<>();
        for (var buffer : buffers) {
            slots.add(buffer.bufferSlot());
        }
        for (var attr : state.vertexAttributes()) {
            if (!slots.contains(attr.binding())) {
                throw new IllegalStateException("Missing Iris Metal vertex binding " + attr.binding() + " for attribute " + attr.name());
            }
        }
        return buffers;
    }

    private static BlendFactor factor(int value) {
        return switch (value) {
            case 0 -> BlendFactor.ZERO;
            case 1 -> BlendFactor.ONE;
            case 0x300 -> BlendFactor.SRC_COLOR;
            case 0x301 -> BlendFactor.ONE_MINUS_SRC_COLOR;
            case 0x302 -> BlendFactor.SRC_ALPHA;
            case 0x303 -> BlendFactor.ONE_MINUS_SRC_ALPHA;
            case 0x304 -> BlendFactor.DST_ALPHA;
            case 0x305 -> BlendFactor.ONE_MINUS_DST_ALPHA;
            case 0x306 -> BlendFactor.DST_COLOR;
            case 0x307 -> BlendFactor.ONE_MINUS_DST_COLOR;
            case 0x308 -> BlendFactor.SRC_ALPHA_SATURATE;
            case 0x8001 -> BlendFactor.CONSTANT_COLOR;
            case 0x8002 -> BlendFactor.ONE_MINUS_CONSTANT_COLOR;
            case 0x8003 -> BlendFactor.CONSTANT_ALPHA;
            case 0x8004 -> BlendFactor.ONE_MINUS_CONSTANT_ALPHA;
            default -> throw new IllegalArgumentException("Unknown Iris blend factor " + value);
        };
    }

    @Override
    public void close() {
        this.pipelines.forEach(Pipeline::close);
        this.pipelines.clear();
        this.bindings.close();
        if (this.vertex != null) {
            MemoryUtil.memFree(this.vertex);
            this.vertex = null;
        }
        if (this.fragment != null) {
            MemoryUtil.memFree(this.fragment);
            this.fragment = null;
        }
    }

    record Pipeline(FramebufferDescription framebuffer, MetalCompiledRenderPipeline nativePipeline,
                    MetalIrisBindings bindings, PipelineState state) implements GraphicsPipeline {
        void bind(MetalRenderPass pass) {
            bindings.bind(pass::setUniform);

            if (state.zeroVertexBuffer() != null) {
                pass.setConstantVertexBuffer(state.zeroVertexBuffer().slice());
            }
        }

        @Override
        public void close() {
            nativePipeline.close();
        }
    }
}
