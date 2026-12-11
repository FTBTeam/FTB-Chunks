package dev.ftb.mods.ftbchunks.core.mixin;

import dev.ftb.mods.ftbchunks.core.BiomeFTBC;
import net.minecraft.world.level.biome.Biome;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(Biome.class)
public abstract class BiomeMixin implements BiomeFTBC {
	@Unique
    private int ftbchunks$biomeColorIndex = -1;

	@Override
	public void ftbchunks$setBiomeColorIndex(int c) {
		ftbchunks$biomeColorIndex = c;
	}

	@Override
	public int ftbchunks$getBiomeColorIndex() {
		return ftbchunks$biomeColorIndex;
	}
}
