/*
 * Ported from Wurst (https://github.com/Wurst-Imperium/Wurst7).
 * Copyright (c) 2014-2026 Wurst-Imperium and contributors.
 *
 * This source code is subject to the terms of the GNU General Public License, version 3.
 */
package anticope.rejects.modules;

import anticope.rejects.MeteorRejectsAddon;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import meteordevelopment.meteorclient.events.render.Render3DEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.renderer.ShapeMode;
import meteordevelopment.meteorclient.settings.*;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.utils.player.FindItemResult;
import meteordevelopment.meteorclient.utils.player.InvUtils;
import meteordevelopment.meteorclient.utils.player.Rotations;
import meteordevelopment.meteorclient.utils.render.color.SettingColor;
import meteordevelopment.meteorclient.utils.world.BlockUtils;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.client.gui.screens.inventory.MerchantScreen;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.protocol.game.ServerboundSelectTradePacket;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.EnchantmentTags;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.MerchantMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.trading.MerchantOffer;
import net.minecraft.world.item.trading.MerchantOffers;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

public class AutoLibrarian extends Module {
    private static final int CLICK_DELAY = 10;
    private static final int OFFERS_TIMEOUT = 40;
    private static final int WARN_TICKS = 100;
    private static final int LOSE_JOB_TIMEOUT = 300;
    private static final int GET_JOB_WARN_TICKS = 600;

    private final SettingGroup sgGeneral = settings.getDefaultGroup();
    private final SettingGroup sgRender = settings.createGroup("Render");

    private final Setting<List<String>> wantedBooks = sgGeneral.add(new StringListSetting.Builder()
        .name("wanted-books")
        .description("Books to look for, as: name, minimum level, highest price. For example \"mending\", \"efficiency 5\" or \"mending 1 20\". Without a level, it has to be the highest one.")
        .defaultValue("depth_strider", "efficiency", "feather_falling", "fortune", "looting", "mending", "protection", "respiration", "sharpness", "silk_touch", "unbreaking")
        .build()
    );

    private final Setting<Boolean> lockInTrade = sgGeneral.add(new BoolSetting.Builder()
        .name("lock-in-trade")
        .description("Buys something once the villager sells a wanted book, so its trades never change again. Carry 24 paper and 9 emeralds, or 1 book and 64 emeralds.")
        .defaultValue(false)
        .build()
    );

    private final Setting<UpdateBooks> updateBooks = sgGeneral.add(new EnumSetting.Builder<UpdateBooks>()
        .name("update-books")
        .description("What to do with a wanted book once found. Remove: take it off the list. Price: only accept it for less next time.")
        .defaultValue(UpdateBooks.Remove)
        .build()
    );

    private final Setting<Double> villagerRange = sgGeneral.add(new DoubleSetting.Builder()
        .name("villager-range")
        .description("How far away the villager can be.")
        .defaultValue(3)
        .range(1, 6)
        .sliderRange(1, 6)
        .build()
    );

    private final Setting<Double> lecternRange = sgGeneral.add(new DoubleSetting.Builder()
        .name("lectern-range")
        .description("How far away the lectern can be.")
        .defaultValue(4.5)
        .range(1, 6)
        .sliderRange(1, 6)
        .build()
    );

    private final Setting<Boolean> rotate = sgGeneral.add(new BoolSetting.Builder()
        .name("rotate")
        .description("Faces the villager and the lectern when using them.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Integer> minDurability = sgGeneral.add(new IntSetting.Builder()
        .name("min-durability")
        .description("Does not use a tool with this many uses left or fewer.")
        .defaultValue(1)
        .range(0, 100)
        .sliderRange(0, 100)
        .build()
    );

    private final Setting<Boolean> render = sgRender.add(new BoolSetting.Builder()
        .name("render")
        .description("Highlights the villager and its lectern.")
        .defaultValue(true)
        .build()
    );

    private final Setting<SettingColor> sideColor = sgRender.add(new ColorSetting.Builder()
        .name("side-color")
        .defaultValue(new SettingColor(0, 255, 0, 30))
        .visible(render::get)
        .build()
    );

    private final Setting<SettingColor> lineColor = sgRender.add(new ColorSetting.Builder()
        .name("line-color")
        .defaultValue(new SettingColor(0, 255, 0, 190))
        .visible(render::get)
        .build()
    );

    private final Set<Integer> experienced = new HashSet<>();
    private State state = State.Find;
    private Villager villager;
    private BlockPos lectern;
    /** Ticks spent in the current state, and ticks left until the next click. */
    private int ticks, clickDelay;
    private boolean warned;

    public AutoLibrarian() {
        super(MeteorRejectsAddon.CATEGORY, "auto-librarian", "Replaces a librarian's lectern until the villager sells a book you want.");
    }

    @Override
    public void onActivate() {
        experienced.clear();
        villager = null;
        lectern = null;
        clickDelay = 0;
        setState(State.Find);

        if (mc.level != null && readWantedBooks(true).isEmpty()) {
            error("There are no usable books in wanted-books.");
            toggle();
        }
    }

    @Override
    public void onDeactivate() {
        villager = null;
        lectern = null;
    }

    @EventHandler
    private void onTick(TickEvent.Pre event) {
        if (mc.player == null || mc.level == null) return;

        if (clickDelay > 0) clickDelay--;
        ticks++;

        if (state == State.Find) {
            find();
            return;
        }

        if (villager.isRemoved() || !villager.isAlive()) {
            stop("Lost the villager.");
            return;
        }

        switch (state) {
            case Open -> openTrades();
            case Break -> breakLectern();
            case LoseJob -> waitUntilJobless();
            case Place -> placeLectern();
            case GetJob -> waitUntilLibrarian();
            default -> {}
        }
    }

    private void find() {
        double best = Double.MAX_VALUE;
        for (Entity entity : mc.level.entitiesForRendering()) {
            if (!(entity instanceof Villager v) || !v.isAlive() || v.isBaby() || experienced.contains(v.getId())) continue;
            if (!isLibrarian(v) || v.getVillagerData().level() != 1) continue;

            double distance = distanceTo(v);
            if (distance > villagerRange.get() || distance >= best) continue;
            best = distance;
            villager = v;
        }

        if (best == Double.MAX_VALUE) {
            stop(experienced.isEmpty() ? "Could not find a new librarian in range."
                : "Could not find another librarian in range that has never traded.");
            return;
        }

        lectern = findLectern();
        if (lectern == null) {
            stop("Could not find the librarian's lectern in range.");
            return;
        }

        setState(State.Open);
    }

    private BlockPos findLectern() {
        Vec3 eyes = mc.player.getEyePosition();
        double range = lecternRange.get();
        int radius = Mth.ceil(range);
        BlockPos center = BlockPos.containing(eyes), closest = null;

        for (BlockPos pos : BlockPos.betweenClosed(center.offset(-radius, -radius, -radius), center.offset(radius, radius, radius))) {
            if (!mc.level.getBlockState(pos).is(Blocks.LECTERN) || eyes.distanceTo(Vec3.atCenterOf(pos)) > range) continue;
            if (closest == null || villager.distanceToSqr(Vec3.atCenterOf(pos)) < villager.distanceToSqr(Vec3.atCenterOf(closest)))
                closest = pos.immutable();
        }
        return closest;
    }

    private void openTrades() {
        if (mc.gui.screen() instanceof MerchantScreen screen) {
            readTrades(screen.getMenu());
            return;
        }
        if (mc.gui.screen() != null || clickDelay > 0) return;

        if (distanceTo(villager) > villagerRange.get()) {
            stop("The villager is out of range. Trap it so it can't wander off.");
            return;
        }
        if (villager.isSleeping()) {
            warnOnce("The villager is asleep. Waiting for it to wake up.");
            return;
        }

        ticks = 0;
        clickDelay = CLICK_DELAY;
        Vec3 center = villager.getBoundingBox().getCenter();
        Villager target = villager;
        aimAnd(center, () -> {
            // The rotation can finish after the module was turned off.
            if (villager == target) mc.gameMode.interact(mc.player, target, new EntityHitResult(target, center), InteractionHand.MAIN_HAND);
        });
    }

    private void readTrades(MerchantMenu menu) {
        // The trades arrive after the screen opens.
        MerchantOffers offers = menu.getOffers();
        if (offers.isEmpty()) {
            if (ticks > OFFERS_TIMEOUT) closeTrades();
            return;
        }

        // Only visible once the trades are open.
        if (menu.getTraderXp() > 0) {
            warning("This villager has already traded, so its trades can't change. Looking for another one.");
            experienced.add(villager.getId());
            closeTrades();
            setState(State.Find);
            return;
        }

        Offer offer = findBook(offers);
        if (offer == null) {
            info("No enchanted book.");
            closeTrades();
            setState(State.Break);
            return;
        }

        info("%s for %d emerald%s.", Enchantment.getFullname(offer.enchantment, offer.level).getString(), offer.price, offer.price == 1 ? "" : "s");
        WantedBook wanted = readWantedBooks(false).stream().filter(book -> book.matches(offer)).findFirst().orElse(null);
        if (wanted == null) {
            closeTrades();
            setState(State.Break);
            return;
        }

        if (lockInTrade.get() && !buyAnything(menu, offers.size()))
            warning("Could not lock in the trade, because you can't afford any of them. Buy something yourself, and don't break the lectern until then.");
        closeTrades();

        updateWantedBooks(wanted, offer);
        info("Found a book you want!");
        toggle();
    }

    private Offer findBook(MerchantOffers offers) {
        for (MerchantOffer offer : offers) {
            ItemStack result = offer.getResult();
            if (!result.is(Items.ENCHANTED_BOOK)) continue;

            for (Object2IntMap.Entry<Holder<Enchantment>> entry : EnchantmentHelper.getEnchantmentsForCrafting(result).entrySet())
                return new Offer(entry.getKey(), entry.getIntValue(), offer.getCostA().getCount());
        }
        return null;
    }

    private boolean buyAnything(MerchantMenu menu, int trades) {
        for (int i = 0; i < trades; i++) {
            // The same steps as clicking on a trade in the list.
            menu.setSelectionHint(i);
            menu.tryMoveItems(i);
            mc.getConnection().send(new ServerboundSelectTradePacket(i));
            if (!menu.getSlot(2).hasItem()) continue;

            mc.gameMode.handleContainerInput(menu.containerId, 2, 0, ContainerInput.PICKUP, mc.player);
            return true;
        }
        return false;
    }

    private void closeTrades() {
        mc.player.closeContainer();
        clickDelay = CLICK_DELAY;
    }

    private void breakLectern() {
        BlockState block = mc.level.getBlockState(lectern);
        if (!block.is(Blocks.LECTERN)) {
            setState(State.LoseJob);
            return;
        }
        if (mc.gui.screen() != null) return;
        if (!lecternInRange()) return;

        int tool = findTool(block);
        if (tool != -1) InvUtils.swap(tool, false);
        else if (isWornOut(mc.player.getMainHandItem())) {
            stop("The tool in your hand is about to break.");
            return;
        }
        BlockPos pos = lectern;
        aimAnd(Vec3.atCenterOf(pos), () -> {
            if (pos.equals(lectern)) BlockUtils.breakBlock(pos, true);
        });
    }

    /** A new lectern placed too early would let the villager keep its old trades. */
    private void waitUntilJobless() {
        if (mc.level.getBlockState(lectern).is(Blocks.LECTERN)) setState(State.Break); // The server put it back
        else if (!isLibrarian(villager)) setState(State.Place);
        else if (ticks > LOSE_JOB_TIMEOUT) stop("The villager is still a librarian. It may be using another lectern nearby.");
    }

    private void placeLectern() {
        BlockState block = mc.level.getBlockState(lectern);
        if (block.is(Blocks.LECTERN)) {
            setState(State.GetJob);
            return;
        }
        if (mc.gui.screen() != null || clickDelay > 0 || !lecternInRange()) return;
        if (!block.canBeReplaced()) {
            stop("Something else is in the lectern's place.");
            return;
        }

        FindItemResult item = InvUtils.findInHotbar(Items.LECTERN);
        if (!item.found()) {
            FindItemResult stored = InvUtils.find(Items.LECTERN);
            if (stored.found()) {
                InvUtils.move().from(stored.slot()).toHotbar(freeHotbarSlot());
                clickDelay = 2;
            } else if (ticks > WARN_TICKS) warnOnce("You have no lectern. Pick up the old one or get another.");
            return;
        }

        clickDelay = CLICK_DELAY;
        if (!BlockUtils.place(lectern, item, rotate.get(), 50, true) && ticks > WARN_TICKS)
            warnOnce("Can't place the lectern. Something may be standing in its place.");
    }

    private void waitUntilLibrarian() {
        if (!mc.level.getBlockState(lectern).is(Blocks.LECTERN)) setState(State.Place); // The server did not accept it
        else if (isLibrarian(villager)) setState(State.Open);
        else if (!villager.getVillagerData().profession().is(VillagerProfession.NONE)) stop("The villager took a different job. Remove other job blocks nearby.");
        else if (ticks > GET_JOB_WARN_TICKS) warnOnce("The villager still has no job. It needs to be able to reach the lectern, and it won't take a job at night.");
    }

    private boolean lecternInRange() {
        if (mc.player.getEyePosition().distanceTo(Vec3.atCenterOf(lectern)) <= lecternRange.get()) return true;
        warnOnce("The lectern is out of range. Move closer.");
        return false;
    }

    private int findTool(BlockState block) {
        int best = -1;
        float bestSpeed = 1;
        for (int i = 0; i < 9; i++) {
            ItemStack stack = mc.player.getInventory().getItem(i);
            float speed = stack.getDestroySpeed(block);
            if (speed <= bestSpeed || isWornOut(stack)) continue;
            bestSpeed = speed;
            best = i;
        }
        return best;
    }

    private boolean isWornOut(ItemStack stack) {
        return stack.isDamageableItem() && stack.getMaxDamage() - stack.getDamageValue() <= minDurability.get();
    }

    /** An empty slot if there is one, and never the one with the axe. */
    private int freeHotbarSlot() {
        for (int i = 0; i < 9; i++) {
            if (mc.player.getInventory().getItem(i).isEmpty()) return i;
        }
        return findTool(Blocks.LECTERN.defaultBlockState()) == 8 ? 7 : 8;
    }

    private void aimAnd(Vec3 target, Runnable action) {
        if (rotate.get()) Rotations.rotate(Rotations.getYaw(target), Rotations.getPitch(target), 50, action);
        else action.run();
    }

    private double distanceTo(Villager v) {
        return Math.sqrt(v.getBoundingBox().distanceToSqr(mc.player.getEyePosition()));
    }

    private static boolean isLibrarian(Villager v) {
        return v.getVillagerData().profession().is(VillagerProfession.LIBRARIAN);
    }

    private void setState(State next) {
        state = next;
        ticks = 0;
        warned = false;
    }

    private void warnOnce(String message) {
        if (warned) return;
        warned = true;
        warning(message);
    }

    private void stop(String reason) {
        error(reason);
        toggle();
    }

    private List<WantedBook> readWantedBooks(boolean warn) {
        Registry<Enchantment> registry = mc.level.registryAccess().lookupOrThrow(Registries.ENCHANTMENT);
        List<WantedBook> books = new ArrayList<>();
        for (String text : wantedBooks.get()) {
            if (text.isBlank()) continue;
            Optional<WantedBook> book = WantedBook.parse(text, registry);
            if (book.isPresent()) books.add(book.get());
            else if (warn) warning("Ignoring \"%s\": not a book that villagers sell, or a wrong level or price.", text);
        }
        return books;
    }

    private void updateWantedBooks(WantedBook found, Offer offer) {
        if (updateBooks.get() == UpdateBooks.Off) return;

        List<String> books = new ArrayList<>(wantedBooks.get());
        int index = books.indexOf(found.text);
        if (updateBooks.get() == UpdateBooks.Remove || offer.price <= 1) books.remove(index);
        else books.set(index, "%s %d %d".formatted(found.id.toShortString(), found.level, offer.price - 1));
        wantedBooks.set(books);
    }

    @EventHandler
    private void onRender(Render3DEvent event) {
        if (!render.get()) return;
        if (villager != null) event.renderer.box(villager.getBoundingBox(), sideColor.get(), lineColor.get(), ShapeMode.Both, 0);
        if (lectern != null) event.renderer.box(lectern, sideColor.get(), lineColor.get(), ShapeMode.Both, 0);
    }

    private enum State {
        Find, Open, Break, LoseJob, Place, GetJob
    }

    public enum UpdateBooks {
        Off, Remove, Price
    }

    private record Offer(Holder<Enchantment> enchantment, int level, int price) {}

    private record WantedBook(String text, Identifier id, int level, int maxPrice) {
        /** Also reads Wurst's own format, such as "minecraft:mending;1;20". */
        static Optional<WantedBook> parse(String text, Registry<Enchantment> registry) {
            String[] parts = text.trim().toLowerCase().split("[;,\\s]+");
            Identifier id = Identifier.tryParse(parts[0]);
            if (id == null || parts.length > 3) return Optional.empty();

            Holder<Enchantment> enchantment = registry.get(id).orElse(null);
            if (enchantment == null || !enchantment.is(EnchantmentTags.TRADEABLE)) return Optional.empty();

            try {
                int highest = enchantment.value().getMaxLevel();
                int level = parts.length > 1 ? Integer.parseInt(parts[1]) : highest;
                int price = parts.length > 2 ? Integer.parseInt(parts[2]) : 64;
                if (level < 1 || level > highest || price < 1) return Optional.empty();
                return Optional.of(new WantedBook(text, id, level, price));
            } catch (NumberFormatException e) {
                return Optional.empty();
            }
        }

        boolean matches(Offer offer) {
            return offer.enchantment.is(id) && offer.level >= level && offer.price <= maxPrice;
        }
    }
}
