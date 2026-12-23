package anticope.rejects.modules;

import anticope.rejects.MeteorRejectsAddon;
import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.pathing.goals.Goal;
import baritone.api.pathing.goals.GoalComposite;
import baritone.api.pathing.goals.GoalNear;
import baritone.api.pathing.goals.GoalXZ;
import meteordevelopment.meteorclient.events.game.OpenScreenEvent;
import meteordevelopment.meteorclient.events.render.Render3DEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.gui.WidgetScreen;
import meteordevelopment.meteorclient.pathing.BaritoneUtils;
import meteordevelopment.meteorclient.pathing.PathManagers;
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
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.gui.screens.Screen;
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

    /** Clear the two logs above the bottom one, stand on it, chop upwards, then take the bottom log last. */
    private enum Step { Approach, Clear, Mount, Top, Base, Sweep }

    private static final TagKey<Block> NATURAL_LOGS = blockTag("overworld_natural_logs");
    private static final TagKey<Block> SAPLING_GROUND = blockTag("supports_vegetation");

    private static final int MAX_TREE_LOGS = 300;
    private static final int MAX_TREE_SPREAD = 8;
    private static final int PATH_TIMEOUT = 300;
    private static final int BREAK_TIMEOUT = 160;
    private static final int PATH_START_GRACE = 3;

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
            .defaultValue(4.5)
            .min(1)
            .sliderMax(4.5)
            .build()
    );

    private final Setting<Boolean> throughLeaves = sgGeneral.add(new BoolSetting.Builder()
            .name("through-leaves")
            .description("Chop logs through leaves. Turn off to clear the leaves in the way first.")
            .defaultValue(true)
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
    private Step step = Step.Approach;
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
        if (BaritoneUtils.IS_AVAILABLE) {
            Nav.allowDigging(true);
            if (mc.player != null) Nav.stop();
        }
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

    /**
     * Meteor's Baritone settings tab and Baritone's #set command write every setting to disk. Put the
     * player's own values back before such a screen opens, so the temporary ones are never saved.
     */
    @EventHandler
    private void onOpenScreen(OpenScreenEvent event) {
        if (!canSaveSettings(event.screen) || !Nav.isRestricted()) return;

        Nav.stop();
        pathTarget = null;
        Nav.allowDigging(true);
        // The settings tab has already read the temporary values, so make it read them again.
        PathManagers.get().getSettings().get().onActivated();
    }

    private static boolean canSaveSettings(Screen screen) {
        return screen instanceof WidgetScreen || screen instanceof ChatScreen;
    }

    // Finding trees

    private void startSearch() {
        Nav.allowDigging(true);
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
            step = Step.Approach;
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
        if (continueBreaking()) return;

        switch (step) {
            case Approach -> {
                if (walkTo(treeBase, () -> Nav.closeTo(treeBase))) return;
                if (!inReach(treeBase)) skipTree("Could not walk to the trunk");
                else nextStep(Step.Clear);
            }
            case Clear -> {
                if (!startBreaking(List.of(treeBase.above(), treeBase.above(2)))) nextStep(Step.Mount);
            }
            case Mount -> {
                boolean more = treeLogs.stream().anyMatch(p -> !bases.contains(p));
                if (!more || standingOnBase()) nextStep(Step.Top);
                // If the bot cannot get up there, Top still takes whatever is in reach from here.
                else if (!walkTo(treeBase.above(), () -> Nav.near(treeBase.above(), 0))) nextStep(Step.Top);
            }
            case Top -> {
                if (!startBreaking(treeLogs.stream().filter(p -> !bases.contains(p)).toList())) nextStep(Step.Base);
            }
            case Base -> {
                // The log under the player's feet goes last.
                List<BlockPos> bottom = new ArrayList<>(bases);
                bottom.remove(treeBase);
                bottom.add(treeBase);
                bottom.removeIf(p -> !treeLogs.contains(p));
                if (!startBreaking(bottom)) nextStep(Step.Sweep);
            }
            case Sweep -> {
                if (!mc.player.onGround() && ++pathTicks < 40) return;
                if (!startBreaking(treeLogs)) finishTree();
            }
        }
    }

    private void nextStep(Step next) {
        Nav.stop();
        resetTargets();
        step = next;
    }

    private void finishTree() {
        chopped++;
        if (!treeLogs.isEmpty()) info("Left %d logs that were out of reach.", treeLogs.size());
        skippedTrees.addAll(treeLogs);
        treeLogs.clear();
        Nav.stop();
        resetTargets();
        collectTicks = 0;
        state = State.Collect;
    }

    private boolean standingOnBase() {
        return mc.player.onGround() && mc.player.blockPosition().equals(treeBase.above());
    }

    /** Keeps working on the current block, since switching targets resets the breaking progress. */
    private boolean continueBreaking() {
        if (breaking == null) return false;

        BlockState current = mc.level.getBlockState(breaking);
        if (!isLog(current) && !isNaturalLeaves(current) || !inReach(breaking)) {
            breaking = null;
            return false;
        }
        if (++breakTicks > BREAK_TIMEOUT) {
            skippedTrees.add(breaking);
            treeLogs.remove(breaking);
            breaking = null;
            return false;
        }
        if (!equipAxe()) return true;

        BlockPos target = breaking;
        Rotations.rotate(Rotations.getYaw(target), Rotations.getPitch(target), 50, () -> BlockUtils.breakBlock(target, true));
        return true;
    }

    /** Starts on the first of these logs that can be broken from here. */
    private boolean startBreaking(List<BlockPos> targets) {
        breaking = nextBreakable(targets);
        breakTicks = 0;
        return breaking != null;
    }

    /** The first log in reach, or the leaves directly in the way of it. */
    private BlockPos nextBreakable(List<BlockPos> targets) {
        Vec3 eyes = mc.player.getEyePosition();
        for (BlockPos log : targets) {
            if (!treeLogs.contains(log) || !inReach(log)) continue;
            if (throughLeaves.get()) return log;

            HitResult hit = mc.level.clip(new ClipContext(eyes, Vec3.atCenterOf(log), ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, mc.player));
            if (hit.getType() != HitResult.Type.BLOCK) continue;

            BlockPos pos = ((BlockHitResult) hit).getBlockPos();
            if (pos.equals(log) || treeLogs.contains(pos) && !bases.contains(pos) || isNaturalLeaves(mc.level.getBlockState(pos))) return pos.immutable();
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
        if (collect.get() && collectTicks < 40) return;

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
            // Drops still falling or resting on the leaves are not worth climbing for.
            if (!item.onGround() || item.blockPosition().getY() > treeBase.getY() + 2) continue;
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
        // Wait, since walking needs the temporary settings. See onOpenScreen.
        if (canSaveSettings(mc.gui.screen())) return true;

        if (!target.equals(pathTarget)) {
            Nav.allowDigging(false);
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

    /** Measured to the nearest point of the block, the same way the game does it. */
    private boolean inReach(BlockPos pos) {
        Vec3 eyes = mc.player.getEyePosition();
        double x = Math.clamp(eyes.x, pos.getX(), pos.getX() + 1.0) - eyes.x;
        double y = Math.clamp(eyes.y, pos.getY(), pos.getY() + 1.0) - eyes.y;
        double z = Math.clamp(eyes.z, pos.getZ(), pos.getZ() + 1.0) - eyes.z;
        return x * x + y * y + z * z <= reach.get() * reach.get();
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
        private static boolean restricted, oldBreak, oldPlace;
        private static List<Block> oldBreakAnyway;

        private static IBaritone baritone() {
            return BaritoneAPI.getProvider().getPrimaryBaritone();
        }

        private static void go(Goal goal) {
            baritone().getCustomGoalProcess().setGoalAndPath(goal);
        }

        /** Close enough to the bottom log to also reach the two above it. */
        static void closeTo(BlockPos pos) {
            go(new GoalNear(pos, 2));
        }

        /** Stops Baritone digging and building around the tree, apart from leaves in its way. Restores the settings afterwards. */
        static void allowDigging(boolean allow) {
            var settings = BaritoneAPI.getSettings();
            if (!allow && !restricted) {
                oldBreak = settings.allowBreak.value;
                oldPlace = settings.allowPlace.value;
                settings.allowBreak.value = false;
                settings.allowPlace.value = false;
                oldBreakAnyway = settings.allowBreakAnyway.value;
                List<Block> leaves = new ArrayList<>();
                for (Block block : BuiltInRegistries.BLOCK) {
                    if (block instanceof LeavesBlock) leaves.add(block);
                }
                settings.allowBreakAnyway.value = leaves;
                restricted = true;
            } else if (allow && restricted) {
                settings.allowBreak.value = oldBreak;
                settings.allowPlace.value = oldPlace;
                settings.allowBreakAnyway.value = oldBreakAnyway;
                restricted = false;
            }
        }

        static boolean isRestricted() {
            return restricted;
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

        static void stop() {
            baritone().getPathingBehavior().cancelEverything();
        }
    }
}
