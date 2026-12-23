package anticope.rejects.modules;

import anticope.rejects.MeteorRejectsAddon;
import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.pathing.goals.Goal;
import baritone.api.pathing.goals.GoalComposite;
import baritone.api.pathing.goals.GoalGetToBlock;
import baritone.api.pathing.goals.GoalNear;
import baritone.api.pathing.goals.GoalXZ;
import meteordevelopment.meteorclient.events.render.Render3DEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.pathing.BaritoneUtils;
import meteordevelopment.meteorclient.renderer.ShapeMode;
import meteordevelopment.meteorclient.settings.BlockListSetting;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.utils.player.FindItemResult;
import meteordevelopment.meteorclient.utils.player.InvUtils;
import meteordevelopment.meteorclient.utils.player.Rotations;
import meteordevelopment.meteorclient.utils.render.color.Color;
import meteordevelopment.meteorclient.utils.world.BlockUtils;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.ItemTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Chops natural trees one at a time, picks up the drops and replants. Baritone does the walking. */
public class TreeBot extends Module {
    private enum State { Find, Chop, Collect, Replant }

    private static final TagKey<Block> NATURAL_LOGS = blockTag("overworld_natural_logs");
    private static final TagKey<Block> SAPLING_GROUND = blockTag("supports_vegetation");

    private static final int MAX_TREE_LOGS = 300;
    private static final int MAX_TREE_SPREAD = 8;
    private static final int PATH_TIMEOUT = 300;
    private static final int BREAK_TIMEOUT = 200;
    private static final int PATH_START_GRACE = 20;

    private final SettingGroup sgGeneral = settings.getDefaultGroup();

    private final Setting<List<Block>> logs = sgGeneral.add(new BlockListSetting.Builder()
            .name("logs")
            .description("Which logs to chop. Leave empty for every natural overworld tree.")
            .filter(block -> BuiltInRegistries.BLOCK.getKey(block).getPath().endsWith("_log"))
            .build()
    );

    private final Setting<Integer> searchRadius = sgGeneral.add(new IntSetting.Builder()
            .name("search-radius")
            .description("How far away to look for trees.")
            .defaultValue(32)
            .min(4)
            .sliderMax(64)
            .build()
    );

    private final Setting<Integer> minLeaves = sgGeneral.add(new IntSetting.Builder()
            .name("min-leaves")
            .description("Natural leaves that must touch the logs. Keeps the bot away from log buildings.")
            .defaultValue(5)
            .min(1)
            .sliderMax(20)
            .build()
    );

    private final Setting<Double> reach = sgGeneral.add(new DoubleSetting.Builder()
            .name("reach")
            .description("How far away blocks can be broken.")
            .defaultValue(4.2)
            .min(1)
            .sliderMax(4.5)
            .build()
    );

    private final Setting<Boolean> replant = sgGeneral.add(new BoolSetting.Builder()
            .name("replant")
            .description("Plant a matching sapling where the tree stood. Saplings must be in the hotbar.")
            .defaultValue(true)
            .build()
    );

    private final Setting<Boolean> collect = sgGeneral.add(new BoolSetting.Builder()
            .name("collect-drops")
            .description("Pick up logs and saplings after each tree.")
            .defaultValue(true)
            .build()
    );

    private final Setting<Boolean> requireAxe = sgGeneral.add(new BoolSetting.Builder()
            .name("require-axe")
            .description("Stop when there is no axe in the hotbar with more than 10 durability left.")
            .defaultValue(true)
            .build()
    );

    private final Setting<Boolean> explore = sgGeneral.add(new BoolSetting.Builder()
            .name("explore")
            .description("Let Baritone explore for more trees instead of stopping when none are nearby.")
            .defaultValue(false)
            .build()
    );

    private final Setting<Boolean> render = sgGeneral.add(new BoolSetting.Builder()
            .name("render")
            .description("Outline the tree being chopped.")
            .defaultValue(true)
            .build()
    );

    private final Color sideColor = new Color(60, 200, 90, 35);
    private final Color lineColor = new Color(60, 200, 90, 220);

    private final List<BlockPos> treeLogs = new ArrayList<>();
    private final List<BlockPos> bases = new ArrayList<>();
    private final Set<BlockPos> skippedTrees = new HashSet<>();
    private final Set<Integer> skippedDrops = new HashSet<>();

    private State state = State.Find;
    private BlockPos treeBase;
    private String saplingName;
    private BlockPos breaking;
    private BlockPos pathTarget;
    private int breakTicks, pathTicks, collectTicks, scanTimer, chopped;
    private boolean exploring;

    public TreeBot() {
        super(MeteorRejectsAddon.CATEGORY, "tree-bot", "Chops natural trees, collects the drops and replants. Needs Baritone.");
    }

    @Override
    public void onActivate() {
        if (!BaritoneUtils.IS_AVAILABLE) {
            error("Baritone is not installed.");
            toggle();
            return;
        }
        if (!Nav.canBreakAndPlace()) {
            warning("Baritone's allowBreak or allowPlace is off, so tall trees may be left unfinished.");
        }
        skippedTrees.clear();
        skippedDrops.clear();
        chopped = 0;
        exploring = false;
        startSearch();
    }

    @Override
    public void onDeactivate() {
        treeLogs.clear();
        bases.clear();
        if (BaritoneUtils.IS_AVAILABLE && mc.player != null) Nav.stop();
        if (chopped > 0) info("Chopped %d trees.", chopped);
    }

    @EventHandler
    private void onTick(TickEvent.Pre event) {
        if (mc.player == null || mc.level == null) return;

        switch (state) {
            case Find -> find();
            case Chop -> chop();
            case Collect -> collectDrops();
            case Replant -> replantSaplings();
        }
    }

    // Finding trees

    private void startSearch() {
        state = State.Find;
        treeLogs.clear();
        bases.clear();
        treeBase = null;
        scanTimer = 0;
        resetTargets();
    }

    private void find() {
        if (scanTimer-- > 0) return;
        scanTimer = 20;

        if (inventoryFull()) {
            info("Inventory is full.");
            toggle();
            return;
        }

        if (findTree()) {
            if (exploring) Nav.stop();
            exploring = false;
            state = State.Chop;
            return;
        }

        if (!explore.get()) {
            info("No more trees within %d blocks.", searchRadius.get());
            toggle();
        } else if (!exploring) {
            exploring = true;
            Nav.explore(mc.player.blockPosition());
        }
    }

    private boolean findTree() {
        BlockPos center = mc.player.blockPosition();
        int radius = searchRadius.get();
        List<BlockPos> candidates = new ArrayList<>();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();

        for (int x = -radius; x <= radius; x++) {
            for (int z = -radius; z <= radius; z++) {
                for (int y = -12; y <= 12; y++) {
                    pos.set(center.getX() + x, center.getY() + y, center.getZ() + z);
                    if (!isWantedLog(mc.level.getBlockState(pos))) continue;
                    if (!mc.level.getBlockState(pos.below()).is(SAPLING_GROUND)) continue;
                    if (!skippedTrees.contains(pos)) candidates.add(pos.immutable());
                }
            }
        }

        candidates.sort(Comparator.comparingDouble(p -> p.distSqr(center)));
        for (BlockPos candidate : candidates) {
            if (!skippedTrees.contains(candidate) && loadTree(candidate)) return true;
        }
        return false;
    }

    /** Collects every connected log of the same kind and checks that it really is a tree. */
    private boolean loadTree(BlockPos start) {
        Block log = mc.level.getBlockState(start).getBlock();
        Set<BlockPos> seen = new HashSet<>();
        Set<BlockPos> leaves = new HashSet<>();
        ArrayDeque<BlockPos> queue = new ArrayDeque<>();
        seen.add(start);
        queue.add(start);

        while (!queue.isEmpty() && seen.size() <= MAX_TREE_LOGS) {
            BlockPos current = queue.poll();
            for (int x = -1; x <= 1; x++) {
                for (int y = -1; y <= 1; y++) {
                    for (int z = -1; z <= 1; z++) {
                        BlockPos next = current.offset(x, y, z);
                        if (Math.abs(next.getX() - start.getX()) > MAX_TREE_SPREAD
                                || Math.abs(next.getZ() - start.getZ()) > MAX_TREE_SPREAD) continue;

                        BlockState nextState = mc.level.getBlockState(next);
                        if (nextState.getBlock() == log) {
                            if (seen.add(next)) queue.add(next);
                        } else if (isNaturalLeaves(nextState)) {
                            leaves.add(next);
                        }
                    }
                }
            }
        }

        if (leaves.size() < minLeaves.get() || seen.size() > MAX_TREE_LOGS) {
            skippedTrees.addAll(seen);
            return false;
        }

        treeLogs.clear();
        treeLogs.addAll(seen);
        treeLogs.sort(Comparator.comparingInt((BlockPos p) -> p.getY()).thenComparingDouble(p -> p.distSqr(start)));

        bases.clear();
        for (BlockPos p : treeLogs) {
            if (Math.abs(p.getX() - start.getX()) <= 1 && Math.abs(p.getZ() - start.getZ()) <= 1
                    && mc.level.getBlockState(p.below()).is(SAPLING_GROUND)) bases.add(p);
        }

        String wood = BuiltInRegistries.BLOCK.getKey(log).getPath().replace("_log", "");
        saplingName = wood.equals("mangrove") ? "mangrove_propagule" : wood + "_sapling";
        treeBase = start;
        resetTargets();
        return true;
    }

    // Chopping

    private void chop() {
        treeLogs.removeIf(p -> !isLog(mc.level.getBlockState(p)));

        if (treeLogs.isEmpty()) {
            chopped++;
            Nav.stop();
            resetTargets();
            collectTicks = 0;
            state = State.Collect;
            return;
        }

        // Finish the current block first, since switching targets resets the breaking progress.
        if (breaking != null && (!inReach(breaking)
                || !treeLogs.contains(breaking) && !isNaturalLeaves(mc.level.getBlockState(breaking)))) breaking = null;
        if (breaking == null) {
            breaking = nextBreakable();
            breakTicks = 0;
        }

        if (breaking != null) {
            if (pathTarget != null) {
                Nav.stop();
                pathTarget = null;
            }
            if (++breakTicks > BREAK_TIMEOUT) {
                skipTree("A block would not break");
                return;
            }
            if (!equipAxe()) return;

            BlockPos target = breaking;
            Rotations.rotate(Rotations.getYaw(target), Rotations.getPitch(target), 50, () -> BlockUtils.breakBlock(target, true));
            return;
        }

        BlockPos next = treeLogs.getFirst();
        if (!walkTo(next, () -> Nav.nextTo(next))) skipTree("Could not reach a log");
    }

    /** The first log in reach, or the leaves directly in the way of it. */
    private BlockPos nextBreakable() {
        Vec3 eyes = mc.player.getEyePosition();
        for (BlockPos log : treeLogs) {
            if (!inReach(log)) continue;

            HitResult hit = mc.level.clip(new ClipContext(eyes, Vec3.atCenterOf(log), ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, mc.player));
            if (hit.getType() != HitResult.Type.BLOCK) continue;

            BlockPos pos = ((BlockHitResult) hit).getBlockPos();
            if (treeLogs.contains(pos) || isNaturalLeaves(mc.level.getBlockState(pos))) return pos.immutable();
        }
        return null;
    }

    private boolean equipAxe() {
        FindItemResult axe = InvUtils.findInHotbar(stack -> stack.is(ItemTags.AXES)
                && (!stack.isDamageableItem() || stack.getMaxDamage() - stack.getDamageValue() > 10));

        if (axe.found()) {
            if (axe.isHotbar()) InvUtils.swap(axe.slot(), false);
            return true;
        }
        if (!requireAxe.get()) return true;

        error("No usable axe in the hotbar.");
        toggle();
        return false;
    }

    private void skipTree(String reason) {
        warning("%s, skipping this tree.", reason);
        skippedTrees.addAll(treeLogs);
        skippedTrees.add(treeBase);
        Nav.stop();
        startSearch();
    }

    // Collecting drops

    private void collectDrops() {
        // Give the last drops a moment to land, and never spend more than 30 seconds here.
        collectTicks++;
        if (collect.get() && collectTicks < 15) return;

        ItemEntity drop = collect.get() && collectTicks < 600 && !inventoryFull() ? nearestDrop() : null;
        if (drop == null) {
            Nav.stop();
            resetTargets();
            state = State.Replant;
            return;
        }

        BlockPos pos = drop.blockPosition();
        if (!walkTo(pos, () -> Nav.near(pos, 0))) {
            skippedDrops.add(drop.getId());
            resetTargets();
        }
    }

    private ItemEntity nearestDrop() {
        ItemEntity best = null;
        for (Entity entity : mc.level.entitiesForRendering()) {
            if (!(entity instanceof ItemEntity item) || skippedDrops.contains(item.getId())) continue;

            String name = itemName(item.getItem());
            if (!name.endsWith("_log") && !name.equals(saplingName)) continue;
            if (item.blockPosition().distSqr(treeBase) > 144) continue;
            if (best == null || item.distanceToSqr(mc.player) < best.distanceToSqr(mc.player)) best = item;
        }
        return best;
    }

    // Replanting

    private void replantSaplings() {
        if (!replant.get()) {
            startSearch();
            return;
        }

        bases.removeIf(p -> !mc.level.getBlockState(p).canBeReplaced() || !mc.level.getBlockState(p.below()).is(SAPLING_GROUND));
        FindItemResult sapling = InvUtils.findInHotbar(stack -> itemName(stack).equals(saplingName));

        // These two only grow as a 2x2, so do not waste saplings on part of one.
        boolean needsFour = saplingName.equals("dark_oak_sapling") || saplingName.equals("pale_oak_sapling");
        if (bases.isEmpty() || !sapling.found() || !sapling.isHotbar() || (needsFour && sapling.count() < bases.size())) {
            Nav.stop();
            startSearch();
            return;
        }

        BlockPos base = bases.getFirst();
        if (inReach(base) && BlockUtils.canPlace(base, true)) {
            if (pathTarget != null) Nav.stop();
            BlockUtils.place(base, sapling, true, 50, true);
            bases.removeFirst();
            resetTargets();
            return;
        }

        if (!walkTo(base, () -> Nav.beside(base))) {
            bases.removeFirst();
            resetTargets();
        }
    }

    // Helpers

    /** Starts or continues walking. Returns false once Baritone gives up or takes too long. */
    private boolean walkTo(BlockPos target, Runnable start) {
        if (!target.equals(pathTarget)) {
            pathTarget = target;
            pathTicks = 0;
            start.run();
            return true;
        }
        pathTicks++;
        return pathTicks < PATH_START_GRACE || (pathTicks < PATH_TIMEOUT && Nav.isActive());
    }

    private void resetTargets() {
        breaking = null;
        pathTarget = null;
        breakTicks = 0;
        pathTicks = 0;
    }

    private boolean inReach(BlockPos pos) {
        return mc.player.getEyePosition().distanceTo(Vec3.atCenterOf(pos)) <= reach.get();
    }

    private boolean isLog(BlockState state) {
        return state.is(NATURAL_LOGS);
    }

    private boolean isWantedLog(BlockState state) {
        return isLog(state) && (logs.get().isEmpty() || logs.get().contains(state.getBlock()));
    }

    private static boolean isNaturalLeaves(BlockState state) {
        return state.getBlock() instanceof LeavesBlock && !state.getValue(LeavesBlock.PERSISTENT);
    }

    private static boolean inventoryFull() {
        return !InvUtils.find(ItemStack::isEmpty, 0, 35).found();
    }

    private static String itemName(ItemStack stack) {
        return BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath();
    }

    private static TagKey<Block> blockTag(String name) {
        return TagKey.create(Registries.BLOCK, Identifier.withDefaultNamespace(name));
    }

    @EventHandler
    private void onRender(Render3DEvent event) {
        if (!render.get()) return;
        for (BlockPos pos : treeLogs) event.renderer.box(pos, sideColor, lineColor, ShapeMode.Both, 0);
    }

    /** Keeps Baritone classes out of the module itself, so it still loads when Baritone is missing. */
    private static class Nav {
        private static IBaritone baritone() {
            return BaritoneAPI.getProvider().getPrimaryBaritone();
        }

        private static void go(Goal goal) {
            baritone().getCustomGoalProcess().setGoalAndPath(goal);
        }

        static void nextTo(BlockPos pos) {
            go(new GoalGetToBlock(pos));
        }

        static void near(BlockPos pos, int range) {
            go(new GoalNear(pos, range));
        }

        /** Two blocks to any side, so the player is not standing where the sapling goes. */
        static void beside(BlockPos pos) {
            int x = pos.getX(), z = pos.getZ();
            go(new GoalComposite(new GoalXZ(x + 2, z), new GoalXZ(x - 2, z), new GoalXZ(x, z + 2), new GoalXZ(x, z - 2)));
        }

        static void explore(BlockPos center) {
            baritone().getExploreProcess().explore(center.getX(), center.getZ());
        }

        static boolean isActive() {
            return baritone().getCustomGoalProcess().isActive();
        }

        static boolean canBreakAndPlace() {
            return BaritoneAPI.getSettings().allowBreak.value && BaritoneAPI.getSettings().allowPlace.value;
        }

        static void stop() {
            baritone().getPathingBehavior().cancelEverything();
        }
    }
}
