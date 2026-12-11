package xyz.acrylicstyle.storageBox.listener;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockDropItemEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.metadata.MetadataValue;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.NotNull;
import xyz.acrylicstyle.storageBox.utils.StorageBox;
import xyz.acrylicstyle.storageBox.utils.StorageBoxUtils;

import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Puts block drops straight into the breaking player's Storage Boxes, with mcMMO's bonus drops when mcMMO runs.
 * <p>
 * This works without mcMMO: it used to be registered only when mcMMO was enabled at startup, so drops stopped going
 * into boxes whenever mcMMO was missing or had failed to start.
 * <p>
 * Current mcMMO (2.2+) adds the bonus to the drop stacks itself in its LOWEST handler and removes the metadata there,
 * so by the time this NORMAL handler runs the amounts are final and no metadata is left. Old mcMMO handled the
 * metadata later; for it the bonus is added here and the metadata removed, so it does not drop the bonus as well.
 * <p>
 * Like before 1.8.1, cancelled events are handled too.
 */
public class BlockDropCollector implements Listener {
    private static final String MCMMO = "mcMMO";
    private static final String BONUS_DROPS_KEY = "mcMMO: Double Drops";

    @EventHandler
    public void onBlockDropItem(@NotNull BlockDropItemEvent e) {
        Player player = e.getPlayer();
        List<Item> items = e.getItems();
        if (items.isEmpty()) return;

        Block block = e.getBlock();
        Plugin mcmmo = Bukkit.getPluginManager().getPlugin(MCMMO);
        boolean mcmmoEnabled = mcmmo != null && mcmmo.isEnabled();
        List<MetadataValue> bonusMeta = mcmmoEnabled ? block.getMetadata(BONUS_DROPS_KEY) : Collections.<MetadataValue>emptyList();
        int bonusCount = bonusMeta.isEmpty() ? 0 : Math.max(0, bonusMeta.get(0).asInt());
        boolean onlyRewardBlocks = false;
        if (bonusCount > 0) {
            // same rules as mcMMO: no bonus for container contents; with mixed drops only blocks get one
            Set<Material> uniqueMaterials = new HashSet<>();
            int blockCount = 0;
            for (Item item : items) {
                Material m = item.getItemStack().getType();
                uniqueMaterials.add(m);
                if (m.isBlock()) blockCount++;
            }
            if (blockCount > 1) bonusCount = 0;
            onlyRewardBlocks = uniqueMaterials.size() > 1;
        }

        PlayerInventory inventory = player.getInventory();
        boolean collected = false;
        for (Iterator<Item> it = items.iterator(); it.hasNext(); ) {
            Item item = it.next();
            ItemStack stack = item.getItemStack();
            if (stack.getAmount() <= 0) continue;
            Map.Entry<Integer, StorageBox> storageBox = StorageBoxUtils.getStorageBoxForType(inventory, stack);
            if (storageBox == null) continue; // leave it to drop normally

            long amount = stack.getAmount();
            if (bonusCount > 0 && (!onlyRewardBlocks || stack.getType().isBlock())
                    && McMMODoubleDrops.isEnabled(stack.getType())) {
                amount += bonusCount;
            }

            StorageBox box = storageBox.getValue();
            box.setAmount(box.getAmount() + amount);
            inventory.setItem(storageBox.getKey(), box.getItemStack());
            it.remove(); // removed from the event: it is not spawned
            item.remove();
            collected = true;
        }

        if (collected && !bonusMeta.isEmpty()) block.removeMetadata(BONUS_DROPS_KEY, mcmmo);
    }
}
