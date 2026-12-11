package dev.ftb.mods.ftbchunks.client.map;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import dev.ftb.mods.ftbchunks.FTBChunks;
import dev.ftb.mods.ftbchunks.client.ClientTaskQueue;
import dev.ftb.mods.ftbchunks.client.FTBChunksClient;
import dev.ftb.mods.ftbchunks.util.RetryTracker;
import dev.ftb.mods.ftblibrary.icon.Color4I;
import dev.ftb.mods.ftblibrary.math.MathUtils;
import dev.ftb.mods.ftblibrary.math.XZ;
import net.minecraft.client.Minecraft;
import net.minecraft.world.level.ChunkPos;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

public class MapRegion implements MapTask {
	public static final Color4I GRID_COLOR = Color4I.rgba(70, 70, 70, 50);

	// how many times to try to read a region file which exists but can't be read, before giving up on it
	private static final int MAX_LOAD_ATTEMPTS = 3;

	public final MapDimension dimension;
	public final XZ pos;

	@Nullable
	private volatile MapRegionData data;
	// temporary empty data handed out while a failing region load is being retried; never saved. Guarded by the manager lock
	@Nullable
	private MapRegionData fallbackData;
	private volatile long lastDataAccess; // time of last access, so stale regions can be released to save memory
	private volatile boolean isLoadingData;
	private boolean shouldSave;
	private NativeImage renderedMapImage;
	private boolean updateRenderedMapImage;
	private boolean updateRenderedMapTexture;
	private int renderedMapImageTextureId;
	private boolean mapImageLoaded;
	private boolean renderingMapImage;
	private final Map<XZ, MapChunk> chunks = new HashMap<>();

	private final RetryTracker loadingRetryTracker = new RetryTracker();
	private final RetryTracker renderRetryTracker = new RetryTracker();

	public MapRegion(MapDimension d, XZ p) {
		dimension = d;
		pos = p;
		data = null;
		isLoadingData = false;
		shouldSave = false;
		renderedMapImage = null;
		updateRenderedMapImage = true;
		updateRenderedMapTexture = true;
		renderedMapImageTextureId = -1;
		mapImageLoaded = false;
	}

	public void created() {
		dimension.markDirty();
	}

	public boolean isDataLoaded() {
		return data != null;
	}

	public long getLastDataAccess() {
		return lastDataAccess;
	}

	public boolean isMapImageLoaded() {
		return mapImageLoaded;
	}

	@NotNull
	public MapRegionData getDataBlocking() {
		return getDataBlockingNoSync();
	}

	/**
	 * Get the region data, loading it from disk if necessary. This never returns null, but if the region file
	 * exists and can't currently be read, the returned data is a temporary, empty, <em>unpublished</em> placeholder:
	 * the region is not considered loaded ({@link #isDataLoaded()} is false), it is never saved, and loading is
	 * retried with backoff. After {@link #MAX_LOAD_ATTEMPTS} failed attempts the damaged file is moved aside
	 * (see {@link MapRegionData#quarantineDamagedFile()}) and a fresh empty region is published in its place.
	 *
	 * @return the region data
	 */
	@NotNull
	public MapRegionData getDataBlockingNoSync() {
		MapRegionData localData = data;

		if (localData == null) {
			boolean recovering = loadingRetryTracker.failureCount() > 0;
			if (recovering && !loadingRetryTracker.readyToTry()) {
				// a previous load failed; don't hammer the disk until the backoff delay has expired
				return getFallbackData();
			}

			// Constructs and reads the (potentially slow - disk I/O + image decoding) MapRegionData without
			// holding the global manager lock, so other regions aren't blocked while this one loads.
			MapRegionData newData = new MapRegionData(this);
			boolean readOk = false;
			try {
				newData.read();
				loadingRetryTracker.succeeded();
				readOk = true;
			} catch (Exception ex) {
				loadingRetryTracker.failed();
				FTBChunks.LOGGER.error("can't read map region data for {}/{} (attempt {}/{})",
						dimension.dimension.location(), pos, loadingRetryTracker.failureCount(), MAX_LOAD_ATTEMPTS, ex);
			}

			if (!readOk) {
				if (loadingRetryTracker.failureCount() < MAX_LOAD_ATTEMPTS) {
					// Don't publish: leave data null so that loading gets retried, and so that this
					// partial/empty data can never be saved over the (possibly recoverable) file on disk
					return getFallbackData();
				}

				// Retries exhausted. Keep the damaged file for manual recovery, and start the region afresh.
				// The chunk table may have been partially populated from the damaged file, so reset that too.
				newData.quarantineDamagedFile();
				newData = new MapRegionData(this);
				synchronized (dimension.getManager().lock) {
					chunks.clear();
				}
				loadingRetryTracker.succeeded();
			}

			// This is the only part that actually needs to use the global lock
			boolean published = false;
			synchronized (dimension.getManager().lock) {
				if (data == null) {
					data = newData;
					fallbackData = null;
					published = true;
				}
				localData = data;
			}

			if (published && recovering) {
				// anything rendered from the placeholder data is stale now
				update(false);
			}
		}

		lastDataAccess = System.currentTimeMillis();
		return Objects.requireNonNull(localData);  // localData should never be null at this point!
	}

	private MapRegionData getFallbackData() {
		synchronized (dimension.getManager().lock) {
			if (fallbackData == null) {
				fallbackData = new MapRegionData(this);
			}
			return fallbackData;
		}
	}

	@Nullable
	public MapRegionData getData() {
		if (data == null && !isLoadingData && loadingRetryTracker.readyToTry()) {
			isLoadingData = true;
			try {
				FTBChunksClient.MAP_EXECUTOR.execute(() -> {
					try {
						getDataBlocking();
					} finally {
						isLoadingData = false;
					}
				});
			} catch (Exception ex) {
				isLoadingData = false;
				loadingRetryTracker.failed();
				FTBChunks.LOGGER.error("couldn't schedule data load for region {}: {}", pos, ex.getMessage());
			}
		}

		if (data != null) {
			lastDataAccess = System.currentTimeMillis();
		}

		return data;
	}

	public NativeImage getRenderedMapImage() {
		synchronized (dimension.getManager().lock) {
			if (renderedMapImage == null) {
				renderedMapImage = new NativeImage(NativeImage.Format.RGBA, 512, 512, true);
				renderedMapImage.fillRect(0, 0, 512, 512, 0);
				update(false);
			}
		}

		if (updateRenderedMapImage && !renderingMapImage && renderRetryTracker.readyToTry()) {
			updateRenderedMapImage = false;
			mapImageLoaded = false;
			renderingMapImage = true;

			RenderMapImageTask task = new RenderMapImageTask(this);
			FTBChunksClient.MAP_EXECUTOR.execute(() -> {
				try {
					task.runMapTask();
					renderRetryTracker.succeeded();
				} catch (Exception ex) {
					renderRetryTracker.failed();
					renderingMapImage = false;
					FTBChunks.LOGGER.error(
							"Failed to render map image for region {} (attempt {}), retrying in {} ms",
							pos, renderRetryTracker.failureCount(), renderRetryTracker.getDelay(), ex);
				}
			});
		}

		return renderedMapImage;
	}

	public int getRenderedMapImageTextureId() {
		if (renderedMapImageTextureId == -1) {
			renderedMapImageTextureId = FTBChunksClient.INSTANCE.generateTextureId(512, 512);
		}

		getRenderedMapImage();

		if (updateRenderedMapTexture) {
			mapImageLoaded = false;

			Minecraft.getInstance().submit(() -> {
				RenderSystem.bindTexture(renderedMapImageTextureId);
				uploadRenderedMapImage();
				mapImageLoaded = true;
				FTBChunksClient.INSTANCE.scheduleMinimapUpdate();
			});

			updateRenderedMapTexture = false;
		}

		return renderedMapImageTextureId;
	}

	public void release(boolean releaseMapChunks) {
		MapRegionData oldData;
		synchronized (dimension.getManager().lock) {
			oldData = data;
			data = null;
			fallbackData = null;
		}

		if (shouldSave && oldData != null) {
			try {
				oldData.write();
			} catch (IOException ex) {
				ex.printStackTrace();
			}
		}

		if (releaseMapChunks) chunks.clear();
		lastDataAccess = 0L;
		isLoadingData = false;
		releaseMapImage();
	}

	public void releaseIfStale(long now, long releaseIntervalMillis) {
		if (now - lastDataAccess > releaseIntervalMillis && data != null) {
			if (pos.equals(XZ.regionFromChunk(Minecraft.getInstance().player.chunkPosition()))) {
				FTBChunks.LOGGER.debug("not releasing region {} / {} - player present", this, pos);
				return;  // don't release region where the player is
			}
			for (ChunkPos cp : FTBChunksClient.INSTANCE.getPendingRerender()) {
				if (XZ.regionFromChunk(cp).equals(pos)) {
					FTBChunks.LOGGER.debug("not releasing region {} / {} - re-render pending", this, pos);
					return;  // don't release regions that have a re-render pending
				}
			}
			FTBChunks.LOGGER.debug("releasing data for region {} / {} (not accessed in last {} seconds)", this, pos, releaseIntervalMillis / 1000L);
			release(false);
		}
	}

	public void releaseMapImage() {
		synchronized (dimension.getManager().lock) {
			if (renderedMapImage != null) {
				renderedMapImage.close();
				renderedMapImage = null;
			}
		}

		if (renderedMapImageTextureId != -1) {
			GlStateManager._deleteTexture(renderedMapImageTextureId);
			renderedMapImageTextureId = -1;
		}

		mapImageLoaded = false;
	}

	@Override
	public void runMapTask() throws Exception {
		MapRegionData localData = data;
		if (localData != null) {
			localData.write();
		}
	}

	public void setRenderedMapImageRGBA(int x, int z, int col) {
		synchronized (dimension.getManager().lock) {
			getRenderedMapImage().setPixelRGBA(x, z, col);
		}
	}

	private void uploadRenderedMapImage() {
		synchronized (dimension.getManager().lock) {
			getRenderedMapImage().upload(0, 0, 0, false);
		}
	}

	public void afterImageRenderTask() {
		synchronized (dimension.getManager().lock) {
			updateRenderedMapTexture = true;
			FTBChunksClient.INSTANCE.scheduleMinimapUpdate();
			renderingMapImage = false;
		}
	}

	public void update(boolean save) {
		if (save) {
			markDirty();
			dimension.markDirty();
		}

		updateRenderedMapImage = true;
		updateRenderedMapTexture = true;
		FTBChunksClient.INSTANCE.scheduleMinimapUpdate();
	}

	public MapRegion offset(int x, int z) {
		return dimension.getRegion(pos.offset(x, z));
	}

	public RegionSyncKey getSyncKey() {
		return new RegionSyncKey(dimension.dimension, pos.x(), pos.z(), MathUtils.RAND.nextInt());
	}

	public double distToPlayer() {
		return MathUtils.distSq(pos.x() * 512D + 256D, pos.z() * 512D + 256D, Minecraft.getInstance().player.getX(), Minecraft.getInstance().player.getZ());
	}

	@Override
	public String toString() {
		return pos.toRegionString();
	}

	public MapChunk getMapChunk(XZ xz) {
		return chunks.get(xz);
	}

	public MapChunk getOrCreateMapChunk(XZ xz) {
		return chunks.computeIfAbsent(xz, p -> new MapChunk(this, p).created());
	}

	public MapChunk getChunkForAbsoluteChunkPos(XZ pos) {
		XZ effectivePos = pos.x() != (pos.x() & 31) || pos.z() != (pos.z() & 31) ?
				XZ.of(pos.x() & 31, pos.z() & 31) :
				pos;

		synchronized (dimension.getManager().lock) {
			return getOrCreateMapChunk(effectivePos);
		}
	}

	public void addMapChunk(MapChunk mapChunk) {
		chunks.put(mapChunk.getPos(), mapChunk);
	}

	public Collection<MapChunk> getModifiedChunks() {
		return chunks.values().stream().filter(c -> c.getModified() > 0L).toList();
	}

	public void saveIfChanged() {
		if (shouldSave) {
			ClientTaskQueue.queue(this);
			shouldSave = false;
		}
	}

	public void markDirty() {
		shouldSave = true;
	}
}