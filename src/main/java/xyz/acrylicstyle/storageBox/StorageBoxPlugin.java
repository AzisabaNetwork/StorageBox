package xyz.acrylicstyle.storageBox;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.protocol.component.ComponentTypes;
import com.github.retrooper.packetevents.protocol.nbt.NBTCompound;
import com.github.retrooper.packetevents.protocol.nbt.codec.NBTCodec;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.github.retrooper.packetevents.event.PacketListenerCommon;
import io.github.retrooper.packetevents.util.SpigotConversionUtil;
import net.md_5.bungee.api.ChatMessageType;
import net.md_5.bungee.api.chat.TextComponent;
import net.milkbowl.vault.economy.Economy;
import org.bukkit.*;
import org.bukkit.block.BlockState;
import org.bukkit.block.Container;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockDispenseEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.inventory.CraftItemEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.inventory.PrepareItemCraftEvent;
import org.bukkit.event.player.PlayerItemConsumeEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.ShapedRecipe;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.Contract;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.acrylicstyle.storageBox.gui.ShopScreen;
import xyz.acrylicstyle.storageBox.listener.BlockDropCollector;
import xyz.acrylicstyle.storageBox.listener.McMMOReplantGuard;
import xyz.acrylicstyle.storageBox.listener.MyPetListener;
import xyz.acrylicstyle.storageBox.network.PacketListener;
import xyz.acrylicstyle.storageBox.utils.StorageBox;
import xyz.acrylicstyle.storageBox.utils.StorageBoxUtils;

import java.io.InputStreamReader;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

public class StorageBoxPlugin extends JavaPlugin implements Listener {
    private static final Gson GSON = new Gson();
    public static JsonObject materialTranslations;
    public static Logger LOGGER;
    public static List<UUID> bypassingPlayers = new ArrayList<>();
    public static Integer customModelData = null;
    public final Map<ItemStack, Long> buyPrices = new ConcurrentHashMap<>();
    public final Map<ItemStack, Long> sellPrices = new ConcurrentHashMap<>();

    /**
     * This plugin's listener. packetevents itself is the server's packetevents plugin (depend in plugin.yml), which
     * loads, initializes and terminates its API on its own: building or terminating it here would replace it for
     * every plugin, and on a hot reload the new instance does not know the online players (init() then fails).
     */
    private @Nullable PacketListenerCommon packetListener;

    @Override
    public void onEnable() {
        LOGGER = getLogger();
        saveDefaultConfig();
        customModelData = (Integer) getConfig().get("custom-model-data");
        loadPrices("buyPrices", buyPrices);
        loadPrices("sellPrices", sellPrices);

        Objects.requireNonNull(Bukkit.getPluginCommand("storagebox")).setTabCompleter(new StorageBoxTabCompleter());
        Objects.requireNonNull(Bukkit.getPluginCommand("storagebox")).setExecutor(new RootCommand());

        Bukkit.getPluginManager().registerEvents(this, this);
        Bukkit.getPluginManager().registerEvents(new ShopScreen.EventListener(), this);
        if (getConfig().getBoolean("legacy-upgrade.auto", true)) {
            Bukkit.getPluginManager().registerEvents(new xyz.acrylicstyle.storageBox.listener.LegacyUpgradeListener(this), this);
        }

        if (!getConfig().getBoolean("disable-crafting", false)) {
            try {
                ShapedRecipe recipe = new ShapedRecipe(new NamespacedKey(this, "storage_box"), StorageBox.getNewStorageBox().getItemStack());
                recipe.shape("DDD", "DCD", "DDD");
                recipe.setIngredient('D', Material.DIAMOND);
                recipe.setIngredient('C', Material.CHEST);
                Bukkit.addRecipe(recipe);
            } catch (RuntimeException ex) {
                // ignore any "dupe recipe" error or something like that
            }
        }

        packetListener = PacketEvents.getAPI().getEventManager().registerListener(new PacketListener());

        // delay init
        Bukkit.getScheduler().runTask(this, () -> {
            if (Bukkit.getPluginManager().isPluginEnabled("MyPet")) {
                Bukkit.getPluginManager().registerEvents(new MyPetListener(), this);
            } else {
                getLogger().info("MyPet is not enabled, skipping event registration");
            }
            // with or without mcMMO; it adds mcMMO's bonus drops while mcMMO is enabled
            Bukkit.getPluginManager().registerEvents(new BlockDropCollector(), this);
            if (Bukkit.getPluginManager().isPluginEnabled("mcMMO")) {
                // registered after mcMMO's own listeners, so its MONITOR handler runs after mcMMO's replant
                Bukkit.getPluginManager().registerEvents(new McMMOReplantGuard(this), this);
            } else {
                getLogger().info("mcMMO is not enabled, skipping replant guard registration");
            }
        });
    }

    /**
     * Material names that were renamed between Minecraft versions.
     * Each entry is a pair of names that refer to the same item; lookups work in both directions,
     * so a config written for either version loads on the other.
     */
    private static final String[][] MATERIAL_ALIASES = {
            {"GRASS", "SHORT_GRASS"},       // renamed in 1.20.3
            {"SCUTE", "TURTLE_SCUTE"},      // renamed in 1.20.5
            {"GRASS_PATH", "DIRT_PATH"},    // renamed in 1.17
    };

    /**
     * Resolves a material name, falling back to its renamed counterpart if the name
     * does not exist on the running server version.
     *
     * @throws IllegalArgumentException if neither the name nor any alias exists
     */
    private static @NotNull Material resolveMaterial(@NotNull String name) {
        String upper = name.toUpperCase(Locale.ROOT);
        try {
            return Material.valueOf(upper);
        } catch (IllegalArgumentException e) {
            for (String[] pair : MATERIAL_ALIASES) {
                String alias = null;
                if (pair[0].equals(upper)) alias = pair[1];
                else if (pair[1].equals(upper)) alias = pair[0];
                if (alias == null) continue;
                try {
                    Material material = Material.valueOf(alias);
                    LOGGER.info("Material " + upper + " does not exist on this server version, using " + alias + " instead");
                    return material;
                } catch (IllegalArgumentException ignored) {
                }
            }
            throw e;
        }
    }

    private void loadPrices(@NotNull String path, @NotNull Map<ItemStack, Long> map) {
        map.clear();
        ConfigurationSection section = getConfig().getConfigurationSection(path);
        if (section == null) return;
        for (String key : section.getKeys(false)) {
            try {
                int bracketLocation = key.indexOf('{');
                if (bracketLocation == -1) {
                    map.put(new ItemStack(resolveMaterial(key)), section.getLong(key));
                } else {
                    String material = key.substring(0, bracketLocation);
                    String snbt = key.substring(bracketLocation);
                    JsonElement jsonElement = new JsonParser().parse(snbt);
                    NBTCompound tag = (NBTCompound) NBTCodec.jsonToNBT(jsonElement);
                    ItemStack stack = new ItemStack(resolveMaterial(material));
                    com.github.retrooper.packetevents.protocol.item.ItemStack peItem = SpigotConversionUtil.fromBukkitItemStack(stack);
                    if (peItem != null) {
                        peItem.setNBT(tag);
                        try {
                            peItem.setComponent(ComponentTypes.CUSTOM_DATA, tag.copy());
                        } catch (Throwable ignored) {}
                        ItemStack converted = SpigotConversionUtil.toBukkitItemStack(peItem);
                        if (converted != null) {
                            map.put(converted, section.getLong(key));
                        }
                    }
                }
            } catch (Exception e) {
                getLogger().info("Failed to load " + path + "." + key);
                e.printStackTrace();
            }
        }
    }

    public long findBuyPrice(@NotNull ItemStack itemStack) {
        return buyPrices.entrySet()
                .stream()
                .filter(e -> e.getKey().isSimilar(itemStack))
                .findFirst()
                .map(Map.Entry::getValue)
                .orElse(0L);
    }

    public long getStorageBoxCreationPrice() {
        long diamondPrice = findBuyPrice(new ItemStack(Material.DIAMOND));
        long chestPrice = findBuyPrice(new ItemStack(Material.CHEST));
        if (chestPrice > 0) {
            return diamondPrice <= 0 ? 0 : diamondPrice * 8 + chestPrice;
        }

        long plankPrice = Arrays.stream(Material.values())
                .filter(material -> material.name().endsWith("_PLANKS"))
                .mapToLong(material -> findBuyPrice(new ItemStack(material)))
                .filter(price -> price > 0)
                .min()
                .orElse(0L);
        if (diamondPrice <= 0 || plankPrice <= 0) {
            return 0;
        }
        return diamondPrice * 8 + plankPrice * 8;
    }

    @Override
    public void onDisable() {
        if (packetListener != null) {
            PacketEvents.getAPI().getEventManager().unregisterListener(packetListener);
            packetListener = null;
        }
    }

    @Override
    public void reloadConfig() {
        super.reloadConfig();
        customModelData = (Integer) getConfig().get("custom-model-data");
        loadPrices("buyPrices", buyPrices);
        loadPrices("sellPrices", sellPrices);
    }

    public void run(Runnable runnable) { Bukkit.getScheduler().runTask(this, runnable); }

    public void runAsync(Runnable runnable) { Bukkit.getScheduler().runTaskAsynchronously(this, runnable); }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent e) {
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (e.getPlayer().isOnline()) {
                Inventory inventory = e.getPlayer().getInventory();
                for (int i = 0; i < inventory.getSize(); i++) {
                    ItemStack item = inventory.getItem(i);
                    if (item == null) continue;
                    if (StorageBox.getStorageBox(item) != null) {
                        StorageBox storageBox = StorageBox.getStorageBox(item);
                        if (storageBox != null) {
                            inventory.setItem(i, storageBox.getItemStack());
                        }
                    }
                }
            }
        }, 20 * 5);
    }

    private boolean processing = false;
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onBlockPlace(BlockPlaceEvent e) {
        if (processing) return;
        boolean mainHand = e.getHand() == EquipmentSlot.HAND;
        ItemStack handItem = mainHand ? e.getPlayer().getInventory().getItemInMainHand() : e.getPlayer().getInventory().getItemInOffHand();
        StorageBox storageBox = StorageBox.getStorageBox(handItem);
        if (storageBox == null) {
            return;
        }
        boolean autoBuy = false;
        long price = 0;
        if (storageBox.isEmpty()) {
            if (!storageBox.isAutoBuy()) {
                e.getPlayer().sendMessage(ChatColor.RED + "Storage Boxが空です。");
                e.setCancelled(true);
                return;
            }
            price = findBuyPrice(Objects.requireNonNull(storageBox.getComponentItemStack()));
            if (price <= 0) {
                e.getPlayer().sendMessage(ChatColor.RED + "このStorage Boxのアイテムは自動購入できません。");
                e.setCancelled(true);
                return;
            }
            if (getEconomy().getBalance(e.getPlayer()) < price) {
                e.getPlayer().sendMessage(ChatColor.RED + "お金が足りないので、自動購入できません。");
                e.setCancelled(true);
                return;
            }
            autoBuy = true;
        }
        BlockState placedState = e.getBlockPlaced().getState();
        e.setCancelled(true);
        boolean finalAutoBuy = autoBuy;
        long finalPrice = price;
        run(() -> {
            if (!e.getPlayer().isOnline()) return;
            BlockPlaceEvent event = new BlockPlaceEvent(e.getBlockPlaced(), e.getBlockReplacedState(), e.getBlockAgainst(), e.getItemInHand(), e.getPlayer(), e.canBuild(), e.getHand());
            processing = true;
            try {
                Bukkit.getPluginManager().callEvent(event);
            } finally {
                processing = false;
            }
            if (!event.isCancelled()) {
                ItemStack currentHandItem = mainHand ? e.getPlayer().getInventory().getItemInMainHand() : e.getPlayer().getInventory().getItemInOffHand();
                StorageBox currentStorageBox = StorageBox.getStorageBox(currentHandItem);
                if (currentStorageBox == null) {
                    return;
                }
                if (finalAutoBuy) {
                    if (!getEconomy().withdrawPlayer(e.getPlayer(), finalPrice).transactionSuccess()) {
                        e.getPlayer().sendMessage(ChatColor.RED + "お金が足りないので、自動購入できません。");
                        return;
                    }
                    currentStorageBox.setAmount(1);
                    e.getPlayer().spigot().sendMessage(ChatMessageType.ACTION_BAR, new TextComponent(ChatColor.translateAlternateColorCodes('&', "&a&lStorage Boxのアイテムを自動購入して設置しました。")));
                }
                currentStorageBox.decreaseAmount();
                if (mainHand) {
                    e.getPlayer().getInventory().setItemInMainHand(currentStorageBox.getItemStack());
                } else {
                    e.getPlayer().getInventory().setItemInOffHand(currentStorageBox.getItemStack());
                }
                if (placedState instanceof Container) {
                    ((Container) placedState).setCustomName(currentStorageBox.getComponentItemStackDisplayName());
                }
                placedState.update(true, true);
            } else {
                e.getPlayer().updateInventory();
            }
        });
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlayerItemConsume(PlayerItemConsumeEvent e) {
        StorageBox storageBox = StorageBox.getStorageBox(e.getItem());
        if (storageBox == null) return;
        if (!getConfig().getBoolean("extensions.eat", false)) {
            e.getPlayer().sendMessage(ChatColor.RED + "Storage Boxのアイテムを食べることはできません。");
            e.setCancelled(true);
            return;
        }
        boolean autoBought = false;
        if (storageBox.isEmpty()) {
            if (!storageBox.isAutoBuy()) {
                e.getPlayer().sendMessage(ChatColor.RED + "Storage Boxが空です。");
                e.setCancelled(true);
                return;
            }
            long price = findBuyPrice(Objects.requireNonNull(storageBox.getComponentItemStack()));
            if (price <= 0) {
                e.getPlayer().sendMessage(ChatColor.RED + "このStorage Boxのアイテムは自動購入できません。");
                e.setCancelled(true);
                return;
            }
            if (!getEconomy().withdrawPlayer(e.getPlayer(), price).transactionSuccess()) {
                e.getPlayer().sendMessage(ChatColor.RED + "お金が足りないので、自動購入できません。");
                e.setCancelled(true);
                return;
            }
            storageBox.setAmount(1);
            autoBought = true;
        }
        storageBox.decreaseAmount();
        if (autoBought) {
            e.getPlayer().spigot().sendMessage(ChatMessageType.ACTION_BAR, new TextComponent(ChatColor.translateAlternateColorCodes('&', "&a&lStorage Boxのアイテムを自動購入して食べました。")));
        }
        boolean mainHand = e.getItem().equals(e.getPlayer().getInventory().getItemInMainHand());
        ItemStack newBox = storageBox.getItemStack();
        run(() -> {
            if (mainHand) {
                e.getPlayer().getInventory().setItemInMainHand(newBox);
            } else {
                e.getPlayer().getInventory().setItemInOffHand(newBox);
            }
        });
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPlayerAttemptPickupItem(@NotNull EntityPickupItemEvent e) {
        if (!(e.getEntity() instanceof Player)) return;
        Player player = (Player) e.getEntity();
        if (StorageBox.getStorageBox(e.getItem().getItemStack()) != null) return;
        Map.Entry<Integer, StorageBox> storageBox = StorageBoxUtils.getStorageBoxForType(player.getInventory(), e.getItem().getItemStack());
        if (storageBox == null) return;
        long amount = e.getItem().getItemStack().getAmount();
        e.setCancelled(true);
        e.getItem().getItemStack().setAmount(0);
        e.getItem().remove();
        player.playSound(player.getLocation(), Sound.ENTITY_ITEM_PICKUP, 0.8F, 1.9F);
        storageBox.getValue().setAmount(storageBox.getValue().getAmount() + amount);
        player.getInventory().setItem(storageBox.getKey(), storageBox.getValue().getItemStack());
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onBlockDispense(@NotNull BlockDispenseEvent e) {
        if (StorageBox.getStorageBox(e.getItem()) != null) e.setCancelled(true);
    }

    @Contract("null -> new; !null -> param1")
    private static @NotNull ItemStack n(ItemStack item) {
        return item == null ? new ItemStack(Material.AIR) : item;
    }

    @EventHandler
    public void onPrepareItemCraft(@NotNull PrepareItemCraftEvent e) {
        if (getConfig().getBoolean("disable-crafting", false)) {
            return;
        }
        ItemStack[] matrix = e.getInventory().getMatrix();
        if (matrix.length == 9) {
            if (
                    n(matrix[0]).getType() == Material.DIAMOND && n(matrix[1]).getType() == Material.DIAMOND && n(matrix[2]).getType() == Material.DIAMOND
                            && n(matrix[3]).getType() == Material.DIAMOND && n(matrix[4]).getType() == Material.CHEST && n(matrix[5]).getType() == Material.DIAMOND
                            && n(matrix[6]).getType() == Material.DIAMOND && n(matrix[7]).getType() == Material.DIAMOND && n(matrix[8]).getType() == Material.DIAMOND
            ) {
                e.getInventory().setResult(StorageBox.getNewStorageBox().getItemStack());
                return;
            }
        }
        if (Arrays.stream(e.getInventory().getMatrix()).map(StorageBox::getStorageBox).anyMatch(Objects::nonNull)) e.getInventory().setResult(null);
        ItemStack item = e.getInventory().getResult();
        if (item == null) return;
        if (StorageBox.getStorageBox(item) == null) return;
        e.getInventory().setResult(StorageBox.getNewStorageBox().getItemStack());
    }

    @EventHandler
    public void onCraftItem(CraftItemEvent e) {
        if (e.getInventory().getResult() != null && StorageBox.getStorageBox(e.getInventory().getResult()) != null) {
            e.getWhoClicked().sendMessage(ChatColor.GREEN + "アイテムの種類を設定するには、設定したいものをオフハンドに持ったうえで" + ChatColor.YELLOW + "/sb changetype" + ChatColor.GREEN + "を実行してください。");
            e.getWhoClicked().sendMessage(ChatColor.GREEN + "アイテムを取り出すには" + ChatColor.YELLOW + "/sb extract <数>" + ChatColor.GREEN + "を実行してください。");
            e.getWhoClicked().sendMessage(ChatColor.GREEN + "自動収集をオフにするには" + ChatColor.YELLOW + "/sb autocollect" + ChatColor.GREEN + "を実行してください。");
            e.getWhoClicked().sendMessage(ChatColor.GREEN + "その他の使い方などは" + ChatColor.YELLOW + "/sb" + ChatColor.GREEN + "を見てください。");
        }
    }

    @EventHandler
    public void onInventoryClick(@NotNull InventoryClickEvent e) {
        if (e.getWhoClicked().getGameMode() == GameMode.CREATIVE) return;
        if (e.getClickedInventory() == null) return;
        if (e.getCurrentItem() == null || e.getCurrentItem().getType().isAir()) return;
        if (e.getClickedInventory().getType() == InventoryType.PLAYER || e.getClickedInventory().getType() == InventoryType.WORKBENCH) {
            InventoryType type = e.getInventory().getType();
            if (type == InventoryType.BREWING
                    || type == InventoryType.FURNACE
                    || type == InventoryType.ANVIL
                    || type == InventoryType.GRINDSTONE
                    || type == InventoryType.STONECUTTER) {
                if (StorageBox.getStorageBox(e.getCurrentItem()) == null) return;
                e.setCancelled(true);
            }
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onInventoryClickBundle(@NotNull InventoryClickEvent e) {
        // prevent Storage Box from being put into a bundle (causes duplication on 1.21.x)
        ItemStack cursor = e.getCursor();
        ItemStack current = e.getCurrentItem();
        if ((isBundle(cursor) && current != null && StorageBox.getStorageBox(current) != null)
                || (isBundle(current) && cursor != null && StorageBox.getStorageBox(cursor) != null)) {
            e.setCancelled(true);
            e.getWhoClicked().sendMessage(ChatColor.RED + "Storage Boxはバンドルに入れられません。");
        }
    }

    private static boolean isBundle(@Nullable ItemStack item) {
        // Material.BUNDLE does not exist in 1.15 API; colored bundles exist since 1.21.2
        return item != null && item.getType().name().endsWith("BUNDLE");
    }

    public static int getEmptySlots(@NotNull Player p) {
        // Only the 36 storage slots (hotbar + main inventory): getContents() also has the armor and off hand slots,
        // and on 1.21.5+ the body and saddle equipment slots too, which were counted as free space.
        int i = 0;
        for (ItemStack item : p.getInventory().getStorageContents()) if (item == null || item.getType() == Material.AIR) i++;
        return i;
    }

    public static @NotNull StorageBoxPlugin getInstance() {
        return getPlugin(StorageBoxPlugin.class);
    }

    public static @NotNull Economy getEconomy() {
        RegisteredServiceProvider<Economy> provider = Bukkit.getServicesManager().getRegistration(Economy.class);
        return Objects.requireNonNull(provider).getProvider();
    }

    public static @NotNull JsonObject getMaterialTranslations() {
        if (materialTranslations != null) return materialTranslations;
        String filename = "ja_jp.json";
        return materialTranslations = GSON.fromJson(new InputStreamReader(Objects.requireNonNull(StorageBoxPlugin.class.getResourceAsStream("/material_translations/" + filename))), JsonObject.class);
    }

    public static @Nullable String findTranslation(@NotNull Material material) {
        JsonObject translations = getMaterialTranslations();
        String key = material.name().toLowerCase(Locale.ROOT);
        JsonElement element = translations.get("block.minecraft." + key);
        if (element == null || !element.isJsonPrimitive()) {
            element = translations.get("item.minecraft." + key);
        }
        if (element == null || !element.isJsonPrimitive()) {
            return null; // not in the bundled translation file (e.g. newer materials)
        }
        return element.getAsString();
    }
}