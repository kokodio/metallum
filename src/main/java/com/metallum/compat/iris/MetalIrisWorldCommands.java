package com.metallum.compat.iris;

import com.metallum.render.MetalConversions;
import com.metallum.render.MetalDevice;
import com.metallum.render.MetalGpuBuffer;
import com.metallum.render.MetalRenderPass;
import com.metallum.render.MetalUtilities;

import java.util.List;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import io.github.kokodio.metaljvm.metal.MTLTexture;
import net.irisshaders.iris.backend.ForwardingRenderPass;
import net.irisshaders.iris.backend.GraphicsPipeline;
import net.irisshaders.iris.backend.WorldPassCommands;

final class MetalIrisWorldCommands extends ForwardingRenderPass implements WorldPassCommands {
    private final MetalDevice device;
    private final MetalRenderPass pass;
    private final boolean owned;
    private MetalIrisShader.Pipeline pipeline;
    private boolean ended;
    private final ByteBuffer constants = ByteBuffer.allocateDirect(128).order(ByteOrder.nativeOrder());

    MetalIrisWorldCommands(MetalDevice device, MetalRenderPass pass, boolean owned) {
        super(pass);
        this.device = device;
        this.pass = pass;
        this.owned = owned;
    }

    @Override
    public void bindPipeline(GraphicsPipeline pipeline) {
        this.pipeline = (MetalIrisShader.Pipeline) pipeline;
        this.pass.setPipeline(this.pipeline.nativePipeline());
        // ExtendedShader.apply() exposes draw resources only during this call.
        // MetalRenderPass retains the resolved bindings and reapplies them on encoder changes.
        this.pipeline.bind(this.pass);
        updateConstants();
    }

    private void updateConstants() {
        // Iris reserves the first 32 bytes for shader uniforms; draw constants start at 32.
        ByteBuffer values = this.pipeline.bindings().pushConstants();
        if (values != null && values.hasRemaining()) {
            if (values.remaining() > this.constants.capacity()) {
                throw new IllegalStateException("Iris push constants exceed Metal bridge capacity");
            }
            this.constants.duplicate().position(0).put(values.duplicate());
        }
        this.pass.pushConstants(this.constants.duplicate());
    }

    @Override
    public void pushConstants(ByteBuffer value) {
        if (this.pipeline == null) {
            super.pushConstants(value);
        } else {
            this.constants.duplicate().position(32).put(value.duplicate());
            this.pass.pushConstants(this.constants.duplicate());
        }
    }

    @Override
    public void setPipeline(BackendRenderPipeline pipeline) {
        this.pipeline = null;
        super.setPipeline(pipeline);
    }

    @Override
    public void setViewport(int x, int y, int width, int height) {
        this.pass.setViewport(x, y, width, height);
    }

    @Override
    public void setAttachments(List<GpuTextureView> colors, GpuTextureView depth, RenderPass.RenderArea area) {
        this.pass.setAttachments(colors.toArray(GpuTextureView[]::new), depth, area);
    }

    @Override
    public long getTexelBufferView(GpuBufferSlice slice, GpuFormat format) {
        MetalGpuBuffer buffer = (MetalGpuBuffer) slice.buffer();
        if (slice.length() <= 0 || slice.length() % format.blockSize() != 0) {
            throw new IllegalArgumentException("Invalid Iris texel buffer range");
        }
        MTLTexture texture = MetalUtilities.nonNil(MetalUtilities.newBufferTextureView(this.device.metalDevice(),
                buffer.metalBuffer(), buffer.storageMode(), MetalConversions.pixelFormat(format),
                slice.offset(), slice.length() / format.blockSize(), slice.length()), "Iris texel buffer");
        this.device.createCommandEncoder().queueForDestroy(texture::release);
        return texture.handle();
    }

    @Override
    public void end() {
        if (!this.ended) {
            this.ended = true;
            this.pipeline = null;
            if (this.owned) {
                this.device.createCommandEncoder().submitRenderPass();
                this.device.createCommandEncoder().endEncoder();
            }
        }
    }

    @Override
    public void close() {
        end();
    }
}
