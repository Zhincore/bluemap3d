package dev.duzo.bluemap3d.create;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.saveddata.SavedData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * World saved data backing one provider's per-level "last known state" cache, so the cache
 * survives a server restart.
 *
 * <p>Stored through the level's own {@link ServerLevel#getDataStorage()}, so there is one
 * file per dimension, {@code <dimension folder>/data/<name>.dat}, written by the world's
 * normal saves and only while marked dirty. The provider decides what is dirty; this class
 * only carries the format:
 * <pre>{@code
 * { Version: int, Entries: [ {entry}, ... ] }
 * }</pre>
 * where each entry's layout belongs to the provider and is tied to its {@code Version}.
 *
 * <p>Reading never throws. A file whose {@code Version} is not the provider's current one
 * is ignored with one log line, and an entry the provider's reader rejects or throws on is
 * skipped and counted into one log line per file; a file that cannot be read at all is
 * already logged and replaced by an empty one inside {@code DimensionDataStorage}. The
 * next save then writes the current format over it.
 *
 * <p>Like the caches it backs, this is only ever touched on the server thread: providers
 * read and mark it inside {@code objects()}, and the world save that calls
 * {@link #save(CompoundTag)} runs there too.
 */
final class SavedCache extends SavedData {

    private static final Logger LOGGER = LoggerFactory.getLogger("BlueMap3D/Create");

    private static final String VERSION_KEY = "Version";
    private static final String ENTRIES_KEY = "Entries";

    private final String name;
    private final int version;
    /** The tag read from disk, until {@link #readEntries} consumes it. */
    private CompoundTag loaded;
    private Supplier<ListTag> writer;

    private SavedCache(String name, int version, CompoundTag loaded) {
        this.name = name;
        this.version = version;
        this.loaded = loaded;
    }

    /** This level's saved cache called {@code name}, read from disk on first use. */
    static SavedCache of(ServerLevel level, String name, int version) {
        return level.getDataStorage().computeIfAbsent(
                tag -> new SavedCache(name, version, tag),
                () -> new SavedCache(name, version, null),
                name);
    }

    /**
     * Hands every readable saved entry to {@code sink}, once; later calls see nothing.
     *
     * @param reader turns one entry into a value, or returns {@code null} to skip it
     */
    <T> void readEntries(Function<CompoundTag, T> reader, Consumer<T> sink) {
        CompoundTag tag = loaded;
        loaded = null;
        if (tag == null || tag.isEmpty()) {
            return;
        }
        int found = tag.contains(VERSION_KEY, Tag.TAG_INT) ? tag.getInt(VERSION_KEY) : -1;
        if (found != version) {
            LOGGER.warn("Ignoring saved {}: format version {}, this build reads {}", name, found, version);
            return;
        }
        int skipped = 0;
        for (Tag entry : tag.getList(ENTRIES_KEY, Tag.TAG_COMPOUND)) {
            T value;
            try {
                value = reader.apply((CompoundTag) entry);
            } catch (RuntimeException e) {
                value = null;
            }
            if (value == null) {
                skipped++;
            } else {
                sink.accept(value);
            }
        }
        if (skipped > 0) {
            LOGGER.warn("Skipped {} unreadable entries in saved {}", skipped, name);
        }
    }

    /** Sets what {@link #save(CompoundTag)} writes: the provider's current entries. */
    void writeWith(Supplier<ListTag> writer) {
        this.writer = writer;
    }

    @Override
    public CompoundTag save(CompoundTag tag) {
        if (writer == null) {
            return loaded == null ? tag : loaded;
        }
        tag.putInt(VERSION_KEY, version);
        tag.put(ENTRIES_KEY, writer.get());
        return tag;
    }
}
