package dev.duzo.bluemap3d.create;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * One provider's per-level "last known state" cache as a file, so the cache survives a
 * server restart. Opened through {@link CacheStore#open}, which decides where the file
 * lives and when it is written.
 *
 * <p>The file is compressed NBT in this format:
 * <pre>{@code
 * { Version: int, Entries: [ {entry}, ... ] }
 * }</pre>
 * where each entry's layout belongs to the provider and is tied to its {@code Version}.
 *
 * <p>Reading never throws. A file that cannot be read at all, or whose {@code Version} is
 * not the provider's current one, is ignored with one log line. An entry the provider's
 * reader rejects is skipped with one line naming the entry and the reason: a reader
 * states a failed check with {@link #require} or {@link Rejected}, and any other
 * exception is reported with its message, plus its stack trace at debug level. The next
 * save then writes the current format over the skipped entries.
 *
 * <p>Writing happens only while marked dirty, to a temporary file that is then moved over
 * the real one, so a crash mid-write leaves the previous file intact. A failed write is
 * logged once per attempt and leaves the cache dirty, so the next save tries again.
 *
 * <p>A cache with no file - see {@link CacheStore} for when that happens - behaves the
 * same in memory and never reads or writes anything.
 *
 * <p>Like the caches it backs, this is only ever touched on the server thread: providers
 * read and mark it inside {@code objects()}, and every save trigger in
 * {@link CacheStore} runs there too.
 */
final class SavedCache {

    private static final Logger LOGGER = LoggerFactory.getLogger("BlueMap3D/Create");

    private static final String VERSION_KEY = "Version";
    private static final String ENTRIES_KEY = "Entries";

    private final Path file;
    private final int version;
    /** The tag read from disk, until {@link #readEntries} consumes it. */
    private CompoundTag loaded;
    private Supplier<ListTag> writer;
    private boolean dirty;

    /** @param file where this cache is kept, or {@code null} to keep it in memory only */
    SavedCache(Path file, int version) {
        this.file = file;
        this.version = version;
        this.loaded = file == null ? null : read(file);
    }

    private static CompoundTag read(Path file) {
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try (InputStream in = Files.newInputStream(file)) {
            return NbtIo.readCompressed(in);
        } catch (IOException | RuntimeException e) {
            LOGGER.warn("Ignoring unreadable cache {}: {}", file, e.toString());
            return null;
        }
    }

    /**
     * Hands every readable saved entry to {@code sink}, once; later calls see nothing.
     *
     * @param reader turns one entry into a value, throwing {@link Rejected} (or anything
     *               else) to skip it
     */
    <T> void readEntries(Function<CompoundTag, T> reader, Consumer<T> sink) {
        CompoundTag tag = loaded;
        loaded = null;
        if (tag == null || tag.isEmpty()) {
            return;
        }
        int found = tag.contains(VERSION_KEY, Tag.TAG_INT) ? tag.getInt(VERSION_KEY) : -1;
        if (found != version) {
            LOGGER.warn("Ignoring cache {}: format version {}, this build reads {}", file, found, version);
            return;
        }
        int index = 0;
        for (Tag entry : tag.getList(ENTRIES_KEY, Tag.TAG_COMPOUND)) {
            try {
                T value = reader.apply((CompoundTag) entry);
                if (value == null) {
                    throw new Rejected("the reader returned nothing");
                }
                sink.accept(value);
            } catch (Rejected e) {
                LOGGER.warn("Skipping entry {} of cache {}: {}", index, file, e.getMessage());
                if (e.getCause() != null) {
                    LOGGER.debug("Cause of skipping entry {} of cache {}", index, file, e.getCause());
                }
            } catch (RuntimeException e) {
                LOGGER.warn("Skipping entry {} of cache {}: {}", index, file, e.toString());
                LOGGER.debug("Stack trace for entry {} of cache {}", index, file, e);
            }
            index++;
        }
    }

    /** Throws {@link Rejected} with {@code reason} unless {@code ok}. */
    static void require(boolean ok, String reason) {
        if (!ok) {
            throw new Rejected(reason);
        }
    }

    /**
     * A saved entry that failed a reader's check. The message is the whole log line's
     * reason, so it names the entry and what failed; a cause, if any, is logged with its
     * stack trace at debug level. Carries no stack trace of its own.
     */
    static final class Rejected extends RuntimeException {
        Rejected(String reason) {
            super(reason, null, false, false);
        }

        Rejected(String reason, Throwable cause) {
            super(reason + ": " + cause, cause, false, false);
        }
    }

    /** Sets what {@link #save} writes: the provider's current entries. */
    void writeWith(Supplier<ListTag> writer) {
        this.writer = writer;
    }

    /** Marks the cache as changed since it was last written. */
    void setDirty() {
        dirty = true;
    }

    /** Writes the cache if it has changed since it was last written and has a file. */
    void save() {
        if (!dirty || writer == null || file == null) {
            return;
        }
        CompoundTag tag = new CompoundTag();
        tag.putInt(VERSION_KEY, version);
        tag.put(ENTRIES_KEY, writer.get());
        Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            Files.createDirectories(file.getParent());
            try (OutputStream out = Files.newOutputStream(temp)) {
                NbtIo.writeCompressed(tag, out);
            }
            try {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                // Some filesystems cannot do an atomic move across a rename; fall back.
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
            dirty = false;
        } catch (IOException | RuntimeException e) {
            LOGGER.warn("Could not write cache {}; will retry on the next save. {}", file, e.toString());
        }
    }
}
