package com.metallum.compat.iris;

import com.metallum.render.MetalDevice;
import com.metallum.render.MetalGpuTexture;
import com.metallum.render.MetalGpuTextureView;
import com.metallum.render.MetalUtilities;

import java.util.HashMap;
import java.util.Map;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuTexture;
import io.github.kokodio.metaljvm.metal.*;

final class MetalIrisMipmaps implements AutoCloseable {
    private static final String VERTEX = """
            #include <metal_stdlib>
            using namespace metal;
            struct Varying { float4 position [[position]]; float2 uv; };
            vertex Varying mipVertex(uint id [[vertex_id]]) {
                float2 p = float2((id << 1) & 2, id & 2);
                return {float4(p * float2(2, -2) + float2(-1, 1), 0, 1), p};
            }
            """;

    private final MetalDevice device;
    private final Map<String, MTLRenderPipelineState> pipelines = new HashMap<>();

    MetalIrisMipmaps(MetalDevice device) {
        this.device = device;
    }

    void generate(GpuTexture texture, boolean linear, boolean depth) {
        if (texture.getMipLevels() <= 1) {
            return;
        }
        MetalGpuTexture metal = (MetalGpuTexture) texture;
        var encoder = this.device.createCommandEncoder();
        encoder.flushPendingClear(metal);
        if (linear && !depth && !texture.getFormat().name().endsWith("_UINT") && !texture.getFormat().name().endsWith("_SINT")) {
            encoder.blitCommandEncoder().generateMipmapsForTexture(metal.metalTexture());
            encoder.endEncoder();
            metal.markContentsDirty();
            return;
        }
        if (texture.getDepthOrLayers() != 1) {
            throw new UnsupportedOperationException("Iris Metal mipmap requires 2D texture");
        }
        String format = texture.getFormat().name();
        String type = format.endsWith("_UINT") ? "uint" : format.endsWith("_SINT") ? "int" : "float";
        MTLRenderPipelineState pipeline = this.pipelines.computeIfAbsent(format + ":" + depth,
                ignored -> createPipeline(metal.mtlPixelFormat(), type, depth));
        for (int level = 1; level < texture.getMipLevels(); level++) {
            try (var source = this.device.createTextureView(texture, level - 1, 1);
                 var target = this.device.createTextureView(texture, level, 1)) {
                MTLTexture src = ((MetalGpuTextureView) source).metalTexture();
                MTLTexture dst = ((MetalGpuTextureView) target).metalTexture();
                int width = target.getWidth(0);
                int height = target.getHeight(0);
                var render = encoder.renderCommandEncoder(
                        depth ? new MTLTexture[0] : new MTLTexture[]{dst},
                        depth ? new MTLPixelFormat[0] : new MTLPixelFormat[]{metal.mtlPixelFormat()},
                        depth ? dst : null, depth ? metal.mtlPixelFormat() : MTLPixelFormat.Invalid,
                        width, height, null, null, new RenderPass.RenderArea(0, 0, width, height), true);
                render.setRenderPipelineState(pipeline);
                render.setCullMode(MTLCullMode.None);
                render.setTriangleFillMode(MTLTriangleFillMode.Fill);
                render.setScissorRect(new MTLScissorRect(0, 0, width, height));
                if (depth) {
                    render.setDepthStencilState(this.device.depthStencilState(MTLCompareFunction.Always, true));
                }
                render.setFragmentTexture(src, 0);
                render.drawPrimitives(MTLPrimitiveType.Triangle, 0, 3);
                encoder.endEncoder();
            }
        }
        metal.markContentsDirty();
    }

    private MTLRenderPipelineState createPipeline(MTLPixelFormat format, String type, boolean depth) {
        String fragment = depth ? """
                struct DepthOut { float depth [[depth(any)]]; };
                fragment DepthOut mipFragment(Varying in [[stage_in]], depth2d<float> source [[texture(0)]]) {
                    constexpr sampler s(coord::normalized, address::clamp_to_edge, filter::linear);
                    return {source.sample(s, in.uv)};
                }
                """ : """
                fragment %s4 mipFragment(Varying in [[stage_in]], texture2d<%s, access::read> source [[texture(0)]]) {
                    uint2 size = uint2(source.get_width(), source.get_height());
                    return source.read(min(uint2(in.uv * float2(size)), size - 1));
                }
                """.formatted(type, type);
        var vertex = MetalUtilities.nonNil(this.device.getOrCompileFunction(VERTEX, "mipVertex", "Iris mip vertex"), "Iris mip vertex");
        var pixel = MetalUtilities.nonNil(this.device.getOrCompileFunction(VERTEX + fragment, "mipFragment", "Iris mip fragment"), "Iris mip fragment");
        MTLRenderPipelineDescriptor descriptor = MTLRenderPipelineDescriptor.alloc().init();
        try {
            descriptor.setVertexFunction(vertex);
            descriptor.setFragmentFunction(pixel);
            if (depth) {
                descriptor.setDepthAttachmentPixelFormat(format);
            } else {
                descriptor.colorAttachments().objectAtIndexedSubscript(0).setPixelFormat(format);
            }
            return MetalUtilities.nonNil(MetalUtilities.newRenderPipelineState(this.device.metalDevice(), descriptor), "Iris mip pipeline");
        } finally {
            descriptor.release();
        }
    }

    @Override
    public void close() {
        this.pipelines.values().forEach(this.device::queueResourceRelease);
        this.pipelines.clear();
    }
}
