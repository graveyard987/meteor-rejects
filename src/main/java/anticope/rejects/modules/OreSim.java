package anticope.rejects.modules;

import anticope.rejects.MeteorRejectsAddon;
import anticope.rejects.events.PlayerRespawnEvent;
import anticope.rejects.events.SeedChangedEvent;
import anticope.rejects.utils.Ore;
import anticope.rejects.utils.seeds.Seed;
import anticope.rejects.utils.seeds.Seeds;
import baritone.api.BaritoneAPI;
import meteordevelopment.meteorclient.events.render.Render3DEvent;
import meteordevelopment.meteorclient.events.world.BlockUpdateEvent;
import meteordevelopment.meteorclient.events.world.ChunkDataEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.pathing.BaritoneUtils;
import meteordevelopment.meteorclient.settings.*;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.utils.Utils;
import meteordevelopment.meteorclient.utils.player.PlayerUtils;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.tags.TagKey;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.phys.Vec3;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

public class OreSim extends Module {

    private final Map<Long, Map<Ore, Set<Vec3>>> chunkRenderers = new ConcurrentHashMap<>();
    private ClientLevel trackedLevel;
    private Seed worldSeed = null;
    private Map<ResourceKey<Biome>, List<Ore>> oreConfig;
    public List<BlockPos> oreGoals = new ArrayList<>();

    public enum AirCheck {
        ON_LOAD,
        RECHECK,
        OFF
    }

    private final SettingGroup sgGeneral = settings.getDefaultGroup();

    private final Setting<Integer> horizontalRadius = sgGeneral.add(new IntSetting.Builder()
            .name("chunk-range")
            .description("Taxi cap distance of chunks being shown.")
            .defaultValue(5)
            .min(1)
            .sliderMax(10)
            .build()
    );

    private final Setting<AirCheck> airCheck = sgGeneral.add(new EnumSetting.Builder<AirCheck>()
            .name("air-check-mode")
            .description("Checks if there is air at a calculated ore pos.")
            .defaultValue(AirCheck.RECHECK)
            .build()
    );

    private final Setting<Boolean> baritone = sgGeneral.add(new BoolSetting.Builder()
            .name("baritone")
            .description("Set baritone ore positions to the simulated ones.")
            .defaultValue(false)
            .build()
    );

    public OreSim() {
        super(MeteorRejectsAddon.CATEGORY, "ore-sim", "Xray on crack.");
        SettingGroup sgOres = settings.createGroup("Ores");
        Ore.oreSettings.forEach(sgOres::add);
    }

    public boolean baritone() {
        return isActive() && baritone.get() && BaritoneUtils.IS_AVAILABLE;
    }

    @EventHandler
    private void onRender(Render3DEvent event) {
        if (mc.player == null || oreConfig == null) {
            return;
        }
        if (Seeds.get().getSeed() != null) {
            int chunkX = mc.player.chunkPosition().x();
            int chunkZ = mc.player.chunkPosition().z();

            int rangeVal = horizontalRadius.get();
            for (int range = 0; range <= rangeVal; range++) {
                for (int x = -range + chunkX; x <= range + chunkX; x++) {
                    renderChunk(x, chunkZ + range - rangeVal, event);
                }
                for (int x = (-range) + 1 + chunkX; x < range + chunkX; x++) {
                    renderChunk(x, chunkZ - range + rangeVal + 1, event);
                }
            }
        }

    }

    private void renderChunk(int x, int z, Render3DEvent event) {
        long chunkKey = ChunkPos.pack(x,z);

        if (chunkRenderers.containsKey(chunkKey)) {
            Map<Ore, Set<Vec3>> chunk = chunkRenderers.get(chunkKey);

            for (Map.Entry<Ore, Set<Vec3>> oreRenders : chunk.entrySet()) {
                if (oreRenders.getKey().active.get()) {
                    for (Vec3 pos : oreRenders.getValue()) {
                        event.renderer.boxLines(pos.x, pos.y, pos.z, pos.x + 1, pos.y + 1, pos.z + 1, oreRenders.getKey().color, 0);
                    }
                }
            }
        }
    }

    @EventHandler
    private void onBlockUpdate(BlockUpdateEvent event) {
        if (airCheck.get() != AirCheck.RECHECK || event.newState.canOcclude()) return;

        long chunkKey = ChunkPos.pack(event.pos);
        if (chunkRenderers.containsKey(chunkKey)) {
            Vec3 pos = Vec3.atLowerCornerOf(event.pos);
            for (var ore : chunkRenderers.get(chunkKey).values()) {
                ore.remove(pos);
            }
        }
    }

    @EventHandler
    private void onTick(TickEvent.Pre event) {
        ClientLevel level = mc.level;

        if (level != trackedLevel) {
            chunkRenderers.clear();
            oreGoals.clear();

            if (level != null && mc.player != null) {
                reload();
            } else if (level == null) {
                trackedLevel = null;
            }
        }

        if (level != null) {
            chunkRenderers.keySet().removeIf(chunkKey ->
                    !level.hasChunk(ChunkPos.getX(chunkKey), ChunkPos.getZ(chunkKey))
            );
        }

        if (mc.player == null || level == null || oreConfig == null) return;

        if (baritone() && BaritoneAPI.getProvider().getPrimaryBaritone().getMineProcess().isActive()) {
            oreGoals.clear();
            var chunkPos = mc.player.chunkPosition();
            int rangeVal = 4;
            for (int range = 0; range <= rangeVal; ++range) {
                for (int x = -range + chunkPos.x(); x <= range + chunkPos.x(); ++x) {
                    oreGoals.addAll(addToBaritone(x, chunkPos.z() + range - rangeVal));
                }
                for (int x = -range + 1 + chunkPos.x(); x < range + chunkPos.x(); ++x) {
                    oreGoals.addAll(this.addToBaritone(x, chunkPos.z() - range + rangeVal + 1));
                }
            }
        }
    }

    private ArrayList<BlockPos> addToBaritone(int chunkX, int chunkZ) {
        ArrayList<BlockPos> baritoneGoals = new ArrayList<>();
        long chunkKey = ChunkPos.pack(chunkX, chunkZ);
        if (this.chunkRenderers.containsKey(chunkKey)) {
            this.chunkRenderers.get(chunkKey).entrySet().stream()
                    .filter(entry -> entry.getKey().active.get())
                    .flatMap(entry -> entry.getValue().stream())
                    .map(BlockPos::containing)
                    .forEach(baritoneGoals::add);
        }
        return baritoneGoals;
    }

    @Override
    public void onActivate() {
        if (Seeds.get().getSeed() == null) {
            error("No seed found. To set a seed do .seed <seed>");
            this.toggle();
            return;
        }
        reload();
    }

    @Override
    public void onDeactivate() {
        this.chunkRenderers.clear();
        this.oreGoals.clear();
        this.oreConfig = null;
        this.trackedLevel = null;
    }

    @EventHandler
    private void onSeedChanged(SeedChangedEvent event) {
        reload();
    }

    @EventHandler
    private void onPlayerRespawn(PlayerRespawnEvent event) {
        reload();
    }

    private void loadVisibleChunks() {
        if (mc.player == null) {
            return;
        }

        for (ChunkAccess chunk : Utils.chunks(false)) {
            doMathOnChunk(chunk);
        }
    }

    private void reload() {
        trackedLevel = mc.level;
        Seed seed = Seeds.get().getSeed();
        if (seed == null || mc.level == null) return;
        worldSeed = seed;
        oreConfig = Ore.getRegistry(PlayerUtils.getDimension());

        chunkRenderers.clear();
        if (mc.level != null && worldSeed != null) {
            loadVisibleChunks();
        }
    }

    @EventHandler
    public void onChunkData(ChunkDataEvent event) {
        doMathOnChunk(event.chunk());
    }

    private void doMathOnChunk(ChunkAccess chunk) {

        var chunkPos = chunk.getPos();
        long chunkKey = chunkPos.pack();

        ClientLevel world = mc.level;

        if (chunkRenderers.containsKey(chunkKey) || world == null || oreConfig == null || worldSeed == null) {
            return;
        }

        Set<ResourceKey<Biome>> biomes = new HashSet<>();
        ChunkPos.rangeClosed(chunkPos, 1).forEach(chunkPosx -> {
            ChunkAccess chunkxx = world.getChunk(chunkPosx.x(), chunkPosx.z(), ChunkStatus.BIOMES, false);
            if (chunkxx == null) return;

            for (LevelChunkSection chunkSection : chunkxx.getSections()) {
                chunkSection.getBiomes().getAll(entry -> entry.unwrapKey().ifPresent(biomes::add));
            }
        });
        Set<Ore> oreSet = biomes.stream().flatMap(b -> getDefaultOres(b).stream()).collect(Collectors.toSet());

        int chunkX = chunkPos.x() << 4;
        int chunkZ = chunkPos.z() << 4;
        WorldgenRandom random = new WorldgenRandom(WorldgenRandom.Algorithm.XOROSHIRO.newInstance(0));

        long populationSeed = random.setDecorationSeed(worldSeed.seed, chunkX, chunkZ);
        HashMap<Ore, Set<Vec3>> h = new HashMap<>();

        for (Ore ore : oreSet) {
            if (ore.heightProvider == null) continue;

            HashSet<Vec3> ores = new HashSet<>();

            random.setFeatureSeed(populationSeed, ore.index, ore.step);

            int repeat = ore.count.sample(random);

            for (int i = 0; i < repeat; i++) {

                if (ore.rarity != 1F && random.nextFloat() >= 1/ore.rarity) {
                    continue;
                }

                int x = random.nextInt(16) + chunkX;
                int z = random.nextInt(16) + chunkZ;
                int y = ore.heightProvider.sample(random, ore.heightContext);
                BlockPos origin = new BlockPos(x, y, z);

                ResourceKey<Biome> biome = chunk.getBiome(x, y, z).unwrapKey().orElse(null);

                if (biome == null || !getDefaultOres(biome).contains(ore)) {
                    continue;
                }

                if (ore.hostSize > 0 && generateNormal(world, random, origin, ore.hostSize, 0F).isEmpty()) {
                    continue;
                }

                if (ore.scattered) {
                    ores.addAll(generateHidden(world, random, origin, ore.size));
                } else {
                    ores.addAll(generateNormal(world, random, origin, ore.size, ore.discardOnAirChance));
                }
            }
            if (!ores.isEmpty()) {
                h.put(ore, ores);
            }
        }
        chunkRenderers.put(chunkKey, h);
    }

    private List<Ore> getDefaultOres(ResourceKey<Biome> biomeRegistryKey) {
        if (oreConfig == null || oreConfig.isEmpty()) {
            return Collections.emptyList();
        }
        if (oreConfig.containsKey(biomeRegistryKey)) {
            return oreConfig.get(biomeRegistryKey);
        } else {
            return this.oreConfig.values().stream().findAny().orElse(Collections.emptyList());
        }
    }

    private ArrayList<Vec3> generateNormal(ClientLevel world, WorldgenRandom random, BlockPos blockPos, int veinSize, float discardOnAir) {
        float f = random.nextFloat() * 3.1415927F;
        float g = (float) veinSize / 8.0F;
        int i = Mth.ceil(((float) veinSize / 16.0F * 2.0F + 1.0F) / 2.0F);
        double d = (double) blockPos.getX() + Math.sin(f) * (double) g;
        double e = (double) blockPos.getX() - Math.sin(f) * (double) g;
        double h = (double) blockPos.getZ() + Math.cos(f) * (double) g;
        double j = (double) blockPos.getZ() - Math.cos(f) * (double) g;
        double l = (blockPos.getY() + random.nextInt(3) - 2);
        double m = (blockPos.getY() + random.nextInt(3) - 2);
        int n = blockPos.getX() - Mth.ceil(g) - i;
        int o = blockPos.getY() - 2 - i;
        int p = blockPos.getZ() - Mth.ceil(g) - i;
        int q = 2 * (Mth.ceil(g) + i);

        for (int s = n; s < n + q; ++s) {
            for (int t = p; t < p + q; ++t) {
                if (o <= world.getHeight(Heightmap.Types.MOTION_BLOCKING, s, t)) {
                    return this.generateVeinPart(world, random, veinSize, d, e, h, j, l, m, n, p, q, discardOnAir);
                }
            }
        }

        return new ArrayList<>();
    }

    /**
     * Mirrors OreFeature#doPlace. The order in which blocks are visited matters, because the air
     * exposure check advances the random.
     */
    private ArrayList<Vec3> generateVeinPart(ClientLevel world, WorldgenRandom random, int veinSize, double startX, double endX, double startZ, double endZ, double startY, double endY, int xStart, int zStart, int size, float discardOnAir) {
        double[] data = new double[veinSize * 4];
        double maxRadius = 0;

        for (int i = 0; i < veinSize; i++) {
            float step = (float) i / veinSize;
            double s = random.nextDouble() * veinSize / 16.0;
            double radius = ((Mth.sin((float) Math.PI * step) + 1.0F) * s + 1.0) / 2.0;
            data[i * 4] = Mth.lerp(step, startX, endX);
            data[i * 4 + 1] = Mth.lerp(step, startY, endY);
            data[i * 4 + 2] = Mth.lerp(step, startZ, endZ);
            data[i * 4 + 3] = radius;
            maxRadius = Math.max(maxRadius, radius);
        }

        double stepDist = Mth.length(endX - startX, endY - startY, endZ - startZ) / veinSize;

        for (int i = 0; i < veinSize - 1; i++) {
            double radius = data[i * 4 + 3];
            if (radius <= 0) continue;

            for (int j = i + 1; j < veinSize; j++) {
                double otherRadius = data[j * 4 + 3];
                if (otherRadius <= 0) continue;

                double dist = (j - i) * stepDist;
                double dr = radius - otherRadius;
                if (dr * dr > dist * dist) {
                    if (dr <= 0) {
                        data[i * 4 + 3] = -1;
                        break;
                    }
                    data[j * 4 + 3] = -1;
                }
                if (dist > maxRadius) break;
            }
        }

        int minY = world.getMinY();
        int maxY = world.getMaxY();
        int xEnd = xStart + size - 1;
        int zEnd = zStart + size - 1;
        int[] columnMinY = new int[size * size];
        int[] columnMaxY = new int[size * size];
        Arrays.fill(columnMinY, Integer.MAX_VALUE);
        Arrays.fill(columnMaxY, Integer.MIN_VALUE);

        for (int i = 0; i < veinSize; i++) {
            double radius = data[i * 4 + 3];
            if (radius < 0) continue;

            double cx = data[i * 4];
            double cy = data[i * 4 + 1];
            double cz = data[i * 4 + 2];
            int xMin = Math.max(Mth.floor(cx - radius), xStart);
            int zMin = Math.max(Mth.floor(cz - radius), zStart);
            int xMax = Math.clamp(Mth.floor(cx + radius), xMin, xEnd);
            int zMax = Math.clamp(Mth.floor(cz + radius), zMin, zEnd);

            for (int x = xMin; x <= xMax; x++) {
                double dx = x + 0.5 - cx;
                double remainingX = Mth.square(radius) - dx * dx;
                if (remainingX <= 0) continue;

                for (int z = zMin; z <= zMax; z++) {
                    double dz = z + 0.5 - cz;
                    double remaining = remainingX - dz * dz;
                    if (remaining <= 0) continue;

                    double halfSpan = Math.sqrt(remaining);
                    int yLow = Math.max(Mth.floor(cy - 0.5 - halfSpan) + 1, minY);
                    int yHigh = Math.min(Mth.ceil(cy - 0.5 + halfSpan) - 1, maxY);
                    if (yLow > yHigh) continue;

                    int column = (x - xStart) * size + z - zStart;
                    columnMinY[column] = Math.min(columnMinY[column], yLow);
                    columnMaxY[column] = Math.max(columnMaxY[column], yHigh);
                }
            }
        }

        ArrayList<Vec3> poses = new ArrayList<>();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();

        for (int column = 0; column < columnMinY.length; column++) {
            int x = xStart + column / size;
            int z = zStart + column % size;

            // empty columns have min > max
            for (int y = columnMinY[column]; y <= columnMaxY[column]; y++) {
                pos.set(x, y, z);
                if (canHoldOre(world.getBlockState(pos)) && shouldPlace(world, pos, discardOnAir, random)) {
                    poses.add(new Vec3(x, y, z));
                }
            }
        }

        return poses;
    }

    private static final List<TagKey<Block>> ORE_HOLDERS = List.of(
            blockTag("stone_ore_replaceables"),
            blockTag("deepslate_ore_replaceables"),
            blockTag("height_specific_ore_replaceables"),
            blockTag("base_stone_nether"),
            blockTag("coal_ores"),
            blockTag("iron_ores"),
            blockTag("gold_ores"),
            blockTag("redstone_ores"),
            blockTag("diamond_ores"),
            blockTag("lapis_ores"),
            blockTag("copper_ores"),
            blockTag("emerald_ores")
    );

    private static TagKey<Block> blockTag(String name) {
        return TagKey.create(Registries.BLOCK, Identifier.withDefaultNamespace(name));
    }

    /**
     * World generation only tests a vein block (and only advances the random) when the existing block
     * is replaceable. The client sees the finished chunk, so blocks that already became ore count too.
     */
    private boolean canHoldOre(BlockState state) {
        if (state.isAir()) return airCheck.get() == AirCheck.OFF;

        for (TagKey<Block> tag : ORE_HOLDERS) {
            if (state.is(tag)) return true;
        }
        return state.is(Blocks.NETHER_QUARTZ_ORE) || state.is(Blocks.ANCIENT_DEBRIS);
    }

    private boolean shouldPlace(ClientLevel world, BlockPos orePos, float discardOnAir, WorldgenRandom random) {
        if (discardOnAir == 0F || (discardOnAir != 1F && random.nextFloat() >= discardOnAir)) {
            return true;
        }

        for (Direction direction : Direction.values()) {
            if (!world.getBlockState(orePos.offset(direction.getUnitVec3i())).canOcclude() && discardOnAir != 1F) {
                return false;
            }
        }
        return true;
    }

    private ArrayList<Vec3> generateHidden(ClientLevel world, WorldgenRandom random, BlockPos blockPos, int size) {

        ArrayList<Vec3> poses = new ArrayList<>();

        int i = random.nextInt(size + 1);

        for (int j = 0; j < i; ++j) {
            size = Math.min(j, 7);
            int x = this.randomCoord(random, size) + blockPos.getX();
            int y = this.randomCoord(random, size) + blockPos.getY();
            int z = this.randomCoord(random, size) + blockPos.getZ();
            if (canHoldOre(world.getBlockState(new BlockPos(x, y, z)))) {
                if (shouldPlace(world, new BlockPos(x, y, z), 1F, random)) {
                    poses.add(new Vec3(x, y, z));
                }
            }
        }

        return poses;
    }

    private int randomCoord(WorldgenRandom random, int size) {
        return Math.round((random.nextFloat() - random.nextFloat()) * (float) size);
    }
}
