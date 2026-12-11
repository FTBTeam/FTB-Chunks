package dev.ftb.mods.ftbchunks.core.mixin;

import dev.ftb.mods.ftbchunks.core.BlockStateFTBC;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluids;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(BlockState.class)
public abstract class BlockStateMixin implements BlockStateFTBC {
	@Unique
    private Boolean fTBChunks121$cachedFTBCIsWater;

	@Override
	public boolean ftbchunks$isWater() {
		if (fTBChunks121$cachedFTBCIsWater == null) {
			fTBChunks121$cachedFTBCIsWater = ((BlockState) (Object) this).getFluidState().getType().isSame(Fluids.WATER);
		}

		return fTBChunks121$cachedFTBCIsWater;
	}
}
