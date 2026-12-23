package anticope.rejects.modules;

import anticope.rejects.MeteorRejectsAddon;
import baritone.api.BaritoneAPI;
import baritone.api.process.IBuilderProcess;
import meteordevelopment.meteorclient.events.entity.player.BreakBlockEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.pathing.BaritoneUtils;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.client.KeyMapping;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.Deque;

public class BaritoneUnstuck extends Module {
    private static final int MAX_STOP_TICKS = 20;
    /** Blocks the server keeps putting back do not count as progress. */
    private static final int REMEMBERED_BLOCKS = 8;

    private final SettingGroup sgGeneral = settings.getDefaultGroup();

    private final Setting<Double> delay = sgGeneral.add(new DoubleSetting.Builder()
        .name("delay")
        .description("How many seconds without any progress count as stuck.")
        .defaultValue(3)
        .min(1)
        .sliderRange(1, 15)
        .build()
    );

    private final Setting<Integer> stepTicks = sgGeneral.add(new IntSetting.Builder()
        .name("step-ticks")
        .description("How long to walk for. 5 ticks is about one block.")
        .defaultValue(5)
        .range(1, 20)
        .sliderRange(1, 20)
        .build()
    );

    private final Setting<Boolean> notify = sgGeneral.add(new BoolSetting.Builder()
        .name("notify")
        .description("Says in chat when it steps.")
        .defaultValue(true)
        .build()
    );

    private final Deque<BlockPos> lastBroken = new ArrayDeque<>();
    private State state = State.Watch;
    private Vec3 lastPos;
    private KeyMapping key;
    private int ticks, bestStage, attempts;

    public BaritoneUnstuck() {
        super(MeteorRejectsAddon.CATEGORY, "baritone-unstuck", "Takes a step when Baritone gets stuck while clearing or building an area.");
    }

    @Override
    public void onActivate() {
        state = State.Watch;
        key = null;
        attempts = 0;
        lastBroken.clear();
        progress();

        if (!BaritoneUtils.IS_AVAILABLE) {
            error("Baritone is not installed.");
            toggle();
        }
    }

    @Override
    public void onDeactivate() {
        if (state != State.Watch) finishStep();
    }

    @EventHandler
    private void onBreakBlock(BreakBlockEvent event) {
        BlockPos pos = event.blockPos.immutable();
        if (lastBroken.contains(pos)) return;

        lastBroken.addLast(pos);
        if (lastBroken.size() > REMEMBERED_BLOCKS) lastBroken.removeFirst();
        attempts = 0;
        progress();
    }

    @EventHandler
    private void onTick(TickEvent.Pre event) {
        if (mc.player == null || mc.level == null) return;
        ticks++;

        switch (state) {
            case Watch -> watch();
            case Stop -> {
                // Let Baritone finish its move, so that it hands back the controls.
                if (Builder.isPathing() && ticks < MAX_STOP_TICKS) return;
                key = safeDirection();
                state = State.Step;
                ticks = 0;
                if (key == null) finishStep();
                else key.setDown(true);
            }
            case Step -> {
                if (ticks >= stepTicks.get() || mc.gui.screen() != null) finishStep();
                else key.setDown(true);
            }
        }
    }

    private void watch() {
        // A build that the player paused stays paused.
        if (!Builder.isRunning() || mc.gui.screen() != null || mc.player.isUsingItem() || !mc.player.onGround()) {
            progress();
            return;
        }

        if (lastPos == null || mc.player.position().distanceToSqr(lastPos) > 1) {
            progress();
            return;
        }

        // Hard blocks take a while, but their cracks keep growing.
        int stage = mc.gameMode.getDestroyStage();
        if (stage > bestStage) {
            bestStage = stage;
            ticks = 0;
        }

        if (ticks < delay.get() * 20) return;
        if (notify.get()) info("Baritone looks stuck, taking a step.");
        Builder.pause();
        state = State.Stop;
        ticks = 0;
    }

    private void progress() {
        if (state != State.Watch) return;
        lastPos = mc.player == null ? null : mc.player.position();
        bestStage = -1;
        ticks = 0;
    }

    private void finishStep() {
        if (key != null) key.setDown(false);
        key = null;
        attempts++;
        state = State.Watch;
        if (BaritoneUtils.IS_AVAILABLE) Builder.resume();
        progress();
    }

    /** Forwards if possible, and a different way each time that did not help. */
    private KeyMapping safeDirection() {
        KeyMapping[] keys = {mc.options.keyUp, mc.options.keyLeft, mc.options.keyRight, mc.options.keyDown};
        int[] angles = {0, -90, 90, 180};

        for (int i = 0; i < keys.length; i++) {
            int index = (i + attempts) % keys.length;
            Vec3 direction = Vec3.directionFromRotation(0, mc.player.getYRot() + angles[index]);
            double distance = Math.max(1, stepTicks.get() * 0.22);
            boolean safe = true;
            for (double d = 0.5; safe && d < distance + 0.5; d += 0.5) safe = canStand(mc.player.position().add(direction.scale(d)));
            if (safe) return keys[index];
        }
        return null;
    }

    /** Room for the player, and ground at most one block lower. */
    private boolean canStand(Vec3 position) {
        BlockPos feet = BlockPos.containing(position.x, position.y + 0.01, position.z);
        if (isSolid(feet) || isSolid(feet.above())) return false;
        for (int i = 0; i <= 2; i++) {
            if (mc.level.getFluidState(feet.below(i)).is(FluidTags.LAVA)) return false;
            if (i > 0 && isSolid(feet.below(i))) return true;
        }
        return false;
    }

    private boolean isSolid(BlockPos pos) {
        return !mc.level.getBlockState(pos).getCollisionShape(mc.level, pos).isEmpty();
    }

    private enum State {
        Watch, Stop, Step
    }

    /** Keeps the Baritone classes out of the way when it is not installed. */
    private static class Builder {
        private static IBuilderProcess process() {
            return BaritoneAPI.getProvider().getPrimaryBaritone().getBuilderProcess();
        }

        static boolean isRunning() {
            return process().isActive() && !process().isPaused();
        }

        static boolean isPathing() {
            return BaritoneAPI.getProvider().getPrimaryBaritone().getPathingBehavior().isPathing();
        }

        static void pause() {
            process().pause();
        }

        static void resume() {
            process().resume();
        }
    }
}
