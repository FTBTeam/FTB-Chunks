package dev.ftb.mods.ftbchunks.core.mixin;

import dev.ftb.mods.ftbchunks.FTBChunks;
import dev.ftb.mods.ftbchunks.client.FTBChunksClient;
import net.minecraft.Util;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.concurrent.TimeUnit;

@Mixin(Util.class)
public abstract class UtilMixin {
	@Inject(method = "shutdownExecutors", at = @At("RETURN"))
	private static void ftbchunks$shutdownExecutors(CallbackInfo ci) {
		FTBChunks.LOGGER.info("Shutting down map thread");
		FTBChunksClient.MAP_EXECUTOR.shutdown();

		boolean shutdownOK;
		try {
			shutdownOK = FTBChunksClient.MAP_EXECUTOR.awaitTermination(3L, TimeUnit.SECONDS);
		} catch (InterruptedException ex) {
			shutdownOK = false;
		}

		if (!shutdownOK) {
			FTBChunksClient.MAP_EXECUTOR.shutdownNow();
		}
	}
}
