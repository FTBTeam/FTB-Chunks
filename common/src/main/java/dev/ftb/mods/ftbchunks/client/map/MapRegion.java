package dev.ftb.mods.ftbchunks.client.map;

import dev.ftb.mods.ftbchunks.FTBChunks;
import dev.ftb.mods.ftbchunks.client.ClientTaskQueue;
import dev.ftb.mods.ftbchunks.client.FTBChunksClient;
import dev.ftb.mods.ftbchunks.util.RetryTracker;
import dev.ftb.mods.ftblibrary.client.util.ClientUtils;
import dev.ftb.mods.ftblibrary.icon.Color4I;
import dev.ftb.mods.ftblibrary.math.MathUtils;
import dev.ftb.mods.ftblibrary.math.XZ;
import net.minecraft.client.Minecraft;
import net.minecraft.world.level.ChunkPos;
import org.jspecify.annotations.Nullable;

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

	private final Map<XZ, MapChunk> chunks = new HashMap<>();
	private final MapRegionTexture regionTexture;

	private final RetryTracker retryTracker = new RetryTracker();

	public MapRegion(MapDimension dimension, XZ pos) {
		this.dimension = dimension;
		this.pos = pos;

		data = null;
		isLoadingData = false;
		shouldSave = false;
		regionTexture = new MapRegionTexture(this);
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

	// Marks this region as genuinely in-use (e.g. its already-baked map texture is actually being
	// displayed right now) without loading/touching its data. A region whose texture was baked once
	// and is still being shown doesn't call getDataBlocking() again, so without this the stale-data
	// reaper would eventually release it - and close its texture - while it's still on screen.
	public void touch() {
		lastDataAccess = System.currentTimeMillis();
	}

	public MapRegionData getDataBlocking() {
		return getDataBlockingNoSync();
	}

	public MapRegionData getDataBlockingNoSync() {
		MapRegionData localData = loadDataIfAbsent();
		lastDataAccess = System.currentTimeMillis();
		return localData;
	}

	/**
     * Like getDataBlocking(), but does NOT update lastDataAccess. Used for incidental reads of
     * this region's data that aren't a genuine user-facing access - e.g. a neighboring region
     * being pulled in purely to blend/shade the edge of a different region's map texture. Those
     * reads shouldn't make this region look "recently used" and so block it from being released
     * by the stale-data reaper while the player is nowhere near it.
     */
    public MapRegionData peekDataBlocking() {
		return loadDataIfAbsent();
	}

	/**
	 * Get the region data, loading it from disk if necessary. This never returns null, but if the region file
	 * exists and can't currently be read, the returned data is a temporary, empty, <em>unpublished</em> placeholder:
	 * the region is not considered loaded ({@link #isDataLoaded()} is false), it is never saved, and loading is
	 * retried with backoff. After {@link #MAX_LOAD_ATTEMPTS} failed attempts the damaged file is moved aside
	 * (see {@link MapRegionData#quarantineDamagedFile()}) and a fresh empty region is published in its place.
	 */
	private MapRegionData loadDataIfAbsent() {
		MapRegionData localData = data;

		if (localData == null) {
			boolean recovering = retryTracker.failureCount() > 0;
			if (recovering && !retryTracker.readyToTry()) {
				// a previous load failed; don't hammer the disk until the backoff delay has expired
				return getFallbackData();
			}

			// Constructs and reads the (potentially slow - disk I/O + image decoding) MapRegionData without
			// holding the global manager lock, so other regions aren't blocked while this one loads.
			MapRegionData newData = new MapRegionData(this);
			boolean readOk = false;
			try {
				newData.read();
				retryTracker.succeeded();
				readOk = true;
			} catch (Exception ex) {
				retryTracker.failed();
				FTBChunks.LOGGER.error("can't read map region data for {}/{} (attempt {}/{})",
						dimension.dimension.identifier(), pos, retryTracker.failureCount(), MAX_LOAD_ATTEMPTS, ex);
			}

			if (!readOk) {
				if (retryTracker.failureCount() < MAX_LOAD_ATTEMPTS) {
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
				retryTracker.succeeded();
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
				// anything baked from the placeholder data is stale now
				update(false);
			}
		}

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
		if (data == null && !isLoadingData && retryTracker.readyToTry()) {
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
				retryTracker.failed();
				FTBChunks.LOGGER.error("couldn't schedule data load for region {}: {}", pos, ex.getMessage());
			}
		}

		if (data != null) {
			lastDataAccess = System.currentTimeMillis();
		}
		return data;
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
				FTBChunks.LOGGER.error("can't write map region data for {}/{}: {}", dimension.dimension.identifier(), pos, ex.getMessage());
			}
		}

		if (releaseMapChunks) chunks.clear();
		lastDataAccess = 0L;
		isLoadingData = false;
		releaseMapImage();
	}

	public void releaseIfStale(long now, long releaseIntervalMillis) {
		if (now - lastDataAccess > releaseIntervalMillis && data != null) {
			if (pos.equals(XZ.regionFromChunk(ClientUtils.getClientPlayer().chunkPosition()))) {
				FTBChunks.LOGGER.debug("not releasing region {} / {} - player present", this, pos);
				return;  // don't release region where the player is
			}
			for (ChunkPos cp : FTBChunksClient.INSTANCE.getRerenderTracker().getPendingRerender()) {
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
		if (regionTexture.isOpen()) {
			regionTexture.close();
		}
	}

	@Override
	public void runMapTask() throws Exception {
		MapRegionData localData = data;
		if (localData != null) {
			localData.write();
		}
	}

	public MapRegionTexture regionTexture() {
		return regionTexture;
	}

	public void update(boolean save) {
		if (save) {
			markDirty();
			dimension.markDirty();
		}

		// Update the region texture on the main thread
		Minecraft.getInstance().execute(regionTexture::requestBake);
		FTBChunksClient.INSTANCE.getMinimapRenderer().requestTextureRefresh();
	}

	public MapRegion offset(int x, int z) {
		return dimension.getRegion(pos.offset(x, z));
	}

	public RegionSyncKey getSyncKey() {
		return new RegionSyncKey(dimension.dimension, pos.x(), pos.z(), MathUtils.RAND.nextInt());
	}

	@Override
	public String toString() {
		return pos.toRegionString();
	}

	@Nullable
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
