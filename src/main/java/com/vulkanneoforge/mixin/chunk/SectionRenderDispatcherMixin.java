package com.vulkanneoforge.mixin.chunk;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.vulkanneoforge.bench.Benchmark;
import com.vulkanneoforge.telemetry.VkCounters;
import com.vulkanneoforge.upload.AsyncTerrainUploader;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(SectionRenderDispatcher.class)
public abstract class SectionRenderDispatcherMixin {
    @WrapMethod(method = "uploadTerrainBuffersToGpu")
    private void vulkanneoforge$timeUpload(Operation<Void> original) {
        long start = System.nanoTime();
        long copiesBefore = VkCounters.UPLOAD_COPIES.get();
        AsyncTerrainUploader.beginScope();
        try {
            original.call();
        } finally {
            AsyncTerrainUploader.endScope();
            VkCounters.TERRAIN_UPLOAD_NANOS.add(System.nanoTime() - start);
            if (VkCounters.UPLOAD_COPIES.get() != copiesBefore) {
                Benchmark.markTerrainUpload();
            }
        }
    }
}
