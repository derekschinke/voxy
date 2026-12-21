package me.cortex.voxy.client.core.rendering.section.geometry;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.ints.IntSet;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import me.cortex.voxy.client.core.rendering.building.FlatWaterQuads;
import me.cortex.voxy.client.core.rendering.building.BuiltSection;
import me.cortex.voxy.common.util.AllocationArena;
import me.cortex.voxy.common.util.HierarchicalBitSet;
import me.cortex.voxy.common.util.MemoryBuffer;
import org.lwjgl.system.MemoryUtil;

import java.util.function.Consumer;


//Is basicly the manager for an "undefined" data store, the underlying store is irrelevant
// this manager serves as an overlay, that is, it allows an implementation to do "async management" of the data store
public class BasicAsyncGeometryManager implements IGeometryManager {
    public static final int SECTION_METADATA_SIZE = 32;

    private static final long GEOMETRY_ELEMENT_SIZE = 8;
    private final HierarchicalBitSet allocationSet;
    private final AllocationArena allocationHeap = new AllocationArena();
    private final ObjectArrayList<SectionMeta> sectionMetadata = new ObjectArrayList<>(1<<15);

    //Changes that need to be applied to the underlying data store to match this state
    private final IntOpenHashSet invalidatedIds = new IntOpenHashSet(1024);//Ids that need to be invalidated
    //TODO: maybe change from it pointing to MemoryBuffer, to BuiltSection
    //Note!: the int part is an unsigned int ptr, must be scaled by GEOMETRY_ELEMENT_SIZE
    private final Int2ObjectOpenHashMap<MemoryBuffer> heapUploads = new Int2ObjectOpenHashMap<>(1024);//Uploads into the buffer at the given location
    private final IntOpenHashSet heapRemoveUploads = new IntOpenHashSet(1024);//Any removals are added here, so that it can be properly synced
    private long usedCapacity = 0;
    private final FlatWaterQuads flatWater;

    public BasicAsyncGeometryManager(int maxSectionCount, long geometryCapacity) {
        this(maxSectionCount, geometryCapacity, null);
    }

    public BasicAsyncGeometryManager(int maxSectionCount, long geometryCapacity, FlatWaterQuads flatWater) {
        this.flatWater = flatWater;
        this.allocationSet = new HierarchicalBitSet(maxSectionCount);
        if (geometryCapacity%GEOMETRY_ELEMENT_SIZE != 0)  throw new IllegalStateException();
        this.allocationHeap.setLimit(geometryCapacity/GEOMETRY_ELEMENT_SIZE);
    }

    /** An admission failure leaves ownership with the caller and existing geometry intact. */
    public static final class CapacityExceeded extends IllegalStateException {
        public final boolean canRetry;

        private CapacityExceeded(String message, boolean canRetry) {
            super(message);
            this.canRetry = canRetry;
        }
    }

    @Override
    public int uploadSection(BuiltSection section) {
        return this.uploadReplaceSection(-1, section);
    }

    private static int elementCount(BuiltSection section) {
        if (section.isEmpty()) {
            throw new IllegalArgumentException("sectionData is empty, cannot upload nothing");
        }

        long bytes = section.geometryBuffer.size;
        if (bytes <= 0 || bytes % GEOMETRY_ELEMENT_SIZE != 0)
            throw new IllegalArgumentException("Invalid geometry size " + bytes);
        return Math.toIntExact(bytes / GEOMETRY_ELEMENT_SIZE);
    }

    private static int alignedSize(int size) {
        return Math.addExact(size, 127) & ~127;
    }

    /** The node worker exclusively owns the store through subtree removal and parent upload. */
    public boolean canReplaceSections(IntSet ids, BuiltSection parent) {
        if (ids.isEmpty()) return false;
        var addresses = new LongOpenHashSet(ids.size());
        for (var it = ids.iterator(); it.hasNext();) {
            int id = it.nextInt();
            var old = this.sectionMetadata.get(id);
            if (old == null) throw new IllegalStateException("Unknown geometry ID " + id);
            addresses.add(Integer.toUnsignedLong(old.geometryPtr));
        }
        return this.allocationHeap.canAllocateAfterFree(alignedSize(elementCount(parent)), addresses);
    }

    @Override
    public int uploadReplaceSection(int oldId, BuiltSection section) {
        int size = elementCount(section);
        int upsized = alignedSize(size);
        // A failed append must not consume an ID. A failed replacement must
        // also keep the old geometry, pending upload and water column alive.
        long previous = -1;
        if (oldId != -1) {
            var old = this.sectionMetadata.get(oldId);
            if (old == null) throw new IllegalStateException("Unknown geometry ID " + oldId);
            previous = Integer.toUnsignedLong(old.geometryPtr);
        }
        if (!this.allocationHeap.canAllocate(upsized, previous)) {
            throw new CapacityExceeded("Geometry OOM. requested allocation size (in elements): " + size
                    + ", Heap size at top remaining: " + (this.allocationHeap.getLimit() - this.allocationHeap.getSize())
                    + ", used elements: " + this.usedCapacity, upsized <= this.allocationHeap.getLimit());
        }
        if (oldId != -1) {
            //Its here just for future optimization potential
            this.removeSection(oldId);
        }

        int newId =  this.allocationSet.allocateNext();
        if (newId == HierarchicalBitSet.SET_FULL) {
            throw new CapacityExceeded("Tried adding section when section count is already at capacity", true);
        }
        if (newId > this.sectionMetadata.size()) {
            throw new IllegalStateException("Size exceeds limits: " + newId + ", " + this.sectionMetadata.size() + ", " + this.allocationSet.getCount());
        }

        if (newId < this.sectionMetadata.size()) {
            if (this.sectionMetadata.get(newId) != null) {
                throw new IllegalStateException();
            }
        }

        var newMeta = this.createMeta(section, size, upsized);

        if (newId == this.sectionMetadata.size()) {
            this.sectionMetadata.add(newMeta);
        } else {
            if (this.sectionMetadata.set(newId, newMeta) != null) {
                throw new IllegalStateException();
            }
        }

        //Invalidate the section id
        this.invalidatedIds.add(newId);

        //HierarchicalOcclusionTraverser.HACKY_SECTION_COUNT = this.allocationSet.getCount();
        return newId;
    }

    @Override
    public void removeSection(int id) {
        if (!this.allocationSet.free(id)) {
            throw new IllegalStateException("Id was not already allocated. id: " + id);
        }
        var oldMetadata = this.sectionMetadata.set(id, null);
        if (oldMetadata.ocean) this.flatWater.release(oldMetadata.position);
        int ptr = oldMetadata.geometryPtr;
        //Free from the heap
        this.usedCapacity -= this.allocationHeap.free(Integer.toUnsignedLong(ptr));
        //Free the upload if it was uploading
        var buf = this.heapUploads.remove(ptr);
        if (buf != null) {
            buf.free();
        }
        this.heapRemoveUploads.add(ptr);
        this.invalidatedIds.add(id);
    }

    private SectionMeta createMeta(BuiltSection section, int size, int upsized) {
        int addr = (int) this.allocationHeap.alloc(upsized);
        if (addr == -1) throw new IllegalStateException("Geometry arena changed during admission");
        this.usedCapacity += upsized;
        //Create upload
        if (this.heapUploads.put(addr, section.geometryBuffer) != null) {
            throw new IllegalStateException("Addr: " + addr);
        }
        this.heapRemoveUploads.remove(addr);
        //Create Meta
        return new SectionMeta(section.position, section.aabb, addr, size, section.offsets, section.childExistence,
                this.flatWater != null && section.hasFluidQuads && this.flatWater.retain(section.position));
    }

    @Override
    public void downloadAndRemove(int id, Consumer<BuiltSection> callback) {
        throw new IllegalStateException("Not yet implemented");
    }

    public Int2ObjectOpenHashMap<MemoryBuffer> getUploads() {
        return this.heapUploads;
    }

    public IntOpenHashSet getHeapRemovals() {
        return this.heapRemoveUploads;
    }

    public int getSectionCount() {
        return this.allocationSet.getCount();
    }

    public long getGeometryUsedBytes() {
        return this.usedCapacity * GEOMETRY_ELEMENT_SIZE;
    }

    public IntOpenHashSet getUpdateIds() {
        return this.invalidatedIds;
    }

    public void writeMetadata(int sectionId, long ptr) {
        var sec = this.sectionMetadata.get(sectionId);
        if (sec == null) {
            //Write nothing
            MemoryUtil.memSet(ptr, 0, SECTION_METADATA_SIZE);
        } else {
            sec.writeMetadata(ptr);
        }
    }

    public void writeMetadataSplit(int sectionId, long ptrA, long ptrB) {
        if (SECTION_METADATA_SIZE != 32) {//This system only works with 32 byte metadata
            throw new IllegalStateException();
        }
        var sec = this.sectionMetadata.get(sectionId);
        if (sec == null) {
            //Write nothing
            MemoryUtil.memSet(ptrA, 0, 16);
            MemoryUtil.memSet(ptrB, 0, 16);
        } else {
            sec.writeMetadataSplitParts(ptrA, ptrB);
        }
    }

    private record SectionMeta(long position, int aabb, int geometryPtr, int itemCount, int[] offsets, byte childExistence, boolean ocean) {
        public void writeMetadata(long ptr) {
            this.writeMetadataSplitParts(ptr, ptr+16);
        }

        public void writeMetadataSplitParts(long ptrA, long ptrB) {//First 16 bytes are put into ptrA the remaining 16 bytes are put into ptrB
            SectionMetadata.write(ptrA, ptrB, position, aabb, geometryPtr, offsets, itemCount);
        }
    }
}
