// Compile this fixture separately with each Minecraft version and Voxy artifact.
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import me.cortex.voxy.client.core.model.ColourDepthTextureData;
import me.cortex.voxy.client.core.model.MipGen;
import me.cortex.voxy.client.core.model.TextureUtils;
import me.cortex.voxy.client.core.model.bakery.ReuseVertexConsumer;
import me.cortex.voxy.client.core.model.bakery.SoftwareRasterizer;
import me.cortex.voxy.client.core.util.ScanMesher2D;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.config.IMappingStorage;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.voxelization.VoxelizedSection;
import me.cortex.voxy.common.voxelization.WorldVoxilizedSectionMipper;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.common.world.other.Mipper;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import org.joml.Matrix4f;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;
import java.util.HexFormat;
import java.util.TreeMap;
import java.util.jar.JarFile;
import java.security.MessageDigest;
import javax.imageio.ImageIO;

import static me.cortex.voxy.client.core.model.ModelQueries.*;

public final class ModelParity {
    private static void check(boolean condition, String name) {
        if (!condition) throw new AssertionError(name);
    }

    private static DataOutputStream output(String prefix, String kind) throws IOException {
        return new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(Path.of(prefix + "." + kind))));
    }

    // Storage is disposable. Mapper creates the real StateEntry objects from the game's registry.
    private static Mapper mapper() {
        var mapper = new Mapper(new IMappingStorage() {
            public void putIdMapping(int key, ByteBuffer value) {}
            public Int2ObjectOpenHashMap<byte[]> getIdMappingsData() { return new Int2ObjectOpenHashMap<>(); }
            public void flush() {}
            public void close() {}
        });
        BlockState[] states = {
                Blocks.AIR.defaultBlockState(), Blocks.SAND.defaultBlockState(),
                Blocks.WATER.defaultBlockState(), Blocks.STONE.defaultBlockState(),
                Blocks.OAK_LEAVES.defaultBlockState(), Blocks.GLASS.defaultBlockState(),
                Blocks.LAVA.defaultBlockState(), Blocks.OAK_STAIRS.defaultBlockState()
                        .setValue(BlockStateProperties.WATERLOGGED, true)
        };
        for (int i = 0; i < states.length; i++) {
            check(mapper.getIdForBlockState(states[i]) == i, "registry");
            check(mapper.getBlockStateFromBlockId(i) == states[i], "state lookup");
        }
        return mapper;
    }

    private static long reduce(long[] p, Mapper mapper) {
        return Mipper.mip(p[0],p[1],p[2],p[3],p[4],p[5],p[6],p[7],mapper);
    }

    // A loop-based oracle independent of the unrolled Mipper implementation.
    private static long expected(long[] p, Mapper mapper, boolean preferFluid, boolean useWinnerLight) {
        int best = -1, priority = -1, sky = 0, block = 0, sumSky = 0, sumBlock = 0;
        for (int i = 0; i < 8; i++) {
            int light = Mapper.getLightId(p[i]);
            sumSky += light & 15;
            sumBlock += light >>> 4;
            sky = Math.max(sky, light & 15);
            block = Math.max(block, light >>> 4);
            if (Mapper.isAir(p[i])) continue;
            int score = mapper.getBlockStateOpacity(p[i]) * 8 + (i & 1) * 4 + (i >>> 1);
            if (preferFluid && i >= 4 && !mapper.getBlockStateFromBlockId(Mapper.getBlockId(p[i])).getFluidState().isEmpty()) {
                score = 128 + i;
            }
            if (score > priority) {
                best = i;
                priority = score;
            }
        }
        if (best == -1) return Mapper.airWithLight((sumBlock / 8 << 4) | ((sumSky + 7) / 8));
        return useWinnerLight ? p[best] : Mapper.withLight(p[best], (block << 4) | sky);
    }

    private static void voxelData(String prefix, boolean preferFluid, boolean useWinnerLight) throws IOException {
        var mapper = mapper();
        check(WorldEngine.MAX_LOD_LAYER == 4 && WorldSection.SECTION_VOLUME == 32768, "section resolution");
        long[] p = new long[8];
        int changedLight = 0, changedBlock = 0;
        var random = new Random(8139201);
        try (var common = output(prefix, "common"); var selected = output(prefix, "selection");
             var raw = output(prefix, "raw")) {
            for (int b = 0; b < 1 << 20; b++) {
                int biome = b & 511, light = b >>> 12;
                long v = Mapper.composeMappingId((byte) light, b, biome);
                check(Mapper.getBlockId(v) == b && Mapper.getBiomeId(v) == biome && Mapper.getLightId(v) == light,
                        "voxel layout");
                check(Mapper.isAir(v) == (b == 0) && Mapper.isNotAirInt(v) == Math.min(1, b), "air flag");
                check(Mapper.withBlockBiome(Mapper.airWithLight(light), b, biome) == v, "field replacement");
                common.writeLong(v);
            }
            for (int sky = 0; sky <= 120; sky++) for (int block = 0; block <= 120; block++) {
                for (int i = 0; i < 8; i++) {
                    p[i] = Mapper.airWithLight((Math.clamp(block - 15*i, 0, 15) << 4)
                            | Math.clamp(sky - 15*(7-i), 0, 15));
                }
                long v = reduce(p, mapper);
                check(v == expected(p, mapper, preferFluid, useWinnerLight), "all-air rounding");
                common.writeLong(v);
            }
            for (int kind = 0; kind < 3; kind++) for (int mask = 0; mask < 65536; mask++) {
                for (int i = 0; i < 8; i++) {
                    int state = kind == 2 ? random.nextInt(8) : (mask >>> (2*i)) & 3;
                    int light = kind == 2 ? random.nextInt(256) : kind == 1 ? (i << 4) | (7-i) : 0x55;
                    p[i] = Mapper.composeMappingId((byte) light, state, i);
                }
                long v = reduce(p, mapper);
                check(v == expected(p, mapper, preferFluid, useWinnerLight), "block reduction " + kind + "/" + mask);
                long reference = expected(p, mapper, false, true);
                if (Mapper.getLightId(v) != Mapper.getLightId(reference)) changedLight++;
                if (Mapper.withLight(v, 0) != Mapper.withLight(reference, 0)) changedBlock++;
                selected.writeLong(Mapper.withLight(v, 0));
                raw.writeLong(v);
            }
            var section = VoxelizedSection.createEmpty();
            for (int run = 0; run < 256; run++) {
                for (int i = 0; i < 4096; i++) {
                    section.section[i] = Mapper.composeMappingId((byte) random.nextInt(256),
                            run == 0 ? 0 : random.nextInt(8), random.nextInt(512));
                }
                WorldVoxilizedSectionMipper.mipSection(section, mapper);
                for (int level = 1; level <= 4; level++) {
                    int n = 16 >> level;
                    for (int y = 0; y < n; y++) for (int z = 0; z < n; z++) for (int x = 0; x < n; x++) {
                        for (int i = 0; i < 8; i++) {
                            p[i] = section.get(level-1, x*2+(i&1), y*2+(i>>2), z*2+((i>>1)&1));
                        }
                        long v = section.get(level, x, y, z);
                        check(v == expected(p, mapper, preferFluid, useWinnerLight), "section hierarchy");
                        selected.writeLong(Mapper.withLight(v, 0));
                        raw.writeLong(v);
                    }
                }
            }
        }
        check((changedBlock > 0) == preferFluid && (changedLight > 0) == (!useWinnerLight || preferFluid),
                "policy did not take effect");
        System.out.printf("PASS %s 1048576 voxel fields, 14641 air sums, 196608 reductions, 149760 section cells. "
                + "Single-step differences vs upstream: %d block/biome, %d light.%n",prefix,changedBlock,changedLight);
    }

    private static void mesh(DataOutputStream out) throws IOException {
        for (int flag = 0; flag < 65536; flag++) {
            long m = (long) flag << 48;
            out.writeBoolean(isDoubleSided(m));
            out.writeBoolean(isTranslucent(m));
            out.writeBoolean(containsFluid(m));
            out.writeBoolean(isFluid(m));
            out.writeBoolean(isBiomeColoured(m));
            out.writeBoolean(cullsSame(m));
            out.writeBoolean(isFullyOpaque(m));
            out.writeLong(lightEmission(m));
        }
        for (int face = 0; face < 6; face++) for (int flag = 0; flag < 256; flag++) {
            long m = (long) flag << (8 * face);
            out.writeBoolean(faceExists(m, face));
            out.writeBoolean(faceCanBeOccluded(m, face));
            out.writeBoolean(faceOccludes(m, face));
            out.writeBoolean(faceUsesSelfLighting(m, face));
        }
        long[] plane = new long[1024], actual = new long[1024];
        var mesher = new ScanMesher2D() {
            @Override protected void emitQuad(int x, int y, int w, int h, long data) {
                check(w > 0 && w <= 16 && h > 0 && h <= 16 && data != 0, "quad limits");
                for (int j = y-h+1; j <= y; j++) for (int i = x-w+1; i <= x; i++) {
                    check(i >= 0 && i < 32 && actual[j*32+i] == 0, "quad overlap");
                    actual[j*32+i] = data;
                }
                try {
                    out.writeInt(x | y<<8 | w<<16 | h<<24);
                    out.writeLong(data);
                } catch (IOException e) { throw new UncheckedIOException(e); }
            }
        };
        var random = new Random(383292L);
        for (int t = 0; t < 1024; t++) {
            Arrays.fill(actual, 0);
            for (int j = 0; j < 32; j++) {
                for (int i = j*32; i < j*32+32; i++) {
                    plane[i] = random.nextInt(16) < t%17 ? random.nextInt(3)+1 : 0;
                }
                for (int i = j*32; i < j*32+32;) {
                    if (plane[i] != 0) mesher.putNext(plane[i++]);
                    else {
                        int start = i;
                        while (i < j*32+32 && plane[i] == 0) i++;
                        mesher.skip(i-start);
                    }
                }
            }
            mesher.finish();
            check(Arrays.equals(actual, plane), "mesh coverage");
            out.writeInt(0);
        }
    }

    private static void bake(DataOutputStream out) throws IOException {
        var random = new Random(71314L);
        var atlas = new MemoryBuffer(8160); // Six faces of size 16, 8, 4 and 2.
        var vertices = new ReuseVertexConsumer();
        var raster = new SoftwareRasterizer(16);
        try {
            var textures = new ColourDepthTextureData[6];
            for (int t = 0; t < 256; t++) {
                for (int f = 0; f < 6; f++) {
                    int[] colours = new int[256], depths = new int[256];
                    for (int i = 0; i < 256; i++) {
                        colours[i] = switch ((f+t) % 4) {
                            case 0 -> random.nextInt() | 0xff000000;
                            case 1 -> random.nextBoolean() ? 0 : random.nextInt() | 0xff000000;
                            case 2 -> 0;
                            default -> random.nextInt();
                        };
                        depths[i] = random.nextBoolean() ? 0xffffff00 : random.nextInt();
                    }
                    var tex = textures[f] = new ColourDepthTextureData(colours, depths, 16, 16);
                    for (int mode = 1; mode <= 3; mode++) {
                        out.writeInt(TextureUtils.computeFaceTint(tex, mode));
                        for (int v : TextureUtils.computeBounds(tex, mode)) out.writeInt(v);
                        for (long v : TextureUtils.generateMask(tex, mode)) out.writeLong(v);
                        for (int i = 1; i <= 3; i++) out.writeFloat(TextureUtils.computeDepth(tex, i, mode));
                    }
                }
                MipGen.putTexturesNoMip(textures, atlas);
                byte[] bytes = new byte[8160];
                atlas.asByteBuffer().get(bytes, 0, 6144);
                out.write(bytes, 0, 6144);
                MipGen.putTextures((t & 64) != 0, textures, t & 63, atlas);
                atlas.asByteBuffer().get(bytes);
                out.write(bytes);

                raster.setSamplerTexture(textures[0].colour(), 16, 16);
                for (int mode = 0; mode < 3; mode++) {
                    raster.clear();
                    raster.setUVRaster(mode == 1);
                    raster.setBlending(mode == 2);
                    vertices.reset();
                    for (int q = 0; q < 4; q++) {
                        float z = 0.75f - q*0.5f;
                        float s = (16-q)/16f;
                        vertices.setDefaultMeta((t+q) & 5);
                        vertices.addVertex(-s,-s,z).setUv(0,0);
                        vertices.addVertex( s,-s,z).setUv(1,0);
                        vertices.addVertex( s, s,z).setUv(1,1);
                        vertices.addVertex(-s, s,z).setUv(0,1);
                    }
                    raster.raster(new Matrix4f().rotateZ(t * 0.021f), vertices);
                    int drawn = 0;
                    for (long pixel : raster.getRawFramebuffer()) {
                        out.writeLong(pixel);
                        if ((pixel & (127L << 32)) != 0) drawn++;
                    }
                    check(drawn > 0, "empty raster");
                }
            }
        } finally {
            vertices.free();
            atlas.free();
        }
    }

    // Each runtime reads only its own client JAR. Compare matching assets and states by name.
    private static void vanilla(String mode) throws Exception {
        var entries = new TreeMap<String,String>();
        for (var block : BuiltInRegistries.BLOCK) {
            for (var state : block.getStateDefinition().getPossibleStates()) {
                var mapped = new Mapper.StateEntry(1, state);
                check(entries.put(state.toString(), Integer.toString(mapped.opacity)) == null, "duplicate block state");
            }
        }
        int states = entries.size();
        var raster = new SoftwareRasterizer(16);
        var v = new ReuseVertexConsumer();
        var atlas = new MemoryBuffer(8160);
        int tiles = 0;
        try (var jar = new JarFile(Path.of(SharedConstants.class.getProtectionDomain()
                .getCodeSource().getLocation().toURI()).toFile())) {
            v.addVertex(-1,-1,0).setUv(0,0);
            v.addVertex( 1,-1,0).setUv(1,0);
            v.addVertex( 1, 1,0).setUv(1,1);
            v.addVertex(-1, 1,0).setUv(0,1);
            var digest = MessageDigest.getInstance("SHA-256");
            var hex = HexFormat.of();
            for (var file : jar.stream().filter(f -> f.getName().startsWith("assets/minecraft/textures/block/")
                    && f.getName().endsWith(".png")).toList()) {
                byte[] png;
                try (var input = jar.getInputStream(file)) { png = input.readAllBytes(); }
                String key = file.getName() + " " + hex.formatHex(digest.digest(png));
                var image = ImageIO.read(new ByteArrayInputStream(png));
                int n = image.getWidth();
                check(image.getHeight() % n == 0, "non-square vanilla tile");
                for (int y = 0; y < image.getHeight(); y += n) {
                    int[] texels = image.getRGB(0,y,n,n,null,0,n);
                    for (int i = 0; i < texels.length; i++) {
                        int argb = texels[i];
                        texels[i] = (argb & 0xff00ff00) | ((argb >> 16) & 255) | ((argb & 255) << 16);
                    }
                    raster.clear();
                    raster.setSamplerTexture(texels,n,n);
                    raster.raster(new Matrix4f(), v);
                    long[] pixels = raster.getRawFramebuffer();
                    int[] colours = new int[256], depths = new int[256];
                    for (int i = 0; i < 256; i++) {
                        colours[i] = (int) pixels[i];
                        depths[i] = (int) (pixels[i] >>> 32);
                    }
                    var faces = new ColourDepthTextureData[6];
                    Arrays.fill(faces, new ColourDepthTextureData(colours,depths,16,16));
                    for (boolean darkened : new boolean[]{false,true}) {
                        MipGen.putTextures(darkened, faces, 0, atlas);
                        digest.update(atlas.asByteBuffer());
                    }
                    tiles++;
                }
                entries.put(key, hex.formatHex(digest.digest()));
            }
        } finally {
            atlas.free();
            v.free();
        }
        check(states > 10000 && entries.size() - states > 1000, "incomplete vanilla client");
        var reference = Path.of("reference.tsv");
        if (mode.equals("reference-winner")) {
            try (var out = Files.newBufferedWriter(reference)) {
                for (var e : entries.entrySet()) out.write(e.getKey() + "\t" + e.getValue() + "\n");
            }
        } else {
            int matchedStates = 0, matchedTextures = 0, missing = 0;
            for (String row : Files.readAllLines(reference)) {
                String[] pair = row.split("\t");
                String value = entries.get(pair[0]);
                if (value == null) {
                    System.out.println("Upstream-only key or changed asset " + pair[0]);
                    missing++;
                    continue;
                }
                check(pair[1].equals(value), "vanilla mismatch " + pair[0]);
                if (pair[0].startsWith("assets/")) matchedTextures++;
                else matchedStates++;
            }
            check(matchedStates == 35721 && matchedTextures == 1298 && missing == 4, "insufficient overlap");
            System.out.printf("PASS %d matched vanilla state opacities and %d identical-source PNGs, "
                    + "%d upstream-only or changed keys, %d candidate-only or changed keys%n",
                    matchedStates, matchedTextures, missing, entries.size() - matchedTextures - matchedStates);
        }
        System.out.printf("Checked %s %d block states, %d PNGs and %d square tiles%n",
                mode, states, entries.size()-states, tiles);
    }

    // Exchange compressed StateEntry records between the two actual registries.
    private static void migration(String mode) throws IOException {
        var file = Path.of("reference.states");
        if (mode.equals("reference-winner")) {
            int count = 0;
            try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(file)))) {
                for (var block : BuiltInRegistries.BLOCK) {
                    for (var state : block.getStateDefinition().getPossibleStates()) {
                        var entry = new Mapper.StateEntry(++count, state);
                        byte[] bytes = entry.serialize();
                        out.writeUTF(state.toString());
                        out.writeInt(entry.opacity);
                        out.writeInt(bytes.length);
                        out.write(bytes);
                    }
                }
            }
            check(count == 35723, "26.3 state count");
            return;
        }
        boolean previous = Logger.SHUTUP_INFO;
        try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            Logger.SHUTUP_INFO = true; // Skip the repeated migration notice. Keep errors and warnings visible.
            int jukebox = 0;
            for (int id = 1; id <= 35723; id++) {
                String name = in.readUTF();
                int opacity = in.readInt();
                var update = new boolean[1];
                var entry = Mapper.StateEntry.deserialize(id, in.readNBytes(in.readInt()), update);
                check(update[0] && entry.id == id && entry.opacity == opacity, "migrated fields " + name);
                if (name.startsWith("Block{minecraft:jukebox}")) {
                    jukebox++;
                    boolean record = name.contains("has_record=true");
                    check(entry.state == Blocks.JUKEBOX.defaultBlockState().setValue(
                            net.minecraft.world.level.block.JukeboxBlock.HAS_RECORD, record), "jukebox " + name);
                } else {
                    check(entry.state.toString().equals(name), "changed block " + name);
                }
                update[0] = false;
                var reopened = Mapper.StateEntry.deserialize(id, entry.serialize(), update);
                check(!update[0] && reopened.state == entry.state, "state reopen " + name);
            }
            check(in.read() == -1 && jukebox == 2, "26.3 mapping image");
        } finally {
            Logger.SHUTUP_INFO = previous;
        }
        System.out.println("PASS migration and reopen of 35723 vanilla states, including both old jukebox states");
    }

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        check(SharedConstants.getCurrentVersion().name().equals(args[0]), "wrong Minecraft version");
        String mode = args[1];
        voxelData(mode, mode.startsWith("fluid"), mode.endsWith("winner"));
        if (mode.equals("reference-winner") || mode.equals("candidate")) {
            vanilla(mode);
            migration(mode);
            try (var out = output(mode, "model")) {
                mesh(out);
                bake(out);
            }
            System.out.println("PASS model flags, 1024 mesh planes, 1536 faces, 256 atlases, 768 raster passes");
        }
    }
}
