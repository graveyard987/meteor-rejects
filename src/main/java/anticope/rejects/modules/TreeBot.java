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
import meteordevelopment.meteorclient.utils.player.PlayerUtils;
import meteordevelopment.meteorclient.utils.player.Rotations;
import meteordevelopment.meteorclient.utils.render.color.Color;
import meteordevelopment.meteorclient.utils.world.BlockUtils;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.ItemTags;
import net.minecraft.tags.TagKey;
import net.minecraft.util.Mth;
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
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Chops a few natural trees, then picks up the drops and replants them all. Baritone does the walking. */
public class TreeBot extends Module {
    private enum State { Find, Chop, Collect, Replant }

    /**
     * Short trees: Enter clears the bottom two logs and steps into the gap, then Top chops straight up.
     * Taller trees: Clear the two logs above the bottom one, Mount it, chop upwards, then take it last.
     * Tall 2x2 trees go Climb, Middle, Descend instead of Top, Base: up a spiral of steps left in the
     * trunk, to the spot where all four columns meet, then back down one block at a time.
     */
    private enum Step { Approach, Enter, Clear, Mount, Top, Base, Climb, Middle, Descend, Sweep }

    /** Where a sapling belongs, and the tree that stood there. */
    private record Spot(BlockPos pos, BlockPos tree, String sapling) {}

    private static final TagKey<Block> NATURAL_LOGS = blockTag("overworld_natural_logs");
    private static final TagKey<Block> SAPLING_GROUND = blockTag("supports_vegetation");

    private static final int MAX_TREE_LOGS = 300;
    private static final int MAX_TREE_SPREAD = 8;
    private static final int PATH_TIMEOUT = 300;
    private static final int BREAK_TIMEOUT = 160;
    private static final int PATH_START_GRACE = 3;
    private static final int MAX_BREAK_TRIES = 4;
    private static final int MAX_SETTLE_TICKS = 20;
    private static final int CAMERA_YIELD_TICKS = 20;
    private static final int NEXT_TREE_RANGE = 16;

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

    private final Setting<Integer> treesPerTrip = sgGeneral.add(new IntSetting.Builder()
            .name("trees-per-trip")
            .description("How many nearby trees to chop before collecting the drops and replanting.")
            .defaultValue(4)
            .min(1)
            .sliderMax(10)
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

    private final Setting<Boolean> rotate = sgGeneral.add(new BoolSetting.Builder()
            .name("rotate")
            .description("Look at each block and hold the attack button, like a player. Only breaks what the crosshair can hit, and only clears leaves that block the trunk.")
            .defaultValue(true)
            .build()
    );

    private final Setting<Integer> turnSpeed = sgGeneral.add(new IntSetting.Builder()
            .name("turn-speed")
            .description("How quickly the camera glides to the next block. Higher is faster.")
            .defaultValue(12)
            .min(1)
            .sliderRange(1, 30)
            .visible(rotate::get)
            .build()
    );

    private final Setting<Boolean> throughLeaves = sgGeneral.add(new BoolSetting.Builder()
            .name("through-leaves")
            .description("Chop logs through leaves. Turn off to clear the leaves in the way first.")
            .defaultValue(true)
            .visible(() -> !rotate.get())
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

    /** Every log the tree started with, and the ones still standing that are worth trying. */
    private final List<BlockPos> allLogs = new ArrayList<>();
    private final List<BlockPos> treeLogs = new ArrayList<>();
    private final Map<BlockPos, Integer> breakTries = new HashMap<>();
    private final Set<BlockPos> givenUp = new HashSet<>();
    private final List<BlockPos> bases = new ArrayList<>();
    /** Spots of every tree chopped on this trip. */
    private final List<Spot> toPlant = new ArrayList<>();
    private final Set<BlockPos> skippedTrees = new HashSet<>();
    private final Set<Integer> skippedDrops = new HashSet<>();

    private State state = State.Find;
    private Step step = Step.Approach;
    private BlockPos treeBase;
    /** The four bottom logs of a 2x2 trunk in walking order, or empty. */
    private List<BlockPos> trunk = List.of();
    private BlockPos stair;
    /** Where the camera should turn to, or null to leave it alone. */
    private Vec3 lookTarget;
    /** While walking, the camera is only borrowed: Baritone needs it to break leaves in its path. */
    private boolean walkingLook, cameraMoved;
    private float lastYaw, lastPitch;
    private int cameraYield;
    private String saplingName;
    private Spot planting;
    private BlockPos plantingTree;
    private BlockPos breaking;
    private BlockPos pathTarget;
    private int breakTicks, pathTicks, settleTicks, collectTicks, scanTimer, tripTrees, chopped;
    private boolean exploring, holdingKeys;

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
        toPlant.clear();
        releaseKeys();
        if (BaritoneUtils.IS_AVAILABLE) {
            Nav.allowDigging(true);
            if (mc.player != null) Nav.stop();
        }
        if (chopped > 0) info("Chopped %d trees.", chopped);
    }

    @EventHandler
    private void onTick(TickEvent.Pre event) {
        if (mc.player == null || mc.level == null) return;

        lookTarget = null;
        walkingLook = false;
        if (cameraYield > 0) cameraYield--;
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
        toPlant.clear();
        tripTrees = 0;
        planting = null;
        plantingTree = null;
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

        if (findTree(searchRadius.get())) {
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

    private boolean findTree(int radius) {
        BlockPos center = mc.player.blockPosition();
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

        allLogs.clear();
        allLogs.addAll(treeLogs);
        breakTries.clear();
        givenUp.clear();

        bases.clear();
        for (BlockPos p : treeLogs) {
            if (Math.abs(p.getX() - start.getX()) <= 1 && Math.abs(p.getZ() - start.getZ()) <= 1
                    && mc.level.getBlockState(p.below()).is(SAPLING_GROUND)) bases.add(p);
        }

        String wood = BuiltInRegistries.BLOCK.getKey(log).getPath().replace("_log", "");
        saplingName = wood.equals("mangrove") ? "mangrove_propagule" : wood + "_sapling";
        treeBase = start;
        trunk = findTrunk(start);
        resetTargets();
        return true;
    }

    /** The four columns of a 2x2 trunk around this log, each next to the one before. */
    private List<BlockPos> findTrunk(BlockPos start) {
        for (int x = -1; x <= 0; x++) {
            for (int z = -1; z <= 0; z++) {
                BlockPos corner = start.offset(x, 0, z);
                List<BlockPos> columns = List.of(corner, corner.east(), corner.east().south(), corner.south());
                if (columns.stream().allMatch(p -> treeLogs.contains(p) && treeLogs.contains(p.above()))) return columns;
            }
        }
        return List.of();
    }

    // Chopping

    private void chop() {
        // Checked from the full list every tick, since the server can put back a log that looked broken.
        treeLogs.clear();
        for (BlockPos p : allLogs) {
            if (!givenUp.contains(p) && isLog(mc.level.getBlockState(p))) treeLogs.add(p);
        }
        hold(mc.options.keyAttack, false);
        if (continueBreaking()) return;

        switch (step) {
            case Approach -> {
                if (walkTo(treeBase, () -> Nav.closeTo(treeBase))) {
                    lookAhead(Vec3.atCenterOf(treeBase.above()));
                    return;
                }
                if (!inReach(treeBase)) skipTree("Could not walk to the trunk");
                else nextStep(needsHeight() ? Step.Clear : Step.Enter);
            }
            case Enter -> {
                if (startBreaking(List.of(treeBase.above(), treeBase))) return;
                if (treeLogs.isEmpty() || standingOn(treeBase.below())) nextStep(Step.Top);
                // If the bot cannot get in there, Top still takes whatever it can see from here.
                else if (!walkTo(treeBase, () -> Nav.near(treeBase, 0)) && mc.player.onGround()) nextStep(Step.Top);
            }
            case Clear -> {
                if (!startBreaking(List.of(treeBase.above(), treeBase.above(2)))) nextStep(Step.Mount);
            }
            case Mount -> {
                boolean more = treeLogs.stream().anyMatch(p -> !bases.contains(p));
                if (!more) nextStep(Step.Top);
                else if (standingOn(treeBase)) {
                    stair = treeBase;
                    nextStep(trunk.isEmpty() ? Step.Top : Step.Climb);
                }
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
            case Climb -> climb();
            case Middle -> {
                releaseKeys();
                int feet = mc.player.blockPosition().getY();
                if (startBreaking(topDown(feet))) return;
                if (inMiddle() || ++pathTicks > 60) nextStep(Step.Descend);
                else walkToMiddle();
            }
            case Descend -> {
                // Land on the next step before breaking it.
                if (!mc.player.onGround() && ++pathTicks < 40) return;
                pathTicks = 0;
                if (!startBreaking(topDown(Integer.MIN_VALUE))) nextStep(Step.Sweep);
            }
            case Sweep -> {
                if (!mc.player.onGround() && ++pathTicks < 40) return;
                // Give the server a moment to put back anything it did not accept as broken.
                if (!startBreaking(treeLogs) && ++settleTicks >= settleTime()) finishTree();
            }
        }
    }

    /** Whether standing on the bottom log, or climbing a 2x2 trunk, gets to logs that the ground does not. */
    private boolean needsHeight() {
        Vec3 ground = Vec3.atBottomCenterOf(treeBase).add(0, mc.player.getEyeHeight(), 0);
        Vec3 onLog = ground.add(0, 1, 0);
        return treeLogs.stream().anyMatch(p -> !inReach(ground, p) && (!trunk.isEmpty() || inReach(onLog, p)));
    }

    /** Leaves one log per level as a step, each in the next column round, and clears the space above it. */
    private void climb() {
        BlockPos column = trunk.get((columnOf(stair) + 1) % 4);
        BlockPos next = column.atY(stair.getY() + 1);

        if (standingOn(next)) {
            stair = next;
            resetTargets();
            return;
        }

        boolean restInReach = treeLogs.stream().filter(p -> p.getY() > stair.getY()).allMatch(this::inReach);
        if (pathTarget == null && restInReach || !treeLogs.contains(next)) {
            nextStep(Step.Middle);
            return;
        }

        // Head room for jumping from this step to the next one.
        if (startBreaking(List.of(stair.above(3), next.above(), next.above(2)))) return;

        boolean walking = walkTo(next.above(), () -> Nav.near(next.above(), 0));
        // Baritone can finish just before the player lands on the step.
        if (!walking && (mc.player.onGround() || pathTicks >= PATH_TIMEOUT)) nextStep(Step.Middle);
    }

    private int columnOf(BlockPos log) {
        for (int i = 0; i < trunk.size(); i++) {
            if (trunk.get(i).getX() == log.getX() && trunk.get(i).getZ() == log.getZ()) return i;
        }
        return 0;
    }

    /** Remaining logs at or above this height, highest first. */
    private List<BlockPos> topDown(int minY) {
        return treeLogs.stream().filter(p -> p.getY() >= minY)
                .sorted(Comparator.comparingInt((BlockPos p) -> p.getY()).reversed()).toList();
    }

    /** The corner shared by all four columns. */
    private Vec3 middle() {
        BlockPos corner = trunk.getFirst();
        return new Vec3(corner.getX() + 1, mc.player.getY(), corner.getZ() + 1);
    }

    /** Close enough that the player rests on whichever column is highest. */
    private boolean inMiddle() {
        return mc.player.position().distanceToSqr(middle()) < 0.15 * 0.15;
    }

    /** Baritone only walks to whole blocks. Sneaking keeps this slow, and stops the player walking off the step. */
    private void walkToMiddle() {
        lookTarget = middle().add(0, mc.player.getEyeHeight(), 0);
        if (Math.abs(Rotations.getYaw(lookTarget) - mc.player.getYRot()) > 10) return;
        hold(mc.options.keyShift, true);
        hold(mc.options.keyUp, true);
        holdingKeys = true;
    }

    private void releaseKeys() {
        hold(mc.options.keyAttack, false);
        if (!holdingKeys) return;
        hold(mc.options.keyShift, false);
        hold(mc.options.keyUp, false);
        holdingKeys = false;
    }

    /** With "toggle" controls, pressing flips the key and releasing does nothing. */
    private static void hold(KeyMapping key, boolean down) {
        if (key.isDown() != down) key.setDown(down);
        if (key.isDown() != down) key.setDown(true);
    }

    /** Long enough for the server's answer to arrive. */
    private static int settleTime() {
        return Math.clamp(PlayerUtils.getPing() / 50 + 4, 5, MAX_SETTLE_TICKS);
    }

    private void nextStep(Step next) {
        releaseKeys();
        Nav.stop();
        resetTargets();
        step = next;
    }

    private void finishTree() {
        chopped++;
        tripTrees++;
        for (BlockPos base : bases) toPlant.add(new Spot(base, treeBase, saplingName));
        if (!treeLogs.isEmpty()) info("Left %d logs that were out of reach or behind leaves.", treeLogs.size());
        skippedTrees.addAll(treeLogs);
        nextTreeOrCollect();
    }

    /** Carries on with another tree close by, or ends the trip once there are enough. */
    private void nextTreeOrCollect() {
        treeLogs.clear();
        Nav.stop();
        resetTargets();

        if (toPlant.isEmpty()) {
            startSearch();
        } else if (tripTrees < treesPerTrip.get() && !inventoryFull()
                && findTree(Math.min(NEXT_TREE_RANGE, searchRadius.get()))) {
            step = Step.Approach;
        } else {
            collectTicks = 0;
            state = State.Collect;
        }
    }

    private boolean standingOn(BlockPos log) {
        return mc.player.onGround() && mc.player.blockPosition().equals(log.above());
    }

    /** Keeps working on the current block, since switching targets resets the breaking progress. */
    private boolean continueBreaking() {
        if (breaking == null) return false;

        BlockState current = mc.level.getBlockState(breaking);
        boolean broken = !isLog(current) && !isInTheWay(current);
        if (broken || !inReach(breaking)) {
            if (broken) breakTries.merge(breaking, 1, Integer::sum);
            breaking = null;
            return false;
        }
        // The game ignores the attack button while a screen is open or the window is not focused.
        if (rotate.get() && (mc.gui.screen() != null || !mc.mouseHandler.isMouseGrabbed())) return true;
        if (++breakTicks > BREAK_TIMEOUT) {
            giveUp(breaking);
            breaking = null;
            return false;
        }
        if (!equipAxe()) return true;

        BlockPos target = breaking;
        if (rotate.get()) {
            Vec3 aim = visiblePoint(target);
            if (aim == null) {
                breaking = null;
                return false;
            }
            lookTarget = aim;
            // Only once the crosshair is on it, so nothing else gets broken.
            if (mc.hitResult instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(target)) {
                hold(mc.options.keyAttack, true);
            }
            return true;
        }
        Rotations.rotate(Rotations.getYaw(target), Rotations.getPitch(target), 50, () -> BlockUtils.breakBlock(target, true));
        return true;
    }

    /** Starts on the first of these logs that can be broken from here. */
    private boolean startBreaking(List<BlockPos> targets) {
        breaking = nextBreakable(targets);
        breakTicks = 0;
        if (breaking == null) return false;

        settleTicks = 0;
        // Start turning right away, so the camera does not pause between blocks.
        if (rotate.get() && mc.gui.screen() == null) lookTarget = visiblePoint(breaking);
        if (breakTries.getOrDefault(breaking, 0) >= MAX_BREAK_TRIES) {
            warning("The server keeps putting back the block at %s, leaving it.", breaking.toShortString());
            giveUp(breaking);
            breaking = null;
        }
        return true;
    }

    private void giveUp(BlockPos pos) {
        givenUp.add(pos);
        skippedTrees.add(pos);
        treeLogs.remove(pos);
    }

    /** The first log in reach, or whatever can be cleared out of the way of it. */
    private BlockPos nextBreakable(List<BlockPos> targets) {
        for (BlockPos log : targets) {
            if (!treeLogs.contains(log) || !inReach(log)) continue;
            if (!rotate.get() && throughLeaves.get() || visiblePoint(log) != null) return log;

            BlockHitResult hit = lookAt(Vec3.atCenterOf(log));
            if (hit.getType() != HitResult.Type.BLOCK) continue;

            BlockPos pos = hit.getBlockPos().immutable();
            if (givenUp.contains(pos) || !inReach(pos) || visiblePoint(pos) == null) continue;
            BlockState blocking = mc.level.getBlockState(pos);
            // Leaves only matter around the trunk's foot. Further up, the way is clear straight above the player.
            if (isNaturalLeaves(blocking) && rotate.get() && step != Step.Enter && step != Step.Clear) continue;
            if (treeLogs.contains(pos) && !bases.contains(pos) || isInTheWay(blocking)) return pos;
        }
        return null;
    }

    /** What the crosshair would hit when looking at this point. */
    private BlockHitResult lookAt(Vec3 point) {
        return mc.level.clip(new ClipContext(mc.player.getEyePosition(), point, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, mc.player));
    }

    /** A point on the block that can be seen and reached from here: its center, or else near one of its sides. */
    private Vec3 visiblePoint(BlockPos pos) {
        Vec3 center = Vec3.atCenterOf(pos);
        if (canHit(pos, center)) return center;
        for (Direction side : Direction.values()) {
            Vec3 point = center.add(side.getStepX() * 0.4, side.getStepY() * 0.4, side.getStepZ() * 0.4);
            if (canHit(pos, point)) return point;
        }
        return null;
    }

    private boolean canHit(BlockPos pos, Vec3 point) {
        BlockHitResult hit = lookAt(point);
        return hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(pos)
                && hit.getLocation().distanceToSqr(mc.player.getEyePosition()) <= reach.get() * reach.get();
    }

    /** Leaves, and plants such as tall grass or vines. */
    private static boolean isInTheWay(BlockState state) {
        return isNaturalLeaves(state) || !state.isAir() && state.canBeReplaced() && state.getFluidState().isEmpty();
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
        nextTreeOrCollect();
    }

    // Collecting drops

    private void collectDrops() {
        // Never spend more than 30 seconds per tree here.
        collectTicks++;

        ItemEntity drop = collect.get() && collectTicks < 600 * tripTrees && !inventoryFull() ? nearestDrop() : null;
        if (drop == null) {
            // Give the last drops a moment to land.
            if (collect.get() && collectTicks < 40) return;
            Nav.stop();
            resetTargets();
            state = State.Replant;
            return;
        }

        BlockPos pos = drop.blockPosition();
        lookAhead(drop.position());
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
            if (!name.endsWith("_log") && toPlant.stream().noneMatch(spot -> name.equals(spot.sapling()))) continue;
            // Drops still falling or resting on the leaves are not worth climbing for.
            BlockPos pos = item.blockPosition();
            if (!item.onGround() || toPlant.stream().noneMatch(spot ->
                    pos.distSqr(spot.tree()) <= 144 && pos.getY() <= spot.tree().getY() + 2)) continue;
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

        toPlant.removeIf(spot -> !mc.level.getBlockState(spot.pos()).canBeReplaced()
                || !mc.level.getBlockState(spot.pos().below()).is(SAPLING_GROUND));
        if (!toPlant.contains(planting)) planting = nextSpot();
        if (planting == null) {
            Nav.stop();
            startSearch();
            return;
        }

        Spot spot = planting;
        FindItemResult sapling = InvUtils.findInHotbar(stack -> itemName(stack).equals(spot.sapling()));

        // These two only grow as a 2x2, so do not waste saplings on part of one.
        boolean needsFour = spot.sapling().equals("dark_oak_sapling") || spot.sapling().equals("pale_oak_sapling");
        long treeSpots = toPlant.stream().filter(other -> other.tree().equals(spot.tree())).count();
        if (!sapling.found() || !sapling.isHotbar() || (needsFour && sapling.count() < treeSpots)) {
            toPlant.removeIf(other -> other.tree().equals(spot.tree()));
            Nav.stop();
            resetTargets();
            return;
        }

        BlockPos base = spot.pos();
        if (inReach(base) && BlockUtils.canPlace(base, true)) {
            if (pathTarget != null) Nav.stop();
            BlockUtils.place(base, sapling, true, 50, true);
            toPlant.remove(spot);
            resetTargets();
            return;
        }

        lookAhead(Vec3.atCenterOf(base));
        if (!walkTo(base, () -> Nav.beside(base))) {
            toPlant.remove(spot);
            resetTargets();
        }
    }

    /** The closest spot, finishing one tree before starting on the next. */
    private Spot nextSpot() {
        BlockPos player = mc.player.blockPosition();
        Spot next = toPlant.stream()
                .min(Comparator.comparing((Spot spot) -> !spot.tree().equals(plantingTree))
                        .thenComparingDouble(spot -> spot.pos().distSqr(player)))
                .orElse(null);
        if (next != null) plantingTree = next.tree();
        return next;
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
        settleTicks = 0;
    }

    /** Measured to the nearest point of the block, the same way the game does it. */
    private boolean inReach(BlockPos pos) {
        return inReach(mc.player.getEyePosition(), pos);
    }

    private boolean inReach(Vec3 eyes, BlockPos pos) {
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
        turnCamera(Math.min(event.frameTime, 0.1));
        if (!render.get()) return;
        for (BlockPos pos : treeLogs) event.renderer.box(pos, sideColor, lineColor, ShapeMode.Both, 0);
    }

    /** Faces where the bot is walking to. Up close the camera stays as it is, to not stare at the ground. */
    private void lookAhead(Vec3 target) {
        double x = target.x - mc.player.getX(), z = target.z - mc.player.getZ();
        if (!rotate.get() || x * x + z * z < 4 || mc.gui.screen() != null || !Nav.canLookFreely()) return;
        lookTarget = target;
        walkingLook = true;
    }

    /** Glides towards the target every frame, quickly at first and slowing down as it gets there. */
    private void turnCamera(double seconds) {
        if (lookTarget == null || mc.player == null) {
            cameraMoved = false;
            return;
        }

        // Baritone or the player turned the camera since the last frame, so leave it to them for a moment.
        if (walkingLook && cameraMoved && (Math.abs(Mth.wrapDegrees(mc.player.getYRot() - lastYaw)) > 0.5
                || Math.abs(mc.player.getXRot() - lastPitch) > 0.5)) cameraYield = CAMERA_YIELD_TICKS;
        if (!walkingLook || cameraYield == 0) turnTowardsTarget(seconds);

        lastYaw = mc.player.getYRot();
        lastPitch = mc.player.getXRot();
        cameraMoved = true;
    }

    private void turnTowardsTarget(double seconds) {
        double part = 1 - Math.exp(-turnSpeed.get() * seconds);
        double yaw = Rotations.getYaw(lookTarget) - mc.player.getYRot();
        double pitch = Rotations.getPitch(lookTarget) - mc.player.getXRot();

        // The direction means nothing when looking straight up or down, so do not spin around.
        double x = lookTarget.x - mc.player.getX(), z = lookTarget.z - mc.player.getZ();
        if (x * x + z * z < 0.15 * 0.15) yaw = 0;

        // The same call as moving the mouse, which turns 0.15 degrees per unit.
        mc.player.turn(yaw * part / 0.15, pitch * part / 0.15);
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

        /** Whether Baritone walks without needing the camera to face its way. */
        static boolean canLookFreely() {
            return BaritoneAPI.getSettings().freeLook.value;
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
