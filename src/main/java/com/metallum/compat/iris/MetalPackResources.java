package com.metallum.compat.iris;

import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import net.irisshaders.iris.backend.PackResources;

public final class MetalPackResources implements PackResources {
    private GpuBufferSlice frameUniforms;

    @Override
    public void beginFrame(GpuBufferSlice uniforms) {
        this.frameUniforms = uniforms;
    }

    public GpuBufferSlice getFrameUniforms() {
        return this.frameUniforms;
    }

    @Override
    public void close() {
        this.frameUniforms = null;
    }
}
