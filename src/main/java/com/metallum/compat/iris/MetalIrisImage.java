package com.metallum.compat.iris;

import com.metallum.render.MetalDevice;
import com.metallum.render.MetalGpuTexture;
import com.metallum.render.MetalGpuTextureView;

import java.nio.ByteBuffer;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.irisshaders.iris.backend.IrisImage;
import net.irisshaders.iris.gl.texture.TextureType;
import org.joml.Vector4f;

final class MetalIrisImage implements IrisImage {
    private final MetalDevice device;
    private final TextureType type;
    private final GpuTexture texture;
    private final GpuTextureView view;

    MetalIrisImage(MetalDevice device, String name, TextureType type, GpuFormat format, int width, int height, int depth, boolean storage) {
        if (type != TextureType.TEXTURE_2D || depth > 1) {
            throw new UnsupportedOperationException("Iris Metal image dimension: " + type);
        }
        this.device = device;
        this.type = type;
        int usage = GpuTexture.USAGE_COPY_SRC | GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING
                | GpuTexture.USAGE_RENDER_ATTACHMENT;
        if (storage) {
            usage |= MetalGpuTexture.USAGE_SHADER_WRITE;
        }
        this.texture = device.createTexture(name, usage, format, width, height, 1, 1);
        this.view = device.createTextureView(this.texture, 0, 1);
    }

    GpuTextureView view() { return this.view; }
    @Override public TextureType getType() { return this.type; }
    @Override public int getWidth() { return this.texture.getWidth(0); }
    @Override public int getHeight() { return this.texture.getHeight(0); }
    @Override public int getDepth() { return 1; }
    @Override public long getView() { return ((MetalGpuTextureView) this.view).metalTexture().handle(); }

    @Override
    public void upload(ByteBuffer data) {
        this.device.createCommandEncoder().writeToTexture(this.texture, data.slice(), 0, 0, 0, 0, getWidth(), getHeight());
    }

    @Override
    public void clear() {
        this.device.createCommandEncoder().clearColorTexture(this.texture, new Vector4f());
    }

    @Override
    public void close() {
        this.view.close();
        this.texture.close();
    }
}
