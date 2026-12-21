package me.cortex.voxy.common.config.storage;

import me.cortex.voxy.common.config.IMappingStorage;
import me.cortex.voxy.common.config.IStoredSectionPositionIterator;
import me.cortex.voxy.common.util.MemoryBuffer;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.IntFunction;

public abstract class StorageBackend implements IMappingStorage, IStoredSectionPositionIterator {

    //Implementation may use the scratch buffer as the return value, it MUST NOT free the scratch buffer
    public abstract MemoryBuffer getSectionData(long key, MemoryBuffer scratch);

    public abstract void setSectionData(long key, MemoryBuffer data);

    public abstract void deleteSectionData(long key);

    public abstract void flush();

    public abstract void close();

    public List<StorageBackend> getChildBackends() {
        return List.of();
    }

    /** Release open databases if a later child fails to initialize. */
    protected static StorageBackend[] openChildren(int count, IntFunction<StorageBackend> open) {
        var children = new StorageBackend[count];
        int opened = 0;
        try {
            for (; opened < count; opened++) {
                children[opened] = Objects.requireNonNull(open.apply(opened), "Missing storage backend");
            }
            return children;
        } catch (RuntimeException | Error failure) {
            while (opened > 0) {
                try {
                    children[--opened].close();
                } catch (RuntimeException | Error cleanup) {
                    if (cleanup != failure) failure.addSuppressed(cleanup);
                }
            }
            throw failure;
        }
    }

    /** A failed flush or close must not prevent cleanup of the other children. */
    protected final void forEachChild(Consumer<StorageBackend> operation) {
        Throwable first = null;
        for (var child : this.getChildBackends()) {
            try {
                operation.accept(child);
            } catch (RuntimeException | Error failure) {
                if (first == null) first = failure;
                else if (first != failure) first.addSuppressed(failure);
            }
        }
        if (first instanceof Error error) throw error;
        if (first instanceof RuntimeException failure) throw failure;
    }

    public final List<StorageBackend> collectAllBackends() {
        List<StorageBackend> backends = new ArrayList<>();
        backends.add(this);
        for (var child : this.getChildBackends()) {
            backends.addAll(child.collectAllBackends());
        }
        return backends;
    }
}
