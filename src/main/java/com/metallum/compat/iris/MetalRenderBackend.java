package com.metallum.compat.iris;

import com.metallum.render.MetalCommandEncoder;
import com.metallum.render.MetalConversions;
import com.metallum.render.MetalDevice;
import com.metallum.render.MetalGpuBuffer;
import com.metallum.render.MetalRenderPass;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Optional;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.RenderPassBackend;
import io.github.kokodio.metaljvm.foundation.NSRange;
import net.irisshaders.iris.backend.*;
import net.irisshaders.iris.gl.texture.TextureType;
import net.irisshaders.iris.mixin.FrontendDeviceAccessor;
import net.irisshaders.iris.pipeline.transform.PatchedShader;
import net.irisshaders.iris.samplers.PackSamplers;
import net.irisshaders.iris.samplers.ProgramSamplers;
import net.irisshaders.iris.uniforms.buffer.DrawUniforms;
import org.joml.Vector4f;
import org.lwjgl.system.MemoryUtil;

public final class MetalRenderBackend implements RenderBackend {
    private final MetalDevice device = (MetalDevice) ((FrontendDeviceAccessor) RenderSystem.getDevice()).iris$getBackend();
    private final MetalCommandEncoder encoder = this.device.createCommandEncoder();
    private final MetalIrisMipmaps mipmaps = new MetalIrisMipmaps(this.device);

    @Override
    public WorldPassCommands createRenderPass(RenderPassDescriptor descriptor) {
        return new MetalIrisWorldCommands(this.device, (MetalRenderPass) this.encoder.createRenderPass(descriptor), true);
    }

    @Override
    public WorldPassCommands adaptRenderPass(RenderPassBackend backend, RenderPass.RenderArea area) {
        MetalIrisWorldCommands commands = new MetalIrisWorldCommands(this.device, (MetalRenderPass) backend, false);
        commands.setViewport(area.x(), area.y(), area.width(), area.height());
        return commands;
    }

    @Override
    public void generateMipmaps(GpuTexture texture, boolean linear) {
        this.mipmaps.generate(texture, linear, false);
    }

    @Override
    public void generateDepthMips(GpuTexture texture) {
        this.mipmaps.generate(texture, true, true);
    }

    @Override
    public void clearColors(List<GpuTextureView> textures, Vector4f color) {
        for (GpuTextureView view : textures) {
            if (view == null) {
                continue;
            }
            RenderPassDescriptor descriptor = RenderPassDescriptor.builder(() -> "Iris clear")
                    .withColorAttachment(view, Optional.of(color))
                    .withRenderArea(new RenderPass.RenderArea(0, 0, view.getWidth(0), view.getHeight(0)))
                    .build();
            this.encoder.createRenderPass(descriptor);
            this.encoder.submitRenderPass();
        }
    }

    @Override
    public PackResources createPackResources(PackSamplers samplers) {
        return new MetalPackResources();
    }

    @Override
    public GraphicsShader createGraphicsShader(String name, PatchedShader shader, ProgramSamplers samplers, DrawUniforms uniforms) {
        return new MetalIrisShader(this.device, name, shader, samplers, uniforms);
    }

    @Override
    public ComputePipeline createComputePipeline(String name, PatchedShader shader, ProgramSamplers samplers, DrawUniforms uniforms) {
        return new MetalIrisCompute(this.device, name, shader, samplers, uniforms);
    }

    @Override
    public IrisImage createImage(String name, TextureType type, GpuFormat format, int width, int height, int depth, boolean storage) {
        return new MetalIrisImage(this.device, name, type, format, width, height, depth, storage);
    }

    @Override
    public GpuBuffer createStorageBuffer(String name, long size, byte[] data) {
        if (size <= 0 || (data != null && data.length > size)) {
            throw new IllegalArgumentException("Invalid Iris storage buffer size: " + size);
        }
        MetalGpuBuffer buffer = (MetalGpuBuffer) this.device.createBuffer(() -> name, MetalGpuBuffer.USAGE_SHADER_STORAGE | GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_COPY_SRC | GpuBuffer.USAGE_INDIRECT_PARAMETERS, size);
        this.encoder.blitCommandEncoder().fillBuffer(buffer.metalBuffer(), new NSRange(0, buffer.allocationSize()), (byte) 0);
        this.encoder.endEncoder();
        if (data != null && data.length > 0) {
            ByteBuffer bytes = MemoryUtil.memAlloc(data.length);
            try {
                bytes.put(data).flip();
                this.encoder.writeToBuffer(buffer.slice(0, data.length), bytes);
            } finally {
                MemoryUtil.memFree(bytes);
            }
        }
        return buffer;
    }

    @Override
    public void retire(Runnable destructor) {
        this.encoder.queueForDestroy(destructor);
    }

    @Override
    public void sync(long sourceStages, long destinationStages, long access) {
        // Every encoder transition in Metallum uses its shared MTLFence.
        this.encoder.endEncoder();
    }

    @Override
    public void resetBindings() {
        this.encoder.endEncoder();
    }

    @Override
    public int getMipmapUsage(GpuFormat format) {
        return GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING;
    }

    @Override
    public GpuFormat getRenderTargetFormat(GpuFormat format) {
        String name = format.name();
        if (name.matches("RGB(8|16|32)_.*")) {
            return GpuFormat.valueOf("RGBA" + name.substring(3));
        }
        if (name.equals("RGBA4_UNORM")) {
            return GpuFormat.RGBA8_UNORM;
        }
        if (name.equals("RGB9E5_FLOAT")) {
            return GpuFormat.RGBA16_FLOAT;
        }
        MetalConversions.pixelFormat(format);
        return format;
    }

    @Override
    public void finishCompilation() {
        // Compilation in this backend is synchronous.
    }

    @Override
    public void close() {
        this.mipmaps.close();
    }
}
