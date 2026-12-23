package anticope.rejects.gui.hud;

import anticope.rejects.MeteorRejectsAddon;
import baritone.api.BaritoneAPI;
import baritone.api.selection.ISelection;
import meteordevelopment.meteorclient.pathing.BaritoneUtils;
import meteordevelopment.meteorclient.settings.*;
import meteordevelopment.meteorclient.systems.hud.Hud;
import meteordevelopment.meteorclient.systems.hud.HudElement;
import meteordevelopment.meteorclient.systems.hud.HudElementInfo;
import meteordevelopment.meteorclient.systems.hud.HudRenderer;
import meteordevelopment.meteorclient.utils.render.color.SettingColor;
import net.minecraft.core.BlockPos;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

import static meteordevelopment.meteorclient.MeteorClient.mc;

public class SelectionProgressHud extends HudElement {
    public static final HudElementInfo<SelectionProgressHud> INFO = new HudElementInfo<>(MeteorRejectsAddon.HUD_GROUP, "selection-progress", "Shows how much of your Baritone selection is cleared, and how long the rest will take.", SelectionProgressHud::new);

    private static final int BLOCKS_PER_TICK = 20_000;
    /** The speed is measured over the last two minutes, and needs a few seconds before it means anything. */
    private static final double MAX_SAMPLE_AGE = 120, MIN_SAMPLE_AGE = 15;

    private final SettingGroup sgGeneral = settings.getDefaultGroup();

    private final Setting<Boolean> bar = sgGeneral.add(new BoolSetting.Builder()
            .name("bar")
            .description("Shows a progress bar.")
            .defaultValue(true)
            .build()
    );

    private final Setting<Boolean> shadow = sgGeneral.add(new BoolSetting.Builder()
            .name("shadow")
            .description("Text shadow.")
            .defaultValue(true)
            .build()
    );

    private final Setting<SettingColor> textColor = sgGeneral.add(new ColorSetting.Builder()
            .name("text-color")
            .description("Color of the text.")
            .defaultValue(new SettingColor())
            .build()
    );

    private final Setting<SettingColor> barColor = sgGeneral.add(new ColorSetting.Builder()
            .name("bar-color")
            .description("Color of the progress bar.")
            .defaultValue(new SettingColor(0, 200, 0, 200))
            .visible(bar::get)
            .build()
    );

    private final Setting<SettingColor> backgroundColor = sgGeneral.add(new ColorSetting.Builder()
            .name("background-color")
            .description("Color behind the progress bar.")
            .defaultValue(new SettingColor(0, 0, 0, 100))
            .visible(bar::get)
            .build()
    );

    private final Deque<Sample> samples = new ArrayDeque<>();
    private List<Box> boxes = List.of();
    /** The result of the last full count, or -1 before the first one. */
    private long total, left = -1;
    private boolean tooFar;

    // The count in progress. Big selections take several ticks.
    private int box;
    private long index, countedTotal, countedLeft;

    public SelectionProgressHud() {
        super(INFO);
    }

    @Override
    public void tick(HudRenderer renderer) {
        if (mc.level == null || !BaritoneUtils.IS_AVAILABLE) {
            reset(List.of());
            return;
        }

        List<Box> current = Selections.get();
        if (!current.equals(boxes)) reset(current);
        if (!boxes.isEmpty()) count();
    }

    private void reset(List<Box> newBoxes) {
        boxes = newBoxes;
        samples.clear();
        left = -1;
        tooFar = false;
        restartCount();
    }

    private void restartCount() {
        box = 0;
        index = countedTotal = countedLeft = 0;
    }

    private void count() {
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int i = 0; i < BLOCKS_PER_TICK; i++) {
            Box current = boxes.get(box);
            current.get(index, pos);

            // Blocks in chunks that are not loaded look like air.
            if (!mc.level.getChunkSource().hasChunk(pos.getX() >> 4, pos.getZ() >> 4)) {
                tooFar = true;
                samples.clear();
                restartCount();
                return;
            }

            if (!inEarlierBox(pos)) {
                countedTotal++;
                if (!mc.level.getBlockState(pos).isAir()) countedLeft++;
            }

            if (++index < current.volume()) continue;
            index = 0;
            if (++box < boxes.size()) continue;

            finishCount();
            return;
        }
    }

    private boolean inEarlierBox(BlockPos pos) {
        for (int i = 0; i < box; i++) {
            if (boxes.get(i).contains(pos)) return true;
        }
        return false;
    }

    private void finishCount() {
        total = countedTotal;
        left = countedLeft;
        tooFar = false;
        restartCount();

        double now = System.nanoTime() / 1e9;
        if (samples.isEmpty() || now - samples.getLast().time >= 1) samples.addLast(new Sample(now, left));
        while (now - samples.getFirst().time > MAX_SAMPLE_AGE) samples.removeFirst();
    }

    private String eta() {
        if (left == 0) return "Done";
        if (samples.isEmpty()) return "ETA: measuring...";

        Sample first = samples.getFirst(), last = samples.getLast();
        double seconds = last.time - first.time;
        if (seconds < MIN_SAMPLE_AGE) return "ETA: measuring...";

        long cleared = first.left - last.left;
        if (cleared <= 0) return "ETA: not digging";
        return "ETA: " + format(Math.round(left * seconds / cleared));
    }

    private static String format(long seconds) {
        if (seconds >= 3600) return "%dh %02dm".formatted(seconds / 3600, seconds / 60 % 60);
        return "%dm %02ds".formatted(seconds / 60, seconds % 60);
    }

    @Override
    public void render(HudRenderer renderer) {
        double progress;
        String first, second;

        if (isInEditor() && (left < 0 || boxes.isEmpty())) {
            progress = 0.62;
            first = "Cleared: 62.0% (584 left)";
            second = "ETA: 12m 30s";
        } else if (boxes.isEmpty()) {
            return;
        } else if (tooFar) {
            progress = 0;
            first = "Selection too far away";
            second = "";
        } else if (left < 0) {
            return;
        } else {
            progress = total == 0 ? 1 : (double) (total - left) / total;
            // Rounded down, so it only says 100% when nothing is left.
            first = "Cleared: %.1f%% (%d left)".formatted(Math.floor(progress * 1000) / 10, left);
            second = eta();
        }

        double scale = Hud.get().getTextScale();
        double lineHeight = renderer.textHeight(shadow.get(), scale);
        double width = Math.max(renderer.textWidth(first, shadow.get(), scale), renderer.textWidth(second, shadow.get(), scale));
        double barHeight = bar.get() ? lineHeight / 2 : 0;
        setSize(width, lineHeight * 2 + barHeight);

        renderer.text(first, x, y, textColor.get(), shadow.get(), scale);
        renderer.text(second, x, y + lineHeight, textColor.get(), shadow.get(), scale);
        if (bar.get()) {
            double barY = y + lineHeight * 2;
            renderer.quad(x, barY, width, barHeight, backgroundColor.get());
            renderer.quad(x, barY, width * progress, barHeight, barColor.get());
        }
    }

    private record Sample(double time, long left) {}

    private record Box(int x, int y, int z, int sizeX, int sizeY, int sizeZ) {
        long volume() {
            return (long) sizeX * sizeY * sizeZ;
        }

        void get(long index, BlockPos.MutableBlockPos pos) {
            long layer = (long) sizeX * sizeZ, inLayer = index % layer;
            pos.set(x + (int) (inLayer % sizeX), y + (int) (index / layer), z + (int) (inLayer / sizeX));
        }

        boolean contains(BlockPos pos) {
            return pos.getX() >= x && pos.getX() < x + sizeX && pos.getY() >= y && pos.getY() < y + sizeY && pos.getZ() >= z && pos.getZ() < z + sizeZ;
        }
    }

    /** Keeps the Baritone classes out of the way when it is not installed. */
    private static class Selections {
        static List<Box> get() {
            List<Box> boxes = new ArrayList<>();
            for (ISelection selection : BaritoneAPI.getProvider().getPrimaryBaritone().getSelectionManager().getSelections()) {
                var min = selection.min();
                var size = selection.size();
                boxes.add(new Box(min.x, min.y, min.z, size.getX(), size.getY(), size.getZ()));
            }
            return boxes;
        }
    }
}
