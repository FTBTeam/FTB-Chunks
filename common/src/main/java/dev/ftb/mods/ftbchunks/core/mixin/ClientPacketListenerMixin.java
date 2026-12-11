package dev.ftb.mods.ftbchunks.core.mixin;

import dev.ftb.mods.ftbchunks.client.FTBChunksClient;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientPacketListener.class)
public abstract class ClientPacketListenerMixin {
	@Inject(method = "handleChunkBlocksUpdate", at = @At("RETURN"))
	public void ftbchunks$handleChunkBlocksUpdate(ClientboundSectionBlocksUpdatePacket packet, CallbackInfo ci) {
		FTBChunksClient.INSTANCE.handlePacket(packet);
	}

	@Inject(method = "handleLevelChunkWithLight", at = @At("RETURN"))
	public void ftbchunks$handleLevelChunk(ClientboundLevelChunkWithLightPacket packet, CallbackInfo ci) {
		FTBChunksClient.INSTANCE.handlePacket(packet);
	}

	@Inject(method = "handleBlockUpdate", at = @At("RETURN"))
	public void ftbchunks$handleBlockUpdate(ClientboundBlockUpdatePacket packet, CallbackInfo ci) {
		FTBChunksClient.INSTANCE.handlePacket(packet);
	}
}
