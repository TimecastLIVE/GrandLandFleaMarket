package com.grandland.fleamarket;

import com.griefdefender.api.GriefDefender;
import com.griefdefender.api.claim.Claim;
import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.OfflinePlayer;
import org.bukkit.Sound;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryCreativeEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.inventory.PrepareItemCraftEvent;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.inventory.meta.EnchantmentStorageMeta;
import org.bukkit.inventory.meta.FireworkMeta;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class GrandLandFleaMarketPlugin extends JavaPlugin implements Listener, TabCompleter {

    private static final int PAGE_SIZE = 45;

    private Economy economy;
    private OrdersManager ordersManager;
    private DemandTracker demandTracker;
    private NamespacedKey uiButtonKey;
    private NamespacedKey fleshToLeatherKey;
    private File listingsFile;
    private File tradersFile;

    // Config
    private String currencySymbol;
    private boolean requireProperty;
    private double minPrice;
    private double maxPrice;
    private double listingFeePercent;
    private double saleTaxPercent;
    private int baseSlots;
    private int salesPerRep;
    private int bonusSlotsPerRep;
    private int maxSlots;

    // Auto-Pricing Config
    private double undercutPercent;
    private double minUndercut;
    private double shopDiscountPercent;
    private boolean respectShopSellFloor;
    private double enchantLevelMultiplier;
    private final Map<String, Double> enchantValues = new HashMap<>();
    private final Map<String, Double> firRarityMultipliers = new HashMap<>();
    private final Map<String, Double> firSetMultipliers = new HashMap<>();
    private double firUncommonMendingBonus;

    // Stale / Overpriced & Foreclosure Maintenance Config
    private double overpriceMultiplier;
    private int staleWarnDays;
    private int overpriceReturnDays;
    private int foreclosureGraceDays;
    private double foreclosureSellMultiplier;

    // EconomyShopGUI-Premium reflection handles (zero compile-time dep on paid JAR)
    private Method esguiGetBuyPrice;
    private Method esguiGetSellPrice;
    private Method esguiBuyPriceGetPrices;
    private Method esguiSellPriceGetPrices;
    private Method esguiGetItemBuyPriceGlobal;
    private Method esguiGetItemSellPriceGlobal;
    private boolean esguiReady;

    // Data
    private long nextListingId = 1L;
    private final Map<Long, Listing> listings = new LinkedHashMap<>();
    private final Map<UUID, TraderProfile> traders = new HashMap<>();
    private final Map<UUID, List<ItemStack>> pickupBoxes = new HashMap<>();
    private org.bukkit.scheduler.BukkitTask pendingSaveTask = null;
    private final Object fileIoLock = new Object();

    // Players currently typing a search term, custom batch price, or custom buy quantity in chat
    private final Map<UUID, GuiState> pendingSearch = new ConcurrentHashMap<>();
    private final Map<UUID, PendingCustomPrice> pendingCustomPrices = new ConcurrentHashMap<>();
    private final Map<UUID, PendingCustomBuy> pendingCustomBuys = new ConcurrentHashMap<>();
    private final Map<UUID, PendingSetPrice> pendingSetPrices = new ConcurrentHashMap<>();
    private final Map<UUID, PendingListingEdit> pendingListingEdits = new ConcurrentHashMap<>();

    // Short 15-second cache of property ownership (UUID -> hasActiveProperty)
    private final Map<UUID, Long> propCacheTime = new HashMap<>();
    private final Map<UUID, Boolean> propCacheVal = new HashMap<>();
    private final Map<UUID, Long> fleaOrderWarnBypass = new HashMap<>();

    @Override
    public void onEnable() {
        saveDefaultConfig();
        loadSettings();

        if (!setupVault()) {
            getLogger().severe("Vault Economy not found! Disabling GrandLandFleaMarket.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        this.uiButtonKey = new NamespacedKey(this, "flea_ui_button");
        this.fleshToLeatherKey = new NamespacedKey(this, "rotten_flesh_to_leather");
        Bukkit.removeRecipe(fleshToLeatherKey);
        org.bukkit.inventory.ShapedRecipe leatherRecipe =
            new org.bukkit.inventory.ShapedRecipe(fleshToLeatherKey, new ItemStack(Material.LEATHER, 1));
        leatherRecipe.shape("FFF", "FFF", "FFF");
        leatherRecipe.setIngredient('F', Material.ROTTEN_FLESH);
        Bukkit.addRecipe(leatherRecipe);
        this.listingsFile = new File(getDataFolder(), "listings.yml");
        this.tradersFile = new File(getDataFolder(), "traders.yml");
        setupEconomyShopGUI();
        loadData();

        getServer().getPluginManager().registerEvents(this, this);
        if (getCommand("flea") != null) {
            getCommand("flea").setExecutor(this);
            getCommand("flea").setTabCompleter(this);
        }

        this.demandTracker = new DemandTracker(this);
        this.demandTracker.enable();

        this.ordersManager = new OrdersManager(this);
        this.ordersManager.enable();
        for (String cmdName : new String[]{"orders", "order", "orderadmin"}) {
            if (getCommand(cmdName) != null) {
                getCommand(cmdName).setExecutor(ordersManager);
                getCommand(cmdName).setTabCompleter(ordersManager);
            }
        }

        // Run stale/overpriced & foreclosure maintenance 15s after startup, then every 30 minutes
        Bukkit.getScheduler().runTaskTimer(this, this::runMaintenanceSweep, 300L, 36_000L);

        getLogger().info("GrandLandFleaMarket v" + getDescription().getVersion()
            + " enabled (" + listings.size() + " persistent listings loaded, ESGUI hook=" + esguiReady + ").");
    }

    @Override
    public void onDisable() {
        // Safely return any items currently held in open Bulk Sell GUIs or pending custom price edits
        for (Player p : Bukkit.getOnlinePlayers()) {
            Inventory top = p.getOpenInventory().getTopInventory();
            if (top.getHolder() instanceof SellDropHolder dropHolder && !dropHolder.consumed) {
                dropHolder.consumed = true;
                for (int i = 0; i < PAGE_SIZE; i++) {
                    ItemStack it = top.getItem(i);
                    if (it != null && it.getType() != Material.AIR) {
                        returnItemSafely(p, it);
                        top.setItem(i, null);
                    }
                }
            } else if (top.getHolder() instanceof SellReviewHolder revHolder && !revHolder.consumed) {
                revHolder.consumed = true;
                for (ReviewEntry entry : revHolder.entries) {
                    if (entry != null && entry.item != null && entry.item.getType() != Material.AIR) {
                        returnItemSafely(p, entry.item);
                    }
                }
                revHolder.entries.clear();
            } else if (top.getHolder() instanceof FleaOrderInterceptHolder intHolder && !intHolder.consumed) {
                intHolder.consumed = true;
                for (ReviewEntry entry : intHolder.entries) {
                    if (entry != null && entry.item != null && entry.item.getType() != Material.AIR) {
                        returnItemSafely(p, entry.item);
                    }
                }
                intHolder.entries.clear();
            } else if (top.getHolder() instanceof BundleSellHolder bundleHolder && !bundleHolder.consumed) {
                bundleHolder.consumed = true;
                for (int i = 0; i < 9; i++) {
                    ItemStack it = top.getItem(i);
                    if (it != null && it.getType() != Material.AIR && !isUiButton(it)) {
                        returnItemSafely(p, it);
                        top.setItem(i, null);
                    }
                }
            }
        }
        for (Map.Entry<UUID, PendingCustomPrice> e : pendingCustomPrices.entrySet()) {
            for (ReviewEntry entry : e.getValue().entries) {
                if (entry != null && entry.item != null && entry.item.getType() != Material.AIR) {
                    pickupBoxes.computeIfAbsent(e.getKey(), k -> new ArrayList<>()).add(entry.item.clone());
                }
            }
        }
        pendingCustomPrices.clear();
        for (Map.Entry<UUID, PendingSetPrice> e : pendingSetPrices.entrySet()) {
            for (ItemStack it : e.getValue().items) {
                if (it != null && it.getType() != Material.AIR) {
                    pickupBoxes.computeIfAbsent(e.getKey(), k -> new ArrayList<>()).add(it.clone());
                }
            }
        }
        pendingSetPrices.clear();
        pendingListingEdits.clear();
        if (ordersManager != null) ordersManager.disable();
        if (demandTracker != null) demandTracker.disable();
        saveDataSync();
    }

    private void loadSettings() {
        reloadConfig();
        this.currencySymbol = getConfig().getString("currency-symbol", "\u26C3");
        this.requireProperty = getConfig().getBoolean("require-property", true);
        this.minPrice = Math.max(0.01, getConfig().getDouble("min-price", 1.0));
        this.maxPrice = Math.max(minPrice, getConfig().getDouble("max-price", 100000000.0));
        this.listingFeePercent = Math.max(0.0, Math.min(50.0, getConfig().getDouble("listing-fee-percent", 0.0)));
        this.saleTaxPercent = Math.max(0.0, Math.min(50.0, getConfig().getDouble("sale-tax-percent", 0.0)));
        this.baseSlots = Math.max(1, getConfig().getInt("slots.base-slots", 5));
        this.salesPerRep = Math.max(1, getConfig().getInt("slots.sales-per-rep", 5));
        this.bonusSlotsPerRep = Math.max(0, getConfig().getInt("slots.bonus-slots-per-rep", 2));
        this.maxSlots = Math.max(baseSlots, getConfig().getInt("slots.max-slots", 50));

        this.undercutPercent = Math.max(0.0, Math.min(50.0, getConfig().getDouble("auto-price.undercut-percent", 0.0)));
        this.minUndercut = Math.max(0.0, getConfig().getDouble("auto-price.min-undercut", 0.0));
        this.shopDiscountPercent = Math.max(0.0, Math.min(75.0, getConfig().getDouble("auto-price.shop-discount-percent", 10.0)));
        this.respectShopSellFloor = getConfig().getBoolean("auto-price.respect-shop-sell-floor", true);
        this.enchantLevelMultiplier = Math.max(1.0, getConfig().getDouble("auto-price.enchant-level-multiplier", 1.65));

        this.overpriceMultiplier = Math.max(1.1, getConfig().getDouble("maintenance.overprice-multiplier", 2.0));
        this.staleWarnDays = Math.max(1, getConfig().getInt("maintenance.stale-warn-days", 7));
        this.overpriceReturnDays = Math.max(staleWarnDays + 1, getConfig().getInt("maintenance.overprice-return-days", 10));
        this.foreclosureGraceDays = Math.max(1, getConfig().getInt("maintenance.foreclosure-grace-days", 14));
        this.foreclosureSellMultiplier = Math.max(0.1, Math.min(1.0, getConfig().getDouble("maintenance.foreclosure-sell-multiplier", 0.85)));

        enchantValues.clear();
        ConfigurationSection eSec = getConfig().getConfigurationSection("auto-price.enchant-values");
        if (eSec != null) {
            for (String k : eSec.getKeys(false)) {
                enchantValues.put(k.trim().toUpperCase(Locale.ROOT), Math.max(0.0, eSec.getDouble(k, 500.0)));
            }
        }
        enchantValues.putIfAbsent("DEFAULT", 500.0);

        firRarityMultipliers.clear();
        firRarityMultipliers.put("COMMON", 0.18);
        firRarityMultipliers.put("UNCOMMON", 0.30);
        firRarityMultipliers.put("RARE", 0.65);
        firRarityMultipliers.put("EPIC", 1.50);
        firRarityMultipliers.put("LEGENDARY", 2.25);
        firRarityMultipliers.put("ULTIMATE", 3.50);
        firRarityMultipliers.put("DEFAULT", 0.35);
        ConfigurationSection firSec = getConfig().getConfigurationSection("auto-price.fir-gear-multipliers");
        if (firSec != null) {
            for (String k : firSec.getKeys(false)) {
                firRarityMultipliers.put(k.trim().toUpperCase(Locale.ROOT), Math.max(0.01, firSec.getDouble(k, 0.35)));
            }
        }

        firSetMultipliers.clear();
        firSetMultipliers.put("RARE", 0.85);
        firSetMultipliers.put("EPIC", 1.85);
        firSetMultipliers.put("LEGENDARY", 2.75);
        firSetMultipliers.put("ULTIMATE", 4.25);
        ConfigurationSection setSec = getConfig().getConfigurationSection("auto-price.fir-set-multipliers");
        if (setSec != null) {
            for (String k : setSec.getKeys(false)) {
                firSetMultipliers.put(k.trim().toUpperCase(Locale.ROOT), Math.max(0.01, setSec.getDouble(k, 1.0)));
            }
        }

        this.firUncommonMendingBonus = Math.max(0.0, getConfig().getDouble("auto-price.fir-uncommon-mending-bonus", 0.10));

        propCacheTime.clear();
        propCacheVal.clear();
    }

    private void setupEconomyShopGUI() {
        try {
            Class<?> hookClass = Class.forName("me.gypopo.economyshopgui.api.EconomyShopGUIHook");
            Class<?> sellPriceClass = Class.forName("me.gypopo.economyshopgui.api.objects.SellPrice");
            this.esguiGetSellPrice = hookClass.getMethod("getSellPrice", OfflinePlayer.class, ItemStack.class);
            this.esguiSellPriceGetPrices = sellPriceClass.getMethod("getPrices");
            try {
                Class<?> buyPriceClass = Class.forName("me.gypopo.economyshopgui.api.objects.BuyPrice");
                this.esguiGetBuyPrice = hookClass.getMethod("getBuyPrice", OfflinePlayer.class, ItemStack.class);
                this.esguiBuyPriceGetPrices = buyPriceClass.getMethod("getPrices");
            } catch (Exception ignored) {
                // Fallback to getItemBuyPrice(Player, ItemStack) if BuyPrice class differs
                try {
                    this.esguiGetBuyPrice = hookClass.getMethod("getItemBuyPrice", Player.class, ItemStack.class);
                    this.esguiBuyPriceGetPrices = null;
                } catch (Exception ignored2) {
                    this.esguiGetBuyPrice = null;
                }
            }
            // Permission-agnostic fallbacks so items in rank-gated /shop sections (e.g. redstone, enchanting)
            // still auto-price cleanly for lower-rank players in /flea bulk sell and /orders.
            try {
                this.esguiGetItemBuyPriceGlobal = hookClass.getMethod("getItemBuyPrice", ItemStack.class);
            } catch (Exception ignored) {
                this.esguiGetItemBuyPriceGlobal = null;
            }
            try {
                this.esguiGetItemSellPriceGlobal = hookClass.getMethod("getItemSellPrice", ItemStack.class);
            } catch (Exception ignored) {
                this.esguiGetItemSellPriceGlobal = null;
            }
            this.esguiReady = true;
        } catch (Exception e) {
            this.esguiReady = false;
            getLogger().warning("EconomyShopGUIHook not available for auto-pricing: " + e.getMessage());
        }
    }

    private static final long SHOP_PRICE_CACHE_TTL_MS = 30_000L;
    private final Map<String, double[]> shopBuyCache = new ConcurrentHashMap<>();
    private final Map<String, double[]> shopSellCache = new ConcurrentHashMap<>();

    @SuppressWarnings("unchecked")
    private double getShopUnitBuyPrice(OfflinePlayer p, ItemStack sample) {
        if (!esguiReady || sample == null || sample.getType() == Material.AIR) return -1.0;
        String key = (p != null ? p.getUniqueId().toString() : "G") + ":" + itemSignature(sample);
        long now = System.currentTimeMillis();
        double[] cached = shopBuyCache.get(key);
        if (cached != null && now < cached[1]) return cached[0];
        double result = -1.0;
        try {
            ItemStack one = sample.clone();
            one.setAmount(1);
            if (esguiGetBuyPrice != null) {
                if (esguiBuyPriceGetPrices != null) {
                    Optional<?> opt = (Optional<?>) esguiGetBuyPrice.invoke(null, p, one);
                    if (opt != null && opt.isPresent()) {
                        Map<?, Double> prices = (Map<?, Double>) esguiBuyPriceGetPrices.invoke(opt.get());
                        if (prices != null && !prices.isEmpty()) {
                            for (Double val : prices.values()) {
                                if (val != null && val > 0.0) { result = val; break; }
                            }
                        }
                    }
                } else if (p instanceof Player online) {
                    Object res = esguiGetBuyPrice.invoke(null, online, one);
                    if (res instanceof Number n && n.doubleValue() > 0.0) result = n.doubleValue();
                }
            }
            if (result <= 0.0 && esguiGetItemBuyPriceGlobal != null) {
                Object res = esguiGetItemBuyPriceGlobal.invoke(null, one);
                if (res instanceof Number n && n.doubleValue() > 0.0) result = n.doubleValue();
            }
        } catch (Throwable ignored) {
        }
        if (shopBuyCache.size() > 2500) shopBuyCache.clear();
        shopBuyCache.put(key, new double[]{result, now + SHOP_PRICE_CACHE_TTL_MS});
        return result;
    }

    @SuppressWarnings("unchecked")
    private double getShopUnitSellPrice(OfflinePlayer p, ItemStack sample) {
        if (!esguiReady || sample == null || sample.getType() == Material.AIR) return -1.0;
        String key = (p != null ? p.getUniqueId().toString() : "G") + ":" + itemSignature(sample);
        long now = System.currentTimeMillis();
        double[] cached = shopSellCache.get(key);
        if (cached != null && now < cached[1]) return cached[0];
        double result = -1.0;
        try {
            ItemStack one = sample.clone();
            one.setAmount(1);
            if (esguiGetSellPrice != null) {
                Optional<?> opt = (Optional<?>) esguiGetSellPrice.invoke(null, p, one);
                if (opt != null && opt.isPresent()) {
                    Map<?, Double> prices = (Map<?, Double>) esguiSellPriceGetPrices.invoke(opt.get());
                    if (prices != null && !prices.isEmpty()) {
                        for (Double val : prices.values()) {
                            if (val != null && val > 0.0) { result = val; break; }
                        }
                    }
                }
            }
            if (result <= 0.0 && esguiGetItemSellPriceGlobal != null) {
                Object res = esguiGetItemSellPriceGlobal.invoke(null, one);
                if (res instanceof Number n && n.doubleValue() > 0.0) result = n.doubleValue();
            }
        } catch (Throwable ignored) {
        }
        if (shopSellCache.size() > 2500) shopSellCache.clear();
        shopSellCache.put(key, new double[]{result, now + SHOP_PRICE_CACHE_TTL_MS});
        return result;
    }

    private boolean setupVault() {
        if (getServer().getPluginManager().getPlugin("Vault") == null) return false;
        RegisteredServiceProvider<Economy> rsp = getServer().getServicesManager().getRegistration(Economy.class);
        if (rsp == null) return false;
        this.economy = rsp.getProvider();
        return this.economy != null;
    }

    // -------------------- Property Ownership Check (GriefDefender) --------------------

    public static final UUID STATE_SELLER_UUID = UUID.fromString("00000000-0000-0000-0000-000000000000");
    public static final String STATE_SELLER_NAME = "State";

    // External entity sellers (e.g. GrandLandCompanies): UUID -> callback receiving (buyerName, itemName, qty, gross, net)
    @FunctionalInterface
    public interface EntitySaleListener {
        void onSale(UUID sellerUuid, String buyerName, String itemName, int qty, double gross, double net);
    }
    private final Map<UUID, EntitySaleListener> entitySaleListeners = new ConcurrentHashMap<>();

    public void registerEntitySeller(UUID entityUuid, EntitySaleListener listener) {
        if (entityUuid != null && listener != null) {
            entitySaleListeners.put(entityUuid, listener);
        }
    }

    public void unregisterEntitySeller(UUID entityUuid) {
        if (entityUuid != null) {
            entitySaleListeners.remove(entityUuid);
        }
    }

    private boolean isVirtualSeller(UUID sellerUuid) {
        return STATE_SELLER_UUID.equals(sellerUuid) || entitySaleListeners.containsKey(sellerUuid);
    }

    private boolean hasActiveProperty(UUID owner) {
        if (isVirtualSeller(owner)) return true;
        if (!requireProperty) return true;
        if (getServer().getPluginManager().getPlugin("GriefDefender") == null) return true;

        long now = System.currentTimeMillis();
        Long cachedAt = propCacheTime.get(owner);
        if (cachedAt != null && (now - cachedAt) < 15_000L) {
            return Boolean.TRUE.equals(propCacheVal.get(owner));
        }

        boolean owns = false;
        try {
            List<Claim> claims = GriefDefender.getCore().getAllPlayerClaims(owner);
            if (claims != null) {
                for (Claim c : claims) {
                    if (c != null && !c.isWilderness()) {
                        owns = true;
                        break;
                    }
                }
            }
        } catch (Throwable t) {
            owns = true; // Fail open if GD API unavailable
        }

        propCacheTime.put(owner, now);
        propCacheVal.put(owner, owns);
        return owns;
    }

    private int getMaxSlotsFor(UUID uuid) {
        TraderProfile prof = getProfile(uuid);
        int rep = prof.completedSales / salesPerRep;
        return Math.min(maxSlots, baseSlots + (rep * bonusSlotsPerRep));
    }

    private int getRepLevel(UUID uuid) {
        return getProfile(uuid).completedSales / salesPerRep;
    }

    private int countActiveListings(UUID uuid) {
        int c = 0;
        for (Listing l : listings.values()) {
            if (l.seller.equals(uuid)) c++;
        }
        return c;
    }

    private TraderProfile getProfile(UUID uuid) {
        return traders.computeIfAbsent(uuid, k -> new TraderProfile());
    }

    // -------------------- Commands --------------------

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length > 0 && args[0].equalsIgnoreCase("reload")) {
            if (!sender.hasPermission("grandlandfleamarket.admin")) {
                sender.sendMessage(color("&cNo permission."));
                return true;
            }
            loadSettings();
            if (demandTracker != null) demandTracker.reload();
            if (ordersManager != null) ordersManager.reload();
            sender.sendMessage(color("&8[&6Flea Market&8] &aReloaded config.yml (require-property=" + requireProperty + ")."));
            return true;
        }

        if (!(sender instanceof Player p)) {
            sender.sendMessage("Players only.");
            return true;
        }

        if (!p.hasPermission("grandlandfleamarket.use") && !p.hasPermission("grandlandfleamarket.admin")) {
            p.sendMessage(color("&cYou don't have permission to use the Flea Market."));
            return true;
        }

        if (args.length == 0) {
            openMarketGui(p, new GuiState());
            return true;
        }

        String sub = args[0].toLowerCase(Locale.ROOT);

        if (sub.equals("sellset") || sub.equals("set") || sub.equals("bundle")) {
            if (!p.hasPermission("grandlandfleamarket.sell") && !p.hasPermission("grandlandfleamarket.admin")) {
                p.sendMessage(color("&cYou don't have permission to list items on the Flea Market."));
                return true;
            }
            if (args.length < 2) {
                openBundleSellGui(p, 0.0, null, null);
                return true;
            }
            handleSellSetCommand(p, args);
            return true;
        }

        if (sub.equals("sell") || sub.equals("list")) {
            if (!p.hasPermission("grandlandfleamarket.sell") && !p.hasPermission("grandlandfleamarket.admin")) {
                p.sendMessage(color("&cYou don't have permission to list items on the Flea Market."));
                return true;
            }
            if (args.length < 2) {
                openSellDropGui(p, null);
                return true;
            }
            handleSell(p, args[1]);
            return true;
        }

        if (sub.equals("search") || sub.equals("find")) {
            GuiState st = new GuiState();
            if (args.length >= 2) {
                st.searchQuery = String.join(" ", Arrays.copyOfRange(args, 1, args.length)).trim();
            }
            openMarketGui(p, st);
            return true;
        }

        if (sub.equals("fir") || sub.equals("raid") || sub.equals("foundinraid")) {
            GuiState st = new GuiState();
            st.category = Category.FOUND_IN_RAID;
            openMarketGui(p, st);
            return true;
        }

        if (sub.equals("seller") || sub.equals("player")) {
            if (args.length < 2) {
                p.sendMessage(color("&8[&6Flea Market&8] &eUsage: /flea seller <playerName>"));
                return true;
            }
            GuiState st = new GuiState();
            st.sellerFilter = args[1].trim();
            openMarketGui(p, st);
            return true;
        }

        if (sub.equals("my") || sub.equals("mine") || sub.equals("selling")) {
            GuiState st = new GuiState();
            st.myListingsOnly = true;
            openMarketGui(p, st);
            return true;
        }

        if (sub.equals("pickup") || sub.equals("claim") || sub.equals("collect")) {
            handlePickup(p);
            return true;
        }

        if (sub.equals("rep") || sub.equals("profile") || sub.equals("stats")) {
            TraderProfile prof = getProfile(p.getUniqueId());
            int rep = getRepLevel(p.getUniqueId());
            int cap = getMaxSlotsFor(p.getUniqueId());
            int used = countActiveListings(p.getUniqueId());
            boolean ownsProp = hasActiveProperty(p.getUniqueId());
            int nextRepIn = salesPerRep - (prof.completedSales % salesPerRep);
            p.sendMessage(color("&8&m-----------------------------------------------------"));
            p.sendMessage(color("&6&lFlea Market Trader Profile &8— &e" + p.getName()));
            p.sendMessage(color("&7• Trader Rep: &6★ " + rep + " &8(" + prof.completedSales + " sales; " + nextRepIn + " more for next Rep)"));
            p.sendMessage(color("&7• Listing Slots: &e" + used + " / " + (cap >= 100000 ? "Unlimited" : String.valueOf(cap))));
            p.sendMessage(color("&7• Total Volume Sold: &a" + formatMoney(prof.totalVolume)));
            p.sendMessage(color("&7• Property Status: " + (ownsProp ? "&aActive Claim (Listings Permanent!)" : "&cNo Claim (Claim land to activate listings)")));
            p.sendMessage(color("&8&m-----------------------------------------------------"));
            return true;
        }

        if (sub.equals("tips") || sub.equals("tip")) {
            if (demandTracker == null) {
                p.sendMessage(color("&8[&6Flea Market&8] &7Demand tips are currently unavailable."));
                return true;
            }
            boolean muted = demandTracker.toggleTipsMuted(p.getUniqueId());
            if (muted) {
                p.playSound(p.getLocation(), Sound.UI_BUTTON_CLICK, 0.7f, 0.75f);
                p.sendMessage(color("&8[&6Flea Market&8] &eMuted /flea demand tips on /sellgui, /sellhand & /sellall. Run &f/flea tips &eto turn them back on."));
            } else {
                p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.7f, 1.3f);
                p.sendMessage(color("&8[&6Flea Market&8] &aEnabled /flea demand tips on /sellgui, /sellhand & /sellall!"));
            }
            return true;
        }

        p.sendMessage(color("&8&m-----------------------------------------------------"));
        p.sendMessage(color("&6&lGrand Land Flea Market &7(/flea)"));
        p.sendMessage(color("&7• &e/flea &7— Open searchable Flea Market GUI (cheapest first!)"));
        p.sendMessage(color("&7• &e/flea sell &7— Open &aBulk Auto-Price Sell GUI &7(undercuts /flea & /shop!)"));
        p.sendMessage(color("&7• &e/flea sell <price> &7— Quick-list held item permanently (requires active claim)"));
        p.sendMessage(color("&7• &e/flea sellset <price> [name] &7— List &d2–9 items as an atomic set &7(sold together!)"));
        p.sendMessage(color("&7• &e/flea fir &7— Filter to &6✔ Found in Raid &7items &a(0% listing fee & tax!)"));
        p.sendMessage(color("&7• &e/flea search <term> &7— Search items & enchantments"));
        p.sendMessage(color("&7• &e/flea seller <name> &7— Filter by seller &8| &e/flea my &7— Manage your listings"));
        p.sendMessage(color("&7• &e/flea pickup &7— Claim returned items &8| &e/flea rep &7— View Trader Rep & slots"));
        p.sendMessage(color("&7• &e/flea tips &7— Toggle smart /flea demand tips on /sellgui & /sellall"));
        p.sendMessage(color("&8&m-----------------------------------------------------"));
        return true;
    }

    private void handleSell(Player p, String priceArg) {
        if (requireProperty && !hasActiveProperty(p.getUniqueId())) {
            p.sendMessage(color("&8[&6Flea Market&8] &cYou must own an active land claim to list items permanently on the Flea Market!"));
            p.sendMessage(color("&7Use a &eFeather &7to claim land (&e/info claims&7) — your listings stay up forever as long as you own property."));
            return;
        }

        int cap = getMaxSlotsFor(p.getUniqueId());
        int used = countActiveListings(p.getUniqueId());
        if (used >= cap) {
            p.sendMessage(color("&8[&6Flea Market&8] &cYou've reached your listing cap (&e" + used + "/" + cap + "&c). "
                + "&7Complete more sales to raise your Trader Rep for more slots!"));
            return;
        }

        ItemStack hand = p.getInventory().getItemInMainHand();
        if (hand == null || hand.getType() == Material.AIR) {
            p.sendMessage(color("&8[&6Flea Market&8] &cHold the item or stack you want to sell in your main hand!"));
            return;
        }

        double price = parsePrice(priceArg);
        if (price < minPrice || price > maxPrice) {
            p.sendMessage(color("&8[&6Flea Market&8] &cPrice must be between &e" + formatMoney(minPrice) + " &cand &e" + formatMoney(maxPrice) + "&c."));
            return;
        }

        if (ordersManager != null) {
            double[] om = ordersManager.previewExternalItem(p, hand);
            int matchQty = (int) om[0];
            if (matchQty > 0) {
                long nowMs = System.currentTimeMillis();
                Long bypassedAt = fleaOrderWarnBypass.get(p.getUniqueId());
                if (bypassedAt == null || (nowMs - bypassedAt) > 15_000L) {
                    fleaOrderWarnBypass.put(p.getUniqueId(), nowMs);
                    p.playSound(p.getLocation(), Sound.BLOCK_NOTE_BLOCK_BELL, 0.8f, 1.2f);
                    p.sendMessage(color("&8[&bBuy Orders&8] &eHold on! An open &b/order &ewants &f" + matchQty + "x "
                        + friendlyItemName(hand) + " &efor &a" + formatMoney(om[1]) + " &7(instant cash, 0% seller fee)!"));
                    p.sendMessage(color("&7Run &b/orders sell &7to fill instantly, or repeat &e/flea sell " + priceArg
                        + " &7within &f15s &7to list on /flea anyway."));
                    return;
                }
                fleaOrderWarnBypass.remove(p.getUniqueId());
            }
        }

        double effFeePct = effectiveListingFeePercent(hand);
        double feePaid = 0.0;
        if (effFeePct > 0.0) {
            double fee = round2(price * (effFeePct / 100.0));
            if (fee > 0.0) {
                if (!economy.has(p, fee)) {
                    p.sendMessage(color("&8[&6Flea Market&8] &cYou need &e" + formatMoney(fee) + " &cfor the non-refundable " + formatPercent(effFeePct) + " listing fee."));
                    return;
                }
                EconomyResponse feeResp = economy.withdrawPlayer(p, fee);
                if (!feeResp.transactionSuccess()) {
                    p.sendMessage(color("&8[&6Flea Market&8] &cFee payment failed: " + feeResp.errorMessage));
                    return;
                }
                feePaid = fee;
                recordActivityReport(p.getUniqueId(), p.getName(), "flea", "listing_fee",
                    "Flea Market", friendlyItemName(hand), hand.getAmount(), -feePaid, price, feePaid,
                    "Upfront listing fee (" + formatPercent(effFeePct) + ")");
            }
        }

        ItemStack listed = hand.clone();
        p.getInventory().setItemInMainHand(null);

        int addedSlots = addOrMergeListing(p.getUniqueId(), p.getName(), listed, price, System.currentTimeMillis());
        saveData();

        p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.7f, 1.3f);
        String feeNote = isFoundInRaid(listed)
            ? "&a0% FiR Fee! "
            : (feePaid > 0.0 ? "&7Fee: &c-" + formatMoney(feePaid) + " &7(" + formatPercent(effFeePct) + " upfront) · " : "");
        p.sendMessage(color("&8[&6Flea Market&8] &aListed &e" + listed.getAmount() + "x " + friendlyItemName(listed)
            + " &afor &e" + formatMoney(price) + " &7("
            + feeNote
            + (addedSlots == 0 ? "Merged into existing stack! " : "")
            + "Permanent while you own property! Slots: " + (used + addedSlots) + "/" + (cap >= 100000 ? "Unlimited" : cap) + ")"));
    }

    private void handlePickup(Player p) {
        List<ItemStack> box = pickupBoxes.get(p.getUniqueId());
        if (box == null || box.isEmpty()) {
            p.sendMessage(color("&8[&6Flea Market&8] &7Your Pickup Box is empty."));
            return;
        }
        int given = 0;
        List<ItemStack> remaining = new ArrayList<>();
        for (ItemStack it : box) {
            if (p.getInventory().firstEmpty() != -1) {
                p.getInventory().addItem(it);
                given++;
            } else {
                remaining.add(it);
            }
        }
        if (remaining.isEmpty()) {
            pickupBoxes.remove(p.getUniqueId());
        } else {
            pickupBoxes.put(p.getUniqueId(), remaining);
        }
        saveData();
        p.sendMessage(color("&8[&6Flea Market&8] &aClaimed &e" + given + " &aitem(s) from your Pickup Box"
            + (remaining.isEmpty() ? "!" : " &7(" + remaining.size() + " still waiting — clear inventory space).")));
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            List<String> opts = new ArrayList<>(Arrays.asList("sell", "sellset", "fir", "search", "seller", "my", "pickup", "rep", "tips"));
            if (sender.hasPermission("grandlandfleamarket.admin")) opts.add("reload");
            String pre = args[0].toLowerCase(Locale.ROOT);
            opts.removeIf(s -> !s.startsWith(pre));
            return opts;
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("seller")) {
            String pre = args[1].toLowerCase(Locale.ROOT);
            List<String> names = new ArrayList<>();
            for (Listing l : listings.values()) {
                if (!names.contains(l.sellerName) && l.sellerName.toLowerCase(Locale.ROOT).startsWith(pre)) {
                    names.add(l.sellerName);
                }
            }
            return names;
        }
        return Collections.emptyList();
    }

    // -------------------- Flea Market GUI --------------------

    private void openMarketGui(Player p, GuiState state) {
        List<Listing> filtered = getFilteredListings(p, state);
        boolean catalogMode = !state.myListingsOnly && state.itemFilterSig.isEmpty();
        List<List<Listing>> groups = buildDisplayGroups(filtered, state.myListingsOnly, catalogMode);
        int totalPages = Math.max(1, (int) Math.ceil((double) groups.size() / PAGE_SIZE));
        if (state.page >= totalPages) state.page = totalPages - 1;
        if (state.page < 0) state.page = 0;

        String title;
        if (state.myListingsOnly) {
            title = color("&6My Flea Listings &8(" + (state.page + 1) + "/" + totalPages + ")");
        } else if (!state.itemFilterSig.isEmpty()) {
            title = color("&6Buy: &e" + truncate(state.itemFilterLabel, 15) + " &8(" + (state.page + 1) + "/" + totalPages + ")");
        } else if (state.searchQuery != null && !state.searchQuery.isEmpty()) {
            title = color("&6Flea: &e" + truncate(state.searchQuery, 14) + " &8(" + (state.page + 1) + "/" + totalPages + ")");
        } else if (state.sellerFilter != null && !state.sellerFilter.isEmpty()) {
            title = color("&6Seller: &e" + truncate(state.sellerFilter, 12) + " &8(" + (state.page + 1) + "/" + totalPages + ")");
        } else {
            title = color("&6Flea Market &8[" + state.category.shortLabel + "] (" + (state.page + 1) + "/" + totalPages + ")");
        }

        FleaHolder holder = new FleaHolder(state);
        Inventory gui = Bukkit.createInventory(holder, 54, title);
        holder.gui = gui;

        int start = state.page * PAGE_SIZE;
        int end = Math.min(groups.size(), start + PAGE_SIZE);
        for (int i = start; i < end; i++) {
            List<Listing> group = groups.get(i);
            int slot = i - start;
            if (catalogMode && group.size() > 1) {
                String sig = itemSignature(group.get(0).item);
                holder.slotToCatalogSig.put(slot, sig);
                holder.slotToCatalogLabel.put(slot, friendlyItemName(group.get(0).item));
                gui.setItem(slot, buildCatalogSummaryItem(group, p));
            } else {
                List<Long> ids = new ArrayList<>(group.size());
                for (Listing gl : group) ids.add(gl.id);
                holder.slotToListingIds.put(slot, ids);
                gui.setItem(slot, buildGroupedListingDisplayItem(group, p, state.myListingsOnly));
            }
        }

        // Control Bar (Row 6: slots 45..53)
        gui.setItem(45, makeButton(state.page > 0 ? Material.ARROW : Material.GRAY_STAINED_GLASS_PANE,
            state.page > 0 ? "&e← Previous Page" : "&8First Page",
            Collections.singletonList("&7Page " + (state.page + 1) + " of " + totalPages)));

        int matchingItems = 0;
        for (Listing fl : filtered) {
            matchingItems += fl.isBundle() ? fl.bundleItems.size() : Math.max(1, fl.item.getAmount());
        }
        gui.setItem(46, makeButton(state.category.icon,
            "&bCategory: &f" + state.category.displayName,
            Arrays.asList(
                "&eRight-Click: &7Next category →",
                "&eLeft-Click: &7← Previous category",
                "&8(" + String.format(Locale.US, "%,d", matchingItems) + " matching items)"
            )));

        gui.setItem(47, makeButton(Material.HOPPER,
            "&aSort: &f" + state.sortMode.displayName,
            Arrays.asList(
                "&eRight-Click: &7Next sort →",
                "&eLeft-Click: &7← Previous sort"
            )));

        gui.setItem(48, makeButton(Material.COMPASS,
            "&eSearch Flea Market",
            Arrays.asList(
                state.searchQuery != null && !state.searchQuery.isEmpty()
                    ? "&7Active search: &f" + state.searchQuery
                    : "&7Search by item name or enchantment!",
                "&aClick to type a search word in chat"
            )));

        TraderProfile prof = getProfile(p.getUniqueId());
        int rep = getRepLevel(p.getUniqueId());
        int cap = getMaxSlotsFor(p.getUniqueId());
        int used = countActiveListings(p.getUniqueId());
        boolean ownsProp = hasActiveProperty(p.getUniqueId());
        gui.setItem(49, makeButton(Material.EMERALD,
            "&a&lSell Items / Sets &8(&6★ Rep " + rep + "&8)",
            Arrays.asList(
                "&eLeft-Click: &aBulk Auto-Price Sell GUI",
                "&eRight-Click: &dSell Anything as a Set (2–9 items)",
                (undercutPercent <= 0.0 && minUndercut <= 0.0)
                    ? "&7Auto-matches /flea & /vendor (anti-bait & floor)"
                    : "&7Auto-undercuts /flea & /shop (with anti-scam floor)",
                "&8&m------------------------",
                "&7Listing Slots: &e" + used + " / " + (cap >= 100000 ? "Unlimited" : String.valueOf(cap)),
                "&7Total Sold: &a" + formatMoney(prof.totalVolume) + " &8(" + prof.completedSales + " sales)",
                "&7Property: " + (ownsProp ? "&aActive (Listings Permanent)" : "&cNo Claim (Listings Paused)")
            )));

        gui.setItem(50, makeButton(state.myListingsOnly ? Material.LIME_DYE : Material.CHEST,
            state.myListingsOnly ? "&aViewing: Your Listings" : "&eMy Listings (" + used + ")",
            Collections.singletonList("&7Click to view or manage your listings")));

        int pickupCount = pickupBoxes.getOrDefault(p.getUniqueId(), Collections.emptyList()).size();
        gui.setItem(51, makeButton(pickupCount > 0 ? Material.ENDER_CHEST : Material.BARREL,
            pickupCount > 0 ? "&aPickup Box (" + pickupCount + " items!)" : "&7Pickup Box (Empty)",
            Collections.singletonList("&7Click to collect returned/cancelled items")));

        if (state.myListingsOnly) {
            int cntUndercut = 0, cntBump = 0, cntOverStale = 0, cntBait = 0;
            Map<String, AuditResult> auditCache = new HashMap<>();
            for (Listing ml : filtered) {
                if (ml.isBundle()) continue;
                String aKey = itemSignature(ml.item) + ":" + round2(ml.price / Math.max(1, ml.item.getAmount()));
                AuditResult ar = auditCache.computeIfAbsent(aKey, k -> auditListing(p, ml));
                switch (ar.status) {
                    case UNDERCUT -> cntUndercut++;
                    case BUMP_SELL_FLOOR, BUMP_MARKET_ROSE -> cntBump++;
                    case OVERPRICED, STALE -> cntOverStale++;
                    case BAIT_SKIP -> cntBait++;
                    default -> {}
                }
            }
            List<String> repriceLore = new ArrayList<>();
            repriceLore.add("&7Undercut: " + (cntUndercut > 0 ? "&e" + cntUndercut : "&80")
                + " &8| &7Bump Up \u25B2: " + (cntBump > 0 ? "&a" + cntBump : "&80"));
            repriceLore.add("&7Over/Stale: " + (cntOverStale > 0 ? "&6" + cntOverStale : "&80")
                + " &8| &7Manual Review: " + (cntBait > 0 ? "&c" + cntBait : "&80"));
            repriceLore.add("&8&m------------------------");
            repriceLore.add("&eLeft-Click: &aAuto-Fix Safe Listings");
            repriceLore.add("&7  &8(Prompts first if any upward fee applies!)");
            repriceLore.add("&eRight-Click: &bPrint Full Audit in Chat");
            repriceLore.add("&8(Keeps /sell floor; ignores <5% stock & custom >50% drops)");
            gui.setItem(52, makeButton(Material.GOLD_BLOCK,
                "&e&l\u21BB Price Audit & Smart Reprice",
                repriceLore));
        } else if (!state.itemFilterSig.isEmpty()) {
            gui.setItem(52, makeButton(Material.OAK_DOOR,
                "&e← Back to All Items",
                Collections.singletonList("&7Return to the main Flea Market catalog")));
        } else {
            gui.setItem(52, makeButton(Material.BARRIER,
                "&cClear All Filters",
                Collections.singletonList("&7Reset search, category & seller filters")));
        }

        gui.setItem(53, makeButton(state.page + 1 < totalPages ? Material.ARROW : Material.GRAY_STAINED_GLASS_PANE,
            state.page + 1 < totalPages ? "&eNext Page →" : "&8Last Page",
            Collections.singletonList("&7Page " + (state.page + 1) + " of " + totalPages)));

        p.openInventory(gui);
    }

    private List<Listing> getFilteredListings(Player viewer, GuiState state) {
        List<Listing> out = new ArrayList<>();
        String q = state.searchQuery != null ? state.searchQuery.toLowerCase(Locale.ROOT).trim() : "";
        String sellerQ = state.sellerFilter != null ? state.sellerFilter.toLowerCase(Locale.ROOT).trim() : "";

        for (Listing l : listings.values()) {
            if (state.myListingsOnly) {
                if (!l.seller.equals(viewer.getUniqueId())) continue;
            } else {
                // Hide listings whose seller no longer owns property (never deleted — seller can still see them in /flea my!)
                if (requireProperty && !hasActiveProperty(l.seller)) continue;
            }

            if (!sellerQ.isEmpty() && !l.sellerName.toLowerCase(Locale.ROOT).contains(sellerQ)) continue;
            if (!state.itemFilterSig.isEmpty() && !state.itemFilterSig.equals(itemSignature(l.item))) continue;
            if (state.category == Category.FOUND_IN_RAID) {
                if (!isListingFoundInRaid(l)) continue;
            } else if (state.category != Category.ALL && categorize(l.item) != state.category) {
                continue;
            }
            if (!q.isEmpty() && !matchesSearch(l, q)) continue;

            out.add(l);
        }

        switch (state.sortMode) {
            case LOWEST_PRICE -> out.sort(Comparator.comparingDouble(l -> l.price));
            case LOWEST_UNIT -> out.sort(Comparator
                .comparingDouble((Listing l) -> l.price / Math.max(1, l.item.getAmount()))
                .thenComparingDouble(l -> l.price));
            case HIGHEST_PRICE -> out.sort(Comparator
                .comparingDouble((Listing l) -> l.price / Math.max(1, l.item.getAmount())).reversed()
                .thenComparing(Comparator.comparingDouble((Listing l) -> l.price).reversed()));
            case NEWEST -> out.sort((a, b) -> Long.compare(b.createdAtMs, a.createdAtMs));
        }
        return out;
    }

    private boolean matchesSearch(Listing l, String q) {
        if (l.isBundle()) {
            if (l.bundleTitle != null && ChatColor.stripColor(l.bundleTitle).toLowerCase(Locale.ROOT).contains(q)) {
                return true;
            }
            for (ItemStack bi : l.bundleItems) {
                if (itemMatchesSearch(bi, q)) return true;
            }
            return false;
        }
        return itemMatchesSearch(l.item, q);
    }

    private boolean itemMatchesSearch(ItemStack item, String q) {
        if (item == null || item.getType() == Material.AIR) return false;
        String typeName = item.getType().name().toLowerCase(Locale.ROOT).replace('_', ' ');
        if (typeName.contains(q)) return true;
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            if (meta.hasDisplayName()) {
                String dn = ChatColor.stripColor(meta.getDisplayName()).toLowerCase(Locale.ROOT);
                if (dn.contains(q)) return true;
            }
            if (meta.hasEnchants()) {
                for (Enchantment e : meta.getEnchants().keySet()) {
                    String en = e.getName();
                    if (en != null && en.toLowerCase(Locale.ROOT).replace('_', ' ').contains(q)) return true;
                }
            }
            if (meta instanceof EnchantmentStorageMeta esm && esm.hasStoredEnchants()) {
                for (Enchantment e : esm.getStoredEnchants().keySet()) {
                    String en = e.getName();
                    if (en != null && en.toLowerCase(Locale.ROOT).replace('_', ' ').contains(q)) return true;
                }
            }
            if (meta.hasLore() && meta.getLore() != null) {
                for (String line : meta.getLore()) {
                    if (line != null && ChatColor.stripColor(line).toLowerCase(Locale.ROOT).contains(q)) return true;
                }
            }
        }
        return false;
    }

    private List<List<Listing>> buildDisplayGroups(List<Listing> sorted, boolean myListingsOnly, boolean catalogMode) {
        List<List<Listing>> out = new ArrayList<>();
        if (myListingsOnly) {
            for (Listing l : sorted) {
                out.add(Collections.singletonList(l));
            }
            return out;
        }
        if (catalogMode) {
            // Catalog View: stack ALL offers of the same item type into 1 clean slot! (Bundles stay separate)
            Map<String, List<Listing>> bySig = new LinkedHashMap<>();
            for (Listing l : sorted) {
                String sig = l.isBundle() ? ("BUNDLE#" + l.id) : itemSignature(l.item);
                bySig.computeIfAbsent(sig, k -> new ArrayList<>()).add(l);
            }
            out.addAll(bySig.values());
            return out;
        }
        // Item Offers Drill-Down View: pool all stacks at the exact same UNIT price (FIFO commodity pool!)
        Map<String, List<Listing>> byKey = new LinkedHashMap<>();
        for (Listing l : sorted) {
            String key;
            if (l.isBundle()) {
                key = "BUNDLE#" + l.id;
            } else {
                double unit = Math.max(0.01, round2(l.price / Math.max(1, l.item.getAmount())));
                key = itemSignature(l.item) + "|U:" + unit;
            }
            byKey.computeIfAbsent(key, k -> new ArrayList<>()).add(l);
        }
        for (List<Listing> grp : byKey.values()) {
            grp.sort(Comparator.comparingLong(l -> l.createdAtMs));
            out.add(grp);
        }
        return out;
    }

    private ItemStack buildCatalogSummaryItem(List<Listing> group, Player viewer) {
        Listing cheapest = group.get(0);
        double minUnit = Double.MAX_VALUE;
        double maxUnit = 0.0;
        int totalItems = 0;
        Set<UUID> uniqueSellers = new java.util.HashSet<>();
        for (Listing gl : group) {
            double u = gl.price / Math.max(1, gl.item.getAmount());
            if (u < minUnit) {
                minUnit = u;
                cheapest = gl;
            }
            if (u > maxUnit) maxUnit = u;
            totalItems += gl.item.getAmount();
            uniqueSellers.add(gl.seller);
        }

        ItemStack display = cheapest.item.clone();
        display.setAmount(1);
        ItemMeta meta = display.getItemMeta();
        if (meta != null) {
            if (isPartiallyUsedExtractionKey(cheapest.item)) {
                String kTier = getExtractionKeyTier(cheapest.item);
                int kUses = getExtractionKeyUses(cheapest.item);
                int kMax = getExtractionKeyMaxUses(kTier);
                String baseName = meta.hasDisplayName() ? meta.getDisplayName() : color("&f" + friendlyItemName(cheapest.item));
                if (!ChatColor.stripColor(baseName).contains("/" + kMax + " uses")) {
                    meta.setDisplayName(baseName + color(" &7(" + kUses + "/" + kMax + " uses)"));
                }
            }
            List<String> lore = meta.hasLore() && meta.getLore() != null
                ? new ArrayList<>(meta.getLore())
                : new ArrayList<>();
            lore.add(color("&8&m------------------------"));
            if (maxUnit > minUnit + 0.005) {
                lore.add(color("&7Price: &a&l" + formatMoney(minUnit) + "/ea"
                    + " &8(up to " + formatMoney(maxUnit) + "/ea)"));
            } else {
                lore.add(color("&7Price: &a&l" + formatMoney(minUnit) + "/ea"
                    + (cheapest.item.getAmount() > 1 ? (" &8(" + formatMoney(cheapest.price) + " / " + cheapest.item.getAmount() + "x)") : "")));
            }
            lore.add(color("&7In Stock: &b&l" + String.format(Locale.US, "%,d", totalItems)
                + " &8(" + uniqueSellers.size() + (uniqueSellers.size() == 1 ? " seller)" : " sellers)")));
            double shopBuyUnit = getShopUnitBuyPrice(viewer, cheapest.item);
            if (shopBuyUnit > 0.0) {
                lore.add(color(formatShopCompareLine(minUnit, shopBuyUnit)));
            }
            if (demandTracker != null && demandTracker.isPlainDemandItem(cheapest.item)) {
                DemandTracker.DemandSummary ds = demandTracker.getSummary(cheapest.item.getType());
                if (ds != null && ds.totalEvents >= demandTracker.getMinEvents()) {
                    double avg = ds.avgFleaUnitPrice > 0.0 ? ds.avgFleaUnitPrice : ds.avgAllUnitPrice;
                    lore.add(color("&6\uD83D\uDD25 " + demandTracker.getWindowDays() + "d Demand: &e"
                        + ds.totalEvents + " trade" + (ds.totalEvents == 1 ? "" : "s")
                        + " &8(avg " + formatMoney(avg) + "/ea)"));
                }
            }
            lore.add(color("&eClick to View Prices & Buy →"));
            meta.setLore(lore);
            display.setItemMeta(meta);
        }
        return display;
    }

    private String formatShopCompareLine(double fleaUnit, double shopUnit) {
        double pct = ((fleaUnit - shopUnit) / shopUnit) * 100.0;
        int roundedPct = (int) Math.round(Math.abs(pct));
        if (fleaUnit < shopUnit - 0.005) {
            return "&7/shop Price: &f" + formatMoney(shopUnit) + "/ea &a(-" + Math.max(1, roundedPct) + "% cheaper!)";
        }
        if (fleaUnit > shopUnit + 0.005) {
            return "&7/shop Price: &f" + formatMoney(shopUnit) + "/ea &c(+" + Math.max(1, roundedPct) + "% above /shop!)";
        }
        return "&7/shop Price: &f" + formatMoney(shopUnit) + "/ea &7(same as /shop)";
    }

    private ItemStack buildGroupedListingDisplayItem(List<Listing> group, Player viewer, boolean myListingsOnly) {
        // Pick the first non-self listing (FIFO) as the next seller to buy from; fall back to first if all are viewer's
        Listing next = group.get(0);
        if (next.isBundle()) {
            return buildBundleListingDisplayItem(next, viewer, myListingsOnly);
        }
        boolean hasBuyable = false;
        int totalStock = 0;
        int buyableStock = 0;
        Set<UUID> uniqueSellers = new java.util.HashSet<>();
        for (Listing gl : group) {
            uniqueSellers.add(gl.seller);
            totalStock += gl.item.getAmount();
            if (!gl.seller.equals(viewer.getUniqueId())) {
                buyableStock += gl.item.getAmount();
                if (!hasBuyable) {
                    next = gl;
                    hasBuyable = true;
                }
            }
        }

        int maxStack = Math.max(1, next.item.getMaxStackSize());
        double unitPrice = Math.max(0.01, round2(next.price / Math.max(1, next.item.getAmount())));

        ItemStack display = next.item.clone();
        if (!myListingsOnly && maxStack > 1) {
            display.setAmount(Math.min(maxStack, Math.max(1, hasBuyable ? buyableStock : totalStock)));
        }
        ItemMeta meta = display.getItemMeta();
        if (meta != null) {
            if (isPartiallyUsedExtractionKey(next.item)) {
                String kTier = getExtractionKeyTier(next.item);
                int kUses = getExtractionKeyUses(next.item);
                int kMax = getExtractionKeyMaxUses(kTier);
                String baseName = meta.hasDisplayName() ? meta.getDisplayName() : color("&f" + friendlyItemName(next.item));
                if (!ChatColor.stripColor(baseName).contains("/" + kMax + " uses")) {
                    meta.setDisplayName(baseName + color(" &7(" + kUses + "/" + kMax + " uses)"));
                }
            }
            List<String> lore = meta.hasLore() && meta.getLore() != null
                ? new ArrayList<>(meta.getLore())
                : new ArrayList<>();
            lore.add(color("&8&m------------------------"));
            if (!myListingsOnly && maxStack > 1 && totalStock > 1) {
                int refStack = Math.min(maxStack, hasBuyable ? buyableStock : totalStock);
                double stackPrice = round2(unitPrice * refStack);
                lore.add(color("&7Price: &a&l" + formatMoney(unitPrice) + "/ea"
                    + (refStack > 1 ? (" &8(" + formatMoney(stackPrice) + " / " + refStack + "x)") : "")));
                lore.add(color("&7In Stock: &b&l" + String.format(Locale.US, "%,d", totalStock)
                    + (hasBuyable && buyableStock < totalStock ? (" &8(" + String.format(Locale.US, "%,d", buyableStock) + " buyable)") : "")));
            } else {
                lore.add(color("&7Price: &a&l" + formatMoney(next.price)
                    + (next.item.getAmount() > 1 ? (" &8(" + formatMoney(unitPrice) + "/ea)") : "")));
                if (!myListingsOnly) {
                    lore.add(color("&7In Stock: &b&l" + String.format(Locale.US, "%,d", Math.max(1, totalStock))));
                }
            }
            double shopBuyUnit = getShopUnitBuyPrice(viewer, next.item);
            if (shopBuyUnit > 0.0) {
                lore.add(color(formatShopCompareLine(unitPrice, shopBuyUnit)));
            }
            if (demandTracker != null && demandTracker.isPlainDemandItem(next.item)) {
                DemandTracker.DemandSummary ds = demandTracker.getSummary(next.item.getType());
                if (ds != null && ds.totalEvents >= demandTracker.getMinEvents()) {
                    double avg = ds.avgFleaUnitPrice > 0.0 ? ds.avgFleaUnitPrice : ds.avgAllUnitPrice;
                    lore.add(color("&6\uD83D\uDD25 " + demandTracker.getWindowDays() + "d Demand: &e"
                        + ds.totalEvents + " trade" + (ds.totalEvents == 1 ? "" : "s")
                        + " &8(avg " + formatMoney(avg) + "/ea)"));
                }
            }
            if (uniqueSellers.size() > 1) {
                lore.add(color("&7Next Seller: &e" + next.sellerName + " &8(&6★ Rep " + getRepLevel(next.seller)
                    + "&8, " + uniqueSellers.size() + " sellers)"));
            } else {
                lore.add(color("&7Seller: &e" + next.sellerName + " &8(&6★ Rep " + getRepLevel(next.seller) + "&8)"));
            }
            boolean allMine = !hasBuyable;
            if (allMine) {
                boolean active = !requireProperty || hasActiveProperty(next.seller);
                if (!active) {
                    lore.add(color("&cPAUSED — Claim land to re-activate!"));
                }
                if (myListingsOnly) {
                    AuditResult ar = auditListing(viewer, next);
                    switch (ar.status) {
                        case BUMP_SELL_FLOOR -> {
                            lore.add(color("&a\u25B2 Below /sell Floor! &7Suggest: &e" + formatMoney(ar.suggestedTotal)));
                        }
                        case BUMP_MARKET_ROSE -> {
                            lore.add(color("&a\u25B2 Underpriced! &7Market rose — suggest: &e" + formatMoney(ar.suggestedTotal)));
                        }
                        case UNDERCUT -> {
                            lore.add(color("&e\u26A0 Undercut! &7Real low: &a" + formatMoney(ar.marketUnit) + "/ea"));
                        }
                        case BAIT_SKIP -> {
                            lore.add(color("&c\u26A0 Extreme Drop! &7Drop >50% — review manually!"));
                        }
                        case OVERPRICED -> {
                            long ageDays = (System.currentTimeMillis() - next.createdAtMs) / 86_400_000L;
                            long daysLeft = Math.max(0L, overpriceReturnDays - ageDays);
                            if (ageDays >= staleWarnDays) {
                                lore.add(color("&c\u26A0 Overpriced (" + ageDays + "d old) — returns in " + daysLeft + "d!"));
                            } else {
                                lore.add(color("&6\u26A0 Overpriced (>2x market)"));
                            }
                        }
                        case STALE -> {
                            long ageDays = (System.currentTimeMillis() - next.createdAtMs) / 86_400_000L;
                            lore.add(color("&6\u26A0 Stale (" + ageDays + "d unsold) — suggest: &e" + formatMoney(ar.suggestedTotal)));
                        }
                        default -> lore.add(color("&a\u2714 Competitively Priced"));
                    }
                    lore.add(color("&eRight-Click: &fEdit Price Manually"));
                    lore.add(color("&cLeft-Click: &7Cancel & Reclaim"));
                } else {
                    lore.add(color("&7Your Listing &8(Cancel/Edit in /flea my)"));
                }
            } else {
                if (buyableStock > 1 && maxStack > 1) {
                    lore.add(color("&aClick to Choose Quantity &8(1 – " + String.format(Locale.US, "%,d", buyableStock) + ")"));
                } else {
                    lore.add(color("&aClick to Buy Now"));
                }
            }
            meta.setLore(lore);
            display.setItemMeta(meta);
        }
        return display;
    }

    // -------------------- GUI Click, Drag, Chat Search & Join Events --------------------

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onGuiClick(InventoryClickEvent event) {
        Inventory top = event.getView().getTopInventory();
        if (!(top.getHolder() instanceof FleaHolder holder)) return;

        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player p)) return;
        if (isUiButton(p.getItemOnCursor())) p.setItemOnCursor(null);
        if (event.getClickedInventory() != top) return;

        int slot = event.getSlot();
        GuiState st = holder.state;

        // Control Bar Buttons
        if (slot == 45) {
            if (st.page > 0) {
                st.page--;
                openMarketGui(p, st);
            }
            return;
        }
        if (slot == 53) {
            st.page++;
            openMarketGui(p, st);
            return;
        }
        if (slot == 46) {
            st.category = event.isRightClick() ? st.category.next() : st.category.prev();
            st.page = 0;
            openMarketGui(p, st);
            return;
        }
        if (slot == 47) {
            st.sortMode = event.isRightClick() ? st.sortMode.next() : st.sortMode.prev();
            st.page = 0;
            openMarketGui(p, st);
            return;
        }
        if (slot == 48) {
            pendingSearch.put(p.getUniqueId(), st);
            p.closeInventory();
            p.sendMessage(color("&8[&6Flea Market&8] &eType your search term in chat &7(e.g. &fmending&7, &fdiamond&7, &fdebris&7) — or type &fcancel&7 / &fclear&7."));
            return;
        }
        if (slot == 49) {
            if (!p.hasPermission("grandlandfleamarket.sell") && !p.hasPermission("grandlandfleamarket.admin")) {
                p.sendMessage(color("&cYou don't have permission to list items on the Flea Market."));
                return;
            }
            if (event.isRightClick()) {
                Bukkit.getScheduler().runTask(this, () -> openBundleSellGui(p, 0.0, null, null));
            } else {
                Bukkit.getScheduler().runTask(this, () -> openSellDropGui(p, null));
            }
            return;
        }
        if (slot == 50) {
            st.myListingsOnly = !st.myListingsOnly;
            st.page = 0;
            openMarketGui(p, st);
            return;
        }
        if (slot == 51) {
            handlePickup(p);
            openMarketGui(p, st);
            return;
        }
        if (slot == 52) {
            if (st.myListingsOnly) {
                if (event.isRightClick()) {
                    printPriceAuditReport(p);
                } else {
                    handleSmartRepriceClick(p, st);
                }
            } else if (!st.itemFilterSig.isEmpty()) {
                st.itemFilterSig = "";
                st.itemFilterLabel = "";
                st.page = 0;
                openMarketGui(p, st);
            } else {
                openMarketGui(p, new GuiState());
            }
            return;
        }
        if (slot >= 45) return;

        // Catalog Summary Slot Click -> drill into all offers for this item type!
        String catalogSig = holder.slotToCatalogSig.get(slot);
        if (catalogSig != null) {
            st.itemFilterSig = catalogSig;
            st.itemFilterLabel = holder.slotToCatalogLabel.getOrDefault(slot, "Item");
            st.page = 0;
            p.playSound(p.getLocation(), Sound.UI_BUTTON_CLICK, 0.7f, 1.15f);
            openMarketGui(p, st);
            return;
        }

        // Listing Slot Click (0..44) — picks oldest non-self FIFO listing in the stacked group!
        List<Long> groupIds = holder.slotToListingIds.get(slot);
        if (groupIds == null || groupIds.isEmpty()) return;

        Listing l = null;
        Long listingId = null;
        // Prefer buying another player's oldest active listing in this price group
        for (Long gid : groupIds) {
            Listing cand = listings.get(gid);
            if (cand != null && !cand.seller.equals(p.getUniqueId())) {
                l = cand;
                listingId = gid;
                break;
            }
        }
        // If all offers in this group belong to the clicking player, pick their oldest one to cancel
        if (l == null) {
            for (Long gid : groupIds) {
                Listing cand = listings.get(gid);
                if (cand != null) {
                    l = cand;
                    listingId = gid;
                    break;
                }
            }
        }
        if (l == null || listingId == null) {
            p.sendMessage(color("&8[&6Flea Market&8] &cThat listing was just purchased or removed!"));
            openMarketGui(p, st);
            return;
        }

        // Bundle / Set listings always open the read-only Set Preview & Buy GUI (never split!)
        if (l.isBundle()) {
            final Listing bundleListing = l;
            p.playSound(p.getLocation(), Sound.UI_BUTTON_CLICK, 0.7f, 1.15f);
            Bukkit.getScheduler().runTask(this, () -> openBundlePreviewGui(p, bundleListing, st));
            return;
        }

        // Never accidentally cancel your own listing from the public Buy/Browse screen!
        boolean isOwner = l.seller.equals(p.getUniqueId());
        if (isOwner && !st.myListingsOnly) {
            p.playSound(p.getLocation(), Sound.ENTITY_VILLAGER_NO, 0.7f, 1.0f);
            p.sendMessage(color("&8[&6Flea Market&8] &eYou can't buy your own listing! &7Use &f/flea my &7(My Listings) to cancel it."));
            return;
        }
        boolean adminRemove = !isOwner && p.hasPermission("grandlandfleamarket.admin") && event.isShiftClick() && event.isRightClick();
        if (isOwner && st.myListingsOnly && event.isRightClick()) {
            AuditResult ar = auditListing(p, l);
            pendingListingEdits.put(p.getUniqueId(), new PendingListingEdit(listingId, st));
            final Listing editRef = l;
            Bukkit.getScheduler().runTask(this, () -> {
                p.closeInventory();
                p.sendMessage(color("&8[&6Flea Market&8] &eType new TOTAL price for &f"
                    + editRef.item.getAmount() + "x " + friendlyItemName(editRef.item)
                    + " &7(current: &a" + formatMoney(editRef.price) + "&7"
                    + (ar.suggestedTotal > 0.0 && Math.abs(ar.suggestedTotal - editRef.price) >= 0.01
                        ? ", suggested: &e" + formatMoney(ar.suggestedTotal) + "&7" : "")
                    + ", or type &fcancel&7):"));
            });
            return;
        }
        if (isOwner || adminRemove) {
            listings.remove(listingId);
            if (isOwner && p.getInventory().firstEmpty() != -1) {
                p.getInventory().addItem(l.item.clone());
                p.sendMessage(color("&8[&6Flea Market&8] &eCancelled listing and returned &f" + l.item.getAmount() + "x " + friendlyItemName(l.item) + "&e."));
            } else {
                pickupBoxes.computeIfAbsent(l.seller, k -> new ArrayList<>()).add(l.item.clone());
                p.sendMessage(color("&8[&6Flea Market&8] &eListing removed — item placed in "
                    + (isOwner ? "your" : (l.sellerName + "'s")) + " &f/flea pickup &ebox."));
            }
            saveData();
            p.playSound(p.getLocation(), Sound.UI_BUTTON_CLICK, 0.7f, 1.0f);
            openMarketGui(p, st);
            return;
        }

        // Purchase Flow: for stackable pools with >1 item, open the Buy Quantity Picker GUI!
        int maxStack = Math.max(1, l.item.getMaxStackSize());
        int buyableStock = 0;
        for (Long gid : groupIds) {
            Listing cand = listings.get(gid);
            if (cand != null && !cand.seller.equals(p.getUniqueId())) {
                buyableStock += cand.item.getAmount();
            }
        }
        if (buyableStock > 1 && maxStack > 1) {
            final List<Long> poolCopy = new ArrayList<>(groupIds);
            p.playSound(p.getLocation(), Sound.UI_BUTTON_CLICK, 0.7f, 1.15f);
            Bukkit.getScheduler().runTask(this, () -> openBuyPickerGui(p, poolCopy, st));
            return;
        }
        executePoolPurchase(p, groupIds, l.item.getAmount(), st);
    }

    private void openBuyPickerGui(Player p, List<Long> poolIds, GuiState returnState) {
        List<Listing> activePool = new ArrayList<>();
        int totalAvail = 0;
        for (Long id : poolIds) {
            Listing cand = listings.get(id);
            if (cand != null && cand.item.getAmount() > 0 && !cand.seller.equals(p.getUniqueId())) {
                activePool.add(cand);
                totalAvail += cand.item.getAmount();
            }
        }
        if (activePool.isEmpty() || totalAvail <= 0) {
            p.sendMessage(color("&8[&6Flea Market&8] &cThose listings were just purchased or removed!"));
            openMarketGui(p, returnState);
            return;
        }

        Listing sample = activePool.get(0);
        int maxStack = Math.max(1, sample.item.getMaxStackSize());
        double unitPrice = Math.max(0.01, round2(sample.price / Math.max(1, sample.item.getAmount())));
        String itemName = friendlyItemName(sample.item);

        double shopBuyUnit = getShopUnitBuyPrice(p, sample.item);
        boolean cheaperAtVendor = shopBuyUnit > 0.0 && shopBuyUnit < unitPrice - 0.005;
        BuyPickerHolder holder = new BuyPickerHolder(poolIds, returnState, totalAvail, unitPrice, itemName, sample.item.clone(), cheaperAtVendor);
        Inventory gui = Bukkit.createInventory(holder, 27, color("&6Buy &e" + truncate(itemName, 16) + " &8(" + formatMoney(unitPrice) + "/ea)"));
        holder.gui = gui;

        ItemStack filler = makeButton(Material.GRAY_STAINED_GLASS_PANE, " ", Collections.emptyList());
        for (int i = 0; i < 27; i++) gui.setItem(i, filler);

        Map<String, Integer> sellerCounts = new LinkedHashMap<>();
        for (Listing cand : activePool) {
            sellerCounts.merge(cand.sellerName, cand.item.getAmount(), Integer::sum);
        }

        // Center Item Preview (slot 4)
        ItemStack preview = sample.item.clone();
        preview.setAmount(1);
        ItemMeta pm = preview.getItemMeta();
        if (pm != null) {
            List<String> plore = pm.hasLore() && pm.getLore() != null ? new ArrayList<>(pm.getLore()) : new ArrayList<>();
            plore.add(color("&8&m------------------------"));
            plore.add(color("&7Unit Price: &a&l" + formatMoney(unitPrice) + "/ea"));
            double shopBuy = getShopUnitBuyPrice(p, sample.item);
            if (shopBuy > 0.0) {
                plore.add(color(formatShopCompareLine(unitPrice, shopBuy)));
            }
            plore.add(color("&7In Stock: &b&l" + String.format(Locale.US, "%,d", totalAvail)));
            if (sellerCounts.size() == 1) {
                plore.add(color("&7Seller: &e" + sample.sellerName + " &8(&6\u2605 Rep " + getRepLevel(sample.seller) + "&8)"));
            } else {
                plore.add(color("&7Next Seller: &e" + sample.sellerName + " &8(&6\u2605 Rep " + getRepLevel(sample.seller) + "&8)"));
                plore.add(color("&7Pool Sellers (&f" + sellerCounts.size() + "&7):"));
                int shown = 0;
                for (Map.Entry<String, Integer> se : sellerCounts.entrySet()) {
                    if (shown >= 5) {
                        plore.add(color("  &8... +" + (sellerCounts.size() - shown) + " more"));
                        break;
                    }
                    plore.add(color("  &8\u2022 &e" + se.getKey() + " &7(\u00d7" + String.format(Locale.US, "%,d", se.getValue()) + ")"));
                    shown++;
                }
            }
            pm.setLore(plore);
            preview.setItemMeta(pm);
        }
        gui.setItem(4, preview);

        // Quantity Preset Buttons (Row 2: slots 10..16)
        addBuyOption(gui, holder, 10, 1, Material.LIME_STAINED_GLASS_PANE, unitPrice, activePool);
        if (totalAvail >= 8) addBuyOption(gui, holder, 11, 8, Material.LIME_STAINED_GLASS_PANE, unitPrice, activePool);
        if (totalAvail >= 16) addBuyOption(gui, holder, 12, 16, Material.LIME_STAINED_GLASS_PANE, unitPrice, activePool);
        if (totalAvail >= 32) addBuyOption(gui, holder, 13, 32, Material.LIME_STAINED_GLASS_PANE, unitPrice, activePool);

        int stackAmt = Math.min(maxStack, totalAvail);
        if (stackAmt > 1 && stackAmt != 8 && stackAmt != 16 && stackAmt != 32) {
            addBuyOption(gui, holder, 14, stackAmt, Material.EMERALD_BLOCK, unitPrice, activePool);
        } else if (totalAvail >= maxStack) {
            addBuyOption(gui, holder, 14, maxStack, Material.EMERALD_BLOCK, unitPrice, activePool);
        }

        // Custom Quantity Button (slot 16)
        gui.setItem(16, makeButton(Material.OAK_SIGN, "&e&lCustom Amount",
            Arrays.asList(
                "&7Click to type any quantity in chat!",
                "&7Available: &b1 – " + String.format(Locale.US, "%,d", totalAvail)
            )));

        // One-click jump to Buy Order (slot 20)
        if (ordersManager != null && (p.hasPermission("grandlandfleamarket.orders")
            || p.hasPermission("grandlandfleamarket.use")
            || p.hasPermission("grandlandfleamarket.admin"))) {
            gui.setItem(20, makeButton(Material.WRITABLE_BOOK,
                "&b&l★ Bid Lower via /order",
                Arrays.asList(
                    "&7Post a Buy Order for &f" + itemName,
                    "&7Auto-prices at live /vendor sell +25%",
                    "&eClick to open Create Order →"
                )));
        }

        // Back Button (slot 22)
        gui.setItem(22, makeButton(Material.ARROW, "&e← Back to Flea Market",
            Collections.singletonList("&7Cancel without buying")));

        // One-click jump to cheaper /vendor (slot 24)
        if (cheaperAtVendor) {
            int savePct = (int) Math.max(1, Math.round(((unitPrice - shopBuyUnit) / unitPrice) * 100.0));
            gui.setItem(24, makeButton(Material.GOLD_INGOT,
                "&6&l★ Buy Cheaper at /vendor!",
                Arrays.asList(
                    "&7/vendor Buy: &a" + formatMoney(shopBuyUnit) + "/ea",
                    "&7Save &a-" + savePct + "% &7vs this /flea listing!",
                    "&eClick to open /vendor →"
                )));
        }

        p.openInventory(gui);
    }

    private void addBuyOption(Inventory gui, BuyPickerHolder holder, int slot, int qty, Material mat, double unitPrice, List<Listing> activePool) {
        double est = round2(unitPrice * qty);
        holder.slotToQty.put(slot, qty);
        Map<String, Integer> fill = new LinkedHashMap<>();
        int rem = qty;
        for (Listing cand : activePool) {
            if (rem <= 0) break;
            int take = Math.min(rem, cand.item.getAmount());
            if (take <= 0) continue;
            fill.merge(cand.sellerName, take, Integer::sum);
            rem -= take;
        }
        List<String> lore = new ArrayList<>();
        lore.add("&7Total Cost: &a" + formatMoney(est));
        lore.add("&7Unit Price: &f" + formatMoney(unitPrice) + "/ea");
        if (fill.size() == 1) {
            lore.add("&7Seller: &e" + fill.keySet().iterator().next());
        } else if (fill.size() > 1) {
            StringBuilder sb = new StringBuilder("&7Sellers: ");
            int shown = 0;
            for (Map.Entry<String, Integer> fe : fill.entrySet()) {
                if (shown >= 3) {
                    sb.append("&8, +").append(fill.size() - shown).append(" more");
                    break;
                }
                if (shown > 0) sb.append("&8, ");
                sb.append("&e").append(fe.getKey()).append(" &7(\u00d7").append(fe.getValue()).append(")");
                shown++;
            }
            lore.add(sb.toString());
        }
        lore.add("&eClick to purchase!");
        ItemStack btn = makeButton(mat, "&a&lBuy " + qty + "x", lore);
        btn.setAmount(Math.min(64, Math.max(1, qty)));
        gui.setItem(slot, btn);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onBuyPickerClick(InventoryClickEvent event) {
        Inventory top = event.getView().getTopInventory();
        if (!(top.getHolder() instanceof BuyPickerHolder holder)) return;
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player p)) return;
        if (event.getClickedInventory() != top) return;

        int slot = event.getSlot();
        if (slot == 20 && ordersManager != null) {
            p.playSound(p.getLocation(), Sound.UI_BUTTON_CLICK, 0.8f, 1.25f);
            Bukkit.getScheduler().runTask(this, () -> ordersManager.openCreateForItem(p, holder.sampleItem));
            return;
        }
        if (slot == 24 && holder.cheaperAtVendor) {
            p.playSound(p.getLocation(), Sound.UI_BUTTON_CLICK, 0.8f, 1.25f);
            Bukkit.getScheduler().runTask(this, () -> {
                p.closeInventory();
                p.performCommand("vendor");
            });
            return;
        }
        if (slot == 22) {
            p.playSound(p.getLocation(), Sound.UI_BUTTON_CLICK, 0.7f, 0.9f);
            Bukkit.getScheduler().runTask(this, () -> openMarketGui(p, holder.returnState));
            return;
        }
        if (slot == 16) {
            pendingCustomBuys.put(p.getUniqueId(), new PendingCustomBuy(new ArrayList<>(holder.poolIds), holder.returnState));
            Bukkit.getScheduler().runTask(this, () -> {
                p.closeInventory();
                p.sendMessage(color("&8[&6Flea Market&8] &eType how many &f" + holder.itemName
                    + " &eto buy &7(1–" + String.format(Locale.US, "%,d", holder.totalAvail)
                    + " @ " + formatMoney(holder.unitPrice) + "/ea, or type &fcancel&7):"));
            });
            return;
        }
        Integer qty = holder.slotToQty.get(slot);
        if (qty != null && qty > 0) {
            Bukkit.getScheduler().runTask(this, () -> executePoolPurchase(p, holder.poolIds, qty, holder.returnState));
        }
    }

    private void executePoolPurchase(Player p, List<Long> poolIds, int requestedQty, GuiState st) {
        List<Listing> activePool = new ArrayList<>();
        int totalAvailable = 0;
        for (Long id : poolIds) {
            Listing l = listings.get(id);
            if (l != null && l.item.getAmount() > 0 && !l.seller.equals(p.getUniqueId())) {
                activePool.add(l);
                totalAvailable += l.item.getAmount();
            }
        }
        if (activePool.isEmpty() || totalAvailable <= 0) {
            p.sendMessage(color("&8[&6Flea Market&8] &cThose listings were just purchased or removed!"));
            openMarketGui(p, st);
            return;
        }

        int targetQty = Math.max(1, Math.min(totalAvailable, requestedQty));
        ItemStack template = activePool.get(0).item.clone();
        int maxStack = Math.max(1, template.getMaxStackSize());
        int slotsNeeded = (int) Math.ceil((double) targetQty / maxStack);

        int emptySlots = 0;
        for (ItemStack invItem : p.getInventory().getStorageContents()) {
            if (invItem == null || invItem.getType() == Material.AIR) emptySlots++;
        }
        if (emptySlots < slotsNeeded) {
            p.sendMessage(color("&8[&6Flea Market&8] &cClear at least &e" + slotsNeeded
                + " &cempty inventory slot(s) before buying &e" + String.format(Locale.US, "%,d", targetQty) + "x&c!"));
            openMarketGui(p, st);
            return;
        }

        // Dry-run FIFO slice calculation across all listings in this price pool
        List<Listing> sliceListings = new ArrayList<>();
        List<Integer> sliceQtys = new ArrayList<>();
        List<Boolean> sliceFulls = new ArrayList<>();
        List<Double> sliceCharges = new ArrayList<>();

        int remaining = targetQty;
        double totalCharge = 0.0;
        for (Listing l : activePool) {
            if (remaining <= 0) break;
            int totalQty = l.item.getAmount();
            int take = Math.min(totalQty, remaining);
            boolean full = (take >= totalQty);
            double charge = full ? l.price : Math.max(0.01, round2(l.price * ((double) take / totalQty)));
            sliceListings.add(l);
            sliceQtys.add(take);
            sliceFulls.add(full);
            sliceCharges.add(charge);
            totalCharge = round2(totalCharge + charge);
            remaining -= take;
        }

        if (!economy.has(p, totalCharge)) {
            p.sendMessage(color("&8[&6Flea Market&8] &cYou need &e" + formatMoney(totalCharge)
                + " &cto buy &e" + String.format(Locale.US, "%,d", targetQty) + "x&c."));
            openMarketGui(p, st);
            return;
        }

        EconomyResponse withdraw = economy.withdrawPlayer(p, totalCharge);
        if (!withdraw.transactionSuccess()) {
            p.sendMessage(color("&cPayment failed: " + withdraw.errorMessage));
            return;
        }

        // Pay each seller their exact FIFO share & update/remove listings
        Map<UUID, Double> sellerPayouts = new LinkedHashMap<>();
        Map<UUID, Double> sellerGross = new LinkedHashMap<>();
        Map<UUID, Integer> sellerItemsSold = new LinkedHashMap<>();
        for (int i = 0; i < sliceListings.size(); i++) {
            Listing l = sliceListings.get(i);
            int take = sliceQtys.get(i);
            boolean full = sliceFulls.get(i);
            double charge = sliceCharges.get(i);
            double effectiveTax = isFoundInRaid(l.item) ? 0.0 : saleTaxPercent;
            double sellerGets = round2(charge * (1.0 - (effectiveTax / 100.0)));

            if (STATE_SELLER_UUID.equals(l.seller)) {
                routeStateProceedsToGov("State Quarry", "Sold " + take + "x " + l.item.getType().name() + " to " + p.getName(), sellerGets);
            } else {
                EntitySaleListener listener = entitySaleListeners.get(l.seller);
                if (listener != null) {
                    try {
                        listener.onSale(l.seller, p.getName(), l.item.getType().name(), take, charge, sellerGets);
                    } catch (Throwable t) {
                        getLogger().warning("EntitySaleListener error: " + t.getMessage());
                    }
                } else {
                    OfflinePlayer seller = Bukkit.getOfflinePlayer(l.seller);
                    economy.depositPlayer(seller, sellerGets);
                }
            }

            if (full) {
                listings.remove(l.id);
            } else {
                l.item.setAmount(l.item.getAmount() - take);
                l.price = Math.max(0.01, round2(l.price - charge));
                l.highestFeeBasisPrice = Math.max(l.price, round2(l.highestFeeBasisPrice - charge));
            }

            TraderProfile prof = getProfile(l.seller);
            if (full) prof.completedSales++;
            prof.totalVolume = round2(prof.totalVolume + charge);
            if (demandTracker != null) {
                demandTracker.recordFleaSale(template, take, charge);
            }

            sellerPayouts.merge(l.seller, sellerGets, (a, b) -> round2(a + b));
            sellerGross.merge(l.seller, charge, (a, b) -> round2(a + b));
            sellerItemsSold.merge(l.seller, take, Integer::sum);
        }

        // Deliver purchased items in clean max-stack chunks
        int toGive = targetQty;
        while (toGive > 0) {
            int chunk = Math.min(maxStack, toGive);
            ItemStack give = template.clone();
            give.setAmount(chunk);
            returnItemSafely(p, give);
            toGive -= chunk;
        }

        // Notify each seller (or record offline earnings)
        boolean firItem = isFoundInRaid(template);
        String itemLabel = friendlyItemName(template);
        for (Map.Entry<UUID, Double> e : sellerPayouts.entrySet()) {
            UUID sid = e.getKey();
            double earned = e.getValue();
            double gross = sellerGross.getOrDefault(sid, earned);
            double taxPaid = Math.max(0.0, round2(gross - earned));
            int qtySold = sellerItemsSold.getOrDefault(sid, 0);
            OfflinePlayer sellerOp = Bukkit.getOfflinePlayer(sid);
            boolean reported = recordActivityReport(
                sid, sellerOp.getName(), "flea", "sale", p.getName(),
                itemLabel, qtySold, earned, gross, taxPaid,
                firItem ? "0% FiR Tax" : ""
            );
            Player onlineSeller = Bukkit.getPlayer(sid);
            if (onlineSeller != null && onlineSeller.isOnline()) {
                String firNote = firItem ? " &a(0% FiR Tax!)" : "";
                onlineSeller.sendMessage(color("&8[&6Flea Market&8] &e" + p.getName() + " &abought &e"
                    + String.format(Locale.US, "%,d", qtySold) + "x " + itemLabel
                    + " &afrom your listings for &e+" + formatMoney(earned) + firNote + "&a!"));
                onlineSeller.playSound(onlineSeller.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.7f, 1.2f);
            } else if (!reported) {
                TraderProfile prof = getProfile(sid);
                prof.offlineEarned = round2(prof.offlineEarned + earned);
                prof.offlineSales++;
            }
        }

        saveData();
        p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.8f, 1.3f);
        p.sendMessage(color("&8[&6Flea Market&8] &aBought &e" + String.format(Locale.US, "%,d", targetQty)
            + "x " + friendlyItemName(template) + " &afor &e" + formatMoney(totalCharge) + "&a!"));

        // Stay in the Buy Quantity Picker if this price pool still has stock left so players can click 64 again!
        if (maxStack > 1) {
            List<Long> remainingPoolIds = new ArrayList<>();
            int remainingStock = 0;
            for (Long id : poolIds) {
                Listing rem = listings.get(id);
                if (rem != null && rem.item.getAmount() > 0 && !rem.seller.equals(p.getUniqueId())) {
                    remainingPoolIds.add(id);
                    remainingStock += rem.item.getAmount();
                }
            }
            if (!remainingPoolIds.isEmpty() && remainingStock > 0) {
                openBuyPickerGui(p, remainingPoolIds, st);
                return;
            }
        }
        openMarketGui(p, st);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onGuiDrag(InventoryDragEvent event) {
        Inventory top = event.getView().getTopInventory();
        if (top.getHolder() instanceof FleaHolder || top.getHolder() instanceof SellReviewHolder || top.getHolder() instanceof FleaOrderInterceptHolder || top.getHolder() instanceof BuyPickerHolder || top.getHolder() instanceof BundlePreviewHolder || top.getHolder() instanceof RepriceConfirmHolder) {
            event.setCancelled(true);
            return;
        }
        if (top.getHolder() instanceof BundleSellHolder) {
            for (int rawSlot : event.getRawSlots()) {
                if (rawSlot >= 9 && rawSlot < 27) {
                    event.setCancelled(true);
                    return;
                }
            }
            return;
        }
        if (top.getHolder() instanceof SellDropHolder) {
            for (int rawSlot : event.getRawSlots()) {
                if (rawSlot >= PAGE_SIZE && rawSlot < 54) {
                    event.setCancelled(true);
                    return;
                }
            }
        }
    }

    // -------------------- Bulk Sell GUI (Drop Box -> Auto-Price Review -> Confirm) --------------------

    private void openSellDropGui(Player p, List<ItemStack> prefill) {
        if (requireProperty && !hasActiveProperty(p.getUniqueId())) {
            p.sendMessage(color("&8[&6Flea Market&8] &cYou must own an active land claim to list items permanently on the Flea Market!"));
            p.sendMessage(color("&7Use a &eFeather &7to claim land (&e/info claims&7) — your listings stay up forever as long as you own property."));
            return;
        }
        int cap = getMaxSlotsFor(p.getUniqueId());
        int used = countActiveListings(p.getUniqueId());
        int avail = Math.max(0, cap - used);
        if (avail <= 0) {
            p.sendMessage(color("&8[&6Flea Market&8] &cYou've reached your listing cap (&e" + used + "/" + cap + "&c). "
                + "&7Complete more sales to raise your Trader Rep for more slots!"));
            return;
        }

        SellDropHolder holder = new SellDropHolder();
        Inventory gui = Bukkit.createInventory(holder, 54, color("&6Flea Bulk Sell &8— Drop Items"));
        holder.gui = gui;

        if (prefill != null) {
            int slot = 0;
            for (ItemStack it : prefill) {
                if (slot >= PAGE_SIZE) break;
                if (it != null && it.getType() != Material.AIR) {
                    gui.setItem(slot++, it.clone());
                }
            }
        }

        ItemStack filler = makeButton(Material.GRAY_STAINED_GLASS_PANE, " ", Collections.emptyList());
        for (int s = PAGE_SIZE; s < 54; s++) gui.setItem(s, filler);

        gui.setItem(45, makeButton(Material.ARROW, "&e← Back to Flea Market",
            Collections.singletonList("&7Returns any dropped items & re-opens /flea")));
        gui.setItem(48, makeButton(Material.BARRIER, "&cCancel & Return All",
            Collections.singletonList("&7Safely returns all items to your inventory")));
        gui.setItem(49, makeButton(Material.PAPER, "&6Auto-Pricing Info",
            Arrays.asList(
                "&7Available Flea Slots: &e" + (cap >= 100000 ? "Unlimited" : String.valueOf(avail))
                    + " &8(" + used + " active)",
                "&7Drop any items/stacks in the slots above!",
                "&a1. &7" + ((undercutPercent <= 0.0 && minUndercut <= 0.0)
                    ? "Matches lowest &e/flea &7listing (no undercut war!)"
                    : "Undercuts lowest &e/flea &7listing (-" + formatPercent(undercutPercent) + ")"),
                "&a2. &7Otherwise &e" + formatPercent(shopDiscountPercent) + " below /shop &7buy price",
                "&a3. &7Smart math for &dMulti-Enchant Books &7& Gear",
                "&6Safety Floor: &7Never auto-prices below &e/sellgui&7!"
            )));
        gui.setItem(51, makeButton(Material.GOLD_BLOCK, "&e&lCalculate Auto-Prices →",
            Arrays.asList(
                "&7Scans all items above and opens",
                "&7the Price Review screen where you can",
                "&7tweak any price before listing!"
            )));
        gui.setItem(53, makeButton(Material.ENDER_CHEST, "&d&l✦ Sell as a Set / Bundle",
            Arrays.asList(
                "&7Sell any &e2–9 items &7above together",
                "&7as one atomic listing (cannot be split)!",
                "&aAuto-detects armor set names!",
                "&6All ✔ Found in Raid = 0% listing fee & tax!"
            )));

        p.openInventory(gui);
    }

    private void openSellReviewGui(Player p, List<ReviewEntry> entries) {
        int cap = getMaxSlotsFor(p.getUniqueId());
        int used = countActiveListings(p.getUniqueId());
        int avail = Math.max(0, cap - used);

        SellReviewHolder holder = new SellReviewHolder(entries);
        Inventory gui = Bukkit.createInventory(holder, 54, color("&6Flea Bulk Sell &8— Review Prices"));
        holder.gui = gui;

        int readyCount = 0;
        int manualCount = 0;
        int clampedCount = 0;
        int totalOrderQty = 0;
        double totalOrderPay = 0.0;
        double totalGross = 0.0;
        double totalListingFees = 0.0;

        for (int i = 0; i < Math.min(PAGE_SIZE, entries.size()); i++) {
            ReviewEntry e = entries.get(i);
            boolean withinCap = readyCount < avail;
            if (e.price > 0.0 && withinCap) {
                readyCount++;
                totalGross = round2(totalGross + e.price);
                double effFee = effectiveListingFeePercent(e.item);
                if (effFee > 0.0) {
                    totalListingFees = round2(totalListingFees + round2(e.price * (effFee / 100.0)));
                }
            } else if (e.price <= 0.0) {
                manualCount++;
            }
            if (e.clampedToFloor) clampedCount++;
            int oQty = 0;
            double oPay = 0.0;
            if (ordersManager != null) {
                double[] om = ordersManager.previewExternalItem(p, e.item);
                oQty = (int) om[0];
                oPay = om[1];
                if (oQty > 0) {
                    totalOrderQty += oQty;
                    totalOrderPay = round2(totalOrderPay + oPay);
                }
            }
            gui.setItem(i, buildReviewDisplayItem(e, withinCap || e.price <= 0.0, oQty, oPay));
        }

        ItemStack filler = makeButton(Material.GRAY_STAINED_GLASS_PANE, " ", Collections.emptyList());
        for (int s = PAGE_SIZE; s < 54; s++) gui.setItem(s, filler);

        gui.setItem(45, makeButton(Material.ARROW, "&e← Back to Drop Box",
            Collections.singletonList("&7Add or remove items from this batch")));
        gui.setItem(47, makeButton(Material.BARRIER, "&cCancel & Return All",
            Collections.singletonList("&7Safely returns all items to your inventory")));

        double estNet = round2(totalGross * (1.0 - (saleTaxPercent / 100.0)));
        List<String> sumLore = new ArrayList<>();
        sumLore.add("&7Ready to List: &a" + readyCount + " &7item(s) &8(Slots avail: " + avail + ")");
        sumLore.add("&7Total Listing Value: &e" + formatMoney(totalGross));
        if (listingFeePercent > 0.0) {
            sumLore.add("&7Upfront Fee (" + formatPercent(listingFeePercent) + ", non-refundable): &c-" + formatMoney(totalListingFees) + " &8(0% FiR)");
        }
        if (saleTaxPercent > 0.0) {
            sumLore.add("&7Est. Payout (after " + formatPercent(saleTaxPercent) + " sale tax): &a" + formatMoney(estNet));
        } else if (listingFeePercent > 0.0) {
            sumLore.add("&7Est. Net Profit (if sold): &a" + formatMoney(round2(totalGross - totalListingFees)));
        }
        if (manualCount > 0) {
            sumLore.add("&c⚠ " + manualCount + " item(s) need a manual price &8(Shift-Left-Click)");
        }
        if (clampedCount > 0) {
            sumLore.add("&6⚠ " + clampedCount + " item(s) clamped above /sellgui floor");
        }
        if (entries.size() > avail) {
            sumLore.add("&eNote: Only first " + avail + " priced items fit in your slots;");
            sumLore.add("&7extra items will be safely returned to you.");
        }
        gui.setItem(49, makeButton(Material.PAPER, "&6Batch Summary", sumLore));

        gui.setItem(50, makeButton(Material.COMPARATOR, "&b&l± Adjust All Prices",
            Arrays.asList(
                "&eLeft-Click: &c-5% All &8| &eRight-Click: &a+5% All",
                "&eShift+Left: &c-10% All &8| &eShift+Right: &a+10% All",
                "&7Quickly discount or raise your whole batch!",
                "&8(Click Recalculate anytime to reset)"
            )));

        gui.setItem(51, makeButton(Material.GOLD_BLOCK, "&e&l↻ Recalculate Auto-Prices",
            Arrays.asList(
                "&7Re-runs live /flea & /shop auto-pricing",
                "&7on every item in this batch!"
            )));

        if (totalOrderQty > 0) {
            holder.hasOrderMatches = true;
            gui.setItem(52, makeButton(Material.NETHER_STAR,
                "&b&l\u2605 Fill Open /orders (" + totalOrderQty + "x)",
                Arrays.asList(
                    "&7Instant Payout: &a&l" + formatMoney(totalOrderPay) + " &8(0% seller fee!)",
                    "&7Skip the &c" + formatPercent(listingFeePercent) + " &7upfront /flea listing fee!",
                    "&7Any leftover items stay ready to list.",
                    "&eClick to fill matching /orders now \u2192"
                )));
            p.playSound(p.getLocation(), Sound.BLOCK_NOTE_BLOCK_BELL, 0.7f, 1.2f);
        }

        gui.setItem(53, makeButton(readyCount > 0 ? Material.EMERALD_BLOCK : Material.RED_WOOL,
            readyCount > 0 ? "&a&l✔ Confirm & List " + readyCount + " Item(s)" : "&cNo Priced Items Ready",
            readyCount > 0
                ? Arrays.asList("&7Lists all priced items permanently on /flea", "&7Unpriced/extra items are returned safely!")
                : Collections.singletonList("&7Set a price on at least 1 item first")));

        p.openInventory(gui);
    }

    private ItemStack buildReviewDisplayItem(ReviewEntry e, boolean fitsSlotCap, int orderMatchQty, double orderMatchPay) {
        ItemStack disp = e.item.clone();
        ItemMeta meta = disp.getItemMeta();
        if (meta != null) {
            List<String> lore = meta.hasLore() && meta.getLore() != null
                ? new ArrayList<>(meta.getLore())
                : new ArrayList<>();
            lore.add(color("&8&m------------------------"));
            if (e.price > 0.0) {
                double unit = e.price / Math.max(1, e.item.getAmount());
                lore.add(color("&7List Price: &a&l" + formatMoney(e.price)
                    + (e.item.getAmount() > 1 ? (" &8(" + formatMoney(unit) + "/ea)") : "")));
                if (isFoundInRaid(e.item)) {
                    lore.add(color("&7Listing Fee: &a" + currencySymbol + "0 &a(0% FiR Fee!)"));
                    lore.add(color("&7On Sale: &a" + formatMoney(e.price)));
                } else {
                    if (listingFeePercent > 0.0) {
                        double upFee = round2(e.price * (listingFeePercent / 100.0));
                        lore.add(color("&7Listing Fee: &c-" + formatMoney(upFee) + " &8(" + formatPercent(listingFeePercent) + " upfront)"));
                    }
                    double net = round2(e.price * (1.0 - (saleTaxPercent / 100.0)));
                    if (saleTaxPercent > 0.0) {
                        lore.add(color("&7You Receive on Sale: &e" + formatMoney(net) + " &8(after " + formatPercent(saleTaxPercent) + " sale tax)"));
                    } else if (listingFeePercent > 0.0) {
                        lore.add(color("&7You Receive on Sale: &a" + formatMoney(e.price) + " &8(0% sale tax)"));
                    }
                }
            } else {
                lore.add(color("&c&lNEEDS MANUAL PRICE &8(Not in /flea or /shop)"));
            }
            lore.add(color("&7Source: &b" + e.reason));
            if (e.shopBuyTotal > 0.0 || e.shopSellTotal > 0.0) {
                if (e.shopBuyTotal > 0.0) {
                    double shopUnit = e.shopBuyTotal / Math.max(1, e.item.getAmount());
                    lore.add(color("&7/vendor Buy: &f" + formatMoney(e.shopBuyTotal)
                        + (e.item.getAmount() > 1 ? (" &8(" + formatMoney(shopUnit) + "/ea)") : "")));
                    if (e.price > e.shopBuyTotal + 0.005) {
                        lore.add(color("&c&l⚠ WARNING: Higher than /vendor (" + formatMoney(e.shopBuyTotal) + ")!"));
                    }
                }
                if (e.shopSellTotal > 0.0) {
                    double sellUnit = e.shopSellTotal / Math.max(1, e.item.getAmount());
                    lore.add(color("&7/vendor Sell: &f" + formatMoney(e.shopSellTotal)
                        + (e.item.getAmount() > 1 ? (" &8(" + formatMoney(sellUnit) + "/ea)") : "")));
                }
            } else if (e.item.getType() == Material.ENCHANTED_BOOK && e.suggestedPrice > 0.0) {
                double estFull = e.suggestedPrice / Math.max(0.1, 1.0 - (shopDiscountPercent / 100.0));
                lore.add(color("&7/vendor: &8Not bought/sold directly"));
                lore.add(color("&7Est. Book Value: &f~" + formatMoney(roundCleanPrice(estFull)) + " &8(lvl-scaled)"));
            }
            if (e.shopSellTotal > 0.0) {
                double effectiveTax = effectiveTotalFeePercent(e.item);
                double net = e.price > 0.0 ? round2(e.price * (1.0 - (effectiveTax / 100.0))) : 0.0;
                if (e.price > 0.0 && net < e.shopSellTotal) {
                    lore.add(color("&c&l⚠ WARNING: Less than /sell (" + formatMoney(e.shopSellTotal) + ")!"));
                } else if (e.clampedToFloor) {
                    lore.add(color("&e✔ Protected above /sell (" + formatMoney(e.shopSellTotal) + ")"));
                }
            } else if (e.suggestedPrice > 0.0 && e.price > 0.0 && e.price < e.suggestedPrice * 0.70) {
                lore.add(color("&c&l⚠ WARNING: Way below est. value (" + formatMoney(e.suggestedPrice) + ")!"));
            }
            double overpriceRef = Math.max(e.suggestedPrice, e.shopBuyTotal);
            if (overpriceRef > 0.0 && e.price > overpriceRef * overpriceMultiplier) {
                lore.add(color("&6⚠ Overpriced (>" + formatPercent(overpriceMultiplier * 100.0)
                    + " of market) — returns in " + overpriceReturnDays + "d!"));
            }
            if (!fitsSlotCap && e.price > 0.0) {
                lore.add(color("&cExceeds available slots — will be returned"));
            }
            if (orderMatchQty > 0) {
                lore.add(color("&b&l\u2605 OPEN BUY ORDER: &a" + orderMatchQty + "x &7for &a" + formatMoney(orderMatchPay) + " &8(0% fee, instant!)"));
            }
            lore.add(color("&8&m------------------------"));
            if (e.price > 0.0) {
                lore.add(color("&eLeft-Click: &c-5% &8| &eRight-Click: &a+5%"));
            }
            lore.add(color("&eShift+Left-Click: &fSet Custom Price"));
            lore.add(color("&eShift+Right-Click: &cRemove & Return Item"));
            meta.setLore(lore);
            disp.setItemMeta(meta);
        }
        return disp;
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onSellDropClick(InventoryClickEvent event) {
        Inventory top = event.getView().getTopInventory();
        if (!(top.getHolder() instanceof SellDropHolder holder)) return;
        if (!(event.getWhoClicked() instanceof Player p)) return;

        // Block double-click / collect-to-cursor (prevents ChestSort & button stealing!)
        if (event.getClick() == ClickType.DOUBLE_CLICK || event.getAction() == InventoryAction.COLLECT_TO_CURSOR) {
            event.setCancelled(true);
            return;
        }

        // Never allow picking up or moving any UI button anywhere
        if (isUiButton(event.getCurrentItem()) || isUiButton(event.getCursor())) {
            event.setCancelled(true);
        }

        // Guard shift-click from player inventory so it can never enter or merge with slots 45..53
        if (event.getClickedInventory() != top && event.isShiftClick()) {
            boolean hasDropSpace = false;
            ItemStack clicked = event.getCurrentItem();
            for (int i = 0; i < PAGE_SIZE; i++) {
                ItemStack s = top.getItem(i);
                if (s == null || s.getType() == Material.AIR) {
                    hasDropSpace = true;
                    break;
                }
                if (clicked != null && s.isSimilar(clicked) && s.getAmount() < s.getMaxStackSize()) {
                    hasDropSpace = true;
                    break;
                }
            }
            if (!hasDropSpace) {
                event.setCancelled(true);
            }
            return;
        }

        // Lock the bottom control bar (raw slots 45..53)
        int raw = event.getRawSlot();
        if (raw >= PAGE_SIZE && raw < 54) {
            event.setCancelled(true);
            if (holder.consumed) return;

            if (raw == 45 || raw == 48) {
                holder.consumed = true;
                returnDropBoxItems(p, top);
                if (raw == 45) {
                    Bukkit.getScheduler().runTask(this, () -> openMarketGui(p, new GuiState()));
                } else {
                    Bukkit.getScheduler().runTask(this, () -> {
                        p.closeInventory();
                        p.sendMessage(color("&8[&6Flea Market&8] &7Bulk sell cancelled — all items returned."));
                    });
                }
                return;
            }
            if (raw == 51) {
                List<ItemStack> items = new ArrayList<>();
                for (int i = 0; i < PAGE_SIZE; i++) {
                    ItemStack it = top.getItem(i);
                    if (it != null && it.getType() != Material.AIR && !isUiButton(it)) {
                        items.add(it.clone());
                        top.setItem(i, null);
                    }
                }
                if (items.isEmpty()) {
                    p.sendMessage(color("&8[&6Flea Market&8] &eDrop at least 1 item into the box first!"));
                    p.playSound(p.getLocation(), Sound.ENTITY_VILLAGER_NO, 0.7f, 1.0f);
                    return;
                }
                holder.consumed = true;
                List<ReviewEntry> entries = new ArrayList<>();
                for (ItemStack it : items) {
                    entries.add(calculateAutoPrice(p, it));
                }
                p.playSound(p.getLocation(), Sound.UI_BUTTON_CLICK, 0.8f, 1.2f);
                Bukkit.getScheduler().runTask(this, () -> openSellReviewGui(p, entries));
                return;
            }
            if (raw == 53) {
                List<ItemStack> items = new ArrayList<>();
                for (int i = 0; i < PAGE_SIZE; i++) {
                    ItemStack it = top.getItem(i);
                    if (it != null && it.getType() != Material.AIR && !isUiButton(it)) {
                        items.add(it.clone());
                    }
                }
                if (items.size() > 9) {
                    p.playSound(p.getLocation(), Sound.ENTITY_VILLAGER_NO, 0.7f, 1.0f);
                    p.sendMessage(color("&8[&6Flea Market&8] &cSets support up to &e9 items &cmax — remove extra items first!"));
                    return;
                }
                holder.consumed = true;
                for (int i = 0; i < PAGE_SIZE; i++) top.setItem(i, null);
                p.playSound(p.getLocation(), Sound.UI_BUTTON_CLICK, 0.8f, 1.2f);
                Bukkit.getScheduler().runTask(this, () -> openBundleSellGui(p, 0.0, null, items));
                return;
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onSellReviewClick(InventoryClickEvent event) {
        Inventory top = event.getView().getTopInventory();
        if (!(top.getHolder() instanceof SellReviewHolder holder)) return;

        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player p)) return;
        if (event.getClickedInventory() != top) return;

        int slot = event.getSlot();
        if (slot == 45) {
            holder.consumed = true;
            List<ItemStack> backItems = new ArrayList<>();
            for (ReviewEntry e : holder.entries) backItems.add(e.item.clone());
            holder.entries.clear();
            Bukkit.getScheduler().runTask(this, () -> openSellDropGui(p, backItems));
            return;
        }
        if (slot == 47 || slot == 48) {
            holder.consumed = true;
            for (ReviewEntry e : holder.entries) returnItemSafely(p, e.item);
            holder.entries.clear();
            Bukkit.getScheduler().runTask(this, () -> {
                p.closeInventory();
                p.sendMessage(color("&8[&6Flea Market&8] &7Bulk sell cancelled — all items returned."));
            });
            return;
        }
        if (slot == 50) {
            double mult;
            String tag;
            if (event.isShiftClick() && event.isLeftClick()) {
                mult = 0.90;
                tag = "Batch (-10%)";
            } else if (event.isShiftClick() && event.isRightClick()) {
                mult = 1.10;
                tag = "Batch (+10%)";
            } else if (event.isLeftClick()) {
                mult = 0.95;
                tag = "Batch (-5%)";
            } else if (event.isRightClick()) {
                mult = 1.05;
                tag = "Batch (+5%)";
            } else {
                return;
            }
            for (ReviewEntry e : holder.entries) {
                if (e.price > 0.0) {
                    e.price = Math.max(minPrice, Math.min(maxPrice, roundCleanPrice(e.price * mult)));
                    e.reason = tag;
                    e.clampedToFloor = false;
                }
            }
            holder.consumed = true;
            List<ReviewEntry> updated = new ArrayList<>(holder.entries);
            holder.entries.clear();
            p.playSound(p.getLocation(), Sound.UI_BUTTON_CLICK, 0.7f, mult < 1.0 ? 0.9f : 1.15f);
            Bukkit.getScheduler().runTask(this, () -> openSellReviewGui(p, updated));
            return;
        }
        if (slot == 51) {
            holder.consumed = true;
            List<ReviewEntry> recalced = new ArrayList<>(holder.entries.size());
            for (ReviewEntry e : holder.entries) {
                recalced.add(calculateAutoPrice(p, e.item));
            }
            holder.entries.clear();
            p.playSound(p.getLocation(), Sound.UI_BUTTON_CLICK, 0.8f, 1.25f);
            Bukkit.getScheduler().runTask(this, () -> openSellReviewGui(p, recalced));
            return;
        }
        if (slot == 52 && holder.hasOrderMatches && ordersManager != null) {
            holder.consumed = true;
            int filledItems = 0;
            double filledPay = 0.0;
            List<ReviewEntry> leftovers = new ArrayList<>();
            for (ReviewEntry e : holder.entries) {
                double[] res = ordersManager.deliverExternalItem(p, e.item);
                int del = (int) res[0];
                double paid = res[1];
                if (del > 0) {
                    filledItems += del;
                    filledPay = round2(filledPay + paid);
                }
                int remQty = e.item.getAmount() - del;
                if (remQty > 0) {
                    if (del > 0) {
                        ItemStack remStack = e.item.clone();
                        remStack.setAmount(remQty);
                        leftovers.add(calculateAutoPrice(p, remStack));
                    } else {
                        leftovers.add(e);
                    }
                }
            }
            holder.entries.clear();
            if (filledItems > 0) {
                p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.8f, 1.3f);
                p.sendMessage(color("&8[&bBuy Orders&8] &aFilled &e" + filledItems + "x &aitem(s) for &a&l" + formatMoney(filledPay) + " &7(instant cash, 0% seller fee)!"));
            } else {
                p.sendMessage(color("&8[&bBuy Orders&8] &cThose open orders were just filled or cancelled."));
            }
            if (!leftovers.isEmpty()) {
                Bukkit.getScheduler().runTask(this, () -> confirmBulkSellEntries(p, leftovers, true));
            } else {
                Bukkit.getScheduler().runTask(this, () -> p.closeInventory());
            }
            return;
        }
        if (slot == 53) {
            Bukkit.getScheduler().runTask(this, () -> confirmBulkSell(p, holder));
            return;
        }
        if (slot < 0 || slot >= holder.entries.size()) return;

        ReviewEntry entry = holder.entries.get(slot);
        if (event.isShiftClick() && event.isRightClick()) {
            // Remove item from batch & return to player
            holder.entries.remove(slot);
            returnItemSafely(p, entry.item);
            p.playSound(p.getLocation(), Sound.UI_BUTTON_CLICK, 0.7f, 0.9f);
            if (holder.entries.isEmpty()) {
                holder.consumed = true;
                p.closeInventory();
                p.sendMessage(color("&8[&6Flea Market&8] &7Batch empty — closed Bulk Sell."));
            } else {
                holder.consumed = true;
                openSellReviewGui(p, holder.entries);
            }
            return;
        }
        if (event.isShiftClick() && event.isLeftClick()) {
            // Prompt player in chat for custom price
            holder.consumed = true;
            List<ReviewEntry> kept = new ArrayList<>(holder.entries);
            holder.entries.clear();
            pendingCustomPrices.put(p.getUniqueId(), new PendingCustomPrice(kept, slot));
            p.closeInventory();
            p.sendMessage(color("&8[&6Flea Market&8] &eType the custom total price for &f" + entry.item.getAmount() + "x "
                + friendlyItemName(entry.item) + " &7(supports k/m, e.g. &f2.5k&7, or type &fcancel&7):"));
            return;
        }
        if (entry.price > 0.0) {
            if (event.isLeftClick()) {
                entry.price = Math.max(minPrice, roundCleanPrice(entry.price * 0.95));
                entry.reason = "Manual (-5%)";
                entry.clampedToFloor = false;
            } else if (event.isRightClick()) {
                entry.price = Math.min(maxPrice, roundCleanPrice(entry.price * 1.05));
                entry.reason = "Manual (+5%)";
                entry.clampedToFloor = false;
            }
            p.playSound(p.getLocation(), Sound.UI_BUTTON_CLICK, 0.6f, event.isLeftClick() ? 0.9f : 1.15f);
            holder.consumed = true;
            openSellReviewGui(p, holder.entries);
        }
    }

    private void confirmBulkSell(Player p, SellReviewHolder holder) {
        holder.consumed = true;
        List<ReviewEntry> batch = new ArrayList<>(holder.entries);
        holder.entries.clear();
        confirmBulkSellEntries(p, batch, false);
    }

    private void confirmBulkSellEntries(Player p, List<ReviewEntry> batch, boolean skipOrderIntercept) {
        if (requireProperty && !hasActiveProperty(p.getUniqueId())) {
            for (ReviewEntry e : batch) returnItemSafely(p, e.item);
            p.sendMessage(color("&8[&6Flea Market&8] &cYou need an active land claim to list items!"));
            return;
        }
        if (!skipOrderIntercept && ordersManager != null) {
            int totalOrderQty = 0;
            double totalOrderPay = 0.0;
            for (ReviewEntry e : batch) {
                if (e == null || e.item == null || e.item.getType() == Material.AIR) continue;
                double[] om = ordersManager.previewExternalItem(p, e.item);
                int q = (int) om[0];
                if (q > 0) {
                    totalOrderQty += q;
                    totalOrderPay = round2(totalOrderPay + om[1]);
                }
            }
            if (totalOrderQty > 0) {
                openFleaOrderInterceptGui(p, batch, totalOrderQty, totalOrderPay);
                return;
            }
        }
        int cap = getMaxSlotsFor(p.getUniqueId());
        int used = countActiveListings(p.getUniqueId());
        int avail = Math.max(0, cap - used);

        int listedCount = 0;
        int addedSlots = 0;
        int returnedCount = 0;
        double totalListed = 0.0;
        double totalFeesPaid = 0.0;

        for (ReviewEntry e : batch) {
            if (e.price < minPrice || e.price > maxPrice || addedSlots >= avail) {
                returnItemSafely(p, e.item);
                returnedCount++;
                continue;
            }
            double effFeePct = effectiveListingFeePercent(e.item);
            if (effFeePct > 0.0) {
                double fee = round2(e.price * (effFeePct / 100.0));
                if (fee > 0.0 && !economy.has(p, fee)) {
                    returnItemSafely(p, e.item);
                    returnedCount++;
                    continue;
                }
                if (fee > 0.0) {
                    EconomyResponse feeResp = economy.withdrawPlayer(p, fee);
                    if (!feeResp.transactionSuccess()) {
                        returnItemSafely(p, e.item);
                        returnedCount++;
                        continue;
                    }
                    totalFeesPaid = round2(totalFeesPaid + fee);
                }
            }
            addedSlots += addOrMergeListing(p.getUniqueId(), p.getName(), e.item.clone(), e.price, System.currentTimeMillis());
            listedCount++;
            totalListed = round2(totalListed + e.price);
        }

        saveData();
        if (totalFeesPaid > 0.0) {
            recordActivityReport(p.getUniqueId(), p.getName(), "flea", "listing_fee",
                "Flea Market", "Bulk Batch", listedCount, -totalFeesPaid, totalListed, totalFeesPaid,
                "Upfront bulk listing fees");
        }
        p.closeInventory();
        if (listedCount > 0) {
            p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.8f, 1.3f);
            String feeSummary = totalFeesPaid > 0.0 ? " &7(Upfront Fee: &c-" + formatMoney(totalFeesPaid) + "&7)" : "";
            p.sendMessage(color("&8[&6Flea Market&8] &aListed &e" + listedCount + " &aitem(s) totaling &e"
                + formatMoney(totalListed) + "&a!" + feeSummary + " &7(Slots: " + (used + addedSlots) + "/" + (cap >= 100000 ? "Unlimited" : cap)
                + (returnedCount > 0 ? "; " + returnedCount + " unpriced/extra item(s) returned" : "") + ")"));
        } else {
            p.sendMessage(color("&8[&6Flea Market&8] &eNo items were listed — all items returned safely."));
        }
    }

    private void openFleaOrderInterceptGui(Player p, List<ReviewEntry> batch, int totalOrderQty, double totalOrderPay) {
        FleaOrderInterceptHolder holder = new FleaOrderInterceptHolder(batch);
        Inventory gui = Bukkit.createInventory(holder, 27, color("&b&l\u2605 Open /orders Want Your Items!"));
        holder.gui = gui;

        ItemStack filler = makeButton(Material.GRAY_STAINED_GLASS_PANE, " ", Collections.emptyList());
        for (int i = 0; i < 27; i++) gui.setItem(i, filler);

        int totalBatchQty = 0;
        for (ReviewEntry e : batch) {
            if (e != null && e.item != null && e.item.getType() != Material.AIR) totalBatchQty += e.item.getAmount();
        }
        int leftoverQty = Math.max(0, totalBatchQty - totalOrderQty);
        gui.setItem(11, makeButton(Material.GOLD_BLOCK,
            "&e&lList on /flea Anyway",
            Arrays.asList(
                "&7Skips open Buy Orders and lists",
                "&7your batch normally on /flea.",
                "&eClick to confirm listing on /flea"
            )));

        gui.setItem(13, makeButton(Material.NETHER_STAR,
            "&b&lOpen Buy Order Match!",
            Arrays.asList(
                "&7Players already want &f" + totalOrderQty + "x &7of your batch!",
                "&7Instant cash: &a" + formatMoney(totalOrderPay) + " &8(0% seller fee)",
                "&7Listing on /flea charges &c" + formatPercent(listingFeePercent) + " &7upfront & waits."
            )));

        gui.setItem(15, makeButton(Material.EMERALD_BLOCK,
            leftoverQty > 0
                ? "&a&l\u2714 Fill /orders & List Rest"
                : "&a&l\u2714 Sell " + totalOrderQty + "x to Open /orders",
            leftoverQty > 0
                ? Arrays.asList(
                    "&7Fills &f" + totalOrderQty + "x &7into open /orders: &a&l" + formatMoney(totalOrderPay) + " &8(0% fee!)",
                    "&7AND immediately lists the remaining &e" + leftoverQty + "x &7onto /flea!",
                    "&eClick to finish both in 1 click!"
                )
                : Arrays.asList(
                    "&7Instant Payout: &a&l" + formatMoney(totalOrderPay),
                    "&7Seller Fee: &a0% &8(skip /flea listing fee!)",
                    "&eClick to fill matching /orders now!"
                )));

        gui.setItem(22, makeButton(Material.ARROW, "&7\u2190 Back to Review",
            Collections.singletonList("&7Adjust prices or edit your batch")));

        p.playSound(p.getLocation(), Sound.BLOCK_NOTE_BLOCK_BELL, 0.85f, 1.25f);
        p.openInventory(gui);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onFleaOrderInterceptClick(InventoryClickEvent event) {
        Inventory top = event.getView().getTopInventory();
        if (!(top.getHolder() instanceof FleaOrderInterceptHolder holder)) return;
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player p)) return;
        if (event.getClickedInventory() != top) return;

        int slot = event.getSlot();
        if (slot == 15 && ordersManager != null) {
            holder.consumed = true;
            int filledItems = 0;
            double filledPay = 0.0;
            List<ReviewEntry> leftovers = new ArrayList<>();
            for (ReviewEntry e : holder.entries) {
                double[] res = ordersManager.deliverExternalItem(p, e.item);
                int del = (int) res[0];
                double paid = res[1];
                if (del > 0) {
                    filledItems += del;
                    filledPay = round2(filledPay + paid);
                }
                int remQty = e.item.getAmount() - del;
                if (remQty > 0) {
                    if (del > 0) {
                        ItemStack remStack = e.item.clone();
                        remStack.setAmount(remQty);
                        leftovers.add(calculateAutoPrice(p, remStack));
                    } else {
                        leftovers.add(e);
                    }
                }
            }
            holder.entries.clear();
            if (filledItems > 0) {
                p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.85f, 1.3f);
                p.sendMessage(color("&8[&bBuy Orders&8] &aFilled &e" + filledItems + "x &aitem(s) for &a&l" + formatMoney(filledPay) + " &7(instant cash, 0% seller fee)!"));
            } else {
                p.sendMessage(color("&8[&bBuy Orders&8] &cThose open orders were just filled or cancelled."));
            }
            if (!leftovers.isEmpty()) {
                Bukkit.getScheduler().runTask(this, () -> confirmBulkSellEntries(p, leftovers, true));
            } else {
                Bukkit.getScheduler().runTask(this, () -> p.closeInventory());
            }
            return;
        }
        if (slot == 11) {
            holder.consumed = true;
            List<ReviewEntry> batch = new ArrayList<>(holder.entries);
            holder.entries.clear();
            Bukkit.getScheduler().runTask(this, () -> confirmBulkSellEntries(p, batch, true));
            return;
        }
        if (slot == 22) {
            holder.consumed = true;
            List<ReviewEntry> batch = new ArrayList<>(holder.entries);
            holder.entries.clear();
            p.playSound(p.getLocation(), Sound.UI_BUTTON_CLICK, 0.7f, 0.9f);
            Bukkit.getScheduler().runTask(this, () -> openSellReviewGui(p, batch));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onSellGuiClose(InventoryCloseEvent event) {
        if (!(event.getPlayer() instanceof Player p)) return;
        Inventory top = event.getInventory();
        if (top.getHolder() instanceof SellDropHolder holder && !holder.consumed) {
            holder.consumed = true;
            returnDropBoxItems(p, top);
        } else if (top.getHolder() instanceof SellReviewHolder holder && !holder.consumed) {
            holder.consumed = true;
            for (ReviewEntry e : holder.entries) {
                if (e != null && e.item != null && e.item.getType() != Material.AIR) {
                    returnItemSafely(p, e.item);
                }
            }
            holder.entries.clear();
        } else if (top.getHolder() instanceof FleaOrderInterceptHolder holder && !holder.consumed) {
            holder.consumed = true;
            for (ReviewEntry e : holder.entries) {
                if (e != null && e.item != null && e.item.getType() != Material.AIR) {
                    returnItemSafely(p, e.item);
                }
            }
            holder.entries.clear();
        } else if (top.getHolder() instanceof BundleSellHolder holder && !holder.consumed) {
            holder.consumed = true;
            for (int i = 0; i < 9; i++) {
                ItemStack it = top.getItem(i);
                if (it != null && it.getType() != Material.AIR && !isUiButton(it)) {
                    returnItemSafely(p, it);
                    top.setItem(i, null);
                }
            }
        }
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        Player p = event.getPlayer();
        pendingSearch.remove(p.getUniqueId());
        pendingCustomBuys.remove(p.getUniqueId());
        pendingListingEdits.remove(p.getUniqueId());
        PendingCustomPrice pend = pendingCustomPrices.remove(p.getUniqueId());
        if (pend != null) {
            for (ReviewEntry e : pend.entries) {
                if (e != null && e.item != null && e.item.getType() != Material.AIR) {
                    pickupBoxes.computeIfAbsent(p.getUniqueId(), k -> new ArrayList<>()).add(e.item.clone());
                }
            }
            saveData();
        }
        PendingSetPrice setPend = pendingSetPrices.remove(p.getUniqueId());
        if (setPend != null) {
            for (ItemStack it : setPend.items) {
                if (it != null && it.getType() != Material.AIR) {
                    pickupBoxes.computeIfAbsent(p.getUniqueId(), k -> new ArrayList<>()).add(it.clone());
                }
            }
            saveData();
        }
    }

    private void returnDropBoxItems(Player p, Inventory top) {
        for (int i = 0; i < PAGE_SIZE; i++) {
            ItemStack it = top.getItem(i);
            if (it != null && it.getType() != Material.AIR && !isUiButton(it)) {
                returnItemSafely(p, it);
                top.setItem(i, null);
            }
        }
    }

    private boolean isUiButton(ItemStack item) {
        if (item == null || item.getType() == Material.AIR || uiButtonKey == null) return false;
        ItemMeta meta = item.getItemMeta();
        return meta != null && meta.getPersistentDataContainer().has(uiButtonKey, PersistentDataType.BYTE);
    }

    private void returnItemSafely(Player p, ItemStack item) {
        if (item == null || item.getType() == Material.AIR) return;
        Map<Integer, ItemStack> overflow = p.getInventory().addItem(item.clone());
        if (!overflow.isEmpty()) {
            for (ItemStack left : overflow.values()) {
                pickupBoxes.computeIfAbsent(p.getUniqueId(), k -> new ArrayList<>()).add(left);
            }
            saveData();
            p.sendMessage(color("&8[&6Flea Market&8] &eInventory full — returned item placed in &f/flea pickup&e!"));
        }
    }

    // -------------------- Smart Auto-Pricing Engine (WoW Auctionator Style) --------------------

    private ReviewEntry calculateAutoPrice(Player p, ItemStack stack) {
        return calculateAutoPrice(p, stack, false);
    }

    private ReviewEntry calculateAutoPrice(Player p, ItemStack stack, boolean ignoreOwnListings) {
        int qty = Math.max(1, stack.getAmount());
        double shopBuyUnit = getShopUnitBuyPrice(p, stack);
        double shopBuyTotal = shopBuyUnit > 0.0 ? round2(shopBuyUnit * qty) : -1.0;
        double shopSellUnit = getShopUnitSellPrice(p, stack);
        double shopSellTotal = shopSellUnit > 0.0 ? round2(shopSellUnit * qty) : -1.0;

        // Fee-adjusted safety floor so seller ALWAYS nets slightly more than /sell (0% fee/tax on Found in Raid!)
        double effectiveTax = effectiveTotalFeePercent(stack);
        double taxKeep = Math.max(0.1, 1.0 - (effectiveTax / 100.0));
        double safeFloorUnit = (respectShopSellFloor && shopSellUnit > 0.0)
            ? (shopSellUnit / taxKeep) * 1.02
            : -1.0;

        String sig = itemSignature(stack);

        // Priority 1: Check existing active /flea listings for exact same item (skipping <50% bait listings!)
        double baselineUnit = estimateBaselineUnitPrice(p, stack);
        Listing lowestOther = null;
        double lowestOtherUnit = Double.MAX_VALUE;
        double lowestOwnUnit = Double.MAX_VALUE;

        for (Listing l : listings.values()) {
            if (l.isBundle()) continue;
            if (requireProperty && !hasActiveProperty(l.seller)) continue;
            if (!sig.equals(itemSignature(l.item))) continue;
            double u = l.price / Math.max(1, l.item.getAmount());
            if (l.seller.equals(p.getUniqueId())) {
                if (u < lowestOwnUnit) lowestOwnUnit = u;
            } else {
                // Ignore suspicious lowball bait listings (<50% of baseline /vendor/enchant/key value)
                if (baselineUnit > 0.0 && u < baselineUnit * 0.50) continue;
                if (u < lowestOtherUnit) {
                    lowestOtherUnit = u;
                    lowestOther = l;
                }
            }
        }

        double chosenUnit = -1.0;
        String reason = "Unpriced item";
        boolean clamped = false;

        if (lowestOther != null) {
            if (undercutPercent <= 0.0 && minUndercut <= 0.0) {
                chosenUnit = lowestOtherUnit;
                reason = "Matched " + lowestOther.sellerName + " (" + formatMoney(lowestOtherUnit) + "/ea)";
            } else {
                double cut = Math.max(minUndercut, lowestOtherUnit * (undercutPercent / 100.0));
                chosenUnit = Math.max(0.01, lowestOtherUnit - cut);
                reason = "Undercut " + lowestOther.sellerName + " (" + formatMoney(lowestOtherUnit) + "/ea)";
            }
        } else if (!ignoreOwnListings && lowestOwnUnit < Double.MAX_VALUE) {
            // Never undercut your own listing — match your own unit price!
            chosenUnit = lowestOwnUnit;
            reason = "Matching your listing (" + formatMoney(lowestOwnUnit) + "/ea)";
        } else if (getCustomXpBottleAmount(stack) > 0) {
            // Priority 2a-xp: Player-made /xpbottle scaled from live /shop EXPERIENCE_BOTTLE price (avg 7 XP/bottle)!
            int storedXp = getCustomXpBottleAmount(stack);
            double vanillaBottleBuy = getShopUnitBuyPrice(p, new ItemStack(Material.EXPERIENCE_BOTTLE));
            double xpUnitPrice = vanillaBottleBuy > 0.0 ? (vanillaBottleBuy / 7.0) : 2.0;
            chosenUnit = storedXp * xpUnitPrice * (1.0 - (shopDiscountPercent / 100.0));
            reason = String.format(Locale.US, "%,d XP (%s below /shop XP)", storedXp, formatPercent(shopDiscountPercent));
        } else if (estimateExtractionKeyValue(stack) > 0.0) {
            // Priority 2a-key: Extraction Keys BEFORE Enchanted Gear (keys have a cosmetic glow enchant!)
            double keyVal = estimateExtractionKeyValue(stack);
            chosenUnit = keyVal;
            if (isPartiallyUsedExtractionKey(stack)) {
                String kTier = getExtractionKeyTier(stack);
                reason = "Used Key (" + getExtractionKeyUses(stack) + "/" + getExtractionKeyMaxUses(kTier) + " uses)";
            } else {
                reason = "Extraction Key Estimate";
            }
        } else if (estimateMountBridleValue(stack) > 0.0) {
            // Priority 2a-mount: Collectible Mount Bridles BEFORE Enchanted Gear (bridles have a cosmetic glow enchant!)
            chosenUnit = estimateMountBridleValue(stack);
            String rarity = getFirRarity(stack);
            reason = (rarity != null ? rarity + " " : "") + "Mount Bridle Estimate";
        } else if (stack.getType() == Material.ENCHANTED_BOOK) {
            // Priority 2a: If /shop sells this exact book, undercut /shop directly; otherwise use live /shop-backed multi-enchant math!
            if (shopBuyUnit > 0.0) {
                chosenUnit = shopBuyUnit * (1.0 - (shopDiscountPercent / 100.0));
                reason = formatPercent(shopDiscountPercent) + " below /shop (" + formatMoney(shopBuyUnit) + "/ea)";
            } else {
                double bookVal = calculateEnchantedBookValue(p, stack);
                if (bookVal > 0.0) {
                    chosenUnit = bookVal * (1.0 - (shopDiscountPercent / 100.0));
                    int cnt = countEnchants(stack);
                    reason = cnt > 1 ? ("Multi-Enchant Book (" + cnt + " enchants)") : "Enchanted Book Math";
                }
            }
        } else if (hasAnyEnchantments(stack)) {
            // Priority 2b: Enchanted Gear (Base + Enchant Math + Durability Scaling)
            double gearVal = calculateEnchantedGearValue(p, stack, shopBuyUnit);
            if (gearVal > 0.0) {
                chosenUnit = gearVal;
                int durPct = getDurabilityPercent(stack);
                reason = "Enchanted Gear" + (durPct < 100 ? (" (" + durPct + "% dur)") : "");
            }
        } else if (shopBuyUnit > 0.0) {
            // Priority 2c: Standard item in /shop -> discount below live /shop buy price (and scale damaged gear)!
            int durPct = getDurabilityPercent(stack);
            double durMult = getUnenchantedDurabilityMultiplier(stack);
            chosenUnit = shopBuyUnit * (1.0 - (shopDiscountPercent / 100.0)) * durMult;
            reason = durPct < 100
                ? formatPercent(shopDiscountPercent) + " below /shop (" + durPct + "% dur)"
                : formatPercent(shopDiscountPercent) + " below /shop (" + formatMoney(shopBuyUnit) + "/ea)";
        } else if (stack.getType() == Material.FIREWORK_ROCKET) {
            // Priority 2c-fw: Crafted Firework Rockets (Flight 1/2/3) -> live Gunpowder + Paper ingredient math!
            double fwVal = estimateFireworkRocketValue(p, stack);
            if (fwVal > 0.0) {
                chosenUnit = fwVal;
                reason = "Firework Flight " + getFireworkPower(stack) + " (Craft Math)";
            } else if (shopSellUnit > 0.0) {
                chosenUnit = shopSellUnit * 2.0;
                reason = "2x /shop sell (" + formatMoney(shopSellUnit) + "/ea)";
            }
        } else if (shopSellUnit > 0.0) {
            // Priority 2d: Sell-only /shop item (e.g. Z_EverythingElse: furnaces, signs, etc.)
            int durPct = getDurabilityPercent(stack);
            double durMult = getUnenchantedDurabilityMultiplier(stack);
            chosenUnit = shopSellUnit * 2.0 * durMult;
            reason = durPct < 100
                ? "2x /shop sell (" + durPct + "% dur)"
                : "2x /shop sell (" + formatMoney(shopSellUnit) + "/ea)";
        }

        if (chosenUnit > 0.0) {
            // Never auto-price above /shop buy price when /shop sells this exact item
            // (skip enchanted gear, custom Extraction Keys & Mount Bridles so enchant/artifact value is never wiped!)
            boolean isEnchantedGear = hasAnyEnchantments(stack) && stack.getType() != Material.ENCHANTED_BOOK;
            if (shopBuyUnit > 0.0 && !isEnchantedGear && estimateExtractionKeyValue(stack) <= 0.0 && estimateMountBridleValue(stack) <= 0.0) {
                int durPct = (!hasAnyEnchantments(stack)) ? getDurabilityPercent(stack) : 100;
                double durMult = (!hasAnyEnchantments(stack)) ? getUnenchantedDurabilityMultiplier(stack) : 1.0;
                double shopCap = shopBuyUnit * (1.0 - (shopDiscountPercent / 100.0)) * durMult;
                if (chosenUnit > shopCap) {
                    chosenUnit = shopCap;
                    reason = durPct < 100
                        ? formatPercent(shopDiscountPercent) + " below /shop (" + durPct + "% dur)"
                        : formatPercent(shopDiscountPercent) + " below /shop (" + formatMoney(shopBuyUnit) + "/ea)";
                }
            }
            // Apply anti-self-scam safety floor (never auto-list below /shop sell value after tax!)
            if (safeFloorUnit > 0.0 && chosenUnit < safeFloorUnit) {
                chosenUnit = safeFloorUnit;
                clamped = true;
            }
            double total = Math.max(minPrice, Math.min(maxPrice, roundCleanPrice(chosenUnit * qty)));
            return new ReviewEntry(stack, total, reason, shopBuyTotal, shopSellTotal, clamped);
        }

        return new ReviewEntry(stack, -1.0, "Needs manual price", shopBuyTotal, shopSellTotal, false);
    }

    private double calculateEnchantedBookValue(OfflinePlayer p, ItemStack book) {
        ItemMeta meta = book.getItemMeta();
        if (!(meta instanceof EnchantmentStorageMeta esm) || !esm.hasStoredEnchants()) return -1.0;
        return computeEnchantBundleValue(p, esm.getStoredEnchants(), true);
    }

    private double calculateEnchantedGearValue(OfflinePlayer p, ItemStack item, double shopBuyUnit) {
        ItemMeta meta = item.getItemMeta();
        if (meta == null || !meta.hasEnchants()) return -1.0;

        // Blanket base-item lookup: always query the unenchanted base item's live /vendor price
        // (buy price first, then 2x sell price for sell-only items) before falling back to material estimates!
        ItemStack cleanBase = new ItemStack(item.getType());
        double cleanBaseBuy = shopBuyUnit > 0.0
            ? shopBuyUnit
            : getShopUnitBuyPrice(p, cleanBase);
        if (cleanBaseBuy <= 0.0) {
            double cleanBaseSell = getShopUnitSellPrice(p, cleanBase);
            if (cleanBaseSell > 0.0) {
                cleanBaseBuy = cleanBaseSell * 2.0;
            }
        }

        double baseItemVal = cleanBaseBuy > 0.0
            ? cleanBaseBuy * (1.0 - (shopDiscountPercent / 100.0))
            : estimateGearBaseMaterialValue(item.getType());

        double enchVal = computeEnchantBundleValue(p, meta.getEnchants(), false)
            * gearEnchantTierMultiplier(item.getType(), cleanBaseBuy);
        double rawTotal = baseItemVal + enchVal;

        // Scale by remaining durability (35% floor + 65% durability ratio)
        int durPct = getDurabilityPercent(item);
        double durMult = 0.35 + (0.65 * (durPct / 100.0));
        return rawTotal * durMult * getFirGearMultiplier(item);
    }

    private static double getUnenchantedDurabilityMultiplier(ItemStack item) {
        int durPct = getDurabilityPercent(item);
        if (durPct >= 100) return 1.0;
        // Matches EconomyShopGUI's price-difference: 0.85 curve for damaged gear
        return 0.15 + (0.85 * (durPct / 100.0));
    }

    private static double gearEnchantTierMultiplier(Material mat, double cleanBaseBuy) {
        String n = mat.name();
        if (n.startsWith("NETHERITE_")
                || mat == Material.BOW
                || mat == Material.CROSSBOW
                || mat == Material.TRIDENT
                || mat == Material.ELYTRA
                || n.equals("MACE")
                || n.endsWith("_SPEAR")) {
            return 0.85;
        }
        if (n.startsWith("DIAMOND_")
                || mat == Material.TURTLE_HELMET
                || mat == Material.SHIELD
                || mat == Material.FISHING_ROD) {
            return 0.70;
        }
        if (n.startsWith("IRON_")) {
            return 0.25;
        }
        if (n.startsWith("WOODEN_") || n.startsWith("STONE_") || n.startsWith("LEATHER_")
                || n.startsWith("GOLDEN_") || n.startsWith("CHAINMAIL_") || n.startsWith("COPPER_")) {
            return 0.15;
        }
        // Blanket future-proof tiering for any brand-new enchantable item based on live /vendor base price
        if (cleanBaseBuy >= 2500.0) return 0.85;
        if (cleanBaseBuy >= 400.0) return 0.70;
        if (cleanBaseBuy >= 100.0) return 0.40;
        return 0.25;
    }

    private double lookupSingleEnchantShopPrice(OfflinePlayer p, Enchantment ench, int level) {
        if (!esguiReady || p == null) return -1.0;
        // 1. Check exact enchantment + level in /shop
        double exact = getShopUnitBuyPrice(p, makeSingleEnchantBook(ench, level));
        if (exact > 0.0) return exact;
        // 2. Check max-level book in /shop and scale down proportionally (many /shop entries only list max level!)
        int maxLvl = Math.max(1, ench.getMaxLevel());
        if (level != maxLvl) {
            double maxShop = getShopUnitBuyPrice(p, makeSingleEnchantBook(ench, maxLvl));
            if (maxShop > 0.0) {
                return maxShop / Math.pow(enchantLevelMultiplier, maxLvl - level);
            }
        }
        return -1.0;
    }

    private static ItemStack makeSingleEnchantBook(Enchantment ench, int level) {
        ItemStack book = new ItemStack(Material.ENCHANTED_BOOK);
        ItemMeta meta = book.getItemMeta();
        if (meta instanceof EnchantmentStorageMeta esm) {
            esm.addStoredEnchant(ench, level, true);
            book.setItemMeta(esm);
        }
        return book;
    }

    private double computeEnchantBundleValue(OfflinePlayer p, Map<Enchantment, Integer> enchants, boolean isBook) {
        if (enchants == null || enchants.isEmpty()) return 0.0;

        List<Map.Entry<Enchantment, Double>> scored = new ArrayList<>();
        boolean hasCurse = false;
        for (Map.Entry<Enchantment, Integer> e : enchants.entrySet()) {
            Enchantment ench = e.getKey();
            int lvl = Math.max(1, e.getValue());
            Object keyObj = ench.getKey();
            String rawKey = keyObj != null ? String.valueOf(keyObj) : "";
            int colonIdx = rawKey.indexOf(':');
            String modernKey = (colonIdx >= 0 ? rawKey.substring(colonIdx + 1) : rawKey).toUpperCase(Locale.ROOT);
            String legacyName = ench.getName() != null ? ench.getName().toUpperCase(Locale.ROOT) : "";
            if (modernKey.contains("CURSE") || legacyName.contains("CURSE")
                    || legacyName.equals("BINDING_CURSE") || legacyName.equals("VANISHING_CURSE")) {
                hasCurse = true;
                continue;
            }
            double shopVal = lookupSingleEnchantShopPrice(p, ench, lvl);
            double val;
            if (shopVal > 0.0) {
                val = shopVal;
            } else {
                Double mapped = !modernKey.isEmpty() ? enchantValues.get(modernKey) : null;
                if (mapped == null && !legacyName.isEmpty()) mapped = enchantValues.get(legacyName);
                double base = mapped != null ? mapped : enchantValues.getOrDefault("DEFAULT", 500.0);
                val = base * Math.pow(enchantLevelMultiplier, lvl - 1);
            }
            scored.add(Map.entry(ench, val));
        }

        if (scored.isEmpty()) return hasCurse ? 100.0 : 0.0;

        // Sort highest-value enchantments first so conflicting extras get discounted instead of the best one
        scored.sort((a, b) -> Double.compare(b.getValue(), a.getValue()));

        List<Enchantment> accepted = new ArrayList<>();
        double total = 0.0;
        int compatibleCount = 0;

        for (Map.Entry<Enchantment, Double> entry : scored) {
            Enchantment ench = entry.getKey();
            double val = entry.getValue();
            boolean conflicts = false;
            for (Enchantment prev : accepted) {
                if (prev.conflictsWith(ench)) {
                    conflicts = true;
                    break;
                }
            }
            if (conflicts) {
                // Conflicting enchantment on a book can't be combined with the stronger one -> steep discount
                total += val * 0.15;
            } else {
                accepted.add(ench);
                total += val;
                compatibleCount++;
            }
        }

        // Compatible multi-enchant books save anvil XP -> small +10% synergy bonus
        if (isBook && compatibleCount >= 2) {
            total *= 1.10;
        }
        // Curses reduce resale value by 15%
        if (hasCurse) {
            total *= 0.85;
        }
        return total;
    }

    private static double estimateGearBaseMaterialValue(Material m) {
        String n = m.name();
        if (n.equals("MACE")) return 15000.0;
        if (n.startsWith("NETHERITE_")) return 3500.0;
        if (n.startsWith("DIAMOND_")) return 600.0;
        if (n.startsWith("IRON_") || n.startsWith("COPPER_")) return 120.0;
        if (n.startsWith("GOLDEN_")) return 150.0;
        if (m == Material.ELYTRA) return 8000.0;
        if (m == Material.TRIDENT) return 3500.0;
        if (m == Material.BOW || m == Material.CROSSBOW) return 150.0;
        return 100.0;
    }

    private static double estimateExtractionKeyValue(ItemStack item) {
        if (item == null || !item.hasItemMeta()) return -1.0;
        String tier = getExtractionKeyTier(item);
        double base = -1.0;
        if (tier != null) {
            base = switch (tier.toLowerCase(Locale.ROOT)) {
                case "marked" -> 15000.0;
                case "vault" -> 7500.0;
                case "armory" -> 3500.0;
                default -> -1.0;
            };
        }
        if (base <= 0.0) {
            ItemMeta meta = item.getItemMeta();
            if (meta == null || !meta.hasDisplayName()) return -1.0;
            String dn = ChatColor.stripColor(meta.getDisplayName()).toLowerCase(Locale.ROOT);
            if (dn.contains("marked room key")) base = 15000.0;
            else if (dn.contains("vault key")) base = 7500.0;
            else if (dn.contains("armory key")) base = 3500.0;
        }
        if (base <= 0.0) return -1.0;
        if (tier != null) {
            int max = getExtractionKeyMaxUses(tier);
            int uses = getExtractionKeyUses(item);
            if (uses >= 0 && uses < max) {
                return base * ((double) uses / max);
            }
        }
        return base;
    }

    private double estimateMountBridleValue(ItemStack item) {
        if (item == null || !item.hasItemMeta()) return -1.0;
        ItemMeta meta = item.getItemMeta();
        if (meta == null) return -1.0;
        boolean isBridle = meta.getPersistentDataContainer().has(
            new NamespacedKey("grandlandextraction", "fir_mount"), PersistentDataType.STRING);
        if (!isBridle && meta.hasDisplayName() && isFoundInRaid(item)) {
            String dn = ChatColor.stripColor(meta.getDisplayName()).toLowerCase(Locale.ROOT);
            isBridle = dn.contains("bridle");
        }
        if (!isBridle) return -1.0;
        String rarity = getFirRarity(item);
        if (rarity == null) return 3500.0;
        return switch (rarity.toUpperCase(Locale.ROOT)) {
            case "COMMON" -> 1500.0;
            case "UNCOMMON" -> 3500.0;
            case "RARE" -> 8500.0;
            case "EPIC" -> 20000.0;
            case "LEGENDARY" -> 45000.0;
            case "ULTIMATE" -> 100000.0;
            default -> 3500.0;
        };
    }

    private static boolean hasAnyEnchantments(ItemStack item) {
        ItemMeta meta = item.getItemMeta();
        return meta != null && meta.hasEnchants();
    }

    private static int countEnchants(ItemStack item) {
        ItemMeta meta = item.getItemMeta();
        if (meta instanceof EnchantmentStorageMeta esm) return esm.getStoredEnchants().size();
        return meta != null ? meta.getEnchants().size() : 0;
    }

    private static int getDurabilityPercent(ItemStack item) {
        int max = item.getType().getMaxDurability();
        if (max <= 0) return 100;
        ItemMeta meta = item.getItemMeta();
        if (meta instanceof Damageable dmg) {
            int rem = Math.max(0, max - dmg.getDamage());
            return Math.max(1, (int) Math.round((rem * 100.0) / max));
        }
        return 100;
    }

    @SuppressWarnings("deprecation")
    private static int getCustomXpBottleAmount(ItemStack item) {
        if (item == null || item.getType() != Material.EXPERIENCE_BOTTLE || !item.hasItemMeta()) return 0;
        ItemMeta meta = item.getItemMeta();
        if (meta == null) return 0;
        NamespacedKey key = new NamespacedKey("grandlandxpbottle", "xp_amount");
        Integer amt = meta.getPersistentDataContainer().get(key, PersistentDataType.INTEGER);
        return amt != null && amt > 0 ? amt : 0;
    }

    private static String itemSignature(ItemStack item) {
        StringBuilder sb = new StringBuilder(item.getType().name());
        int customXp = getCustomXpBottleAmount(item);
        if (customXp > 0) {
            sb.append("|XP:").append(customXp);
        }
        String keyTier = getExtractionKeyTier(item);
        if (keyTier != null) {
            int uses = getExtractionKeyUses(item);
            int max = getExtractionKeyMaxUses(keyTier);
            sb.append("|KEY:").append(keyTier.toLowerCase(Locale.ROOT)).append(':').append(uses).append('/').append(max);
        }
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            if (meta.hasDisplayName()) {
                sb.append("|N:").append(ChatColor.stripColor(meta.getDisplayName()).toLowerCase(Locale.ROOT));
            }
            TreeMap<String, Integer> enchMap = new TreeMap<>();
            if (meta.hasEnchants()) {
                for (Map.Entry<Enchantment, Integer> e : meta.getEnchants().entrySet()) {
                    String en = e.getKey().getName();
                    if (en != null) enchMap.put(en, e.getValue());
                }
            }
            if (meta instanceof EnchantmentStorageMeta esm && esm.hasStoredEnchants()) {
                for (Map.Entry<Enchantment, Integer> e : esm.getStoredEnchants().entrySet()) {
                    String en = e.getKey().getName();
                    if (en != null) enchMap.put("S:" + en, e.getValue());
                }
            }
            if (!enchMap.isEmpty()) {
                sb.append("|E:").append(enchMap);
            }
        }
        return sb.toString();
    }

    private static double roundCleanPrice(double v) {
        if (v >= 100.0) return Math.round(v);
        if (v >= 10.0) return Math.round(v * 2.0) / 2.0;
        return round2(v);
    }

    private static String formatPercent(double pct) {
        if (pct == Math.floor(pct)) return ((int) pct) + "%";
        return String.format(Locale.US, "%.1f%%", pct);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onChatSearch(AsyncPlayerChatEvent event) {
        Player p = event.getPlayer();

        PendingListingEdit editPend = pendingListingEdits.remove(p.getUniqueId());
        if (editPend != null) {
            event.setCancelled(true);
            String msg = event.getMessage().trim();
            Bukkit.getScheduler().runTask(this, () -> {
                if (!msg.equalsIgnoreCase("cancel")) {
                    Listing l = listings.get(editPend.listingId);
                    if (l == null || !l.seller.equals(p.getUniqueId())) {
                        p.sendMessage(color("&8[&6Flea Market&8] &cThat listing is no longer active."));
                    } else {
                        double parsed = parsePrice(msg);
                        if (parsed < minPrice || parsed > maxPrice) {
                            pendingListingEdits.put(p.getUniqueId(), editPend);
                            p.sendMessage(color("&8[&6Flea Market&8] &cInvalid price — type a number between &e"
                                + formatMoney(minPrice) + " &cand &e" + formatMoney(maxPrice) + " &c(or &fcancel&c):"));
                            return;
                        }
                        double newPrice = round2(parsed);
                        double basis = Math.max(l.price, l.highestFeeBasisPrice);
                        double diffFee = 0.0;
                        if (newPrice > basis + 0.005) {
                            double effFeePct = l.isBundle()
                                ? effectiveListingFeePercentForBundle(l.bundleItems)
                                : effectiveListingFeePercent(l.item);
                            if (effFeePct > 0.0) {
                                diffFee = round2((newPrice - basis) * (effFeePct / 100.0));
                                if (diffFee > 0.0) {
                                    if (!economy.has(p, diffFee)) {
                                        pendingListingEdits.put(p.getUniqueId(), editPend);
                                        p.sendMessage(color("&8[&6Flea Market&8] &cRaising price requires &e" + formatMoney(diffFee)
                                            + " &cfor the " + formatPercent(effFeePct) + " listing fee difference (or type &fcancel&c):"));
                                        return;
                                    }
                                    EconomyResponse feeResp = economy.withdrawPlayer(p, diffFee);
                                    if (!feeResp.transactionSuccess()) {
                                        pendingListingEdits.put(p.getUniqueId(), editPend);
                                        p.sendMessage(color("&8[&6Flea Market&8] &cFee payment failed: " + feeResp.errorMessage));
                                        return;
                                    }
                                    recordActivityReport(p.getUniqueId(), p.getName(), "flea", "listing_fee",
                                        "Flea Market", friendlyItemName(l.item), l.item.getAmount(), -diffFee, newPrice, diffFee,
                                        "Reprice listing fee difference (" + formatPercent(effFeePct) + ")");
                                }
                            }
                        }
                        double oldPrice = l.price;
                        l.price = newPrice;
                        if (newPrice > l.highestFeeBasisPrice) {
                            l.highestFeeBasisPrice = newPrice;
                        }
                        l.createdAtMs = System.currentTimeMillis();
                        saveData();
                        p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.8f, 1.3f);
                        String feeNote = diffFee > 0.0 ? " &7(Fee: &c-" + formatMoney(diffFee) + "&7)" : "";
                        p.sendMessage(color("&8[&6Flea Market&8] &aUpdated &f" + l.item.getAmount() + "x "
                            + friendlyItemName(l.item) + " &afrom &7" + formatMoney(oldPrice)
                            + " &a\u2192 &e" + formatMoney(l.price) + feeNote + "&a!"));
                    }
                }
                openMarketGui(p, editPend.returnState);
            });
            return;
        }

        PendingSetPrice setPend = pendingSetPrices.remove(p.getUniqueId());
        if (setPend != null) {
            event.setCancelled(true);
            String msg = event.getMessage().trim();
            Bukkit.getScheduler().runTask(this, () -> {
                if (msg.equalsIgnoreCase("cancel")) {
                    for (ItemStack it : setPend.items) returnItemSafely(p, it);
                    p.sendMessage(color("&8[&6Flea Market&8] &eSet listing cancelled — all items returned safely."));
                    return;
                }
                double parsed = parsePrice(msg);
                if (parsed < minPrice || parsed > maxPrice) {
                    pendingSetPrices.put(p.getUniqueId(), setPend);
                    p.sendMessage(color("&8[&6Flea Market&8] &cInvalid price — type a number between &e"
                        + formatMoney(minPrice) + " &cand &e" + formatMoney(maxPrice) + " &c(or &fcancel&c):"));
                    return;
                }
                int cap = getMaxSlotsFor(p.getUniqueId());
                int used = countActiveListings(p.getUniqueId());
                if (used >= cap) {
                    for (ItemStack it : setPend.items) returnItemSafely(p, it);
                    p.sendMessage(color("&8[&6Flea Market&8] &cListing slot cap reached — all items returned safely."));
                    return;
                }
                double effFeePct = effectiveListingFeePercentForBundle(setPend.items);
                double feePaid = 0.0;
                if (effFeePct > 0.0) {
                    double fee = round2(parsed * (effFeePct / 100.0));
                    if (fee > 0.0 && !economy.has(p, fee)) {
                        pendingSetPrices.put(p.getUniqueId(), setPend);
                        p.sendMessage(color("&8[&6Flea Market&8] &cYou need &e" + formatMoney(fee) + " &cfor the non-refundable " + formatPercent(effFeePct) + " listing fee (or type &fcancel&c):"));
                        return;
                    }
                    if (fee > 0.0) {
                        EconomyResponse feeResp = economy.withdrawPlayer(p, fee);
                        if (!feeResp.transactionSuccess()) {
                            pendingSetPrices.put(p.getUniqueId(), setPend);
                            p.sendMessage(color("&8[&6Flea Market&8] &cFee payment failed: " + feeResp.errorMessage));
                            return;
                        }
                        feePaid = fee;
                        recordActivityReport(p.getUniqueId(), p.getName(), "flea", "listing_fee",
                            "Flea Market", setPend.title + " (Bundle)", setPend.items.size(), -feePaid, round2(parsed), feePaid,
                            "Upfront set listing fee (" + formatPercent(effFeePct) + ")");
                    }
                }
                long id = nextListingId++;
                Listing created = new Listing(id, p.getUniqueId(), p.getName(), setPend.items.get(0).clone(),
                    round2(parsed), System.currentTimeMillis(), setPend.items, setPend.title);
                listings.put(id, created);
                saveData();
                p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.8f, 1.3f);
                String firNote = isListingFoundInRaid(created)
                    ? " &a(0% FiR Fee!)"
                    : (feePaid > 0.0 ? " &7(Fee: &c-" + formatMoney(feePaid) + "&7)" : "");
                p.sendMessage(color("&8[&6Flea Market&8] &aListed Set &d" + setPend.title + " &8(" + setPend.items.size()
                    + " items) &afor &e" + formatMoney(parsed) + firNote + "&a!"));
            });
            return;
        }

        PendingCustomPrice custom = pendingCustomPrices.remove(p.getUniqueId());
        if (custom != null) {
            event.setCancelled(true);
            String msg = event.getMessage().trim();
            if (!msg.equalsIgnoreCase("cancel")) {
                double parsed = parsePrice(msg);
                if (parsed >= minPrice && parsed <= maxPrice) {
                    if (custom.index >= 0 && custom.index < custom.entries.size()) {
                        ReviewEntry e = custom.entries.get(custom.index);
                        e.price = parsed;
                        e.reason = "Custom Price";
                        e.clampedToFloor = false;
                    }
                } else {
                    p.sendMessage(color("&8[&6Flea Market&8] &cInvalid price — must be between "
                        + formatMoney(minPrice) + " and " + formatMoney(maxPrice) + "."));
                }
            }
            Bukkit.getScheduler().runTask(this, () -> openSellReviewGui(p, custom.entries));
            return;
        }

        PendingCustomBuy customBuy = pendingCustomBuys.remove(p.getUniqueId());
        if (customBuy != null) {
            event.setCancelled(true);
            String msg = event.getMessage().trim();
            if (msg.equalsIgnoreCase("cancel")) {
                Bukkit.getScheduler().runTask(this, () -> openMarketGui(p, customBuy.returnState));
                return;
            }
            int parsedQty = -1;
            try {
                parsedQty = Integer.parseInt(msg.replace(",", ""));
            } catch (NumberFormatException ignored) {
            }
            final int qty = parsedQty;
            Bukkit.getScheduler().runTask(this, () -> {
                if (qty <= 0) {
                    p.sendMessage(color("&8[&6Flea Market&8] &cEnter a valid positive whole number!"));
                    openMarketGui(p, customBuy.returnState);
                } else {
                    executePoolPurchase(p, customBuy.poolIds, qty, customBuy.returnState);
                }
            });
            return;
        }

        GuiState st = pendingSearch.remove(p.getUniqueId());
        if (st == null) return;

        event.setCancelled(true);
        String msg = event.getMessage().trim();
        if (msg.equalsIgnoreCase("clear")) {
            st.searchQuery = "";
        } else if (!msg.equalsIgnoreCase("cancel")) {
            st.searchQuery = msg;
            st.page = 0;
        }
        Bukkit.getScheduler().runTask(this, () -> openMarketGui(p, st));
    }

    // -------------------- Maintenance: Overpriced Auto-Return, Auto-Reprice & 14d Foreclosure --------------------

    private int getFireworkPower(ItemStack stack) {
        if (stack == null || stack.getType() != Material.FIREWORK_ROCKET) return 1;
        ItemMeta meta = stack.getItemMeta();
        if (meta instanceof FireworkMeta fm) {
            int p = fm.getPower();
            if (p > 0) return Math.max(1, Math.min(3, p));
        }
        return 1;
    }

    private double estimateFireworkRocketValue(OfflinePlayer p, ItemStack stack) {
        if (stack == null || stack.getType() != Material.FIREWORK_ROCKET) return -1.0;
        int power = getFireworkPower(stack);
        int effects = 0;
        ItemMeta meta = stack.getItemMeta();
        if (meta instanceof FireworkMeta fm) {
            effects = fm.getEffectsSize();
        }
        double gpSell = getShopUnitSellPrice(p, new ItemStack(Material.GUNPOWDER));
        double gpBuy = getShopUnitBuyPrice(p, new ItemStack(Material.GUNPOWDER));
        double paperSell = Math.max(0.0, getShopUnitSellPrice(p, new ItemStack(Material.PAPER)));
        double starSell = effects > 0 ? Math.max(0.0, getShopUnitSellPrice(p, new ItemStack(Material.FIREWORK_STAR))) : 0.0;
        double ingSell = (gpSell > 0.0) ? ((power * gpSell) + paperSell + (effects * starSell)) / 3.0 : -1.0;
        if (ingSell > 0.0) {
            double est = ingSell * 2.0;
            if (gpBuy > 0.0) {
                double cap = ((power * gpBuy) + Math.max(paperSell * 4.0, 0.12) + (effects * starSell * 2.0)) / 3.0
                    * (1.0 - (shopDiscountPercent / 100.0));
                if (cap > 0.0 && est > cap) est = cap;
            }
            return round2(Math.max(0.01, est));
        }
        double val = getShopUnitSellPrice(p, new ItemStack(Material.FIREWORK_ROCKET));
        return val > 0.0 ? round2(val * 2.0 * power) : -1.0;
    }

    private double estimateBaselineUnitPrice(OfflinePlayer seller, ItemStack stack) {
        if (stack == null || stack.getType() == Material.AIR) return -1.0;
        int customXp = getCustomXpBottleAmount(stack);
        if (customXp > 0) {
            double vanillaBuy = getShopUnitBuyPrice(seller, new ItemStack(Material.EXPERIENCE_BOTTLE));
            double xpUnit = vanillaBuy > 0.0 ? (vanillaBuy / 7.0) : 2.0;
            return customXp * xpUnit;
        }
        double shopBuy = getShopUnitBuyPrice(seller, stack);
        if (stack.getType() == Material.ENCHANTED_BOOK) {
            return shopBuy > 0.0 ? shopBuy : calculateEnchantedBookValue(seller, stack);
        }
        if (hasAnyEnchantments(stack)) {
            return calculateEnchantedGearValue(seller, stack, shopBuy);
        }
        if (shopBuy > 0.0) return shopBuy * getUnenchantedDurabilityMultiplier(stack);
        if (stack.getType() == Material.FIREWORK_ROCKET) {
            double fwVal = estimateFireworkRocketValue(seller, stack);
            if (fwVal > 0.0) return fwVal;
        }
        double shopSell = getShopUnitSellPrice(seller, stack);
        if (shopSell > 0.0) return shopSell * 2.0 * getUnenchantedDurabilityMultiplier(stack);
        return estimateExtractionKeyValue(stack);
    }

    private double findLowestCompetingUnitPrice(ItemStack item, UUID excludeSeller) {
        String sig = itemSignature(item);
        double baselineUnit = estimateBaselineUnitPrice(Bukkit.getOfflinePlayer(excludeSeller), item);
        int totalMarketQty = 0;
        int ownQty = 0;
        Map<Double, Integer> tierQty = new TreeMap<>();
        double lowestRawNonBait = Double.MAX_VALUE;

        for (Listing l : listings.values()) {
            if (l.isBundle()) continue;
            if (requireProperty && !hasActiveProperty(l.seller)) continue;
            if (!sig.equals(itemSignature(l.item))) continue;
            int amt = Math.max(1, l.item.getAmount());
            totalMarketQty += amt;
            if (l.seller.equals(excludeSeller)) {
                ownQty += amt;
                continue;
            }
            double u = round2(l.price / amt);
            if (baselineUnit > 0.0 && u < baselineUnit * 0.50) continue; // Ignore <50% bait listings!
            tierQty.merge(u, amt, Integer::sum);
            if (u < lowestRawNonBait) lowestRawNonBait = u;
        }
        if (tierQty.isEmpty()) return -1.0;

        // Supply-share filter: ignore tiny-stock (<5%) price tiers when total market supply >= 20
        if (totalMarketQty >= 20) {
            int minTierQty = Math.max(2, (int) Math.ceil(totalMarketQty * 0.05));
            for (Map.Entry<Double, Integer> e : tierQty.entrySet()) {
                if (e.getValue() >= minTierQty) {
                    return e.getKey();
                }
            }
            // If all competing offers are tiny (<5%) and seller holds stock, ignore them as noise!
            if (ownQty > 0) return -1.0;
        }
        return lowestRawNonBait < Double.MAX_VALUE ? lowestRawNonBait : -1.0;
    }

    private enum AuditStatus {
        OK, UNDERCUT, BAIT_SKIP, BUMP_SELL_FLOOR, BUMP_MARKET_ROSE, OVERPRICED, STALE
    }

    private static final class AuditResult {
        final AuditStatus status;
        final double suggestedTotal;
        final double marketUnit;
        final String detail;

        AuditResult(AuditStatus status, double suggestedTotal, double marketUnit, String detail) {
            this.status = status;
            this.suggestedTotal = suggestedTotal;
            this.marketUnit = marketUnit;
            this.detail = detail;
        }
    }

    private AuditResult auditListing(Player p, Listing l) {
        if (l == null || l.isBundle()) return new AuditResult(AuditStatus.OK, l != null ? l.price : 0.0, -1.0, "");
        int qty = Math.max(1, l.item.getAmount());
        double curUnit = l.price / qty;
        double lowestOther = findLowestCompetingUnitPrice(l.item, p.getUniqueId());
        double refUnit = estimateReferenceUnitPrice(p, l.item, p.getUniqueId());
        long ageDays = (System.currentTimeMillis() - l.createdAtMs) / 86_400_000L;

        // 1. Live /vendor sell-floor safety check (rank-aware!) -> bump UP to close arbitrage
        double shopSellUnit = getShopUnitSellPrice(p, l.item);
        double effectiveTax = effectiveTotalFeePercent(l.item);
        double taxKeep = Math.max(0.1, 1.0 - (effectiveTax / 100.0));
        double safeFloorUnit = (respectShopSellFloor && shopSellUnit > 0.0)
            ? (shopSellUnit / taxKeep) * 1.02 : -1.0;
        if (safeFloorUnit > 0.0 && curUnit < safeFloorUnit - 0.01) {
            return new AuditResult(AuditStatus.BUMP_SELL_FLOOR, round2(safeFloorUnit * qty), lowestOther,
                "Below your /sell floor");
        }

        // 2. Overpriced (>2x reference)
        if (refUnit > 0.0 && curUnit > refUnit * overpriceMultiplier) {
            ReviewEntry calc = calculateAutoPrice(p, l.item, true);
            if (calc.price > 0.0 && calc.price < l.price - 0.009) {
                return new AuditResult(AuditStatus.OVERPRICED, calc.price, lowestOther, "Overpriced (>2x market)");
            }
        }

        // 2b. Above live /shop Buy -> pull down to discount% under /shop Buy (safely above /sell floor)
        double shopBuyUnitCheck = getShopUnitBuyPrice(p, l.item);
        if (shopBuyUnitCheck > 0.0 && curUnit > shopBuyUnitCheck + 0.009) {
            double durMultCheck = (!hasAnyEnchantments(l.item)) ? getUnenchantedDurabilityMultiplier(l.item) : 1.0;
            double underShopUnit = shopBuyUnitCheck * (1.0 - (shopDiscountPercent / 100.0)) * durMultCheck;
            if (safeFloorUnit > 0.0) underShopUnit = Math.max(underShopUnit, safeFloorUnit);
            double targetTotal = round2(underShopUnit * qty);
            if (targetTotal > 0.0 && targetTotal < l.price - 0.009) {
                return new AuditResult(AuditStatus.OVERPRICED, targetTotal, shopBuyUnitCheck,
                    "Above /shop Buy (" + formatMoney(shopBuyUnitCheck) + "/ea)");
            }
        }

        // 3. Undercut vs real supply-share market low (with >50% extreme-drop guard)
        if (lowestOther > 0.0 && curUnit > lowestOther + 0.009) {
            double target = calculateAutoPrice(p, l.item).price;
            if (safeFloorUnit > 0.0) target = Math.max(target, round2(safeFloorUnit * qty));
            if (target > 0.0 && target < l.price - 0.009) {
                if (safeFloorUnit <= 0.0 && target < l.price * 0.50) {
                    return new AuditResult(AuditStatus.BAIT_SKIP, target, lowestOther,
                        "Custom item drop >50% vs " + formatMoney(lowestOther) + "/ea (manual review)");
                }
                return new AuditResult(AuditStatus.UNDERCUT, target, lowestOther,
                    "Undercut (low " + formatMoney(lowestOther) + "/ea)");
            }
        }

        // 4. Safe upward bump when cheaper supply sold out (>15% below next real seller, capped below /vendor buy)
        if (lowestOther > 0.0 && curUnit < lowestOther * 0.85) {
            double shopBuyUnit = getShopUnitBuyPrice(p, l.item);
            double durMult = (!hasAnyEnchantments(l.item)) ? getUnenchantedDurabilityMultiplier(l.item) : 1.0;
            double capUnit = shopBuyUnit > 0.0
                ? shopBuyUnit * (1.0 - (shopDiscountPercent / 100.0)) * durMult
                : lowestOther;
            double targetUnit = Math.min(lowestOther, capUnit);
            if (targetUnit > curUnit + 0.01) {
                return new AuditResult(AuditStatus.BUMP_MARKET_ROSE, round2(targetUnit * qty), lowestOther,
                    "Market rose to " + formatMoney(lowestOther) + "/ea");
            }
        }

        // 5. Stale (unsold >= staleWarnDays)
        if (ageDays >= staleWarnDays) {
            ReviewEntry calc = calculateAutoPrice(p, l.item);
            if (safeFloorUnit <= 0.0 && calc.price > 0.0 && calc.price < l.price * 0.50) {
                return new AuditResult(AuditStatus.BAIT_SKIP, calc.price, lowestOther,
                    "Stale (" + ageDays + "d), suggested drop >50%");
            }
            return new AuditResult(AuditStatus.STALE, calc.price, lowestOther,
                "Stale (" + ageDays + "d unsold)");
        }

        return new AuditResult(AuditStatus.OK, l.price, lowestOther, "OK");
    }

    private void printPriceAuditReport(Player p) {
        List<String> lines = new ArrayList<>();
        int total = 0;
        for (Listing l : listings.values()) {
            if (!l.seller.equals(p.getUniqueId()) || l.isBundle()) continue;
            total++;
            AuditResult ar = auditListing(p, l);
            if (ar.status == AuditStatus.OK) continue;
            String colorTag = switch (ar.status) {
                case BUMP_SELL_FLOOR, BUMP_MARKET_ROSE -> "&a\u25B2";
                case UNDERCUT -> "&e\u26A0";
                case BAIT_SKIP -> "&c\u26A0";
                default -> "&6\u26A0";
            };
            lines.add(color(colorTag + " &f" + l.item.getAmount() + "x " + friendlyItemName(l.item)
                + " &7(" + formatMoney(l.price) + " \u2192 &e" + formatMoney(ar.suggestedTotal)
                + "&7) &8— " + ar.detail));
        }
        p.sendMessage(color("&8&m-----------------------------------------------------"));
        if (lines.isEmpty()) {
            p.sendMessage(color("&a&lPrice Audit Clean! &7All " + total + " listing(s) look fairly priced."));
        } else {
            p.sendMessage(color("&6&lFlea Price Audit &8(" + lines.size() + " of " + total + " flagged):"));
            for (String ln : lines) p.sendMessage(ln);
            p.sendMessage(color("&7Tip: &eLeft-Click &7the Gold Block to auto-fix safe ones, or &eRight-Click &7any item to set its price manually!"));
        }
        p.sendMessage(color("&8&m-----------------------------------------------------"));
    }

    private double estimateReferenceUnitPrice(OfflinePlayer seller, ItemStack stack, UUID sellerId) {
        double competing = findLowestCompetingUnitPrice(stack, sellerId);
        double shopBuy = getShopUnitBuyPrice(seller, stack);
        double scaledShopBuy = (shopBuy > 0.0 && stack.getType() != Material.ENCHANTED_BOOK
            && !hasAnyEnchantments(stack) && getCustomXpBottleAmount(stack) <= 0)
            ? shopBuy * getUnenchantedDurabilityMultiplier(stack)
            : shopBuy;
        double baseRef = Math.max(competing, scaledShopBuy);
        if (baseRef > 0.0 && stack.getType() != Material.ENCHANTED_BOOK && !hasAnyEnchantments(stack) && getCustomXpBottleAmount(stack) <= 0) {
            return baseRef;
        }
        int customXp = getCustomXpBottleAmount(stack);
        if (customXp > 0) {
            double vanillaBuy = getShopUnitBuyPrice(seller, new ItemStack(Material.EXPERIENCE_BOTTLE));
            double xpUnit = vanillaBuy > 0.0 ? (vanillaBuy / 7.0) : 2.0;
            return Math.max(competing, customXp * xpUnit);
        }
        if (stack.getType() == Material.ENCHANTED_BOOK) {
            return Math.max(baseRef, calculateEnchantedBookValue(seller, stack));
        }
        if (hasAnyEnchantments(stack)) {
            return Math.max(baseRef, calculateEnchantedGearValue(seller, stack, shopBuy));
        }
        if (stack.getType() == Material.FIREWORK_ROCKET) {
            return Math.max(baseRef, estimateFireworkRocketValue(seller, stack));
        }
        return Math.max(baseRef, Math.max(estimateExtractionKeyValue(stack), estimateMountBridleValue(stack)));
    }

    private static final class RepricePreview {
        int downCount;
        int upCount;
        double upwardFeeTotal;
        final List<String> feeBreakdown = new ArrayList<>();
    }

    private RepricePreview computeRepricePreview(Player p) {
        RepricePreview prev = new RepricePreview();
        Map<String, AuditResult> auditCache = new HashMap<>();
        for (Listing l : listings.values()) {
            if (!l.seller.equals(p.getUniqueId()) || l.isBundle()) continue;
            String aKey = itemSignature(l.item) + ":" + round2(l.price / Math.max(1, l.item.getAmount()));
            AuditResult ar = auditCache.computeIfAbsent(aKey, k -> auditListing(p, l));
            if (ar.status == AuditStatus.OK || ar.status == AuditStatus.BAIT_SKIP) continue;
            if (ar.suggestedTotal >= minPrice && ar.suggestedTotal <= maxPrice
                    && Math.abs(ar.suggestedTotal - l.price) >= 0.01) {
                double newPrice = round2(ar.suggestedTotal);
                if (newPrice > l.price) {
                    prev.upCount++;
                    double basis = Math.max(l.price, l.highestFeeBasisPrice);
                    if (newPrice > basis + 0.005) {
                        double effFeePct = effectiveListingFeePercent(l.item);
                        if (effFeePct > 0.0) {
                            double diffFee = round2((newPrice - basis) * (effFeePct / 100.0));
                            if (diffFee > 0.0) {
                                prev.upwardFeeTotal = round2(prev.upwardFeeTotal + diffFee);
                                if (prev.feeBreakdown.size() < 6) {
                                    prev.feeBreakdown.add("&8• &f" + l.item.getAmount() + "x " + friendlyItemName(l.item)
                                        + "&7: " + formatMoney(l.price) + " \u2192 &a" + formatMoney(newPrice)
                                        + " &8(&c-" + formatMoney(diffFee) + "&8)");
                                }
                            }
                        }
                    }
                } else {
                    prev.downCount++;
                }
            }
        }
        return prev;
    }

    private void handleSmartRepriceClick(Player p, GuiState st) {
        RepricePreview prev = computeRepricePreview(p);
        if (prev.upwardFeeTotal > 0.0) {
            openRepriceConfirmGui(p, st, prev);
            return;
        }
        repriceUndercutAndStaleListings(p, st, true);
    }

    private void openRepriceConfirmGui(Player p, GuiState returnState, RepricePreview prev) {
        RepriceConfirmHolder holder = new RepriceConfirmHolder(returnState);
        Inventory gui = Bukkit.createInventory(holder, 27, color("&8Confirm Reprice &7(Fee: &c-" + formatMoney(prev.upwardFeeTotal) + "&7)"));
        holder.gui = gui;

        ItemStack glass = makeButton(Material.GRAY_STAINED_GLASS_PANE, "&8 ", Collections.emptyList());
        for (int i = 0; i < 27; i++) gui.setItem(i, glass);

        List<String> allLore = new ArrayList<>();
        allLore.add("&7Lower / Match Undercut: &e" + prev.downCount + " listing(s) &a(FREE)");
        allLore.add("&7Bump Up Underpriced \u25B2: &a" + prev.upCount + " listing(s)");
        allLore.add("&7Upward Incremental Fee: &c-" + formatMoney(prev.upwardFeeTotal));
        if (!prev.feeBreakdown.isEmpty()) {
            allLore.add("&8&m------------------------");
            allLore.addAll(prev.feeBreakdown);
            if (prev.upCount > prev.feeBreakdown.size()) {
                allLore.add("&8  ...and " + (prev.upCount - prev.feeBreakdown.size()) + " more");
            }
        }
        allLore.add("&8&m------------------------");
        allLore.add("&aClick to reprice ALL & pay -" + formatMoney(prev.upwardFeeTotal));
        gui.setItem(11, makeButton(Material.LIME_WOOL,
            "&a&lReprice All &8(&c-" + formatMoney(prev.upwardFeeTotal) + " Fee&8)",
            allLore));

        double bal = economy != null ? economy.getBalance(p) : 0.0;
        gui.setItem(13, makeButton(Material.GOLD_BLOCK,
            "&6&lWhy Is There an Upward Fee?",
            Arrays.asList(
                "&7Lowering prices is always &a100% FREE&7.",
                "&7Raising a listing above its previous",
                "&7paid price charges &e" + formatMoneyPct(listingFeePercent) + " &7only on",
                "&7the added price difference.",
                "&8&m------------------------",
                "&7Your Balance: &e" + formatMoney(bal),
                "&7Total Upward Fee: &c-" + formatMoney(prev.upwardFeeTotal)
            )));

        List<String> downLore = new ArrayList<>();
        downLore.add("&7Lower / Match Undercut: &e" + prev.downCount + " listing(s) &a(FREE)");
        downLore.add("&7Skips all &a" + prev.upCount + " &7upward bump(s)");
        downLore.add("&7Cost to you: &a&l" + formatMoney(0.0));
        downLore.add("&8&m------------------------");
        downLore.add(prev.downCount > 0
            ? "&bClick to ONLY lower items for FREE!"
            : "&8(No downward changes needed right now)");
        gui.setItem(15, makeButton(Material.LIGHT_BLUE_WOOL,
            "&b&lDownward Only &8(&aFREE — " + formatMoney(0.0) + "&8)",
            downLore));

        gui.setItem(22, makeButton(Material.ARROW,
            "&e\u2190 Cancel & Back to My Listings",
            Collections.singletonList("&7Return without changing any prices")));

        p.playSound(p.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 0.7f, 1.2f);
        p.openInventory(gui);
    }

    private String formatMoneyPct(double pct) {
        return (pct == Math.floor(pct)) ? ((int) pct) + "%" : String.format(Locale.US, "%.1f%%", pct);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onRepriceConfirmClick(InventoryClickEvent event) {
        Inventory top = event.getView().getTopInventory();
        if (!(top.getHolder() instanceof RepriceConfirmHolder holder)) return;
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player p)) return;
        if (isUiButton(p.getItemOnCursor())) p.setItemOnCursor(null);
        if (event.getClickedInventory() != top) return;

        int slot = event.getSlot();
        if (slot == 11) {
            repriceUndercutAndStaleListings(p, holder.returnState, true);
        } else if (slot == 15) {
            repriceUndercutAndStaleListings(p, holder.returnState, false);
        } else if (slot == 22) {
            p.playSound(p.getLocation(), Sound.UI_BUTTON_CLICK, 0.7f, 1.0f);
            openMarketGui(p, holder.returnState);
        }
    }

    private void repriceUndercutAndStaleListings(Player p, GuiState st, boolean allowUpward) {
        int downCount = 0;
        int upCount = 0;
        int skippedUpCount = 0;
        double totalRepriceFee = 0.0;
        List<String> skippedNames = new ArrayList<>();
        Map<String, AuditResult> auditCache = new HashMap<>();
        long now = System.currentTimeMillis();
        for (Listing l : listings.values()) {
            if (!l.seller.equals(p.getUniqueId()) || l.isBundle()) continue;
            String aKey = itemSignature(l.item) + ":" + round2(l.price / Math.max(1, l.item.getAmount()));
            AuditResult ar = auditCache.computeIfAbsent(aKey, k -> auditListing(p, l));
            if (ar.status == AuditStatus.OK) continue;
            if (ar.status == AuditStatus.BAIT_SKIP) {
                skippedNames.add(l.item.getAmount() + "x " + friendlyItemName(l.item));
                continue;
            }
            if (ar.suggestedTotal >= minPrice && ar.suggestedTotal <= maxPrice
                    && Math.abs(ar.suggestedTotal - l.price) >= 0.01) {
                double newPrice = round2(ar.suggestedTotal);
                if (newPrice > l.price && !allowUpward) {
                    skippedUpCount++;
                    continue;
                }
                double basis = Math.max(l.price, l.highestFeeBasisPrice);
                if (newPrice > basis + 0.005) {
                    double effFeePct = effectiveListingFeePercent(l.item);
                    if (effFeePct > 0.0) {
                        double diffFee = round2((newPrice - basis) * (effFeePct / 100.0));
                        if (diffFee > 0.0) {
                            if (!economy.has(p, diffFee) || !economy.withdrawPlayer(p, diffFee).transactionSuccess()) {
                                skippedNames.add(l.item.getAmount() + "x " + friendlyItemName(l.item) + " (need " + formatMoney(diffFee) + " fee)");
                                continue;
                            }
                            totalRepriceFee = round2(totalRepriceFee + diffFee);
                        }
                    }
                }
                if (newPrice > l.price) upCount++;
                else downCount++;
                l.price = newPrice;
                if (newPrice > l.highestFeeBasisPrice) {
                    l.highestFeeBasisPrice = newPrice;
                }
                l.createdAtMs = now;
            }
        }
        int totalChanged = downCount + upCount;
        if (totalChanged > 0) {
            saveData();
            if (totalRepriceFee > 0.0) {
                recordActivityReport(p.getUniqueId(), p.getName(), "flea", "listing_fee",
                    "Flea Market", "Auto-Reprice Bump", upCount, -totalRepriceFee, 0.0, totalRepriceFee,
                    "Incremental listing fee on upward reprice");
            }
            p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.8f, 1.3f);
            String feeNote = totalRepriceFee > 0.0 ? " &7(Upward Fee: &c-" + formatMoney(totalRepriceFee) + "&7)" : " &7(&aFREE&7)";
            String skippedUpNote = skippedUpCount > 0 ? " &8(&7skipped " + skippedUpCount + " upward&8)" : "";
            p.sendMessage(color("&8[&6Flea Market&8] &aUpdated &e" + totalChanged + " &alisting(s) &8("
                + downCount + " matched/lowered" + (upCount > 0 ? ", &a" + upCount + " bumped up \u25B2" : "") + "&8)" + feeNote + skippedUpNote + "!"));
        } else if (skippedUpCount > 0) {
            p.playSound(p.getLocation(), Sound.UI_BUTTON_CLICK, 0.7f, 1.0f);
            p.sendMessage(color("&8[&6Flea Market&8] &7No undercut/stale listings needed lowering &8(skipped " + skippedUpCount + " upward bump(s) — &a" + formatMoney(0.0) + " charged&8)."));
        } else if (skippedNames.isEmpty()) {
            p.playSound(p.getLocation(), Sound.UI_BUTTON_CLICK, 0.7f, 1.0f);
            p.sendMessage(color("&8[&6Flea Market&8] &7All of your listings are already competitively priced!"));
        }
        if (!skippedNames.isEmpty()) {
            p.playSound(p.getLocation(), Sound.ENTITY_VILLAGER_NO, 0.7f, 1.0f);
            String preview = String.join(", ", skippedNames.subList(0, Math.min(4, skippedNames.size())))
                + (skippedNames.size() > 4 ? " (+" + (skippedNames.size() - 4) + " more)" : "");
            p.sendMessage(color("&8[&6Flea Market&8] &e\u26A0 Skipped &f" + skippedNames.size()
                + " &elisting(s) (>50% drop — manual review): &f" + preview));
            p.sendMessage(color("&7Right-Click the Gold Block for full audit, or Right-Click an item to edit manually!"));
        }
        openMarketGui(p, st);
    }

    private void runMaintenanceSweep() {
        if (listings.isEmpty()) return;
        long now = System.currentTimeMillis();
        boolean dirty = false;

        // 1. Auto-return OVERPRICED listings (> overpriceMultiplier * ref) unsold for >= overpriceReturnDays
        long overpriceCutoffMs = overpriceReturnDays * 86_400_000L;
        List<Long> toReturnOverpriced = new ArrayList<>();
        for (Listing l : listings.values()) {
            if (l.isBundle()) continue;
            if ((now - l.createdAtMs) < overpriceCutoffMs) continue;
            OfflinePlayer seller = Bukkit.getOfflinePlayer(l.seller);
            double refUnit = estimateReferenceUnitPrice(seller, l.item, l.seller);
            if (refUnit <= 0.0) continue; // Never auto-return custom/unpriced collectibles
            double curUnit = l.price / Math.max(1, l.item.getAmount());
            if (curUnit > refUnit * overpriceMultiplier) {
                toReturnOverpriced.add(l.id);
            }
        }
        for (Long id : toReturnOverpriced) {
            Listing l = listings.remove(id);
            if (l == null) continue;
            pickupBoxes.computeIfAbsent(l.seller, k -> new ArrayList<>()).add(l.item.clone());
            OfflinePlayer sellerOp = Bukkit.getOfflinePlayer(l.seller);
            boolean reported = recordActivityReport(
                l.seller, sellerOp.getName(), "flea", "returned", "Flea Market",
                friendlyItemName(l.item), l.item.getAmount(), 0.0, 0.0, 0.0,
                "Overpriced listing returned to /flea pickup"
            );
            if (!reported) {
                TraderProfile prof = getProfile(l.seller);
                prof.offlineOverpricedReturned++;
            }
            dirty = true;
        }

        // 2. 14-Day Foreclosure Liquidation for sellers with no active land claim
        if (requireProperty) {
            Set<UUID> activeSellers = new java.util.HashSet<>();
            for (Listing l : listings.values()) activeSellers.add(l.seller);

            long graceMs = foreclosureGraceDays * 86_400_000L;
            for (UUID sellerId : activeSellers) {
                if (isVirtualSeller(sellerId)) continue;
            TraderProfile prof = getProfile(sellerId);
                if (hasActiveProperty(sellerId)) {
                    if (prof.propertyLostSinceMs != 0L) {
                        prof.propertyLostSinceMs = 0L;
                        dirty = true;
                    }
                    continue;
                }
                if (prof.propertyLostSinceMs == 0L) {
                    prof.propertyLostSinceMs = now;
                    dirty = true;
                    continue;
                }
                if ((now - prof.propertyLostSinceMs) < graceMs) continue;

                // Liquidate shop-sellable paused items at foreclosureSellMultiplier; move rare/unsellable to /flea pickup
                OfflinePlayer offlineSeller = Bukkit.getOfflinePlayer(sellerId);
                List<Long> sellerIds = new ArrayList<>();
                for (Listing l : listings.values()) {
                    if (l.seller.equals(sellerId)) sellerIds.add(l.id);
                }
                for (Long id : sellerIds) {
                    Listing l = listings.remove(id);
                    if (l == null) continue;
                    if (!l.isBundle()) {
                        double sellUnit = getShopUnitSellPrice(offlineSeller, l.item);
                        if (sellUnit > 0.0) {
                            double payout = round2(sellUnit * l.item.getAmount() * foreclosureSellMultiplier);
                            if (payout > 0.0) {
                                EconomyResponse dep = economy.depositPlayer(offlineSeller, payout);
                                if (dep.transactionSuccess()) {
                                    boolean reported = recordActivityReport(
                                        sellerId, offlineSeller.getName(), "flea", "liquidated", "Flea Market",
                                        friendlyItemName(l.item), l.item.getAmount(), payout, payout, 0.0,
                                        "Foreclosure liquidation (no active land claim)"
                                    );
                                    if (!reported) {
                                        prof.offlineLiquidated = round2(prof.offlineLiquidated + payout);
                                        prof.offlineLiquidatedCount++;
                                    }
                                    dirty = true;
                                    continue;
                                }
                            }
                        }
                    }
                    // Unsellable/rare item or Set bundle -> safely stored in /flea pickup!
                    for (ItemStack ret : l.allItems()) {
                        pickupBoxes.computeIfAbsent(sellerId, k -> new ArrayList<>()).add(ret.clone());
                    }
                    dirty = true;
                }
            }
        }

        if (dirty) {
            saveData();
        }
    }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player p = event.getPlayer();
        if (fleshToLeatherKey != null) {
            p.discoverRecipe(fleshToLeatherKey);
        }
        TraderProfile prof = traders.get(p.getUniqueId());
        int sales = prof != null ? prof.offlineSales : 0;
        double earned = prof != null ? prof.offlineEarned : 0.0;
        int liqCount = prof != null ? prof.offlineLiquidatedCount : 0;
        double liqPaid = prof != null ? prof.offlineLiquidated : 0.0;
        int overReturned = prof != null ? prof.offlineOverpricedReturned : 0;

        if (prof != null && (sales > 0 || liqCount > 0 || overReturned > 0)) {
            prof.offlineSales = 0;
            prof.offlineEarned = 0.0;
            prof.offlineLiquidatedCount = 0;
            prof.offlineLiquidated = 0.0;
            prof.offlineOverpricedReturned = 0;
            saveData();
        }

        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (!p.isOnline()) return;
            if (sales > 0) {
                p.sendMessage(color("&8[&6Flea Market&8] &aWhile you were away, you completed &e" + sales
                    + " &asale(s) earning &e+" + formatMoney(earned) + "&a!"));
            }
            if (liqCount > 0) {
                p.sendMessage(color("&8[&6Flea Market&8] &6Foreclosure Notice: &e" + liqCount
                    + " &7paused listing(s) (no claim for " + foreclosureGraceDays + "+ days) were liquidated for &a+"
                    + formatMoney(liqPaid) + "&7! Any rare items were saved in &f/flea pickup&7."));
            }
            if (overReturned > 0) {
                p.sendMessage(color("&8[&6Flea Market&8] &e" + overReturned
                    + " &7overpriced listing(s) went unsold for " + overpriceReturnDays
                    + " days and were returned safely to &f/flea pickup&7."));
            }

            // Gentle login nudge if the player has undercut or stale overpriced listings (reuses auditListing so it matches Auto-Reprice!)
            int undercutCount = 0;
            int staleOverpricedCount = 0;
            long now = System.currentTimeMillis();
            for (Listing l : listings.values()) {
                if (!l.seller.equals(p.getUniqueId()) || l.isBundle()) continue;
                AuditResult ar = auditListing(p, l);
                if (ar.status == AuditStatus.UNDERCUT) {
                    undercutCount++;
                } else if (ar.status == AuditStatus.OVERPRICED) {
                    long ageDays = (now - l.createdAtMs) / 86_400_000L;
                    if (ageDays >= staleWarnDays) {
                        staleOverpricedCount++;
                    }
                }
            }
            if (undercutCount > 0 || staleOverpricedCount > 0) {
                StringBuilder msg = new StringBuilder("&8[&6Flea Market&8] &e");
                if (undercutCount > 0) {
                    msg.append(undercutCount).append(" &7of your listings have been undercut");
                }
                if (staleOverpricedCount > 0) {
                    if (undercutCount > 0) msg.append(" &7and &c");
                    msg.append(staleOverpricedCount).append(" &7overpriced listing(s) are ").append(staleWarnDays).append("+ days old");
                }
                msg.append(" &7— open &f/flea my &7and click &e↻ Auto-Reprice&7!");
                p.sendMessage(color(msg.toString()));
            }
        }, 60L);
    }

    // -------------------- Categorization --------------------

    private static Category categorize(ItemStack item) {
        Material m = item.getType();
        String n = m.name();
        if (m == Material.ENCHANTED_BOOK) return Category.BOOKS;
        if (n.endsWith("_SWORD") || n.endsWith("_AXE") || n.endsWith("_PICKAXE") || n.endsWith("_SHOVEL")
            || n.endsWith("_HOE") || m == Material.BOW || m == Material.CROSSBOW || m == Material.TRIDENT
            || m == Material.SHIELD || m == Material.FISHING_ROD || m == Material.SHEARS || m == Material.FLINT_AND_STEEL) {
            return Category.WEAPONS_TOOLS;
        }
        if (n.endsWith("_HELMET") || n.endsWith("_CHESTPLATE") || n.endsWith("_LEGGINGS") || n.endsWith("_BOOTS")
            || m == Material.ELYTRA || m == Material.TURTLE_HELMET) {
            return Category.ARMOR;
        }
        if (n.contains("ORE") || n.contains("INGOT") || n.contains("NUGGET") || n.contains("DIAMOND")
            || n.contains("EMERALD") || n.contains("NETHERITE") || n.contains("ANCIENT_DEBRIS")
            || n.contains("RAW_") || m == Material.COAL || m == Material.QUARTZ || m == Material.LAPIS_LAZULI
            || m == Material.AMETHYST_SHARD || m == Material.PRISMARINE_SHARD) {
            return Category.ORES;
        }
        if (n.contains("REDSTONE") || n.contains("PISTON") || n.contains("HOPPER") || n.contains("OBSERVER")
            || n.contains("REPEATER") || n.contains("COMPARATOR") || n.contains("DISPENSER")
            || n.contains("DROPPER") || n.contains("RAIL") || n.contains("LAMP") || m == Material.LEVER || m == Material.SLIME_BLOCK) {
            return Category.REDSTONE;
        }
        if (m.isEdible() || n.contains("POTION") || m == Material.GOLDEN_APPLE || m == Material.ENCHANTED_GOLDEN_APPLE
            || m == Material.EXPERIENCE_BOTTLE || m == Material.TOTEM_OF_UNDYING) {
            return Category.POTIONS_FOOD;
        }
        if (m.isBlock()) return Category.BLOCKS;
        return Category.MISC;
    }

    // -------------------- Persistence --------------------

    @SuppressWarnings("unchecked")
    private void loadData() {
        listings.clear();
        traders.clear();
        pickupBoxes.clear();

        if (listingsFile.exists()) {
            YamlConfiguration yml = YamlConfiguration.loadConfiguration(listingsFile);
            this.nextListingId = yml.getLong("next-id", 1L);
            ConfigurationSection sec = yml.getConfigurationSection("listings");
            if (sec != null) {
                for (String key : sec.getKeys(false)) {
                    ConfigurationSection c = sec.getConfigurationSection(key);
                    if (c == null) continue;
                    try {
                        long id = Long.parseLong(key);
                        ItemStack item = c.getItemStack("item");
                        if (item == null || item.getType() == Material.AIR) continue;
                        List<ItemStack> bItems = (List<ItemStack>) c.getList("bundle-items");
                        String bTitle = c.getString("bundle-title", null);
                        List<ItemStack> cleanBundle = null;
                        if (bItems != null && !bItems.isEmpty()) {
                            cleanBundle = new ArrayList<>();
                            for (ItemStack bi : bItems) {
                                if (bi != null && bi.getType() != Material.AIR) cleanBundle.add(bi);
                            }
                            if (cleanBundle.isEmpty()) cleanBundle = null;
                        }
                        double loadedPrice = c.getDouble("price", 1.0);
                        Listing l = new Listing(
                            id,
                            UUID.fromString(c.getString("seller", "")),
                            c.getString("seller-name", "Unknown"),
                            item,
                            loadedPrice,
                            c.getLong("created-at", System.currentTimeMillis()),
                            cleanBundle,
                            bTitle
                        );
                        l.highestFeeBasisPrice = Math.max(loadedPrice, c.getDouble("highest-fee-basis", loadedPrice));
                        listings.put(id, l);
                        if (id >= nextListingId) nextListingId = id + 1;
                    } catch (Exception ignored) {
                    }
                }
            }
            ConfigurationSection pSec = yml.getConfigurationSection("pickup-boxes");
            if (pSec != null) {
                for (String u : pSec.getKeys(false)) {
                    try {
                        List<ItemStack> items = (List<ItemStack>) pSec.getList(u);
                        if (items != null && !items.isEmpty()) {
                            pickupBoxes.put(UUID.fromString(u), new ArrayList<>(items));
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
        }

        if (tradersFile.exists()) {
            YamlConfiguration yml = YamlConfiguration.loadConfiguration(tradersFile);
            ConfigurationSection sec = yml.getConfigurationSection("traders");
            if (sec != null) {
                for (String u : sec.getKeys(false)) {
                    ConfigurationSection c = sec.getConfigurationSection(u);
                    if (c == null) continue;
                    try {
                        TraderProfile prof = new TraderProfile();
                        prof.completedSales = c.getInt("sales", 0);
                        prof.totalVolume = c.getDouble("volume", 0.0);
                        prof.offlineSales = c.getInt("offline-sales", 0);
                        prof.offlineEarned = c.getDouble("offline-earned", 0.0);
                        prof.propertyLostSinceMs = c.getLong("property-lost-since", 0L);
                        prof.offlineLiquidated = c.getDouble("offline-liquidated", 0.0);
                        prof.offlineLiquidatedCount = c.getInt("offline-liquidated-count", 0);
                        prof.offlineOverpricedReturned = c.getInt("offline-overpriced-returned", 0);
                        traders.put(UUID.fromString(u), prof);
                    } catch (Exception ignored) {
                    }
                }
            }
        }
    }

    /**
     * Merges stackable items into an existing partial listing from the same seller
     * at the same unit price (within 0.005) up to maxStackSize. Unstackable items,
     * tools, books, Extraction Keys, Mount Bridles, and bundles always remain separate.
     *
     * @return number of new listing entries created (0 if fully merged, 1 otherwise).
     */
    private int addOrMergeListing(UUID sellerUuid, String sellerName, ItemStack incoming, double totalPrice, long nowMs) {
        int maxStack = Math.max(1, incoming.getMaxStackSize());
        double unitPrice = totalPrice / Math.max(1, incoming.getAmount());
        int remaining = Math.max(1, incoming.getAmount());
        double remainingPrice = round2(totalPrice);

        if (maxStack > 1) {
            for (Listing l : listings.values()) {
                if (remaining <= 0) break;
                if (l.isBundle() || !l.seller.equals(sellerUuid)) continue;
                if (l.item.getMaxStackSize() <= 1 || l.item.getAmount() >= maxStack) continue;
                if (!l.item.isSimilar(incoming)) continue;
                double existingUnit = l.price / Math.max(1, l.item.getAmount());
                if (Math.abs(existingUnit - unitPrice) > 0.005) continue;

                int space = maxStack - l.item.getAmount();
                int add = Math.min(remaining, space);
                double addPrice = (add == remaining) ? remainingPrice : round2(unitPrice * add);
                if (add > 0 && round2(l.price + addPrice) <= maxPrice) {
                    l.item.setAmount(l.item.getAmount() + add);
                    l.price = round2(l.price + addPrice);
                    l.highestFeeBasisPrice = Math.max(l.price, round2(l.highestFeeBasisPrice + addPrice));
                    remaining -= add;
                    remainingPrice = Math.max(0.0, round2(remainingPrice - addPrice));
                }
            }
        }

        if (remaining > 0) {
            ItemStack remItem = incoming.clone();
            remItem.setAmount(remaining);
            double newPrice = Math.max(0.01, remainingPrice);
            long id = nextListingId++;
            listings.put(id, new Listing(id, sellerUuid, sellerName, remItem, newPrice, nowMs));
            return 1;
        }
        return 0;
    }

    private void saveData() {
        if (!isEnabled()) {
            saveDataSync();
            return;
        }
        if (pendingSaveTask == null) {
            pendingSaveTask = Bukkit.getScheduler().runTaskLater(this, () -> {
                pendingSaveTask = null;
                snapshotAndWriteAsync();
            }, 20L);
        }
    }

    private String[] buildYamlSnapshots() {
        YamlConfiguration lYml = new YamlConfiguration();
        lYml.set("next-id", nextListingId);
        for (Listing l : listings.values()) {
            String base = "listings." + l.id + ".";
            lYml.set(base + "seller", l.seller.toString());
            lYml.set(base + "seller-name", l.sellerName);
            lYml.set(base + "price", l.price);
            lYml.set(base + "highest-fee-basis", Math.max(l.price, l.highestFeeBasisPrice));
            lYml.set(base + "created-at", l.createdAtMs);
            lYml.set(base + "item", l.item);
            if (l.isBundle()) {
                lYml.set(base + "bundle-title", l.bundleTitle);
                lYml.set(base + "bundle-items", l.bundleItems);
            }
        }
        for (Map.Entry<UUID, List<ItemStack>> e : pickupBoxes.entrySet()) {
            lYml.set("pickup-boxes." + e.getKey(), e.getValue());
        }

        YamlConfiguration tYml = new YamlConfiguration();
        for (Map.Entry<UUID, TraderProfile> e : traders.entrySet()) {
            String base = "traders." + e.getKey() + ".";
            TraderProfile prof = e.getValue();
            tYml.set(base + "sales", prof.completedSales);
            tYml.set(base + "volume", prof.totalVolume);
            tYml.set(base + "offline-sales", prof.offlineSales);
            tYml.set(base + "offline-earned", prof.offlineEarned);
            tYml.set(base + "property-lost-since", prof.propertyLostSinceMs);
            tYml.set(base + "offline-liquidated", prof.offlineLiquidated);
            tYml.set(base + "offline-liquidated-count", prof.offlineLiquidatedCount);
            tYml.set(base + "offline-overpriced-returned", prof.offlineOverpricedReturned);
        }
        return new String[] { lYml.saveToString(), tYml.saveToString() };
    }

    private void writeSnapshotsToDisk(String listingsYaml, String tradersYaml) {
        synchronized (fileIoLock) {
            try {
                if (!getDataFolder().exists()) getDataFolder().mkdirs();
                writeFileAtomic(listingsFile, listingsYaml);
                writeFileAtomic(tradersFile, tradersYaml);
            } catch (IOException e) {
                getLogger().severe("Failed to save Flea Market data: " + e.getMessage());
            }
        }
    }

    private void writeFileAtomic(File target, String content) throws IOException {
        File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
        java.nio.file.Files.writeString(tmp.toPath(), content, java.nio.charset.StandardCharsets.UTF_8);
        try {
            java.nio.file.Files.move(
                tmp.toPath(),
                target.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE
            );
        } catch (java.nio.file.AtomicMoveNotSupportedException ignored) {
            java.nio.file.Files.move(
                tmp.toPath(),
                target.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING
            );
        }
    }

    private void snapshotAndWriteAsync() {
        String[] snaps = buildYamlSnapshots();
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> writeSnapshotsToDisk(snaps[0], snaps[1]));
    }

    private void saveDataSync() {
        if (pendingSaveTask != null) {
            pendingSaveTask.cancel();
            pendingSaveTask = null;
        }
        String[] snaps = buildYamlSnapshots();
        writeSnapshotsToDisk(snaps[0], snaps[1]);
    }

    // -------------------- Utilities --------------------

    private void purgeUiButtons(Player p) {
        if (p == null || !p.isOnline()) return;
        if (isUiButton(p.getItemOnCursor())) p.setItemOnCursor(null);
        org.bukkit.inventory.PlayerInventory inv = p.getInventory();
        ItemStack[] storage = inv.getStorageContents();
        boolean changed = false;
        for (int i = 0; i < storage.length; i++) {
            if (isUiButton(storage[i])) { storage[i] = null; changed = true; }
        }
        if (changed) inv.setStorageContents(storage);
        ItemStack[] armor = inv.getArmorContents();
        boolean aChanged = false;
        for (int i = 0; i < armor.length; i++) {
            if (isUiButton(armor[i])) { armor[i] = null; aChanged = true; }
        }
        if (aChanged) inv.setArmorContents(armor);
        if (isUiButton(inv.getItemInOffHand())) inv.setItemInOffHand(null);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onCreativeUiButton(InventoryCreativeEvent event) {
        if (!(event.getWhoClicked() instanceof Player p)) return;
        if (isUiButton(event.getCursor()) || isUiButton(event.getCurrentItem())) {
            event.setCancelled(true);
            event.setCursor(null);
            Bukkit.getScheduler().runTask(this, () -> purgeUiButtons(p));
        }
    }

    @EventHandler
    public void onFleaClosePurge(InventoryCloseEvent event) {
        if (!(event.getPlayer() instanceof Player p)) return;
        if (event.getInventory().getHolder() instanceof FleaHolder) {
            Bukkit.getScheduler().runTask(this, () -> purgeUiButtons(p));
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onBlockPlaceUiButton(BlockPlaceEvent event) {
        if (isUiButton(event.getItemInHand())) {
            event.setCancelled(true);
            event.getPlayer().getInventory().setItem(event.getHand(), null);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onCraftUiButton(PrepareItemCraftEvent event) {
        for (ItemStack it : event.getInventory().getMatrix()) {
            if (isUiButton(it)) {
                event.getInventory().setResult(null);
                return;
            }
        }
    }

    private ItemStack makeButton(Material mat, String name, List<String> loreLines) {
        ItemStack it = new ItemStack(mat);
        ItemMeta meta = it.getItemMeta();
        if (meta != null) {
            meta.setDisplayName(color(name));
            List<String> colored = new ArrayList<>();
            for (String line : loreLines) colored.add(color(line));
            meta.setLore(colored);
            meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES);
            if (uiButtonKey != null) {
                meta.getPersistentDataContainer().set(uiButtonKey, PersistentDataType.BYTE, (byte) 1);
            }
            it.setItemMeta(meta);
        }
        return it;
    }

    private static double parsePrice(String s) {
        try {
            String clean = s.replace(",", "").replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
            double mult = 1.0;
            if (clean.endsWith("k")) {
                mult = 1_000.0;
                clean = clean.substring(0, clean.length() - 1);
            } else if (clean.endsWith("m")) {
                mult = 1_000_000.0;
                clean = clean.substring(0, clean.length() - 1);
            }
            double v = Double.parseDouble(clean) * mult;
            return v > 0.0 && Double.isFinite(v) ? round2(v) : -1.0;
        } catch (NumberFormatException e) {
            return -1.0;
        }
    }

    private static String friendlyItemName(ItemStack item) {
        String base;
        if (item.hasItemMeta()) {
            ItemMeta meta = item.getItemMeta();
            if (meta != null && meta.hasDisplayName()) {
                base = ChatColor.stripColor(meta.getDisplayName());
                if (isPartiallyUsedExtractionKey(item)) {
                    String tier = getExtractionKeyTier(item);
                    int uses = getExtractionKeyUses(item);
                    int max = getExtractionKeyMaxUses(tier);
                    return base + " (" + uses + "/" + max + " uses)";
                }
                return base;
            }
        }
        String[] parts = item.getType().name().toLowerCase(Locale.ROOT).split("_");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) sb.append(' ');
            if (!parts[i].isEmpty()) {
                sb.append(Character.toUpperCase(parts[i].charAt(0))).append(parts[i].substring(1));
            }
        }
        base = sb.toString();
        if (isPartiallyUsedExtractionKey(item)) {
            String tier = getExtractionKeyTier(item);
            int uses = getExtractionKeyUses(item);
            int max = getExtractionKeyMaxUses(tier);
            return base + " (" + uses + "/" + max + " uses)";
        }
        return base;
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max - 1) + "\u2026";
    }

    private String formatMoney(double amount) {
        return currencySymbol + String.format(Locale.US, "%,.2f", amount);
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static String color(String s) {
        return ChatColor.translateAlternateColorCodes('&', s);
    }

    // -------------------- Models & Enums --------------------

    @SuppressWarnings("deprecation")
    private static String getExtractionKeyTier(ItemStack item) {
        if (item == null || item.getType() == Material.AIR || !item.hasItemMeta()) return null;
        ItemMeta meta = item.getItemMeta();
        if (meta == null) return null;
        return meta.getPersistentDataContainer().get(
            new NamespacedKey("grandlandextraction", "extract_key_tier"),
            PersistentDataType.STRING
        );
    }

    private static int getExtractionKeyMaxUses(String tier) {
        return "marked".equalsIgnoreCase(tier) ? 2 : 3;
    }

    @SuppressWarnings("deprecation")
    private static int getExtractionKeyUses(ItemStack item) {
        String tier = getExtractionKeyTier(item);
        if (tier == null) return -1;
        ItemMeta meta = item.getItemMeta();
        if (meta == null) return getExtractionKeyMaxUses(tier);
        Integer uses = meta.getPersistentDataContainer().get(
            new NamespacedKey("grandlandextraction", "extract_key_uses"),
            PersistentDataType.INTEGER
        );
        return uses != null ? Math.max(0, uses) : getExtractionKeyMaxUses(tier);
    }

    private static boolean isPartiallyUsedExtractionKey(ItemStack item) {
        String tier = getExtractionKeyTier(item);
        if (tier == null) return false;
        return getExtractionKeyUses(item) < getExtractionKeyMaxUses(tier);
    }

    private boolean isFoundInRaid(ItemStack item) {
        if (item == null || item.getType() == Material.AIR || !item.hasItemMeta()) return false;
        if (isPartiallyUsedExtractionKey(item)) return false;
        ItemMeta meta = item.getItemMeta();
        if (meta == null) return false;
        org.bukkit.persistence.PersistentDataContainer pdc = meta.getPersistentDataContainer();
        Byte val = pdc.get(new NamespacedKey("grandlandextraction", "found_in_raid"), PersistentDataType.BYTE);
        if (val != null && val == (byte) 1) return true;
        // Also recognize existing Extraction Keys, Mount Bridles & Blueprint artifacts that predate the FiR tag!
        if (pdc.has(new NamespacedKey("grandlandextraction", "extract_key_tier"), PersistentDataType.STRING)) return true;
        if (pdc.has(new NamespacedKey("grandlandextraction", "fir_mount"), PersistentDataType.STRING)) return true;
        if (pdc.has(new NamespacedKey("grandlandextraction", "fir_blueprint"), PersistentDataType.STRING)) return true;
        if (meta.hasLore() && meta.getLore() != null) {
            for (String line : meta.getLore()) {
                if (line != null && ChatColor.stripColor(line).contains("Found in Raid")) {
                    return true;
                }
            }
        }
        return false;
    }

    private String getFirRarity(ItemStack item) {
        if (item == null || !item.hasItemMeta()) return null;
        ItemMeta meta = item.getItemMeta();
        if (meta == null) return null;
        org.bukkit.persistence.PersistentDataContainer pdc = meta.getPersistentDataContainer();
        String r = pdc.get(new NamespacedKey("grandlandextraction", "fir_rarity"), PersistentDataType.STRING);
        if (r != null && !r.isBlank()) {
            return r.trim().toUpperCase(Locale.ROOT);
        }
        if (meta.hasLore() && meta.getLore() != null) {
            for (String line : meta.getLore()) {
                if (line == null) continue;
                String upper = ChatColor.stripColor(line).toUpperCase(Locale.ROOT);
                if (upper.contains("ULTIMATE")) return "ULTIMATE";
                if (upper.contains("LEGENDARY")) return "LEGENDARY";
                if (upper.contains("EPIC")) return "EPIC";
                if (upper.contains("RARE")) return "RARE";
                if (upper.contains("UNCOMMON")) return "UNCOMMON";
                if (upper.contains("COMMON")) return "COMMON";
            }
        }
        return null;
    }

    private boolean isFirSetPiece(ItemStack item) {
        if (item == null || !item.hasItemMeta()) return false;
        ItemMeta meta = item.getItemMeta();
        if (meta == null) return false;
        return meta.getPersistentDataContainer().has(new NamespacedKey("grandlandextraction", "fir_set"), PersistentDataType.STRING);
    }

    private double getFirGearMultiplier(ItemStack item) {
        if (!isFoundInRaid(item)) return 1.0;
        String rarity = getFirRarity(item);
        if (rarity == null) rarity = "DEFAULT";
        if (isFirSetPiece(item) && firSetMultipliers.containsKey(rarity)) {
            return Math.max(0.01, firSetMultipliers.get(rarity));
        }
        double mult = firRarityMultipliers.getOrDefault(rarity, firRarityMultipliers.getOrDefault("DEFAULT", 0.35));
        if ("UNCOMMON".equals(rarity)) {
            ItemMeta meta = item.getItemMeta();
            if (meta != null && meta.hasEnchant(Enchantment.MENDING)) {
                mult += firUncommonMendingBonus;
            }
        }
        return Math.max(0.01, mult);
    }

    private enum Category {
        ALL("All Items", "All", Material.NETHER_STAR),
        FOUND_IN_RAID("Found in Raid", "FiR", Material.TRIAL_KEY),
        WEAPONS_TOOLS("Weapons & Tools", "Tools", Material.DIAMOND_PICKAXE),
        ARMOR("Armor & Elytra", "Armor", Material.DIAMOND_CHESTPLATE),
        BOOKS("Enchanted Books", "Books", Material.ENCHANTED_BOOK),
        ORES("Ores & Resources", "Ores", Material.DIAMOND),
        BLOCKS("Building Blocks", "Blocks", Material.OAK_PLANKS),
        REDSTONE("Redstone & Automation", "Redstone", Material.REDSTONE),
        POTIONS_FOOD("Potions & Food", "Food", Material.GOLDEN_APPLE),
        MISC("Misc & Collectibles", "Misc", Material.PAPER);

        final String displayName;
        final String shortLabel;
        final Material icon;

        Category(String displayName, String shortLabel, Material icon) {
            this.displayName = displayName;
            this.shortLabel = shortLabel;
            this.icon = icon;
        }

        Category next() {
            Category[] v = values();
            return v[(ordinal() + 1) % v.length];
        }

        Category prev() {
            Category[] v = values();
            return v[(ordinal() - 1 + v.length) % v.length];
        }
    }

    private enum SortMode {
        LOWEST_UNIT("Lowest Unit Price"),
        HIGHEST_PRICE("Highest Unit Price"),
        LOWEST_PRICE("Lowest Stack Price"),
        NEWEST("Newest Listed");

        final String displayName;

        SortMode(String displayName) {
            this.displayName = displayName;
        }

        SortMode next() {
            SortMode[] v = values();
            return v[(ordinal() + 1) % v.length];
        }

        SortMode prev() {
            SortMode[] v = values();
            return v[(ordinal() - 1 + v.length) % v.length];
        }
    }

    private static final class GuiState {
        int page = 0;
        Category category = Category.ALL;
        SortMode sortMode = SortMode.LOWEST_UNIT;
        String searchQuery = "";
        String sellerFilter = "";
        String itemFilterSig = "";
        String itemFilterLabel = "";
        boolean myListingsOnly = false;
    }

    private static final class SellDropHolder implements InventoryHolder {
        Inventory gui;
        boolean consumed = false;
        boolean hasOrderMatches = false;

        @Override
        public Inventory getInventory() {
            return gui;
        }
    }

    private static final class FleaOrderInterceptHolder implements InventoryHolder {
        final List<ReviewEntry> entries;
        Inventory gui;
        boolean consumed = false;

        FleaOrderInterceptHolder(List<ReviewEntry> entries) {
            this.entries = entries;
        }

        @Override
        public Inventory getInventory() {
            return gui;
        }
    }

    private static final class SellReviewHolder implements InventoryHolder {
        final List<ReviewEntry> entries;
        Inventory gui;
        boolean consumed = false;
        boolean hasOrderMatches = false;

        SellReviewHolder(List<ReviewEntry> entries) {
            this.entries = entries;
        }

        @Override
        public Inventory getInventory() {
            return gui;
        }
    }

    private static final class ReviewEntry {
        final ItemStack item;
        final double suggestedPrice;
        double price;
        String reason;
        final double shopBuyTotal;
        final double shopSellTotal;
        boolean clampedToFloor;

        ReviewEntry(ItemStack item, double price, String reason, double shopBuyTotal, double shopSellTotal, boolean clampedToFloor) {
            this.item = item;
            this.suggestedPrice = price;
            this.price = price;
            this.reason = reason;
            this.shopBuyTotal = shopBuyTotal;
            this.shopSellTotal = shopSellTotal;
            this.clampedToFloor = clampedToFloor;
        }
    }

    private static final class PendingCustomPrice {
        final List<ReviewEntry> entries;
        final int index;

        PendingCustomPrice(List<ReviewEntry> entries, int index) {
            this.entries = entries;
            this.index = index;
        }
    }

    private static final class FleaHolder implements InventoryHolder {
        final GuiState state;
        final Map<Integer, List<Long>> slotToListingIds = new HashMap<>();
        final Map<Integer, String> slotToCatalogSig = new HashMap<>();
        final Map<Integer, String> slotToCatalogLabel = new HashMap<>();
        Inventory gui;

        FleaHolder(GuiState state) {
            this.state = state;
        }

        @Override
        public Inventory getInventory() {
            return gui;
        }
    }

    private static final class BuyPickerHolder implements InventoryHolder {
        final List<Long> poolIds;
        final GuiState returnState;
        final int totalAvail;
        final double unitPrice;
        final String itemName;
        final ItemStack sampleItem;
        final boolean cheaperAtVendor;
        final Map<Integer, Integer> slotToQty = new HashMap<>();
        Inventory gui;

        BuyPickerHolder(List<Long> poolIds, GuiState returnState, int totalAvail, double unitPrice, String itemName, ItemStack sampleItem, boolean cheaperAtVendor) {
            this.poolIds = poolIds;
            this.returnState = returnState;
            this.totalAvail = totalAvail;
            this.unitPrice = unitPrice;
            this.itemName = itemName;
            this.sampleItem = sampleItem;
            this.cheaperAtVendor = cheaperAtVendor;
        }

        @Override
        public Inventory getInventory() {
            return gui;
        }
    }

    private static final class PendingCustomBuy {
        final List<Long> poolIds;
        final GuiState returnState;

        PendingCustomBuy(List<Long> poolIds, GuiState returnState) {
            this.poolIds = poolIds;
            this.returnState = returnState;
        }
    }

    private double effectiveListingFeePercent(ItemStack item) {
        return isFoundInRaid(item) ? 0.0 : listingFeePercent;
    }

    private boolean areAllFoundInRaid(List<ItemStack> items) {
        if (items == null || items.isEmpty()) return false;
        for (ItemStack it : items) {
            if (!isFoundInRaid(it)) return false;
        }
        return true;
    }

    private double effectiveListingFeePercentForBundle(List<ItemStack> items) {
        return areAllFoundInRaid(items) ? 0.0 : listingFeePercent;
    }

    private double effectiveTotalFeePercent(ItemStack item) {
        return isFoundInRaid(item) ? 0.0 : Math.min(80.0, saleTaxPercent + listingFeePercent);
    }

    private boolean isListingFoundInRaid(Listing l) {
        if (l == null) return false;
        if (!l.isBundle()) return isFoundInRaid(l.item);
        for (ItemStack bi : l.bundleItems) {
            if (!isFoundInRaid(bi)) return false;
        }
        return true;
    }

    private void handleSellSetCommand(Player p, String[] args) {
        double price = parsePrice(args[1]);
        if (price < minPrice || price > maxPrice) {
            p.sendMessage(color("&8[&6Flea Market&8] &cPrice must be between &e" + formatMoney(minPrice) + " &cand &e" + formatMoney(maxPrice) + "&c."));
            return;
        }
        String customTitle = args.length >= 3
            ? String.join(" ", Arrays.copyOfRange(args, 2, args.length)).trim()
            : null;
        if (customTitle != null && customTitle.length() > 36) customTitle = customTitle.substring(0, 36).trim();
        openBundleSellGui(p, round2(price), customTitle, null);
    }

    private void openBundleSellGui(Player p, double prePrice, String customTitle, List<ItemStack> prefill) {
        if (requireProperty && !hasActiveProperty(p.getUniqueId())) {
            if (prefill != null) {
                for (ItemStack it : prefill) returnItemSafely(p, it);
            }
            p.sendMessage(color("&8[&6Flea Market&8] &cYou must own an active land claim to list sets on the Flea Market!"));
            return;
        }
        int cap = getMaxSlotsFor(p.getUniqueId());
        int used = countActiveListings(p.getUniqueId());
        if (used >= cap) {
            if (prefill != null) {
                for (ItemStack it : prefill) returnItemSafely(p, it);
            }
            p.sendMessage(color("&8[&6Flea Market&8] &cYou've reached your listing slot cap (&e" + used + "/" + cap + "&c)!"));
            return;
        }

        boolean hasPrePrice = prePrice > 0.0;
        BundleSellHolder holder = new BundleSellHolder(hasPrePrice ? round2(prePrice) : 0.0, customTitle);
        String guiTitle = hasPrePrice ? "&d&lList Item Set &8(" + formatMoney(prePrice) + ")" : "&d&lList Item Set &8(2–9 Items)";
        Inventory gui = Bukkit.createInventory(holder, 27, color(guiTitle));
        holder.gui = gui;

        if (prefill != null) {
            int slot = 0;
            for (ItemStack it : prefill) {
                if (slot >= 9) break;
                if (it != null && it.getType() != Material.AIR) {
                    gui.setItem(slot++, it.clone());
                }
            }
        }

        ItemStack glass = makeButton(Material.GRAY_STAINED_GLASS_PANE, "&8 ", Collections.emptyList());
        for (int i = 9; i < 27; i++) gui.setItem(i, glass);

        gui.setItem(20, makeButton(Material.RED_WOOL, "&cCancel & Return Items",
            Collections.singletonList("&7Close without listing and get all items back")));
        gui.setItem(22, makeButton(Material.PAPER, "&d&lAtomic Set Listing",
            Arrays.asList(
                "&7Drop ANY &e2–9 items &7in the top row!",
                "&7Total Set Price: " + (hasPrePrice ? "&a" + formatMoney(prePrice) : "&eTyped in chat after confirm"),
                "&7Title: &f" + (customTitle != null && !customTitle.isEmpty() ? customTitle : "&8(Auto-detected)"),
                "&aSold together — buyers cannot split!",
                "&6All ✔ Found in Raid = 0% listing fee & tax!"
            )));
        gui.setItem(24, makeButton(Material.EMERALD_BLOCK,
            hasPrePrice ? "&a&lConfirm & List Set" : "&a&lConfirm & Enter Price in Chat",
            Arrays.asList(
                "&7List all items in the top row",
                hasPrePrice ? "&7as a single bundle for &a" + formatMoney(prePrice) : "&7as a single atomic set bundle!"
            )));

        p.openInventory(gui);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onBundleSellClick(InventoryClickEvent event) {
        Inventory top = event.getView().getTopInventory();
        if (!(top.getHolder() instanceof BundleSellHolder holder)) return;
        if (!(event.getWhoClicked() instanceof Player p)) return;

        int rawSlot = event.getRawSlot();
        if (rawSlot >= 9 && rawSlot < 27) {
            event.setCancelled(true);
            if (rawSlot == 20) {
                holder.consumed = true;
                for (int i = 0; i < 9; i++) {
                    ItemStack it = top.getItem(i);
                    if (it != null && it.getType() != Material.AIR && !isUiButton(it)) {
                        returnItemSafely(p, it);
                        top.setItem(i, null);
                    }
                }
                p.closeInventory();
                p.playSound(p.getLocation(), Sound.UI_BUTTON_CLICK, 0.7f, 0.9f);
                p.sendMessage(color("&8[&6Flea Market&8] &eSet listing cancelled — items returned."));
            } else if (rawSlot == 24) {
                List<ItemStack> items = new ArrayList<>();
                for (int i = 0; i < 9; i++) {
                    ItemStack it = top.getItem(i);
                    if (it != null && it.getType() != Material.AIR && !isUiButton(it)) {
                        items.add(it.clone());
                    }
                }
                if (items.size() < 2) {
                    p.playSound(p.getLocation(), Sound.ENTITY_VILLAGER_NO, 0.7f, 1.0f);
                    p.sendMessage(color("&8[&6Flea Market&8] &cPlace at least &e2 items &cin the top row to list a set!"));
                    return;
                }
                int cap = getMaxSlotsFor(p.getUniqueId());
                int used = countActiveListings(p.getUniqueId());
                if (used >= cap) {
                    p.sendMessage(color("&8[&6Flea Market&8] &cYou've reached your listing slot cap (&e" + used + "/" + cap + "&c)!"));
                    return;
                }
                String title = holder.customTitle;
                if (title == null || title.isEmpty()) {
                    title = detectBundleTitle(items);
                }
                double effFeePct = effectiveListingFeePercentForBundle(items);
                double feePaid = 0.0;
                if (holder.price > 0.0 && effFeePct > 0.0) {
                    double fee = round2(holder.price * (effFeePct / 100.0));
                    if (fee > 0.0 && !economy.has(p, fee)) {
                        p.sendMessage(color("&8[&6Flea Market&8] &cYou need &e" + formatMoney(fee) + " &cfor the non-refundable " + formatPercent(effFeePct) + " listing fee!"));
                        return;
                    }
                    if (fee > 0.0) {
                        EconomyResponse feeResp = economy.withdrawPlayer(p, fee);
                        if (!feeResp.transactionSuccess()) {
                            p.sendMessage(color("&8[&6Flea Market&8] &cFee payment failed: " + feeResp.errorMessage));
                            return;
                        }
                        feePaid = fee;
                        recordActivityReport(p.getUniqueId(), p.getName(), "flea", "listing_fee",
                            "Flea Market", title + " (Bundle)", items.size(), -feePaid, round2(holder.price), feePaid,
                            "Upfront set listing fee (" + formatPercent(effFeePct) + ")");
                    }
                }
                holder.consumed = true;
                for (int i = 0; i < 9; i++) top.setItem(i, null);

                if (holder.price <= 0.0) {
                    pendingSetPrices.put(p.getUniqueId(), new PendingSetPrice(items, title));
                    p.closeInventory();
                    p.playSound(p.getLocation(), Sound.UI_BUTTON_CLICK, 0.8f, 1.2f);
                    p.sendMessage(color("&8[&6Flea Market&8] &eType the total price for &d" + title
                        + " &8(" + items.size() + " items) &e(e.g. &f50000&e or &f50k&e, or type &fcancel&e):"));
                    return;
                }

                long id = nextListingId++;
                Listing created = new Listing(id, p.getUniqueId(), p.getName(), items.get(0).clone(),
                    holder.price, System.currentTimeMillis(), items, title);
                listings.put(id, created);
                saveData();
                p.closeInventory();
                p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.8f, 1.3f);
                String firNote = isListingFoundInRaid(created)
                    ? " &a(0% FiR Fee!)"
                    : (feePaid > 0.0 ? " &7(Fee: &c-" + formatMoney(feePaid) + "&7)" : "");
                p.sendMessage(color("&8[&6Flea Market&8] &aListed Set &d" + title + " &8(" + items.size()
                    + " items) &afor &e" + formatMoney(holder.price) + firNote + "&a!"));
            }
        }
    }

    private String detectBundleTitle(List<ItemStack> items) {
        // 1. Check Extraction Raid Set PDC
        NamespacedKey setKey = new NamespacedKey("grandlandextraction", "fir_set");
        for (ItemStack it : items) {
            if (it == null || !it.hasItemMeta()) continue;
            String setId = it.getItemMeta().getPersistentDataContainer().get(setKey, PersistentDataType.STRING);
            if (setId != null && !setId.isEmpty()) {
                String[] parts = setId.toLowerCase(Locale.ROOT).split("_");
                StringBuilder sb = new StringBuilder();
                for (String pt : parts) {
                    if (pt.isEmpty()) continue;
                    if (sb.length() > 0) sb.append(' ');
                    sb.append(Character.toUpperCase(pt.charAt(0))).append(pt.substring(1));
                }
                if (sb.length() > 0) return sb.append(" Set").toString();
            }
        }
        // 2. Auto-detect vanilla/custom Armor Sets (2+ armor pieces)
        int armorCount = 0;
        String sharedMat = null;
        boolean sameMat = true;
        for (ItemStack it : items) {
            if (it == null) continue;
            String name = it.getType().name();
            boolean isArmor = name.endsWith("_HELMET") || name.endsWith("_CHESTPLATE")
                || name.endsWith("_LEGGINGS") || name.endsWith("_BOOTS");
            if (!isArmor) continue;
            armorCount++;
            String prefix = name.substring(0, name.indexOf('_'));
            if (sharedMat == null) sharedMat = prefix;
            else if (!sharedMat.equals(prefix)) sameMat = false;
        }
        if (armorCount >= 2) {
            if (sameMat && sharedMat != null) {
                String pretty = switch (sharedMat) {
                    case "NETHERITE" -> "Netherite";
                    case "DIAMOND" -> "Diamond";
                    case "IRON" -> "Iron";
                    case "GOLDEN" -> "Gold";
                    case "CHAINMAIL" -> "Chainmail";
                    case "LEATHER" -> "Leather";
                    case "TURTLE" -> "Turtle";
                    default -> sharedMat.charAt(0) + sharedMat.substring(1).toLowerCase(Locale.ROOT);
                };
                return pretty + " Armor Set";
            }
            return "Armor Set";
        }
        // 3. Generic bundle of anything
        return friendlyItemName(items.get(0)) + " Bundle";
    }

    private ItemStack buildBundleListingDisplayItem(Listing l, Player viewer, boolean myListingsOnly) {
        ItemStack display = l.item.clone();
        display.setAmount(1);
        ItemMeta meta = display.getItemMeta();
        if (meta != null) {
            String title = l.bundleTitle != null && !l.bundleTitle.isEmpty() ? l.bundleTitle : "Item Set";
            meta.setDisplayName(color("&d&l\u2726 SET: &f" + title + " &8(" + l.bundleItems.size() + " items)"));
            List<String> lore = new ArrayList<>();
            boolean allFir = isListingFoundInRaid(l);
            lore.add(color("&7Set Price: &a&l" + formatMoney(l.price) + (allFir ? " &6\u2714 FiR (0% Fee & Tax)" : "")));
            lore.add(color("&7Seller: &e" + l.sellerName + " &8(&6\u2605 Rep " + getRepLevel(l.seller) + "&8)"));
            lore.add(color("&8&m------------------------"));
            lore.add(color("&7Included Items:"));
            for (ItemStack bi : l.bundleItems) {
                lore.add(color("&7\u2022 &f" + bi.getAmount() + "x " + friendlyItemName(bi)));
            }
            lore.add(color("&8&m------------------------"));
            boolean isOwner = l.seller.equals(viewer.getUniqueId());
            if (isOwner) {
                lore.add(color(myListingsOnly ? "&cClick to Preview / Cancel Set" : "&7Your Set Listing &8(Cancel in /flea my)"));
            } else {
                lore.add(color("&eClick to Preview & Buy Entire Set"));
                lore.add(color("&8(Sold as a complete set \u2014 cannot be split!)"));
            }
            meta.setLore(lore);
            display.setItemMeta(meta);
        }
        return display;
    }

    private void openBundlePreviewGui(Player p, Listing l, GuiState returnState) {
        String title = l.bundleTitle != null && !l.bundleTitle.isEmpty() ? l.bundleTitle : "Item Set";
        BundlePreviewHolder holder = new BundlePreviewHolder(l.id, returnState);
        Inventory gui = Bukkit.createInventory(holder, 27, color("&dSet: &f" + truncate(title, 20)));
        holder.gui = gui;

        for (int i = 0; i < l.bundleItems.size() && i < 9; i++) {
            gui.setItem(i, l.bundleItems.get(i).clone());
        }

        ItemStack glass = makeButton(Material.GRAY_STAINED_GLASS_PANE, "&8 ", Collections.emptyList());
        for (int i = 9; i < 27; i++) gui.setItem(i, glass);

        gui.setItem(20, makeButton(Material.ARROW, "&e\u2190 Back to Flea Market",
            Collections.singletonList("&7Return to previous screen")));

        boolean isOwner = l.seller.equals(p.getUniqueId());
        boolean isAdmin = p.hasPermission("grandlandfleamarket.admin");
        if (isOwner || isAdmin) {
            gui.setItem(22, makeButton(Material.BARRIER,
                isOwner ? "&c&lCancel Set Listing" : "&c&lAdmin: Remove Set Listing",
                Arrays.asList(
                    "&7Returns all &e" + l.bundleItems.size() + " &7items safely",
                    isOwner ? "&7to your inventory / pickup box." : "&7to &f" + l.sellerName + "'s &7/flea pickup box."
                )));
        }
        if (!isOwner) {
            boolean allFir = isListingFoundInRaid(l);
            gui.setItem(isAdmin ? 24 : 22, makeButton(Material.EMERALD_BLOCK,
                "&a&lBuy Entire Set for " + formatMoney(l.price),
                Arrays.asList(
                    "&7Includes all &e" + l.bundleItems.size() + " &7items above!",
                    "&7Seller: &e" + l.sellerName,
                    allFir ? "&6\u2714 Found in Raid Set (0% Fee & Tax!)" : (saleTaxPercent > 0.0 ? "&7Standard tax applies to seller" : "&70% sale tax (listing fee paid upfront)"),
                    "&8Requires " + l.bundleItems.size() + " empty inventory slot(s)"
                )));
        }

        p.openInventory(gui);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onBundlePreviewClick(InventoryClickEvent event) {
        Inventory top = event.getView().getTopInventory();
        if (!(top.getHolder() instanceof BundlePreviewHolder holder)) return;
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player p)) return;
        if (event.getClickedInventory() != top) return;

        int slot = event.getSlot();
        if (slot == 20) {
            p.playSound(p.getLocation(), Sound.UI_BUTTON_CLICK, 0.7f, 0.9f);
            Bukkit.getScheduler().runTask(this, () -> openMarketGui(p, holder.returnState));
            return;
        }
        Listing l = listings.get(holder.listingId);
        if (l == null || !l.isBundle()) {
            p.sendMessage(color("&8[&6Flea Market&8] &cThat set listing is no longer available!"));
            Bukkit.getScheduler().runTask(this, () -> openMarketGui(p, holder.returnState));
            return;
        }
        boolean isOwner = l.seller.equals(p.getUniqueId());
        boolean isAdmin = p.hasPermission("grandlandfleamarket.admin");

        if (slot == 22 && (isOwner || isAdmin)) {
            listings.remove(l.id);
            for (ItemStack bi : l.bundleItems) {
                if (isOwner) returnItemSafely(p, bi.clone());
                else pickupBoxes.computeIfAbsent(l.seller, k -> new ArrayList<>()).add(bi.clone());
            }
            saveData();
            p.playSound(p.getLocation(), Sound.UI_BUTTON_CLICK, 0.7f, 1.0f);
            p.sendMessage(color("&8[&6Flea Market&8] &eSet listing cancelled — all &f" + l.bundleItems.size()
                + " &eitems returned " + (isOwner ? "safely." : "to " + l.sellerName + "'s /flea pickup box.")));
            Bukkit.getScheduler().runTask(this, () -> openMarketGui(p, holder.returnState));
            return;
        }

        int buySlot = (!isOwner && isAdmin) ? 24 : 22;
        if (!isOwner && slot == buySlot) {
            int emptySlots = 0;
            for (ItemStack invItem : p.getInventory().getStorageContents()) {
                if (invItem == null || invItem.getType() == Material.AIR) emptySlots++;
            }
            if (emptySlots < l.bundleItems.size()) {
                p.sendMessage(color("&8[&6Flea Market&8] &cClear at least &e" + l.bundleItems.size()
                    + " &cempty inventory slot(s) to buy this set!"));
                return;
            }
            if (!economy.has(p, l.price)) {
                p.sendMessage(color("&8[&6Flea Market&8] &cYou need &e" + formatMoney(l.price) + " &cto buy this set!"));
                return;
            }
            EconomyResponse withdraw = economy.withdrawPlayer(p, l.price);
            if (!withdraw.transactionSuccess()) {
                p.sendMessage(color("&cPayment failed: " + withdraw.errorMessage));
                return;
            }
            boolean allFir = isListingFoundInRaid(l);
            double effectiveTax = allFir ? 0.0 : saleTaxPercent;
            double sellerGets = round2(l.price * (1.0 - (effectiveTax / 100.0)));
            if (STATE_SELLER_UUID.equals(l.seller)) {
                routeStateProceedsToGov("State Quarry", "Sold " + l.item.getAmount() + "x " + l.item.getType().name() + " to " + p.getName(), sellerGets);
            } else {
                EntitySaleListener listener = entitySaleListeners.get(l.seller);
                if (listener != null) {
                    try {
                        listener.onSale(l.seller, p.getName(), l.item.getType().name(), l.item.getAmount(), l.price, sellerGets);
                    } catch (Throwable t) {
                        getLogger().warning("EntitySaleListener error: " + t.getMessage());
                    }
                } else {
                    economy.depositPlayer(Bukkit.getOfflinePlayer(l.seller), sellerGets);
                }
            }

            listings.remove(l.id);
            TraderProfile prof = getProfile(l.seller);
            prof.completedSales++;
            prof.totalVolume = round2(prof.totalVolume + l.price);
            if (demandTracker != null && !l.isBundle()) {
                demandTracker.recordFleaSale(l.item, l.item.getAmount(), l.price);
            }

            for (ItemStack bi : l.bundleItems) {
                returnItemSafely(p, bi.clone());
            }

            Player onlineSeller = Bukkit.getPlayer(l.seller);
            String title = l.bundleTitle != null && !l.bundleTitle.isEmpty() ? l.bundleTitle : "Item Set";
            double taxPaid = Math.max(0.0, round2(l.price - sellerGets));
            OfflinePlayer sellerOp = Bukkit.getOfflinePlayer(l.seller);
            boolean reported = recordActivityReport(
                l.seller, sellerOp.getName(), "flea", "sale", p.getName(),
                title + " (Bundle)", l.bundleItems.size(), sellerGets, l.price, taxPaid,
                allFir ? "Atomic Set · 0% FiR Tax" : "Atomic Set"
            );
            if (onlineSeller != null && onlineSeller.isOnline()) {
                onlineSeller.sendMessage(color("&8[&6Flea Market&8] &e" + p.getName() + " &abought your set &d"
                    + title + " &afor &e+" + formatMoney(sellerGets) + (allFir ? " &a(0% FiR Tax!)" : "") + "&a!"));
                onlineSeller.playSound(onlineSeller.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.7f, 1.2f);
            } else if (!reported) {
                prof.offlineEarned = round2(prof.offlineEarned + sellerGets);
                prof.offlineSales++;
            }

            saveData();
            p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.8f, 1.3f);
            p.sendMessage(color("&8[&6Flea Market&8] &aBought set &d" + title + " &8(" + l.bundleItems.size()
                + " items) &afor &e" + formatMoney(l.price) + "&a!"));
            Bukkit.getScheduler().runTask(this, () -> openMarketGui(p, holder.returnState));
        }
    }

    boolean recordActivityReport(
        UUID playerUuid, String playerName, String source, String action,
        String actorName, String itemName, int quantity, double amountDelta,
        double grossAmount, double taxAmount, String details
    ) {
        try {
            org.bukkit.plugin.Plugin p = Bukkit.getPluginManager().getPlugin("GrandLandReports");
            if (p == null || !p.isEnabled()) return false;
            java.lang.reflect.Method m = p.getClass().getMethod(
                "record",
                UUID.class, String.class, String.class, String.class,
                String.class, String.class, int.class, double.class,
                double.class, double.class, String.class
            );
            Object res = m.invoke(null, playerUuid, playerName, source, action,
                actorName, itemName, quantity, amountDelta, grossAmount, taxAmount, details);
            return Boolean.TRUE.equals(res);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static final class PendingListingEdit {
        final long listingId;
        final GuiState returnState;

        PendingListingEdit(long listingId, GuiState returnState) {
            this.listingId = listingId;
            this.returnState = returnState;
        }
    }

    private static final class PendingSetPrice {
        final List<ItemStack> items;
        final String title;

        PendingSetPrice(List<ItemStack> items, String title) {
            this.items = items;
            this.title = title;
        }
    }

    private static final class BundleSellHolder implements InventoryHolder {
        final double price;
        final String customTitle;
        boolean consumed;
        Inventory gui;

        BundleSellHolder(double price, String customTitle) {
            this.price = price;
            this.customTitle = customTitle;
        }

        @Override
        public Inventory getInventory() {
            return gui;
        }
    }

    private static final class RepriceConfirmHolder implements InventoryHolder {
        final GuiState returnState;
        Inventory gui;

        RepriceConfirmHolder(GuiState returnState) {
            this.returnState = returnState;
        }

        @Override
        public Inventory getInventory() {
            return gui;
        }
    }

    private static final class BundlePreviewHolder implements InventoryHolder {
        final long listingId;
        final GuiState returnState;
        Inventory gui;

        BundlePreviewHolder(long listingId, GuiState returnState) {
            this.listingId = listingId;
            this.returnState = returnState;
        }

        @Override
        public Inventory getInventory() {
            return gui;
        }
    }

    private static final class Listing {
        final long id;
        final UUID seller;
        final String sellerName;
        final ItemStack item;
        double price;
        double highestFeeBasisPrice;
        long createdAtMs;
        final List<ItemStack> bundleItems;
        final String bundleTitle;

        Listing(long id, UUID seller, String sellerName, ItemStack item, double price, long createdAtMs) {
            this(id, seller, sellerName, item, price, createdAtMs, null, null);
        }

        Listing(long id, UUID seller, String sellerName, ItemStack item, double price, long createdAtMs,
                List<ItemStack> bundleItems, String bundleTitle) {
            this.id = id;
            this.seller = seller;
            this.sellerName = sellerName;
            this.item = item;
            this.price = price;
            this.highestFeeBasisPrice = price;
            this.createdAtMs = createdAtMs;
            this.bundleItems = bundleItems;
            this.bundleTitle = bundleTitle;
        }

        boolean isBundle() {
            return bundleItems != null && !bundleItems.isEmpty();
        }

        List<ItemStack> allItems() {
            return isBundle() ? bundleItems : Collections.singletonList(item);
        }
    }

    private static final class TraderProfile {
        int completedSales;
        double totalVolume;
        int offlineSales;
        double offlineEarned;
        long propertyLostSinceMs;
        double offlineLiquidated;
        int offlineLiquidatedCount;
        int offlineOverpricedReturned;
    }

    // -------------------- /vendor -> /flea Deal Overlay & Quick-Jump --------------------

    private static final Set<String> VENDOR_MULTI_VARIANT_SKIP = Set.of(
        "POTION",
        "SPLASH_POTION",
        "LINGERING_POTION",
        "TIPPED_ARROW",
        "ENCHANTED_BOOK",
        "SPAWNER",
        "GOAT_HORN",
        "OMINOUS_BOTTLE"
    );

    private static final class VendorFleaLink {
        final String sig;
        final String label;
        VendorFleaLink(String sig, String label) {
            this.sig = sig;
            this.label = label;
        }
    }

    // playerUuid -> (topSlot -> VendorFleaLink)
    private final Map<UUID, Map<Integer, VendorFleaLink>> vendorFleaLinks = new HashMap<>();

    private boolean isOwnFleaGui(Inventory inv) {
        if (inv == null) return false;
        InventoryHolder h = inv.getHolder();
        return h instanceof FleaHolder
            || h instanceof BuyPickerHolder
            || h instanceof SellDropHolder
            || h instanceof SellReviewHolder
            || h instanceof FleaOrderInterceptHolder
            || h instanceof BundleSellHolder
            || h instanceof BundlePreviewHolder
            || h instanceof RepriceConfirmHolder;
    }

    private boolean isLikelyVendorGui(Inventory top) {
        if (top == null || !esguiReady) return false;
        if (top.getType() != InventoryType.CHEST) return false;
        if (top.getLocation() != null) return false; // Never touch physical chests/containers
        if (isOwnFleaGui(top)) return false;
        return true;
    }

    private void decorateVendorInventory(Player p) {
        if (p == null || !p.isOnline()) return;
        Inventory top = p.getOpenInventory().getTopInventory();
        if (!isLikelyVendorGui(top)) {
            vendorFleaLinks.remove(p.getUniqueId());
            return;
        }

        // Pre-index cheapest active plain /flea listing per material signature (O(listings))
        Map<String, double[]> cheapestBySig = new HashMap<>(); // sig -> [minUnit, count]
        for (Listing l : listings.values()) {
            if (l.isBundle() || l.item == null || l.item.getType() == Material.AIR) continue;
            if (requireProperty && !hasActiveProperty(l.seller)) continue;
            String sig = itemSignature(l.item);
            double unit = l.price / Math.max(1, l.item.getAmount());
            if (!(unit > 0.0)) continue;
            double[] arr = cheapestBySig.get(sig);
            if (arr == null) {
                cheapestBySig.put(sig, new double[]{ unit, 1.0 });
            } else {
                if (unit < arr[0]) arr[0] = unit;
                arr[1] += 1.0;
            }
        }

        Map<Integer, VendorFleaLink> slotLinks = new HashMap<>();
        int size = top.getSize();
        for (int slot = 0; slot < size; slot++) {
            ItemStack guiItem = top.getItem(slot);
            if (guiItem == null || guiItem.getType() == Material.AIR) continue;
            Material mat = guiItem.getType();
            if (VENDOR_MULTI_VARIANT_SKIP.contains(mat.name())) continue;

            ItemMeta meta = guiItem.getItemMeta();
            if (meta == null || !meta.hasLore()) continue;
            List<String> lore = meta.getLore();
            if (lore == null || lore.isEmpty()) continue;

            // Only annotate actual EconomyShopGUI /vendor items (must show Buy Price in lore)
            boolean hasBuyPriceLore = false;
            boolean alreadyTagged = false;
            for (String line : lore) {
                String stripped = ChatColor.stripColor(line);
                if (stripped == null) continue;
                String low = stripped.toLowerCase(Locale.ROOT);
                if (low.contains("buy price")) hasBuyPriceLore = true;
                if (low.contains("cheaper on /flea")) alreadyTagged = true;
            }
            if (!hasBuyPriceLore) continue;

            ItemStack probe = new ItemStack(mat, 1);
            String sig = itemSignature(probe);
            double[] fleaInfo = cheapestBySig.get(sig);
            if (fleaInfo == null) continue;

            double vendorBuyUnit = getShopUnitBuyPrice(p, probe);
            if (!(vendorBuyUnit > 0.0)) continue;

            double fleaUnit = fleaInfo[0];
            if (!(fleaUnit < vendorBuyUnit * 0.995)) continue;

            // Count how many active listings are strictly cheaper than vendorBuyUnit
            int cheaperCount = 0;
            for (Listing l : listings.values()) {
                if (l.isBundle() || l.item == null) continue;
                if (requireProperty && !hasActiveProperty(l.seller)) continue;
                if (!sig.equals(itemSignature(l.item))) continue;
                double u = l.price / Math.max(1, l.item.getAmount());
                if (u > 0.0 && u < vendorBuyUnit * 0.995) cheaperCount++;
            }
            if (cheaperCount <= 0) continue;

            slotLinks.put(slot, new VendorFleaLink(sig, friendlyItemName(probe)));

            if (!alreadyTagged) {
                int pctOff = (int) Math.round(((vendorBuyUnit - fleaUnit) / vendorBuyUnit) * 100.0);
                List<String> newLore = new ArrayList<>(lore);
                newLore.add("");
                newLore.add(color("&a&l\u2605 Cheaper on /flea: &e" + formatMoney(fleaUnit) + "/ea &7(-" + pctOff + "% \u00B7 "
                    + cheaperCount + " offer" + (cheaperCount == 1 ? "" : "s") + ")"));
                newLore.add(color("&ePress [Q] / Middle-Click &7to view on /flea!"));
                meta.setLore(newLore);
                guiItem.setItemMeta(meta);
                top.setItem(slot, guiItem);
            }
        }

        if (slotLinks.isEmpty()) {
            vendorFleaLinks.remove(p.getUniqueId());
        } else {
            vendorFleaLinks.put(p.getUniqueId(), slotLinks);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onVendorGuiOpen(InventoryOpenEvent event) {
        if (!(event.getPlayer() instanceof Player p)) return;
        if (!isLikelyVendorGui(event.getInventory())) return;
        Bukkit.getScheduler().runTask(this, () -> decorateVendorInventory(p));
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onVendorGuiFleaJump(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player p)) return;
        Inventory top = event.getView().getTopInventory();
        if (!isLikelyVendorGui(top)) return;

        ClickType ct = event.getClick();
        if (event.getClickedInventory() == top
            && (ct == ClickType.DROP || ct == ClickType.CONTROL_DROP || ct == ClickType.MIDDLE || ct == ClickType.SWAP_OFFHAND)) {
            Map<Integer, VendorFleaLink> slotMap = vendorFleaLinks.get(p.getUniqueId());
            VendorFleaLink link = slotMap != null ? slotMap.get(event.getSlot()) : null;
            if (link != null) {
                event.setCancelled(true);
                vendorFleaLinks.remove(p.getUniqueId());
                p.playSound(p.getLocation(), Sound.UI_BUTTON_CLICK, 0.8f, 1.25f);
                Bukkit.getScheduler().runTask(this, () -> {
                    GuiState st = new GuiState();
                    st.itemFilterSig = link.sig;
                    st.itemFilterLabel = link.label;
                    st.sortMode = SortMode.LOWEST_UNIT;
                    openMarketGui(p, st);
                });
                return;
            }
        }

        // Re-decorate 1 tick later in case player clicked Next/Prev Page inside /vendor
        if (event.getClickedInventory() == top) {
            Bukkit.getScheduler().runTask(this, () -> decorateVendorInventory(p));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onVendorGuiClose(InventoryCloseEvent event) {
        if (event.getPlayer() instanceof Player p) {
            vendorFleaLinks.remove(p.getUniqueId());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onVendorQuitCleanup(PlayerQuitEvent event) {
        vendorFleaLinks.remove(event.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPlayerDeath(PlayerDeathEvent event) {
        UUID uid = event.getEntity().getUniqueId();
        PendingCustomPrice cp = pendingCustomPrices.remove(uid);
        if (cp != null && cp.entries != null) {
            for (ReviewEntry re : cp.entries) {
                if (re != null && re.item != null && re.item.getType() != Material.AIR) {
                    event.getDrops().add(re.item);
                }
            }
        }
        PendingSetPrice sp = pendingSetPrices.remove(uid);
        if (sp != null && sp.items != null) {
            for (ItemStack it : sp.items) {
                if (it != null && it.getType() != Material.AIR) {
                    event.getDrops().add(it);
                }
            }
        }
        pendingListingEdits.remove(uid);
        pendingCustomBuys.remove(uid);
        pendingSearch.remove(uid);
    }

    // -------------------- Package-private helpers for OrdersManager --------------------

    Economy getEconomyPublic() {
        return economy;
    }

    public double getShopSellUnitPublic(OfflinePlayer p, ItemStack sample) {
        return getShopUnitSellPrice(p, sample);
    }

    /**
     * External hook (used by GrandLandQuarry) to auto-deliver a picked-up ItemStack
     * directly to the highest-paying matching open Buy Order(s).
     *
     * @return double[]{deliveredQty, totalPaidNet}
     */
    public double[] deliverQuarryItemToBestOrder(Player seller, ItemStack stack) {
        if (ordersManager == null) {
            return new double[]{0.0, 0.0};
        }
        return ordersManager.deliverExternalItem(seller, stack);
    }

    /**
     * External hook (used by GrandLandQuarry) to list a quarry-supplied ItemStack
     * under the permanent "State" seller with automatic stack merging and zero fees.
     *
     * @return number of new listing slots created (0 if merged into existing stack)
     */
    public int addStateListing(ItemStack stack, double totalPrice) {
        return addEntityListing(STATE_SELLER_UUID, STATE_SELLER_NAME, stack, totalPrice);
    }

    private void routeStateProceedsToGov(String source, String detail, double amount) {
        if (amount <= 0.0) return;
        org.bukkit.plugin.Plugin gov = Bukkit.getPluginManager().getPlugin("GrandLandGov");
        if (gov == null || !gov.isEnabled()) return;
        try {
            java.lang.reflect.Method m = gov.getClass().getMethod("depositPublicWorks", String.class, String.class, double.class);
            m.invoke(gov, source, detail, amount);
        } catch (Throwable ignored) {}
    }

    /**
     * External hook (used by GrandLandCompanies & GrandLandQuarry) to list an ItemStack
     * under a virtual entity seller (permanent, exempt from property checks, auto stack-merging).
     *
     * @return number of new listing slots created (0 if merged into existing stack)
     */
    public int addEntityListing(UUID entityUuid, String entityName, ItemStack stack, double totalPrice) {
        if (entityUuid == null || entityName == null || entityName.isBlank()
            || stack == null || stack.getType() == Material.AIR || stack.getAmount() <= 0 || totalPrice <= 0.0) {
            return 0;
        }
        int added = addOrMergeListing(entityUuid, entityName, stack.clone(), round2(totalPrice), System.currentTimeMillis());
        saveData();
        return added;
    }

    public List<String> getEntityListingsSummary(UUID entityUuid) {
        List<String> out = new ArrayList<>();
        if (entityUuid == null) return out;
        for (Listing l : listings.values()) {
            if (l != null && entityUuid.equals(l.seller) && l.item != null) {
                out.add(l.id + "|" + l.item.getType().name() + "|" + l.item.getAmount() + "|" + round2(l.price) + "|" + l.createdAtMs);
            }
        }
        return out;
    }

    public boolean repriceEntityListing(UUID entityUuid, long listingId, double newTotalPrice) {
        if (entityUuid == null || newTotalPrice <= 0.0) return false;
        Listing l = listings.get(listingId);
        if (l == null || !entityUuid.equals(l.seller)) return false;
        l.price = Math.max(0.01, round2(newTotalPrice));
        saveData();
        return true;
    }

    public ItemStack delistEntityListing(UUID entityUuid, long listingId) {
        if (entityUuid == null) return null;
        Listing l = listings.get(listingId);
        if (l == null || !entityUuid.equals(l.seller)) return null;
        listings.remove(listingId);
        saveData();
        return l.item != null ? l.item.clone() : null;
    }

    public double getShopBuyUnitPublic(OfflinePlayer p, ItemStack sample) {
        return getShopUnitBuyPrice(p, sample);
    }

    void openMarketFilteredPublic(Player p, ItemStack sample) {
        if (sample == null || sample.getType() == Material.AIR) {
            openMarketGui(p, new GuiState());
            return;
        }
        GuiState st = new GuiState();
        st.itemFilterSig = itemSignature(sample);
        st.itemFilterLabel = friendlyItemName(sample);
        st.sortMode = SortMode.LOWEST_UNIT;
        openMarketGui(p, st);
    }

    double findLowestFleaUnitPricePublic(ItemStack sample) {
        if (sample == null || sample.getType() == Material.AIR) return -1.0;
        String sig = itemSignature(sample);
        double best = Double.MAX_VALUE;
        for (Listing l : listings.values()) {
            if (l.isBundle()) continue;
            if (requireProperty && !hasActiveProperty(l.seller)) continue;
            if (!sig.equals(itemSignature(l.item))) continue;
            double unit = round2(l.price / Math.max(1, l.item.getAmount()));
            if (unit > 0.0 && unit < best) best = unit;
        }
        return best == Double.MAX_VALUE ? -1.0 : best;
    }

    String fmtMoneyPublic(double amount) {
        return formatMoney(amount);
    }

    void openMarketGuiPublic(Player p) {
        openMarketGui(p, new GuiState());
    }

    void returnItemSafelyPublic(Player p, ItemStack item) {
        returnItemSafely(p, item);
    }

    DemandTracker getDemandTrackerPublic() {
        return demandTracker;
    }

    double getSaleTaxPercentPublic() {
        return Math.min(80.0, saleTaxPercent + listingFeePercent);
    }

    boolean isFoundInRaidPublic(ItemStack item) {
        return isFoundInRaid(item);
    }

    boolean canListOnFleaPublic(Player p) {
        if (!p.hasPermission("grandlandfleamarket.sell") && !p.hasPermission("grandlandfleamarket.admin")) {
            return false;
        }
        return !requireProperty || hasActiveProperty(p.getUniqueId());
    }

    void openSellDropGuiPublic(Player p, List<ItemStack> prefill) {
        openSellDropGui(p, prefill);
    }
}
