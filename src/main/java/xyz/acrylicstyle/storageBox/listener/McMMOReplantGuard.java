package xyz.acrylicstyle.storageBox.listener;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockDropItemEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.acrylicstyle.storageBox.utils.StorageBox;
import xyz.acrylicstyle.storageBox.utils.StorageBoxItemInfo;
import xyz.acrylicstyle.storageBox.utils.StorageBoxUtils;

import java.util.*;

/**
 * Keeps mcMMO from eating Storage Boxes.
 * <p>
 * mcMMO's Green Thumb (replanting a crop harvested with a hoe) and Shroom Thumb take the seed/mushroom out of the
 * inventory <em>by material only</em> ({@code ItemUtils.removeItemIncludingOffHand}): the first stack whose type
 * matches loses one item. With {@code extensions.plant} a Storage Box of wheat seeds is itself a
 * {@code WHEAT_SEEDS} item (stack size 1), so mcMMO deleted the whole box, with everything in it.
 * <p>
 * This listener remembers the Storage Boxes of the affected materials right before mcMMO runs and, if one of them
 * disappeared, puts it back with one item taken out of it instead: the replant costs one seed from the box, as it
 * would from a plain stack. Every check looks the box up by its id first, so a box is never given back twice.
 * <p>
 * The Azisaba build of mcMMO takes the seed out of the box itself, by lowering {@code storagebox:amount} in the
 * box's persistent data. The box is then still there with a smaller amount, and this listener only redraws its
 * name and lore, which mcMMO does not know about.
 */
public final class McMMOReplantGuard implements Listener {
    /** crop block -> item mcMMO consumes to replant it (mirrors HerbalismManager#processGreenThumbPlants) */
    private static final Map<Material, Material> REPLANT_ITEMS = new EnumMap<>(Material.class);
    /** blocks Shroom Thumb converts; it consumes one brown and one red mushroom */
    private static final Set<Material> SHROOM_BLOCKS = EnumSet.noneOf(Material.class);
    private static final Set<Material> MUSHROOMS = EnumSet.of(Material.BROWN_MUSHROOM, Material.RED_MUSHROOM);

    static {
        // looked up by name: TORCHFLOWER (1.20) and others do not exist on every supported version
        putReplant("WHEAT", "WHEAT_SEEDS");
        putReplant("CARROTS", "CARROT");
        putReplant("POTATOES", "POTATO");
        putReplant("BEETROOTS", "BEETROOT_SEEDS");
        putReplant("NETHER_WART", "NETHER_WART");
        putReplant("COCOA", "COCOA_BEANS");
        putReplant("TORCHFLOWER", "TORCHFLOWER_SEEDS");
        putReplant("SWEET_BERRY_BUSH", "SWEET_BERRIES");
        for (String name : new String[]{"DIRT", "GRASS_BLOCK", "DIRT_PATH", "GRASS_PATH"}) {
            Material material = Material.getMaterial(name);
            if (material != null) SHROOM_BLOCKS.add(material);
        }
    }

    private static void putReplant(@NotNull String block, @NotNull String item) {
        Material blockMaterial = Material.getMaterial(block);
        Material itemMaterial = Material.getMaterial(item);
        if (blockMaterial != null && itemMaterial != null) REPLANT_ITEMS.put(blockMaterial, itemMaterial);
    }

    private final Plugin plugin;
    private final Map<UUID, Snapshot> pending = new HashMap<>();

    public McMMOReplantGuard(@NotNull Plugin plugin) {
        this.plugin = plugin;
    }

    // ---- Green Thumb: mcMMO replants in its BlockBreakEvent handler (MONITOR) ----

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onBlockBreakBefore(@NotNull BlockBreakEvent e) {
        Material replantItem = REPLANT_ITEMS.get(e.getBlock().getType());
        if (replantItem == null) return;
        // mcMMO only replants when a hoe (or an axe, for cocoa) is in the main hand
        String tool = e.getPlayer().getInventory().getItemInMainHand().getType().name();
        if (!tool.endsWith("_HOE") && !tool.endsWith("_AXE")) return;
        remember(e.getPlayer(), Collections.singleton(replantItem));
    }

    /**
     * mcMMO's handler has the same priority; it was registered first (we load after mcMMO), so it normally ran
     * already. The drop event and the next tick below cover the opposite order.
     */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onBlockBreakAfter(@NotNull BlockBreakEvent e) {
        restore(e.getPlayer());
    }

    /** Runs before {@link BlockDropCollector} collects the harvest, so the restored box receives it. */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onBlockDropItem(@NotNull BlockDropItemEvent e) {
        restore(e.getPlayer());
    }

    // ---- Shroom Thumb: mcMMO consumes mushrooms in its PlayerInteractEvent handler (HIGHEST) ----

    @EventHandler(priority = EventPriority.LOWEST)
    public void onInteractBefore(@NotNull PlayerInteractEvent e) {
        if (e.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        Block block = e.getClickedBlock();
        if (block == null || !SHROOM_BLOCKS.contains(block.getType())) return;
        remember(e.getPlayer(), MUSHROOMS);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onInteractAfter(@NotNull PlayerInteractEvent e) {
        restore(e.getPlayer());
    }

    @EventHandler
    public void onQuit(@NotNull PlayerQuitEvent e) {
        restore(e.getPlayer());
        pending.remove(e.getPlayer().getUniqueId());
    }

    // ---- implementation ----

    private void remember(@NotNull Player player, @NotNull Collection<Material> materials) {
        PlayerInventory inventory = player.getInventory();
        ItemStack[] storage = inventory.getStorageContents();
        Snapshot snapshot = null;
        for (int slot = 0; slot <= storage.length; slot++) {
            // mcMMO looks at the 36 storage slots, then at the off hand
            ItemStack item = slot < storage.length ? storage[slot] : inventory.getItemInOffHand();
            if (item == null || !materials.contains(item.getType())) continue;
            StorageBoxItemInfo info = StorageBoxItemInfo.read(item);
            if (info == null) continue;
            if (snapshot == null) snapshot = new Snapshot();
            snapshot.boxes.add(new Entry(slot == storage.length ? OFF_HAND : slot, item.clone(), info.getId(),
                    info.getType(), info.getAmount()));
        }
        UUID uuid = player.getUniqueId();
        if (snapshot == null) {
            pending.remove(uuid);
            return;
        }
        Snapshot remembered = snapshot;
        pending.put(uuid, remembered);
        // last check and cleanup in case neither the MONITOR handler nor a drop event ran after mcMMO
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (pending.get(uuid) != remembered) return;
            if (player.isOnline()) restore(player);
            pending.remove(uuid);
        });
    }

    private void restore(@Nullable Player player) {
        if (player == null) return;
        Snapshot snapshot = pending.get(player.getUniqueId());
        if (snapshot == null) return;
        PlayerInventory inventory = player.getInventory();
        for (Iterator<Entry> it = snapshot.boxes.iterator(); it.hasNext(); ) {
            Entry entry = it.next();
            int slot = findSlot(inventory, entry);
            if (slot != NOT_FOUND) {
                ItemStack current = inventory.getItem(slot);
                StorageBoxItemInfo info = current == null ? null : StorageBoxItemInfo.read(current);
                if (info == null || info.getAmount() == entry.amount) continue;
                // A patched mcMMO takes the seed out of the box's persistent data: redraw its name and lore
                it.remove();
                StorageBox box = StorageBox.getStorageBox(current);
                if (box != null) inventory.setItem(slot, box.getItemStack());
                continue;
            }
            it.remove(); // handled: never give the same box back twice

            StorageBox box = StorageBox.getStorageBox(entry.original);
            if (box == null) continue;
            if (box.getAmount() > 0) {
                box.decreaseAmount(); // the replanted seed comes out of the box
            } else if (entry.type != null) {
                // mcMMO accepted the empty box as a seed: charge it to another stack if there is one
                chargeElsewhere(inventory, entry.type);
            }
            ItemStack restored = box.getItemStack();
            ItemStack current = inventory.getItem(entry.slot);
            if (current == null || current.getType().isAir()) {
                inventory.setItem(entry.slot, restored);
            } else {
                for (ItemStack leftover : inventory.addItem(restored).values()) {
                    player.getWorld().dropItem(player.getLocation(), leftover);
                }
            }
        }
        if (snapshot.boxes.isEmpty()) pending.remove(player.getUniqueId());
    }

    /**
     * @return the inventory slot the box is in now (looked up by id, or at its old slot for legacy boxes without
     *         one), or {@link #NOT_FOUND} when it is gone
     */
    private static int findSlot(@NotNull PlayerInventory inventory, @NotNull Entry entry) {
        if (entry.id == null) {
            ItemStack current = inventory.getItem(entry.slot);
            boolean there = current != null && current.getAmount() >= entry.original.getAmount()
                    && StorageBoxItemInfo.read(current) != null;
            return there ? entry.slot : NOT_FOUND;
        }
        ItemStack[] contents = inventory.getContents();
        for (int i = 0; i < contents.length; i++) {
            ItemStack item = contents[i];
            if (item == null || item.getType() != entry.original.getType()) continue;
            StorageBoxItemInfo info = StorageBoxItemInfo.read(item);
            if (info != null && entry.id.equals(info.getId())) return i;
        }
        return NOT_FOUND;
    }

    private static void chargeElsewhere(@NotNull PlayerInventory inventory, @NotNull Material type) {
        if (StorageBoxUtils.takePlain(inventory, type, 1) > 0) return;
        ItemStack[] contents = inventory.getContents();
        for (int i = 0; i < contents.length; i++) {
            ItemStack item = contents[i];
            if (item == null || item.getType() != type || StorageBoxItemInfo.read(item) != null) continue;
            if (item.getAmount() > 1) {
                item.setAmount(item.getAmount() - 1);
                inventory.setItem(i, item);
            } else {
                inventory.setItem(i, null);
            }
            return;
        }
    }

    /** the off hand's index in {@link PlayerInventory#getContents()} and {@link PlayerInventory#setItem(int, ItemStack)} */
    private static final int OFF_HAND = 40;
    private static final int NOT_FOUND = -1;

    private static final class Snapshot {
        final List<Entry> boxes = new ArrayList<>(2);
    }

    private static final class Entry {
        final int slot;
        final ItemStack original;
        final @Nullable UUID id;
        final @Nullable Material type;
        final long amount;

        Entry(int slot, @NotNull ItemStack original, @Nullable UUID id, @Nullable Material type, long amount) {
            this.slot = slot;
            this.original = original;
            this.id = id;
            this.type = type;
            this.amount = amount;
        }
    }
}
