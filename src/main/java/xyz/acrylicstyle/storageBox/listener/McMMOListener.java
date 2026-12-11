package xyz.acrylicstyle.storageBox.listener;

import com.gmail.nossr50.config.GeneralConfig;
import com.gmail.nossr50.datatypes.skills.PrimarySkillType;
import com.gmail.nossr50.mcMMO;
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

import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Puts block drops straight into the breaking player's Storage Boxes, with mcMMO's bonus drops.
 * <p>
 * Current mcMMO (2.2+, the versions for 1.21.x) adds the bonus to the drop stacks itself in its LOWEST
 * {@link BlockDropItemEvent} handler and removes the metadata there, so by the time this NORMAL handler runs the
 * amounts are final and no metadata is left. Old mcMMO (1.15.2 era) handled the metadata later; for it the bonus is
 * added here and the metadata removed, so mcMMO does not drop the bonus items on the ground as well.
 */
public class McMMOListener implements Listener {
    private static final String BONUS_DROPS_KEY = "mcMMO: Double Drops";

    @EventHandler(ignoreCancelled = true)
    public void onBlockDropItemMcMMO(@NotNull BlockDropItemEvent e) {
        Player player = e.getPlayer();
        List<Item> items = e.getItems();
        if (items.isEmpty()) return;

        Block block = e.getBlock();
        List<MetadataValue> bonusMeta = block.getMetadata(BONUS_DROPS_KEY);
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
            if (bonusCount > 0 && isBonusEligible(stack.getType(), onlyRewardBlocks)) amount += bonusCount;

            StorageBox box = storageBox.getValue();
            box.setAmount(box.getAmount() + amount);
            inventory.setItem(storageBox.getKey(), box.getItemStack());
            it.remove(); // removed from the event: it is not spawned
            item.remove();
            collected = true;
        }

        if (collected && !bonusMeta.isEmpty()) {
            Plugin mcmmo = mcMMO.p;
            if (mcmmo != null) block.removeMetadata(BONUS_DROPS_KEY, mcmmo);
        }
    }

    private static boolean isBonusEligible(@NotNull Material type, boolean onlyRewardBlocks) {
        if (onlyRewardBlocks && !type.isBlock()) return false;
        GeneralConfig config = mcMMO.p.getGeneralConfig();
        return config.getDoubleDropsEnabled(PrimarySkillType.MINING, type)
                || config.getDoubleDropsEnabled(PrimarySkillType.HERBALISM, type)
                || config.getDoubleDropsEnabled(PrimarySkillType.WOODCUTTING, type);
    }
}
