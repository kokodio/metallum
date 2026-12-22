package com.metallum.compat.iris;

import com.metallum.render.MetalDevice;
import com.metallum.render.MetalGpuSampler;
import com.metallum.render.MetalGpuTexture;
import com.metallum.render.MetalGpuTextureView;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.*;
import java.util.function.BiConsumer;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout.UniformDescription;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.textures.*;
import com.mojang.renderpearl.util.TextureViewAndSampler;
import io.github.kokodio.metaljvm.metal.*;
import net.irisshaders.iris.gl.sampler.GlSampler;
import net.irisshaders.iris.pipeline.transform.ShaderResourceLayout;
import net.irisshaders.iris.samplers.ProgramSamplers;
import net.irisshaders.iris.uniforms.buffer.DrawUniforms;

final class MetalIrisBindings implements AutoCloseable {
    private final MetalDevice device;
    private final ShaderResourceLayout layout;
    private final ProgramSamplers samplers;
    private final DrawUniforms uniforms;
    private final List<UniformDescription> descriptions = new ArrayList<>();
    private final Map<GlSampler.Description, GpuSampler> nativeSamplers = new HashMap<>();

    MetalIrisBindings(MetalDevice device, ShaderResourceLayout layout, ProgramSamplers samplers, DrawUniforms uniforms) {
        this.device = device;
        this.layout = layout;
        this.samplers = samplers;
        this.uniforms = uniforms;
        for (var descriptor : layout.descriptors()) {
            if (descriptor.count() != 1) {
                throw new UnsupportedOperationException("Iris Metal descriptor array: " + descriptor.name());
            }
            descriptions.add(switch (descriptor.kind()) {
                case UNIFORM_BUFFER, STORAGE_BUFFER -> new UniformDescription(descriptor.name(), UniformType.UNIFORM_BUFFER);
                case SAMPLER, IMAGE -> new UniformDescription(descriptor.name(), UniformType.COMBINED_IMAGE_SAMPLER);
            });
        }
    }

    List<UniformDescription> descriptions() {
        return this.descriptions;
    }

    // Flatten Vulkan set/binding pairs, accounting for Iris's reserved frame UBO binding.
    // Without bindless lowering, the same pair can identify both a UBO and a sampler.
    void remap(ByteBuffer spirv) {
        spirv.order(ByteOrder.LITTLE_ENDIAN);
        var words = spirv.asIntBuffer();
        Map<Integer, Integer> sets = new HashMap<>();
        Map<Integer, Integer> bindings = new HashMap<>();
        Map<Integer, Integer> storageClasses = new HashMap<>();
        for (int i = 5; i < words.limit();) {
            int instruction = words.get(i);
            int count = instruction >>> 16;
            if (count == 0 || i + count > words.limit()) {
                throw new IllegalArgumentException("Invalid SPIR-V instruction");
            }
            if ((instruction & 0xffff) == 59 && count >= 4) {
                // OpVariable: result type, result ID, storage class, optional initializer.
                storageClasses.put(words.get(i + 2), words.get(i + 3));
            }
            if ((instruction & 0xffff) == 71 && count >= 4) {
                int decoration = words.get(i + 2);
                if (decoration == 34) {
                    sets.put(words.get(i + 1), words.get(i + 3));
                } else if (decoration == 33) {
                    bindings.put(words.get(i + 1), words.get(i + 3));
                }
            }
            i += count;
        }
        Map<Integer, Integer> indexById = new HashMap<>();
        Map<Integer, Integer> idByIndex = new HashMap<>();
        for (var entry : bindings.entrySet()) {
            int id = entry.getKey();
            int set = sets.getOrDefault(id, 0);
            int binding = entry.getValue();
            int storageClass = storageClasses.getOrDefault(id, -1);
            int index = -1;

            for (int j = 0; j < this.layout.descriptors().size(); j++) {
                var descriptor = this.layout.descriptors().get(j);
                if (descriptor.set() == set && descriptor.binding() == binding
                        && matchesStorageClass(descriptor.kind(), storageClass)) {
                    if (index != -1) {
                        throw new IllegalStateException("Ambiguous Iris Metal descriptor for set/binding "
                                + set + "/" + binding + " storage class " + storageClass);
                    }
                    index = j;
                }
            }

            if (index == -1) {
                throw new IllegalStateException("Missing Iris Metal descriptor for set/binding "
                        + set + "/" + binding + " storage class " + storageClass);
            }

            Integer previousId = idByIndex.putIfAbsent(index, id);
            if (previousId != null && previousId != id) {
                throw new IllegalStateException("Multiple SPIR-V resources mapped to Iris descriptor "
                        + this.layout.descriptors().get(index).name());
            }
            indexById.put(id, index);
        }

        for (int i = 5; i < words.limit();) {
            int instruction = words.get(i);
            int count = instruction >>> 16;
            if ((instruction & 0xffff) == 71 && count >= 4) {
                int id = words.get(i + 1);
                int decoration = words.get(i + 2);
                Integer index = indexById.get(id);
                if ((decoration == 33 || decoration == 34) && index != null) {
                    words.put(i + 3, decoration == 34 ? 0 : index);
                }
            }
            i += count;
        }
    }

    private static boolean matchesStorageClass(ShaderResourceLayout.Kind kind, int storageClass) {
        return switch (kind) {
            case UNIFORM_BUFFER -> storageClass == 2; // Uniform
            case STORAGE_BUFFER -> storageClass == 12; // StorageBuffer
            case SAMPLER, IMAGE -> storageClass == 0; // UniformConstant
        };
    }

    ByteBuffer pushConstants() {
        return this.uniforms.pushConstants();
    }

    void bind(BiConsumer<Integer, Object> setter) {
        for (int i = 0; i < this.layout.descriptors().size(); i++) {
            var d = this.layout.descriptors().get(i);
            Object value = switch (d.kind()) {
                case UNIFORM_BUFFER, STORAGE_BUFFER -> buffer(d);
                case SAMPLER -> sampler(d.name());
                case IMAGE -> image(d.name());
            };
            setter.accept(i, value);
        }
    }

    private GpuBufferSlice buffer(ShaderResourceLayout.Descriptor descriptor) {
        String name = descriptor.name();
        if (ShaderResourceLayout.UNIFORM_BLOCK.equals(name)) {
            ByteBuffer bytes = this.uniforms.data().duplicate();
            try (var mapped = this.device.createCommandEncoder().transientMemory()
                    .allocateGpuMapped(bytes.remaining(), 256, GpuBuffer.USAGE_UNIFORM)) {
                mapped.data().put(bytes);
                return mapped.slice();
            }
        }
        if (ShaderResourceLayout.FRAME_BLOCK.equals(name)) {
            if (this.uniforms.frameUniforms() != null) {
                return this.uniforms.frameUniforms().snapshot();
            }
            if (this.samplers.getPackSamplers().getResources() instanceof MetalPackResources pack
                    && pack.getFrameUniforms() != null) {
                return pack.getFrameUniforms();
            }
            throw new IllegalStateException("Missing Iris frame uniform buffer");
        }
        var buffers = this.uniforms.uniformBuffers().get(name);
        if (buffers == null) {
            buffers = this.samplers.getPackSamplers().getBufferBindings(this.layout).get(name);
        }
        if (buffers == null || buffers.size() != 1) {
            throw new IllegalStateException("Missing Iris Metal buffer: " + name);
        }
        return buffers.getFirst();
    }

    private Object sampler(String name) {
        var binding = Objects.requireNonNull(this.samplers.getSamplers().get(name), "Missing Iris sampler " + name);
        if (binding.texelBuffer() != null) {
            long handle = binding.texelBuffer().getAsLong();
            if (handle == 0) {
                throw new IllegalStateException("Missing texel buffer " + name);
            }
            return new MTLTexture(handle);
        }
        var resolved = binding.texture().resolve(binding.reference().type());
        GpuTextureView view = resolved.texture();
        if (view == null && resolved.image() instanceof MetalIrisImage image) {
            view = image.view();
        }
        Objects.requireNonNull(view, "Missing Iris texture " + name);
        GpuSampler sampler = resolved.nativeSampler();
        if (sampler == null) {
            var description = resolved.sampler();
            if (description == null) {
                description = new GlSampler.Description(false, false, false, false, true);
            }
            sampler = this.nativeSamplers.computeIfAbsent(description, this::createSampler);
        }
        this.device.createCommandEncoder().flushPendingClear((MetalGpuTexture) view.texture());
        return new TextureViewAndSampler(view, sampler);
    }

    private MTLTexture image(String name) {
        var binding = Objects.requireNonNull(this.samplers.getImages().get(name), "Missing Iris image " + name);
        GpuTextureView view = binding.texture() == null ? null : binding.texture().get();
        if (view == null && binding.image() != null && binding.image().get() instanceof MetalIrisImage image) {
            view = image.view();
        }
        Objects.requireNonNull(view, "Missing Iris image " + name);
        this.device.createCommandEncoder().flushPendingClear((MetalGpuTexture) view.texture());
        ((MetalGpuTexture) view.texture()).markContentsDirty();
        return ((MetalGpuTextureView) view).metalTexture();
    }

    private GpuSampler createSampler(GlSampler.Description description) {
        AddressMode address = description.clamp() ? AddressMode.CLAMP_TO_EDGE : AddressMode.REPEAT;
        FilterMode filter = description.linear() ? FilterMode.LINEAR : FilterMode.NEAREST;
        MTLSamplerMipFilter mip = !description.mipmapped() ? MTLSamplerMipFilter.NotMipmapped
                : description.linearMips() ? MTLSamplerMipFilter.Linear : MTLSamplerMipFilter.Nearest;
        return new MetalGpuSampler(this.device, address, address, filter, filter, 1,
                description.mipmapped() ? OptionalDouble.empty() : OptionalDouble.of(0), mip,
                description.hardwareShadow() ? MTLCompareFunction.LessEqual : MTLCompareFunction.Never);
    }

    @Override
    public void close() {
        this.nativeSamplers.values().forEach(GpuSampler::close);
        this.nativeSamplers.clear();
    }
}
