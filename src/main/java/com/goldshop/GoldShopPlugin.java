package com.goldshop;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Sound;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerKickEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.NotNull;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;

public class GoldShopPlugin extends JavaPlugin implements Listener {

    private static final int SHOP_GUI_SIZE = 27;
    private static final int CLOSE_SLOT = 22;
    private static final int BACKPACK_BUTTON_SLOT = 26;

    private static final int BACKPACK_STORAGE_SIZE = 27; // 3 rows
    private static final int BACKPACK_GUI_SIZE = 36;     // 4 rows (row 4 = controls)
    private static final int BACKPACK_BACK_SLOT = 27;
    private static final int BACKPACK_CLOSE_SLOT = 35;

    private NamespacedKey shopItemKey;
    private File backpacksFile;
    private FileConfiguration backpacksConfig;

    // Anti-dupe state tracking
    private final Map<UUID, Inventory> activeBackpacks = new ConcurrentHashMap<>();
    private final Map<UUID, Long> purchaseCooldowns = new ConcurrentHashMap<>();
    private final Map<UUID, Long> backpackCooldowns = new ConcurrentHashMap<>();

    @Override
    public void onEnable() {
        this.shopItemKey = new NamespacedKey(this, "shop_item_key");
        saveDefaultConfig();
        loadBackpacksFile();
        getServer().getPluginManager().registerEvents(this, this);
        getLogger().info("GoldShop v1.2.0 (Anti-Dupe Edition) enabled!");
    }

    @Override
    public void onDisable() {
        // Force-save and close all open backpacks on shutdown/reload to prevent rollback dupes
        for (Map.Entry<UUID, Inventory> entry : activeBackpacks.entrySet()) {
            UUID uuid = entry.getKey();
            Inventory inv = entry.getValue();
            saveBackpackFromInventory(uuid, inv);
            Player player = Bukkit.getPlayer(uuid);
            if (player != null && player.isOnline()) {
                player.closeInventory();
            }
        }
        activeBackpacks.clear();
        saveBackpacksFile();
        getLogger().info("GoldShop disabled safely; all backpacks saved.");
    }

    // -------------------------------------------------------------------------
    // File Persistence
    // -------------------------------------------------------------------------

    private void loadBackpacksFile() {
        backpacksFile = new File(getDataFolder(), "backpacks.yml");
        if (!backpacksFile.exists()) {
            try {
                if (getDataFolder() != null && !getDataFolder().exists()) {
                    getDataFolder().mkdirs();
                }
                backpacksFile.createNewFile();
            } catch (IOException e) {
                getLogger().log(Level.SEVERE, "Could not create backpacks.yml!", e);
            }
        }
        backpacksConfig = YamlConfiguration.loadConfiguration(backpacksFile);
    }

    private synchronized void saveBackpacksFile() {
        if (backpacksConfig == null || backpacksFile == null) return;
        try {
            backpacksConfig.save(backpacksFile);
        } catch (IOException e) {
            getLogger().log(Level.SEVERE, "Could not save backpacks.yml!", e);
        }
    }

    private ItemStack[] loadBackpackContents(UUID uuid) {
        ItemStack[] contents = new ItemStack[BACKPACK_STORAGE_SIZE];
        String basePath = uuid.toString();
        ConfigurationSection section = backpacksConfig.getConfigurationSection(basePath);
        if (section != null) {
            for (int i = 0; i < BACKPACK_STORAGE_SIZE; i++) {
                ItemStack item = section.getItemStack(String.valueOf(i));
                if (item != null && item.getType() != Material.AIR) {
                    contents[i] = item.clone();
                }
            }
        }
        return contents;
    }

    private synchronized void saveBackpackContents(UUID uuid, ItemStack[] contents) {
        String basePath = uuid.toString();
        backpacksConfig.set(basePath, null);
        for (int i = 0; i < BACKPACK_STORAGE_SIZE; i++) {
            ItemStack item = (i < contents.length) ? contents[i] : null;
            if (item != null && item.getType() != Material.AIR) {
                backpacksConfig.set(basePath + "." + i, item.clone());
            }
        }
        saveBackpacksFile();
    }

    private void saveBackpackFromInventory(UUID uuid, Inventory guiInv) {
        if (guiInv == null) return;
        ItemStack[] toSave = new ItemStack[BACKPACK_STORAGE_SIZE];
        for (int i = 0; i < BACKPACK_STORAGE_SIZE; i++) {
            ItemStack item = guiInv.getItem(i);
            toSave[i] = (item != null && item.getType() != Material.AIR) ? item.clone() : null;
        }
        saveBackpackContents(uuid, toSave);
    }

    // -------------------------------------------------------------------------
    // GUIs
    // -------------------------------------------------------------------------

    private void openShop(Player player) {
        // Close any open backpack first and save it before opening shop
        Inventory openBp = activeBackpacks.remove(player.getUniqueId());
        if (openBp != null) {
            saveBackpackFromInventory(player.getUniqueId(), openBp);
        }

        ShopHolder holder = new ShopHolder();
        Inventory gui = Bukkit.createInventory(holder, SHOP_GUI_SIZE,
                Component.text("GOLD SHOP", NamedTextColor.GOLD, TextDecoration.BOLD));
        holder.setInventory(gui);

        int invGold = countGoldInArray(player.getInventory().getStorageContents());
        int bpGold = countGoldInArray(loadBackpackContents(player.getUniqueId()));
        int totalGold = invGold + bpGold;

        // Balance indicator at slot 4
        ItemStack balanceItem = new ItemStack(Material.GOLD_BLOCK);
        ItemMeta balMeta = balanceItem.getItemMeta();
        if (balMeta != null) {
            balMeta.displayName(Component.text("Your Gold Balance", NamedTextColor.GOLD, TextDecoration.BOLD)
                    .decoration(TextDecoration.ITALIC, false));
            List<Component> lore = new ArrayList<>();
            lore.add(Component.text(totalGold + " Gold Ingots", NamedTextColor.YELLOW)
                    .decoration(TextDecoration.ITALIC, false));
            lore.add(Component.text("(" + (totalGold / 9) + " Gold Blocks + " + (totalGold % 9) + " Ingots)", NamedTextColor.GRAY)
                    .decoration(TextDecoration.ITALIC, false));
            lore.add(Component.text("Inv: " + invGold + " | Backpack: " + bpGold, NamedTextColor.DARK_GRAY)
                    .decoration(TextDecoration.ITALIC, false));
            balMeta.lore(lore);
            balanceItem.setItemMeta(balMeta);
        }
        gui.setItem(4, balanceItem);

        // Populate up to 10 shop items (slots 10-16, 19-21 or similar clean layout)
        ConfigurationSection itemsSection = getConfig().getConfigurationSection("items");
        int[] itemSlots = {10, 11, 12, 13, 14, 15, 16, 19, 20, 21};
        if (itemsSection != null) {
            int idx = 0;
            for (String key : itemsSection.getKeys(false)) {
                if (idx >= itemSlots.length) break;
                String matName = itemsSection.getString(key + ".material", "STONE");
                int price = itemsSection.getInt(key + ".price", 1);
                Material mat = Material.matchMaterial(matName);
                if (mat == null || mat == Material.AIR) continue;

                ItemStack display = new ItemStack(mat);
                ItemMeta meta = display.getItemMeta();
                if (meta != null) {
                    meta.getPersistentDataContainer().set(shopItemKey, PersistentDataType.STRING, key);
                    List<Component> lore = new ArrayList<>();
                    lore.add(Component.text("Price: " + price + " Gold Ingots", NamedTextColor.GOLD)
                            .decoration(TextDecoration.ITALIC, false));
                    if (price >= 9) {
                        lore.add(Component.text("or " + (price / 9) + " Gold Blocks" + (price % 9 > 0 ? " + " + (price % 9) : ""), NamedTextColor.YELLOW)
                                .decoration(TextDecoration.ITALIC, false));
                    }
                    lore.add(Component.empty());
                    lore.add(Component.text("> Click to buy", NamedTextColor.GREEN)
                            .decoration(TextDecoration.ITALIC, false));
                    lore.add(Component.text("> Shift-Click to buy into Backpack", NamedTextColor.AQUA)
                            .decoration(TextDecoration.ITALIC, false));
                    meta.lore(lore);
                    display.setItemMeta(meta);
                }
                gui.setItem(itemSlots[idx++], display);
            }
        }

        // Close button
        ItemStack closeBtn = new ItemStack(Material.BARRIER);
        ItemMeta closeMeta = closeBtn.getItemMeta();
        if (closeMeta != null) {
            closeMeta.displayName(Component.text("Close Shop", NamedTextColor.RED)
                    .decoration(TextDecoration.ITALIC, false));
            closeBtn.setItemMeta(closeMeta);
        }
        gui.setItem(CLOSE_SLOT, closeBtn);

        // Open Backpack button
        ItemStack bpBtn = new ItemStack(Material.CHEST);
        ItemMeta bpMeta = bpBtn.getItemMeta();
        if (bpMeta != null) {
            bpMeta.displayName(Component.text("Open Backpack", NamedTextColor.AQUA, TextDecoration.BOLD)
                    .decoration(TextDecoration.ITALIC, false));
            bpMeta.lore(List.of(Component.text("> Click to open", NamedTextColor.GRAY)
                    .decoration(TextDecoration.ITALIC, false)));
            bpBtn.setItemMeta(bpMeta);
        }
        gui.setItem(BACKPACK_BUTTON_SLOT, bpBtn);

        player.openInventory(gui);
    }

    private void openBackpack(Player player) {
        UUID uuid = player.getUniqueId();

        // Anti-dupe: prevent rapid re-open spam
        long now = System.currentTimeMillis();
        Long lastOpen = backpackCooldowns.get(uuid);
        if (lastOpen != null && (now - lastOpen) < 250L) {
            return;
        }
        backpackCooldowns.put(uuid, now);

        // Anti-dupe: if already open, close & save old view first
        Inventory existing = activeBackpacks.get(uuid);
        if (existing != null) {
            saveBackpackFromInventory(uuid, existing);
            activeBackpacks.remove(uuid);
        }

        BackpackHolder holder = new BackpackHolder(uuid);
        Inventory gui = Bukkit.createInventory(holder, BACKPACK_GUI_SIZE,
                Component.text("BACKPACK", NamedTextColor.DARK_AQUA, TextDecoration.BOLD));
        holder.setInventory(gui);

        ItemStack[] saved = loadBackpackContents(uuid);
        for (int i = 0; i < BACKPACK_STORAGE_SIZE; i++) {
            if (saved[i] != null) {
                gui.setItem(i, saved[i]);
            }
        }

        // Row 4: filler glass panes + control buttons
        ItemStack filler = new ItemStack(Material.GRAY_STAINED_GLASS_PANE);
        ItemMeta fillerMeta = filler.getItemMeta();
        if (fillerMeta != null) {
            fillerMeta.displayName(Component.empty());
            filler.setItemMeta(fillerMeta);
        }
        for (int i = BACKPACK_STORAGE_SIZE; i < BACKPACK_GUI_SIZE; i++) {
            gui.setItem(i, filler);
        }

        ItemStack backBtn = new ItemStack(Material.ARROW);
        ItemMeta backMeta = backBtn.getItemMeta();
        if (backMeta != null) {
            backMeta.displayName(Component.text("Back to Shop", NamedTextColor.YELLOW)
                    .decoration(TextDecoration.ITALIC, false));
            backMeta.lore(List.of(Component.text("> Click to return to Gold Shop", NamedTextColor.GRAY)
                    .decoration(TextDecoration.ITALIC, false)));
            backBtn.setItemMeta(backMeta);
        }
        gui.setItem(BACKPACK_BACK_SLOT, backBtn);

        ItemStack closeBtn = new ItemStack(Material.BARRIER);
        ItemMeta closeMeta = closeBtn.getItemMeta();
        if (closeMeta != null) {
            closeMeta.displayName(Component.text("Close", NamedTextColor.RED)
                    .decoration(TextDecoration.ITALIC, false));
            closeBtn.setItemMeta(closeMeta);
        }
        gui.setItem(BACKPACK_CLOSE_SLOT, closeBtn);

        activeBackpacks.put(uuid, gui);
        player.openInventory(gui);
    }

    // -------------------------------------------------------------------------
    // Anti-Dupe Event Handlers
    // -------------------------------------------------------------------------

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onInventoryClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;

        Inventory topInv = event.getView().getTopInventory();
        InventoryHolder holder = topInv.getHolder();

        if (holder instanceof ShopHolder) {
            event.setCancelled(true);
            handleShopClick(event, player);
        } else if (holder instanceof BackpackHolder bpHolder) {
            handleBackpackClick(event, player, bpHolder, topInv);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onInventoryDrag(InventoryDragEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;

        Inventory topInv = event.getView().getTopInventory();
        InventoryHolder holder = topInv.getHolder();

        if (holder instanceof ShopHolder) {
            event.setCancelled(true);
            return;
        }

        if (holder instanceof BackpackHolder bpHolder) {
            // Block dragging into control row (slots 27..35)
            for (int rawSlot : event.getRawSlots()) {
                if (rawSlot >= BACKPACK_STORAGE_SIZE && rawSlot < BACKPACK_GUI_SIZE) {
                    event.setCancelled(true);
                    return;
                }
            }
            // Block dragging banned container items into backpack
            if (!getConfig().getBoolean("settings.allow-containers-in-backpack", false)) {
                if (isBlockedContainer(event.getOldCursor())) {
                    for (int rawSlot : event.getRawSlots()) {
                        if (rawSlot < BACKPACK_STORAGE_SIZE) {
                            event.setCancelled(true);
                            player.sendMessage(Component.text("You cannot store containers inside your Backpack!", NamedTextColor.RED));
                            return;
                        }
                    }
                }
            }
            // Immediate post-tick atomic save so packet-closing cannot dupe
            scheduleAtomicSave(player, bpHolder.getOwner(), topInv);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onInventoryClose(InventoryCloseEvent event) {
        if (!(event.getPlayer() instanceof Player player)) return;
        InventoryHolder holder = event.getInventory().getHolder();
        if (holder instanceof BackpackHolder bpHolder) {
            activeBackpacks.remove(bpHolder.getOwner());
            saveBackpackFromInventory(bpHolder.getOwner(), event.getInventory());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuit(PlayerQuitEvent event) {
        cleanupPlayer(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerKick(PlayerKickEvent event) {
        cleanupPlayer(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerDeath(PlayerDeathEvent event) {
        cleanupPlayer(event.getPlayer());
    }

    private void cleanupPlayer(Player player) {
        UUID uuid = player.getUniqueId();
        Inventory inv = activeBackpacks.remove(uuid);
        if (inv != null) {
            saveBackpackFromInventory(uuid, inv);
        }
        purchaseCooldowns.remove(uuid);
        backpackCooldowns.remove(uuid);
    }

    // -------------------------------------------------------------------------
    // Click Logic
    // -------------------------------------------------------------------------

    private void handleShopClick(InventoryClickEvent event, Player player) {
        if (event.getClickedInventory() == null) return;
        if (!(event.getClickedInventory().getHolder() instanceof ShopHolder)) return;

        int slot = event.getRawSlot();
        if (slot == CLOSE_SLOT) {
            player.closeInventory();
            return;
        }
        if (slot == BACKPACK_BUTTON_SLOT) {
            player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 1.0f, 1.0f);
            Bukkit.getScheduler().runTask(this, () -> openBackpack(player));
            return;
        }

        ItemStack clicked = event.getCurrentItem();
        if (clicked == null || clicked.getType() == Material.AIR || !clicked.hasItemMeta()) return;

        String itemKey = clicked.getItemMeta().getPersistentDataContainer().get(shopItemKey, PersistentDataType.STRING);
        if (itemKey == null) return;

        // Anti-dupe: purchase cooldown to block packet burst / double click
        long cooldownMs = getConfig().getLong("settings.purchase-cooldown-ms", 250L);
        long now = System.currentTimeMillis();
        Long last = purchaseCooldowns.get(player.getUniqueId());
        if (last != null && (now - last) < cooldownMs) {
            return;
        }
        purchaseCooldowns.put(player.getUniqueId(), now);

        ConfigurationSection section = getConfig().getConfigurationSection("items." + itemKey);
        if (section == null) return;

        String matName = section.getString("material", "STONE");
        int price = section.getInt("price", 1);
        Material mat = Material.matchMaterial(matName);
        if (mat == null || mat == Material.AIR) return;

        int invGold = countGoldInArray(player.getInventory().getStorageContents());
        int bpGold = countGoldInArray(loadBackpackContents(player.getUniqueId()));
        int totalGold = invGold + bpGold;

        if (totalGold < price) {
            player.sendMessage(Component.text("You don't have enough Gold! Need " + price + " Gold Ingots (You have " + totalGold + ").", NamedTextColor.RED));
            player.playSound(player.getLocation(), Sound.ENTITY_VILLAGER_NO, 1.0f, 1.0f);
            return;
        }

        ItemStack reward = new ItemStack(mat, 1);
        boolean toBackpack = event.isShiftClick();

        if (toBackpack) {
            if (!canFitInBackpack(player.getUniqueId(), reward)) {
                player.sendMessage(Component.text("Your Backpack is full!", NamedTextColor.RED));
                return;
            }
            if (!deductGold(player, price)) {
                player.sendMessage(Component.text("Transaction failed. Please try again.", NamedTextColor.RED));
                return;
            }
            addItemToBackpack(player.getUniqueId(), reward);
            player.sendMessage(Component.text("Purchased " + mat.name() + " into your Backpack for " + price + " Gold!", NamedTextColor.GREEN));
        } else {
            if (!deductGold(player, price)) {
                player.sendMessage(Component.text("Transaction failed. Please try again.", NamedTextColor.RED));
                return;
            }
            giveOrDrop(player, reward);
            player.sendMessage(Component.text("Purchased " + mat.name() + " for " + price + " Gold!", NamedTextColor.GREEN));
        }

        player.playSound(player.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 1.0f, 1.2f);
        // Refresh shop balance display
        Bukkit.getScheduler().runTask(this, () -> openShop(player));
    }

    private void handleBackpackClick(InventoryClickEvent event, Player player, BackpackHolder bpHolder, Inventory topInv) {
        UUID owner = bpHolder.getOwner();
        if (!owner.equals(player.getUniqueId())) {
            event.setCancelled(true);
            player.closeInventory();
            return;
        }

        // Verify this inventory is still the active tracked backpack
        if (activeBackpacks.get(owner) != topInv) {
            event.setCancelled(true);
            player.closeInventory();
            return;
        }

        int rawSlot = event.getRawSlot();

        // Protect control row (slots 27..35)
        if (rawSlot >= BACKPACK_STORAGE_SIZE && rawSlot < BACKPACK_GUI_SIZE) {
            event.setCancelled(true);
            if (rawSlot == BACKPACK_BACK_SLOT) {
                player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 1.0f, 1.0f);
                saveBackpackFromInventory(owner, topInv);
                activeBackpacks.remove(owner);
                Bukkit.getScheduler().runTask(this, () -> openShop(player));
            } else if (rawSlot == BACKPACK_CLOSE_SLOT) {
                player.closeInventory();
            }
            return;
        }

        // Block dangerous click types that can bypass slot protection or desync
        if (event.getClick() == ClickType.DOUBLE_CLICK || event.getAction() == InventoryAction.COLLECT_TO_CURSOR) {
            // Prevent pulling control-bar items onto cursor
            ItemStack cursor = event.getCursor();
            if (cursor != null && (cursor.getType() == Material.GRAY_STAINED_GLASS_PANE
                    || cursor.getType() == Material.BARRIER
                    || cursor.getType() == Material.ARROW)) {
                event.setCancelled(true);
                return;
            }
        }

        // Block storing Shulker Boxes / Bundles inside Backpack if configured
        if (!getConfig().getBoolean("settings.allow-containers-in-backpack", false)) {
            ItemStack incoming = null;
            if (rawSlot >= 0 && rawSlot < BACKPACK_STORAGE_SIZE) {
                if (event.getClick() == ClickType.NUMBER_KEY) {
                    incoming = player.getInventory().getItem(event.getHotbarButton());
                } else if (event.getClick() == ClickType.SWAP_OFFHAND) {
                    incoming = player.getInventory().getItemInOffHand();
                } else {
                    incoming = event.getCursor();
                }
            } else if (event.isShiftClick()) {
                incoming = event.getCurrentItem();
            }

            if (isBlockedContainer(incoming)) {
                event.setCancelled(true);
                player.sendMessage(Component.text("You cannot store containers inside your Backpack!", NamedTextColor.RED));
                return;
            }
        }

        // Save immediately on next tick after Bukkit applies the click
        scheduleAtomicSave(player, owner, topInv);
    }

    private void scheduleAtomicSave(Player player, UUID owner, Inventory topInv) {
        Bukkit.getScheduler().runTask(this, () -> {
            if (activeBackpacks.get(owner) == topInv && player.isOnline()) {
                saveBackpackFromInventory(owner, topInv);
            }
        });
    }

    private boolean isBlockedContainer(ItemStack item) {
        if (item == null || item.getType() == Material.AIR) return false;
        String name = item.getType().name();
        return name.endsWith("SHULKER_BOX") || name.endsWith("BUNDLE");
    }

    // -------------------------------------------------------------------------
    // Gold & Inventory Utilities
    // -------------------------------------------------------------------------

    private int countGoldInArray(ItemStack[] items) {
        int total = 0;
        if (items == null) return 0;
        for (ItemStack item : items) {
            if (item == null) continue;
            if (item.getType() == Material.GOLD_INGOT) {
                total += item.getAmount();
            } else if (item.getType() == Material.GOLD_BLOCK) {
                total += item.getAmount() * 9;
            }
        }
        return total;
    }

    private boolean deductGold(Player player, int amountNeeded) {
        ItemStack[] invContents = player.getInventory().getStorageContents();
        ItemStack[] bpContents = loadBackpackContents(player.getUniqueId());

        int totalAvailable = countGoldInArray(invContents) + countGoldInArray(bpContents);
        if (totalAvailable < amountNeeded) {
            return false;
        }

        int remaining = amountNeeded;
        remaining = clearGoldFromArray(invContents, remaining);
        player.getInventory().setStorageContents(invContents);

        int changeToGive = 0;
        if (remaining < 0) {
            changeToGive += (-remaining);
            remaining = 0;
        }

        if (remaining > 0) {
            remaining = clearGoldFromArray(bpContents, remaining);
            if (remaining < 0) {
                changeToGive += (-remaining);
                remaining = 0;
            }
            saveBackpackContents(player.getUniqueId(), bpContents);
        }

        if (changeToGive > 0) {
            giveGoldToInventory(player, changeToGive);
        }
        return true;
    }

    /**
     * Removes gold ingots first, then gold blocks (breaking a block if needed).
     * Returns <= 0 if satisfied (negative value means change owed to player).
     */
    private int clearGoldFromArray(ItemStack[] array, int remaining) {
        // Pass 1: Gold Ingots
        for (int i = 0; i < array.length && remaining > 0; i++) {
            ItemStack item = array[i];
            if (item != null && item.getType() == Material.GOLD_INGOT) {
                int amt = item.getAmount();
                if (amt <= remaining) {
                    remaining -= amt;
                    array[i] = null;
                } else {
                    item.setAmount(amt - remaining);
                    remaining = 0;
                }
            }
        }
        // Pass 2: Gold Blocks
        for (int i = 0; i < array.length && remaining > 0; i++) {
            ItemStack item = array[i];
            if (item != null && item.getType() == Material.GOLD_BLOCK) {
                int amt = item.getAmount();
                int blocksNeeded = (remaining + 8) / 9;
                if (amt <= blocksNeeded) {
                    int value = amt * 9;
                    remaining -= value; // may become negative (change)
                    array[i] = null;
                } else {
                    item.setAmount(amt - blocksNeeded);
                    int value = blocksNeeded * 9;
                    remaining -= value; // may become negative (change)
                }
            }
        }
        return remaining;
    }

    private void giveGoldToInventory(Player player, int ingots) {
        int blocks = ingots / 9;
        int rem = ingots % 9;
        if (blocks > 0) {
            giveOrDrop(player, new ItemStack(Material.GOLD_BLOCK, blocks));
        }
        if (rem > 0) {
            giveOrDrop(player, new ItemStack(Material.GOLD_INGOT, rem));
        }
    }

    private boolean canFitInBackpack(UUID uuid, ItemStack item) {
        ItemStack[] bp = loadBackpackContents(uuid);
        for (ItemStack slotItem : bp) {
            if (slotItem == null || slotItem.getType() == Material.AIR) {
                return true;
            }
            if (slotItem.isSimilar(item) && slotItem.getAmount() + item.getAmount() <= slotItem.getMaxStackSize()) {
                return true;
            }
        }
        return false;
    }

    private void addItemToBackpack(UUID uuid, ItemStack item) {
        ItemStack[] bp = loadBackpackContents(uuid);
        int left = item.getAmount();
        for (int i = 0; i < bp.length && left > 0; i++) {
            if (bp[i] != null && bp[i].isSimilar(item)) {
                int space = bp[i].getMaxStackSize() - bp[i].getAmount();
                if (space > 0) {
                    int add = Math.min(space, left);
                    bp[i].setAmount(bp[i].getAmount() + add);
                    left -= add;
                }
            }
        }
        for (int i = 0; i < bp.length && left > 0; i++) {
            if (bp[i] == null || bp[i].getType() == Material.AIR) {
                ItemStack placed = item.clone();
                placed.setAmount(Math.min(left, item.getMaxStackSize()));
                bp[i] = placed;
                left -= placed.getAmount();
            }
        }
        saveBackpackContents(uuid, bp);
    }

    private void giveOrDrop(Player player, ItemStack item) {
        HashMap<Integer, ItemStack> leftover = player.getInventory().addItem(item);
        for (ItemStack drop : leftover.values()) {
            player.getWorld().dropItemNaturally(player.getLocation(), drop);
        }
    }

    // -------------------------------------------------------------------------
    // Commands
    // -------------------------------------------------------------------------

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command,
                             @NotNull String label, @NotNull String[] args) {
        String cmdName = command.getName().toLowerCase();

        if (cmdName.equals("backpack")) {
            if (!(sender instanceof Player player)) {
                sender.sendMessage("Only players can use this command.");
                return true;
            }
            openBackpack(player);
            return true;
        }

        if (cmdName.equals("shop")) {
            if (args.length == 0) {
                if (!(sender instanceof Player player)) {
                    sender.sendMessage("Only players can use this command.");
                    return true;
                }
                openShop(player);
                return true;
            }

            if (!sender.hasPermission("goldshop.admin")) {
                sender.sendMessage(Component.text("Only OP can use this command!", NamedTextColor.RED));
                return true;
            }

            String sub = args[0].toLowerCase();
            switch (sub) {
                case "reload" -> {
                    reloadConfig();
                    loadBackpacksFile();
                    sender.sendMessage(Component.text("Reloaded GoldShop config and backpacks!", NamedTextColor.GREEN));
                }
                case "add" -> {
                    if (!(sender instanceof Player player)) {
                        sender.sendMessage("Only players can use this command.");
                        return true;
                    }
                    if (args.length < 3) {
                        sender.sendMessage(Component.text("Usage: /shop add <name> <gold_price> (hold item in hand)", NamedTextColor.YELLOW));
                        return true;
                    }
                    ConfigurationSection items = getConfig().getConfigurationSection("items");
                    if (items != null && items.getKeys(false).size() >= 10) {
                        sender.sendMessage(Component.text("Shop is full (max 10 items)! Remove an old item first using /shop remove <name>.", NamedTextColor.RED));
                        return true;
                    }
                    ItemStack hand = player.getInventory().getItemInMainHand();
                    if (hand.getType() == Material.AIR) {
                        sender.sendMessage(Component.text("Please hold the item you want to sell in your main hand!", NamedTextColor.RED));
                        return true;
                    }
                    int price;
                    try {
                        price = Integer.parseInt(args[2]);
                        if (price <= 0) throw new NumberFormatException();
                    } catch (NumberFormatException e) {
                        sender.sendMessage(Component.text("Price must be a positive number!", NamedTextColor.RED));
                        return true;
                    }
                    String key = args[1];
                    getConfig().set("items." + key + ".material", hand.getType().name());
                    getConfig().set("items." + key + ".price", price);
                    saveConfig();
                    sender.sendMessage(Component.text("Added " + key + " for " + price + " Gold to the shop!", NamedTextColor.GREEN));
                }
                case "remove" -> {
                    if (args.length < 2) {
                        sender.sendMessage(Component.text("Usage: /shop remove <name>", NamedTextColor.YELLOW));
                        return true;
                    }
                    String key = args[1];
                    if (!getConfig().contains("items." + key)) {
                        sender.sendMessage(Component.text("Item '" + key + "' not found in the shop!", NamedTextColor.RED));
                        return true;
                    }
                    getConfig().set("items." + key, null);
                    saveConfig();
                    sender.sendMessage(Component.text("Removed " + key + " from the shop!", NamedTextColor.GREEN));
                }
                case "setprice" -> {
                    if (args.length < 3) {
                        sender.sendMessage(Component.text("Usage: /shop setprice <name> <new_price>", NamedTextColor.YELLOW));
                        return true;
                    }
                    String key = args[1];
                    if (!getConfig().contains("items." + key)) {
                        sender.sendMessage(Component.text("Item '" + key + "' not found in the shop!", NamedTextColor.RED));
                        return true;
                    }
                    int price;
                    try {
                        price = Integer.parseInt(args[2]);
                        if (price <= 0) throw new NumberFormatException();
                    } catch (NumberFormatException e) {
                        sender.sendMessage(Component.text("Price must be a positive number!", NamedTextColor.RED));
                        return true;
                    }
                    getConfig().set("items." + key + ".price", price);
                    saveConfig();
                    sender.sendMessage(Component.text("Updated price of " + key + " to " + price + " Gold!", NamedTextColor.GREEN));
                }
                default -> sender.sendMessage(Component.text("Usage: /shop [add|remove|setprice|reload]", NamedTextColor.YELLOW));
            }
            return true;
        }

        return false;
    }

    // -------------------------------------------------------------------------
    // Custom Inventory Holders
    // -------------------------------------------------------------------------

    private static class ShopHolder implements InventoryHolder {
        private Inventory inventory;

        @Override
        public @NotNull Inventory getInventory() {
            return inventory;
        }

        public void setInventory(Inventory inventory) {
            this.inventory = inventory;
        }
    }

    private static class BackpackHolder implements InventoryHolder {
        private final UUID owner;
        private Inventory inventory;

        public BackpackHolder(UUID owner) {
            this.owner = owner;
        }

        public UUID getOwner() {
            return owner;
        }

        @Override
        public @NotNull Inventory getInventory() {
            return inventory;
        }

        public void setInventory(Inventory inventory) {
            this.inventory = inventory;
        }
    }
}
