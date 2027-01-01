package com.grandland.fleamarket;

import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.Sound;
import org.bukkit.block.ShulkerBox;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BlockStateMeta;
import org.bukkit.inventory.meta.CrossbowMeta;
import org.bukkit.inventory.meta.EnchantmentStorageMeta;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.EventExecutor;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Integrated Buy Orders subsystem (/orders, /order, /orderadmin) for GrandLandFleaMarket.
 * Defaults new buy orders to +10% above live /vendor sell price (via EconomyShopGUIHook)
 * and supports one-click upward adjustments (+5%, +10%, +25%, Outbid Best) and instant-sell.
 */
public final class OrdersManager implements Listener, CommandExecutor, TabCompleter {

    private static final int PAGE_SIZE = 45;
    private static final int DELIVER_SLOTS = 36;
    private static final int[] DURATION_DAYS_OPTIONS = {1, 3, 7, 14, 30};
    private static final long EXTERNAL_NOTIFY_IDLE_MS = 15_000L;
    private static final long EXTERNAL_NOTIFY_MAX_MS = 60_000L;

    private static final List<Material> FEATURED_MATERIALS = Arrays.asList(
        Material.DIAMOND, Material.NETHERITE_INGOT, Material.NETHERITE_SCRAP, Material.EMERALD,
        Material.GOLD_INGOT, Material.IRON_INGOT, Material.ANCIENT_DEBRIS, Material.OBSIDIAN,
        Material.ENDER_PEARL, Material.BLAZE_ROD, Material.SHULKER_SHELL, Material.ELYTRA,
        Material.TOTEM_OF_UNDYING, Material.NETHER_STAR, Material.GOLDEN_CARROT, Material.EXPERIENCE_BOTTLE,
        Material.SLIME_BALL, Material.GUNPOWDER, Material.BONE, Material.STRING,
        Material.OAK_LOG, Material.SPRUCE_LOG, Material.COBBLESTONE, Material.STONE,
        Material.SAND, Material.GLASS, Material.WHEAT, Material.SUGAR_CANE,
        Material.LEATHER, Material.PUMPKIN, Material.GLOWSTONE_DUST, Material.REDSTONE
    );

    private static final Set<String> BLACKLISTED_MATERIALS = Set.of(
        "BEDROCK", "BARRIER", "COMMAND_BLOCK", "CHAIN_COMMAND_BLOCK", "REPEATING_COMMAND_BLOCK",
        "COMMAND_BLOCK_MINECART", "STRUCTURE_BLOCK", "STRUCTURE_VOID", "JIGSAW", "LIGHT",
        "DEBUG_STICK", "KNOWLEDGE_BOOK", "END_PORTAL_FRAME", "TRIAL_SPAWNER", "VAULT",
        "REINFORCED_DEEPSLATE", "BUDDING_AMETHYST", "PETRIFIED_OAK_SLAB", "TEST_BLOCK", "TEST_INSTANCE_BLOCK"
    );

    private final GrandLandFleaMarketPlugin plugin;
    private final NamespacedKey orderUiKey;
    private File ordersFile;

    // Config
    private boolean enabled = true;
    private double defaultMarkupPercent = 25.0;
    private double minPrice = 0.01;
    private double maxPrice = 100000000.0;
    private int maxAmount = 100000;
    private int maxOpenOrders = 50;
    private int defaultDurationDays = 30;
    private double listingFeePercent = 5.0;
    private double sellerTaxPercent = 0.0;
    private boolean broadcastNewOrders = true;
    private int broadcastCooldownSeconds = 30;
    private boolean unpackShulkerBoxes = true;

    // Runtime data
    private long nextOrderId = 1L;
    private final Map<Long, BuyOrder> orders = new LinkedHashMap<>();
    private final Map<UUID, List<String>> offlineNotices = new HashMap<>();
    private final Map<UUID, List<ItemStack>> orphanPickup = new HashMap<>();
    private final Map<UUID, Long> lastBroadcastMs = new ConcurrentHashMap<>();
    private final Map<String, PendingDeliveryDigest> pendingDeliveryDigests = new LinkedHashMap<>();

    // Pending chat inputs
    private final Map<UUID, PendingChatInput> pendingChat = new ConcurrentHashMap<>();
    // Short bypass when player clicks "Sell to /vendor Anyway"
    private final Map<UUID, Long> sellBypassUntil = new ConcurrentHashMap<>();
    // Anti-spam guard when EconomyShopGUI fires multiple PreTransactionEvents in one click
    private final Map<UUID, Long> lastVendorInterceptMs = new ConcurrentHashMap<>();

    // EconomyShopGUI PreTransactionEvent reflection handles (direct /vendor GUI sells)
    private Method esguiPreTxGetPlayer;
    private Method esguiPreTxGetShopItem;
    private Method esguiPreTxGetType;
    private Method esguiShopItemGetItem;
    private boolean esguiPreTxHooked = false;

    public OrdersManager(GrandLandFleaMarketPlugin plugin) {
        this.plugin = plugin;
        this.orderUiKey = new NamespacedKey(plugin, "order_ui_slot");
    }

    public void enable() {
        this.ordersFile = new File(plugin.getDataFolder(), "orders.yml");
        reload();
        if (ordersFile.exists()) {
            loadOrders();
        } else {
            migrateFromDonutOrdersIfNeeded();
            saveOrders();
        }
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        hookEconomyShopGuiPreTransaction();

        // Check expired orders every 60 seconds
        Bukkit.getScheduler().runTaskTimer(plugin, this::sweepExpiredOrders, 200L, 1200L);
        // Flush batched external/Quarry order delivery notifications every 5 seconds
        Bukkit.getScheduler().runTaskTimer(plugin, () -> flushDeliveryDigests(false), 100L, 100L);
        plugin.getLogger().info("[Orders] Buy Orders enabled (" + orders.size()
            + " active order(s), default markup=+" + formatPlain(defaultMarkupPercent) + "% above /vendor sell"
            + ", vendorHook=" + esguiPreTxHooked + ").");
    }

    @SuppressWarnings("unchecked")
    private void hookEconomyShopGuiPreTransaction() {
        if (Bukkit.getPluginManager().getPlugin("EconomyShopGUI") == null
            && Bukkit.getPluginManager().getPlugin("EconomyShopGUI-Premium") == null) {
            esguiPreTxHooked = false;
            return;
        }
        try {
            Class<? extends Event> preTxClass = (Class<? extends Event>) Class.forName(
                "me.gypopo.economyshopgui.api.events.PreTransactionEvent");
            Class<?> shopItemClass = Class.forName("me.gypopo.economyshopgui.objects.ShopItem");

            this.esguiPreTxGetPlayer = preTxClass.getMethod("getPlayer");
            this.esguiPreTxGetShopItem = preTxClass.getMethod("getShopItem");
            this.esguiPreTxGetType = preTxClass.getMethod("getTransactionType");

            Method itemGetter = null;
            for (String candidate : Arrays.asList("getItemToGive", "getShopItem", "getItemStack")) {
                try {
                    Method m = shopItemClass.getMethod(candidate);
                    if (ItemStack.class.isAssignableFrom(m.getReturnType())) {
                        itemGetter = m;
                        break;
                    }
                } catch (NoSuchMethodException ignored) {}
            }
            this.esguiShopItemGetItem = itemGetter;

            EventExecutor executor = (listener, rawEvent) -> handleVendorPreTransaction(rawEvent);
            plugin.getServer().getPluginManager().registerEvent(
                preTxClass,
                this,
                EventPriority.LOW,
                executor,
                plugin,
                true
            );
            this.esguiPreTxHooked = (itemGetter != null);
        } catch (Throwable t) {
            this.esguiPreTxHooked = false;
            plugin.getLogger().warning("[Orders] Could not hook EconomyShopGUI PreTransactionEvent: " + t.getMessage());
        }
    }

    private void handleVendorPreTransaction(Event rawEvent) {
        if (!enabled || !(rawEvent instanceof Cancellable cancellable) || cancellable.isCancelled()) return;
        if (esguiPreTxGetPlayer == null || esguiPreTxGetShopItem == null
            || esguiPreTxGetType == null || esguiShopItemGetItem == null) return;
        try {
            Object typeObj = esguiPreTxGetType.invoke(rawEvent);
            if (typeObj == null) return;
            String typeName = String.valueOf(typeObj).toUpperCase(Locale.ROOT);
            // Intercept direct /vendor GUI sells (SELL_SCREEN, QUICK_SELL, SELL_ALL_SCREEN, etc.)
            // Skip buys and sources already handled elsewhere (/sellgui, /sellhand, /sellall, Auto-Sell Chests).
            if (!typeName.contains("SELL") || typeName.contains("BUY")
                || typeName.contains("GUI") || typeName.contains("COMMAND") || typeName.contains("CHEST")) {
                return;
            }

            Object playerObj = esguiPreTxGetPlayer.invoke(rawEvent);
            if (!(playerObj instanceof Player p)) return;
            long now = System.currentTimeMillis();
            if (sellBypassUntil.getOrDefault(p.getUniqueId(), 0L) > now) return;
            if (now - lastVendorInterceptMs.getOrDefault(p.getUniqueId(), 0L) < 500L) return;

            Object shopItemObj = esguiPreTxGetShopItem.invoke(rawEvent);
            if (shopItemObj == null) return;
            Object stackObj = esguiShopItemGetItem.invoke(shopItemObj);
            if (!(stackObj instanceof ItemStack shopTemplate) || shopTemplate.getType() == Material.AIR) return;

            Material mat = shopTemplate.getType();
            double shopSell = plugin.getShopSellUnitPublic(p, shopTemplate);
            if (shopSell <= 0.0) return;

            // 1. Check active Buy Orders first
            List<BuyOrder> candidates = new ArrayList<>();
            Map<Long, Integer> remByOrder = new HashMap<>();
            for (BuyOrder o : orders.values()) {
                if (!o.ownerUuid.equals(p.getUniqueId()) && o.getRemaining() > 0 && matchesOrderTemplate(o, shopTemplate)) {
                    candidates.add(o);
                    remByOrder.put(o.id, o.getRemaining());
                }
            }
            if (!candidates.isEmpty()) {
                candidates.sort(Comparator.comparingDouble((BuyOrder o) -> o.unitPrice).reversed());
                double taxMult = 1.0 - (sellerTaxPercent / 100.0);
                int takeQty = 0;
                double ordersNet = 0.0;
                for (int s = 0; s < 36; s++) {
                    ItemStack it = p.getInventory().getItem(s);
                    if (it == null || it.getType() != mat) continue;
                    int avail = it.getAmount();
                    for (BuyOrder o : candidates) {
                        if (avail <= 0) break;
                        int rem = remByOrder.getOrDefault(o.id, 0);
                        if (rem <= 0) continue;
                        double netUnit = round2(o.unitPrice * taxMult);
                        if (netUnit <= shopSell + 0.005) continue;
                        if (!matchesOrderTemplate(o, it)) continue;
                        int take = Math.min(avail, rem);
                        avail -= take;
                        remByOrder.put(o.id, rem - take);
                        takeQty += take;
                        ordersNet += take * netUnit;
                    }
                }
                if (takeQty > 0) {
                    cancellable.setCancelled(true);
                    lastVendorInterceptMs.put(p.getUniqueId(), now);
                    double vendorTotal = round2(takeQty * shopSell);
                    double finalOrdersNet = round2(ordersNet);
                    double extra = round2(finalOrdersNet - vendorTotal);
                    int finalTakeQty = takeQty;
                    String label = prettyItem(shopTemplate);
                    Bukkit.getScheduler().runTask(plugin, () -> {
                        if (!p.isOnline()) return;
                        playArm(p);
                        p.sendMessage(color("&8[&aOrders&8] &eStopped /vendor sell — Buy Orders pay &a+"
                            + plugin.fmtMoneyPublic(extra) + " &emore for &f" + finalTakeQty + "× " + label + "&e!"));
                        Map<String, Integer> breakdown = new LinkedHashMap<>();
                        breakdown.put(label, finalTakeQty);
                        openSellInterceptGui(p, breakdown, Collections.singleton(mat),
                            finalTakeQty, vendorTotal, finalOrdersNet, "vendor");
                    });
                    return;
                }
            }

            // 2. Check rolling 7d hot /flea demand
            DemandTracker dt = plugin.getDemandTrackerPublic();
            if (dt == null || !dt.isEnabled() || dt.isTipsMuted(p.getUniqueId()) || !plugin.canListOnFleaPublic(p)) return;

            int qty = 0;
            ItemStack sample = null;
            for (int s = 0; s < 36; s++) {
                ItemStack it = p.getInventory().getItem(s);
                if (it == null || it.getType() != mat) continue;
                if (!dt.isPlainDemandItem(it)) continue;
                if (sample == null) sample = it.clone();
                qty += it.getAmount();
            }
            if (qty <= 0 || sample == null) return;

            sample.setAmount(qty);
            double shopBuy = plugin.getShopBuyUnitPublic(p, sample);
            DemandTracker.Recommendation rec = dt.evaluateForFlea(
                p, sample, shopSell, shopBuy, plugin.getSaleTaxPercentPublic(), plugin.isFoundInRaidPublic(sample));
            if (rec == null) return;

            cancellable.setCancelled(true);
            lastVendorInterceptMs.put(p.getUniqueId(), now);
            double vendorTotal = round2(qty * shopSell);
            double fleaNet = round2(qty * rec.estNetUnitPrice);
            double extra = round2(rec.extraProfitTotal);
            int finalQty = qty;
            int demandEvents = rec.summary.totalEvents;
            int windowDays = dt.getWindowDays();
            String label = prettyItem(sample);
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (!p.isOnline()) return;
                playArm(p);
                p.sendMessage(color("&8[&6Flea Market&8] &eStopped /vendor sell — high " + windowDays
                    + "d demand! Est. &a+" + plugin.fmtMoneyPublic(extra)
                    + " &emore on /flea for &f" + finalQty + "× " + label + "&e!"));
                Map<String, Integer> breakdown = new LinkedHashMap<>();
                breakdown.put(label, finalQty);
                openFleaDemandInterceptGui(p, breakdown, Collections.singleton(mat),
                    finalQty, vendorTotal, fleaNet, demandEvents, windowDays, "vendor", true);
            });
        } catch (Throwable t) {
            plugin.getLogger().warning("[Orders] Error in /vendor PreTransactionEvent hook: " + t.getMessage());
        }
    }

    public void disable() {
        // Safely return any items left inside open Deliver GUIs
        for (Player p : Bukkit.getOnlinePlayers()) {
            Inventory top = p.getOpenInventory().getTopInventory();
            if (top.getHolder() instanceof OrderDeliverHolder dh && !dh.consumed) {
                dh.consumed = true;
                for (int i = 0; i < DELIVER_SLOTS; i++) {
                    ItemStack it = top.getItem(i);
                    if (it != null && it.getType() != Material.AIR && !isOrderUi(it)) {
                        plugin.returnItemSafelyPublic(p, it);
                        top.setItem(i, null);
                    }
                }
            }
        }
        pendingChat.clear();
        flushDeliveryDigests(true);
        saveOrders();
    }

    public void reload() {
        this.enabled = plugin.getConfig().getBoolean("orders.enabled", true);
        this.defaultMarkupPercent = Math.max(0.0, Math.min(200.0, plugin.getConfig().getDouble("orders.default-markup-percent", 10.0)));
        this.minPrice = Math.max(0.01, plugin.getConfig().getDouble("orders.min-price", 0.01));
        this.maxPrice = Math.max(minPrice, plugin.getConfig().getDouble("orders.max-price", 100000000.0));
        this.maxAmount = Math.max(1, plugin.getConfig().getInt("orders.max-amount", 100000));
        this.maxOpenOrders = Math.max(1, plugin.getConfig().getInt("orders.max-open-orders", 50));
        this.defaultDurationDays = Math.max(1, Math.min(30, plugin.getConfig().getInt("orders.default-duration-days", 30)));
        this.listingFeePercent = Math.max(0.0, Math.min(50.0, plugin.getConfig().getDouble("orders.listing-fee-percent", 5.0)));
        this.sellerTaxPercent = Math.max(0.0, Math.min(50.0, plugin.getConfig().getDouble("orders.seller-tax-percent", 0.0)));
        this.broadcastNewOrders = plugin.getConfig().getBoolean("orders.broadcast-new-orders", true);
        this.broadcastCooldownSeconds = Math.max(0, plugin.getConfig().getInt("orders.broadcast-cooldown-seconds", 30));
        this.unpackShulkerBoxes = plugin.getConfig().getBoolean("orders.unpack-shulker-boxes", true);
    }

    // -------------------- Auto-Migration from DonutOrders --------------------

    private void migrateFromDonutOrdersIfNeeded() {
        File dbFile = new File(plugin.getDataFolder().getParentFile(), "DonutOrders" + File.separator + "donutorders.db");
        if (!dbFile.exists()) {
            plugin.getLogger().info("[Orders] No DonutOrders database found; starting with an empty order book.");
            return;
        }
        String url = "jdbc:sqlite:" + dbFile.getAbsolutePath();
        int migrated = 0;
        double totalEscrow = 0.0;
        try (Connection conn = DriverManager.getConnection(url);
             PreparedStatement ps = conn.prepareStatement(
                 "SELECT order_id, owner_uuid, owner_name, item_key, material, match_mode, amount, delivered, collected, price, escrow, created_at, expires_at "
                     + "FROM donut_orders WHERE UPPER(status) = 'ACTIVE'")) {
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String legacyId = rs.getString("order_id");
                    String ownerUuidStr = rs.getString("owner_uuid");
                    String ownerName = rs.getString("owner_name");
                    String itemKey = rs.getString("item_key");
                    String matStr = rs.getString("material");
                    String matchMode = rs.getString("match_mode");
                    int amount = rs.getInt("amount");
                    int delivered = rs.getInt("delivered");
                    int collected = rs.getInt("collected");
                    double price = round2(rs.getDouble("price"));
                    double escrow = round2(rs.getDouble("escrow"));
                    long createdAt = rs.getLong("created_at");
                    long expiresAt = rs.getLong("expires_at");

                    Material mat = Material.matchMaterial(matStr);
                    if (mat == null || mat == Material.AIR) {
                        plugin.getLogger().warning("[Orders] Skipping unmapped DonutOrders material: " + matStr);
                        continue;
                    }
                    ItemStack template = new ItemStack(mat, 1);
                    boolean exact = false;
                    if ("BOOK".equalsIgnoreCase(matchMode) && itemKey != null && itemKey.startsWith("ENCHANTED_BOOK:")) {
                        ItemStack book = buildEnchantedBookFromKey(itemKey);
                        if (book != null) {
                            template = book;
                            exact = true;
                        }
                    } else if ("EXACT".equalsIgnoreCase(matchMode)) {
                        exact = true;
                    }

                    BuyOrder o = new BuyOrder();
                    o.id = nextOrderId++;
                    o.legacyId = legacyId != null ? legacyId : "";
                    o.ownerUuid = UUID.fromString(ownerUuidStr);
                    o.ownerName = ownerName != null ? ownerName : "Player";
                    o.materialName = mat.name();
                    o.exactMatch = exact;
                    o.template = template;
                    o.amount = Math.max(1, amount);
                    o.delivered = Math.max(0, delivered);
                    o.collected = Math.max(0, collected);
                    o.unitPrice = Math.max(minPrice, price);
                    o.escrow = Math.max(0.0, escrow);
                    o.createdAt = createdAt > 0 ? createdAt : System.currentTimeMillis();
                    o.expiresAt = expiresAt > System.currentTimeMillis()
                        ? expiresAt
                        : System.currentTimeMillis() + (defaultDurationDays * 86_400_000L);
                    orders.put(o.id, o);
                    migrated++;
                    totalEscrow += o.escrow;
                }
            }
            plugin.getLogger().info("[Orders] Migrated " + migrated + " active buy order(s) ("
                + plugin.fmtMoneyPublic(totalEscrow) + " total escrow) from DonutOrders.");
        } catch (Throwable t) {
            plugin.getLogger().warning("[Orders] DonutOrders migration skipped/failed: " + t.getMessage());
        }
    }

    private ItemStack buildEnchantedBookFromKey(String itemKey) {
        try {
            // Format: ENCHANTED_BOOK:minecraft:mending:1
            String[] parts = itemKey.split(":");
            if (parts.length < 4) return null;
            NamespacedKey key = new NamespacedKey(parts[1], parts[2]);
            int lvl = Integer.parseInt(parts[3]);
            Enchantment ench = Registry.ENCHANTMENT.get(key);
            if (ench == null) return null;
            ItemStack book = new ItemStack(Material.ENCHANTED_BOOK, 1);
            EnchantmentStorageMeta meta = (EnchantmentStorageMeta) book.getItemMeta();
            if (meta != null) {
                meta.addStoredEnchant(ench, lvl, true);
                book.setItemMeta(meta);
            }
            return book;
        } catch (Exception ignored) {
            return null;
        }
    }

    // -------------------- Persistence (orders.yml) --------------------

    private synchronized void loadOrders() {
        orders.clear();
        offlineNotices.clear();
        orphanPickup.clear();
        YamlConfiguration yml = YamlConfiguration.loadConfiguration(ordersFile);
        this.nextOrderId = Math.max(1L, yml.getLong("next-id", 1L));

        ConfigurationSection sec = yml.getConfigurationSection("orders");
        if (sec != null) {
            for (String k : sec.getKeys(false)) {
                ConfigurationSection os = sec.getConfigurationSection(k);
                if (os == null) continue;
                try {
                    BuyOrder o = new BuyOrder();
                    o.id = Long.parseLong(k);
                    o.legacyId = os.getString("legacy-id", "");
                    o.ownerUuid = UUID.fromString(os.getString("owner-uuid"));
                    o.ownerName = os.getString("owner-name", "Player");
                    o.materialName = os.getString("material", "STONE");
                    o.exactMatch = os.getBoolean("exact-match", false);
                    ItemStack tpl = os.getItemStack("item");
                    if (tpl == null || tpl.getType() == Material.AIR) {
                        Material mat = Material.matchMaterial(o.materialName);
                        if (mat == null || mat == Material.AIR) continue;
                        tpl = new ItemStack(mat, 1);
                    }
                    tpl.setAmount(1);
                    o.template = tpl;
                    o.materialName = tpl.getType().name();
                    o.amount = Math.max(1, os.getInt("amount", 1));
                    o.delivered = Math.max(0, os.getInt("delivered", 0));
                    o.collected = Math.max(0, os.getInt("collected", 0));
                    o.unitPrice = Math.max(minPrice, round2(os.getDouble("price", minPrice)));
                    o.escrow = Math.max(0.0, round2(os.getDouble("escrow", 0.0)));
                    o.createdAt = os.getLong("created-at", System.currentTimeMillis());
                    o.expiresAt = os.getLong("expires-at", System.currentTimeMillis() + defaultDurationDays * 86_400_000L);
                    List<?> rawItems = os.getList("pending-items");
                    if (rawItems != null) {
                        for (Object obj : rawItems) {
                            if (obj instanceof ItemStack is && is.getType() != Material.AIR) {
                                o.pendingItems.add(is);
                            }
                        }
                    }
                    orders.put(o.id, o);
                    if (o.id >= nextOrderId) nextOrderId = o.id + 1;
                } catch (Exception ex) {
                    plugin.getLogger().warning("[Orders] Failed to load order #" + k + ": " + ex.getMessage());
                }
            }
        }

        ConfigurationSection ns = yml.getConfigurationSection("offline-notices");
        if (ns != null) {
            for (String u : ns.getKeys(false)) {
                try {
                    UUID uuid = UUID.fromString(u);
                    List<String> list = ns.getStringList(u);
                    if (!list.isEmpty()) offlineNotices.put(uuid, new ArrayList<>(list));
                } catch (Exception ignored) {}
            }
        }

        ConfigurationSection ps = yml.getConfigurationSection("orphan-pickup");
        if (ps != null) {
            for (String u : ps.getKeys(false)) {
                try {
                    UUID uuid = UUID.fromString(u);
                    List<?> raw = ps.getList(u);
                    if (raw != null) {
                        List<ItemStack> items = new ArrayList<>();
                        for (Object obj : raw) {
                            if (obj instanceof ItemStack is && is.getType() != Material.AIR) {
                                items.add(is);
                            }
                        }
                        if (!items.isEmpty()) orphanPickup.put(uuid, items);
                    }
                } catch (Exception ignored) {}
            }
        }
    }

    private synchronized void saveOrders() {
        YamlConfiguration yml = new YamlConfiguration();
        yml.set("next-id", nextOrderId);
        for (BuyOrder o : orders.values()) {
            String path = "orders." + o.id;
            yml.set(path + ".legacy-id", o.legacyId != null ? o.legacyId : "");
            yml.set(path + ".owner-uuid", o.ownerUuid.toString());
            yml.set(path + ".owner-name", o.ownerName);
            yml.set(path + ".material", o.materialName);
            yml.set(path + ".exact-match", o.exactMatch);
            yml.set(path + ".item", o.template);
            yml.set(path + ".amount", o.amount);
            yml.set(path + ".delivered", o.delivered);
            yml.set(path + ".collected", o.collected);
            yml.set(path + ".price", round2(o.unitPrice));
            yml.set(path + ".escrow", round2(o.escrow));
            yml.set(path + ".created-at", o.createdAt);
            yml.set(path + ".expires-at", o.expiresAt);
            yml.set(path + ".status", "ACTIVE");
            yml.set(path + ".pending-items", o.pendingItems);
        }
        for (Map.Entry<UUID, List<String>> e : offlineNotices.entrySet()) {
            if (!e.getValue().isEmpty()) {
                yml.set("offline-notices." + e.getKey(), e.getValue());
            }
        }
        for (Map.Entry<UUID, List<ItemStack>> e : orphanPickup.entrySet()) {
            if (!e.getValue().isEmpty()) {
                yml.set("orphan-pickup." + e.getKey(), e.getValue());
            }
        }
        try {
            if (!plugin.getDataFolder().exists()) plugin.getDataFolder().mkdirs();
            yml.save(ordersFile);
        } catch (IOException e) {
            plugin.getLogger().severe("[Orders] Failed to save orders.yml: " + e.getMessage());
        }
    }

    // -------------------- Auto-Pricing Engine (+10% above /vendor Sell) --------------------

    private SuggestedPrice computeSuggestedBuyPrice(Player p, ItemStack template) {
        double shopSell = plugin.getShopSellUnitPublic(p, template);
        if (shopSell > 0.0) {
            double markup = shopSell * (1.0 + defaultMarkupPercent / 100.0);
            double price = round2(Math.max(shopSell + 0.01, markup));
            return new SuggestedPrice(
                clampPrice(price),
                "/vendor Sell +" + formatPlain(defaultMarkupPercent) + "%",
                shopSell
            );
        }
        double fleaFloor = plugin.findLowestFleaUnitPricePublic(template);
        if (fleaFloor > 0.0) {
            return new SuggestedPrice(clampPrice(round2(fleaFloor)), "Flea Floor", -1.0);
        }
        double bestOpen = getBestOpenOrderPrice(template, null);
        if (bestOpen > 0.0) {
            return new SuggestedPrice(clampPrice(round2(bestOpen * 1.01)), "Outbid Best (+1%)", -1.0);
        }
        return new SuggestedPrice(clampPrice(10.0), "Default", -1.0);
    }

    private double getBestOpenOrderPrice(ItemStack template, Long excludeOrderId) {
        double best = -1.0;
        for (BuyOrder o : orders.values()) {
            if (excludeOrderId != null && o.id == excludeOrderId) continue;
            if (o.getRemaining() <= 0) continue;
            if (matchesOrderTemplate(o, template)) {
                if (o.unitPrice > best) best = o.unitPrice;
            }
        }
        return best;
    }

    private double clampPrice(double v) {
        if (!Double.isFinite(v)) return minPrice;
        return round2(Math.max(minPrice, Math.min(maxPrice, v)));
    }

    // -------------------- Item Matching --------------------

    private boolean matchesOrderTemplate(BuyOrder order, ItemStack candidate) {
        if (candidate == null || candidate.getType() == Material.AIR) return false;
        if (candidate.getType() != order.template.getType()) return false;
        if (order.exactMatch) {
            ItemStack a = order.template.clone();
            a.setAmount(1);
            ItemStack b = candidate.clone();
            b.setAmount(1);
            return a.isSimilar(b);
        }
        // Plain material match: skip custom-lore / renamed / custom-data items except vanilla enchantments
        if (candidate.hasItemMeta()) {
            ItemMeta meta = candidate.getItemMeta();
            if (meta != null) {
                if (meta.hasDisplayName()) return false;
                if (meta.hasCustomModelData()) return false;
                if (!meta.getPersistentDataContainer().isEmpty()) return false;
            }
        }
        return true;
    }

    private boolean isOrderAllowed(Material mat) {
        if (mat == null || mat == Material.AIR || !mat.isItem()) return false;
        String name = mat.name();
        if (BLACKLISTED_MATERIALS.contains(name)) return false;
        if (name.endsWith("_SPAWN_EGG")) return false;
        return true;
    }

    // -------------------- Expiry & Join Notices --------------------

    private void sweepExpiredOrders() {
        long now = System.currentTimeMillis();
        List<Long> toRemove = new ArrayList<>();
        for (BuyOrder o : orders.values()) {
            if (o.expiresAt <= now) {
                toRemove.add(o.id);
            }
        }
        if (toRemove.isEmpty()) return;
        Economy econ = plugin.getEconomyPublic();
        for (Long id : toRemove) {
            BuyOrder o = orders.remove(id);
            if (o == null) continue;
            if (o.escrow > 0.005) {
                econ.depositPlayer(Bukkit.getOfflinePlayer(o.ownerUuid), o.escrow);
            }
            if (!o.pendingItems.isEmpty()) {
                orphanPickup.computeIfAbsent(o.ownerUuid, k -> new ArrayList<>()).addAll(o.pendingItems);
            }
            boolean reported = plugin.recordActivityReport(
                o.ownerUuid, o.ownerName, "order", "expired", "Buy Orders",
                prettyItem(o.template), o.getRemaining(), o.escrow, o.escrow, 0.0,
                "Order #" + o.id + " expired (escrow refunded)"
            );
            if (!reported) {
                addNotice(o.ownerUuid, "&7Order #" + o.id + " (" + prettyItem(o.template)
                    + ") expired. Refunded &a" + plugin.fmtMoneyPublic(o.escrow) + "&7.");
            } else {
                Player online = Bukkit.getPlayer(o.ownerUuid);
                if (online != null && online.isOnline()) {
                    online.sendMessage(color("&8[&aOrders&8] &7Order #" + o.id + " (" + prettyItem(o.template)
                        + ") expired. Refunded &a" + plugin.fmtMoneyPublic(o.escrow) + "&7."));
                }
            }
        }
        saveOrders();
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player p = event.getPlayer();
        UUID u = p.getUniqueId();
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (!p.isOnline()) return;
            List<String> notes = offlineNotices.remove(u);
            if (notes != null && !notes.isEmpty()) {
                p.sendMessage(color("&8[&aOrders&8] &eUpdates while you were away:"));
                for (String n : notes) {
                    p.sendMessage(color("  &8• " + n));
                }
                saveOrders();
            }
            int waiting = countWaitingItems(u);
            if (waiting > 0) {
                p.sendMessage(color("&8[&aOrders&8] &aYou have &f" + waiting
                    + " &aitem(s) ready to collect in &e/order&a!"));
            }
        }, 60L);
    }

    private int countWaitingItems(UUID owner) {
        int total = 0;
        for (BuyOrder o : orders.values()) {
            if (o.ownerUuid.equals(owner)) {
                for (ItemStack it : o.pendingItems) total += it.getAmount();
            }
        }
        List<ItemStack> orphans = orphanPickup.get(owner);
        if (orphans != null) {
            for (ItemStack it : orphans) total += it.getAmount();
        }
        return total;
    }

    private void addNotice(UUID owner, String msg) {
        Player online = Bukkit.getPlayer(owner);
        if (online != null && online.isOnline()) {
            online.sendMessage(color("&8[&aOrders&8] " + msg));
            return;
        }
        List<String> list = offlineNotices.computeIfAbsent(owner, k -> new ArrayList<>());
        if (list.size() < 20) list.add(msg);
    }

    // -------------------- Commands (/orders, /order, /orderadmin) --------------------

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        String name = cmd.getName().toLowerCase(Locale.ROOT);

        if (name.equals("orderadmin")) {
            if (!sender.hasPermission("grandlandfleamarket.admin")) {
                sender.sendMessage(color("&cNo permission."));
                return true;
            }
            if (args.length == 0) {
                sender.sendMessage(color("&8[&aOrders&8] &e/orderadmin <reload|cancel <id>|list>"));
                return true;
            }
            String sub = args[0].toLowerCase(Locale.ROOT);
            if (sub.equals("reload")) {
                plugin.reloadConfig();
                reload();
                sender.sendMessage(color("&8[&aOrders&8] &aReloaded config (default markup=+"
                    + formatPlain(defaultMarkupPercent) + "%)."));
                return true;
            }
            if (sub.equals("list")) {
                sender.sendMessage(color("&8[&aOrders&8] &f" + orders.size() + " active order(s):"));
                for (BuyOrder o : orders.values()) {
                    sender.sendMessage(color("  &7#" + o.id + " &f" + o.ownerName + " &7wants &e"
                        + o.getRemaining() + "x " + prettyItem(o.template) + " &7@ &a"
                        + plugin.fmtMoneyPublic(o.unitPrice) + " &8(escrow " + plugin.fmtMoneyPublic(o.escrow) + ")"));
                }
                return true;
            }
            if (sub.equals("cancel") && args.length >= 2) {
                try {
                    long id = Long.parseLong(args[1].replace("#", ""));
                    BuyOrder o = orders.remove(id);
                    if (o == null) {
                        sender.sendMessage(color("&cNo active order #" + id + "."));
                        return true;
                    }
                    if (o.escrow > 0.005) {
                        plugin.getEconomyPublic().depositPlayer(Bukkit.getOfflinePlayer(o.ownerUuid), o.escrow);
                    }
                    if (!o.pendingItems.isEmpty()) {
                        orphanPickup.computeIfAbsent(o.ownerUuid, k -> new ArrayList<>()).addAll(o.pendingItems);
                    }
                    saveOrders();
                    addNotice(o.ownerUuid, "&eAn admin cancelled order #" + o.id + " (" + prettyItem(o.template)
                        + "). Refunded &a" + plugin.fmtMoneyPublic(o.escrow) + "&e.");
                    sender.sendMessage(color("&aCancelled order #" + id + " and refunded "
                        + plugin.fmtMoneyPublic(o.escrow) + " to " + o.ownerName + "."));
                } catch (NumberFormatException e) {
                    sender.sendMessage(color("&cInvalid order ID."));
                }
                return true;
            }
            sender.sendMessage(color("&cUsage: /orderadmin <reload|cancel <id>|list>"));
            return true;
        }

        if (!(sender instanceof Player p)) {
            sender.sendMessage("Players only.");
            return true;
        }
        if (!enabled) {
            p.sendMessage(color("&cBuy Orders are currently disabled."));
            return true;
        }
        if (!p.hasPermission("grandlandfleamarket.orders")
            && !p.hasPermission("grandlandfleamarket.use")
            && !p.hasPermission("grandlandfleamarket.admin")) {
            p.sendMessage(color("&cYou need Citizen rank or higher to use Buy Orders."));
            return true;
        }

        if (name.equals("orders")) {
            if (args.length == 0) {
                openBoardGui(p, new BoardState());
                return true;
            }
            String sub = args[0].toLowerCase(Locale.ROOT);
            if (sub.equals("sell")) {
                boolean sellAll = args.length >= 2 && args[1].equalsIgnoreCase("all");
                openSellConfirmGui(p, sellAll);
                return true;
            }
            if (sub.equals("search") && args.length >= 2) {
                BoardState st = new BoardState();
                st.search = String.join(" ", Arrays.copyOfRange(args, 1, args.length));
                openBoardGui(p, st);
                return true;
            }
            if (sub.equals("deliverable")) {
                BoardState st = new BoardState();
                st.deliverableOnly = true;
                openBoardGui(p, st);
                return true;
            }
            if (sub.equals("view") && args.length >= 2) {
                BoardState st = new BoardState();
                st.ownerFilter = args[1];
                openBoardGui(p, st);
                return true;
            }
            if (sub.equals("price")) {
                ItemStack held = p.getInventory().getItemInMainHand();
                if (held == null || held.getType() == Material.AIR) {
                    p.sendMessage(color("&cHold an item to check its suggested buy-order price."));
                    return true;
                }
                SuggestedPrice sug = computeSuggestedBuyPrice(p, held);
                double best = getBestOpenOrderPrice(held, null);
                p.sendMessage(color("&8[&aOrders&8] &f" + prettyItem(held) + ":"));
                if (sug.shopSellUnit > 0) {
                    p.sendMessage(color("  &7/vendor Sell: &f" + plugin.fmtMoneyPublic(sug.shopSellUnit) + "/ea"));
                }
                p.sendMessage(color("  &7Suggested Buy Order: &a" + plugin.fmtMoneyPublic(sug.price)
                    + "/ea &8(" + sug.source + ")"));
                if (best > 0) {
                    p.sendMessage(color("  &7Best Open Order: &6" + plugin.fmtMoneyPublic(best) + "/ea"));
                }
                return true;
            }
            if (sub.equals("help")) {
                p.sendMessage(color("&8[&aOrders&8] &fCommands:"));
                p.sendMessage(color("  &e/orders &7— Browse open buy orders & deliver"));
                p.sendMessage(color("  &e/orders sell [all] &7— Instant-sell to best open orders"));
                p.sendMessage(color("  &e/orders price &7— Check suggested +" + formatPlain(defaultMarkupPercent) + "% price for held item"));
                p.sendMessage(color("  &e/order &7— Manage your orders & collect items"));
                p.sendMessage(color("  &e/order new &7— Create a buy order (auto-priced at /vendor sell +" + formatPlain(defaultMarkupPercent) + "%)"));
                return true;
            }
            // Treat unknown arg as search query
            BoardState st = new BoardState();
            st.search = String.join(" ", args);
            openBoardGui(p, st);
            return true;
        }

        // /order
        if (args.length == 0 || args[0].equalsIgnoreCase("my") || args[0].equalsIgnoreCase("mine")) {
            openMyOrdersGui(p, 0);
            return true;
        }
        String sub = args[0].toLowerCase(Locale.ROOT);
        if (sub.equals("new") || sub.equals("create")) {
            if (sub.equals("new") && args.length == 1) {
                openCatalogGui(p, 0, "");
                return true;
            }
            if (args.length >= 3) {
                // /order create <item|hand> <amount> [price]
                ItemStack template;
                boolean exact = false;
                if (args[1].equalsIgnoreCase("hand")) {
                    ItemStack held = p.getInventory().getItemInMainHand();
                    if (held == null || held.getType() == Material.AIR) {
                        p.sendMessage(color("&cHold an item in your main hand first."));
                        return true;
                    }
                    template = held.clone();
                    template.setAmount(1);
                    exact = hasExactMeta(template);
                } else {
                    Material mat = Material.matchMaterial(args[1].toUpperCase(Locale.ROOT));
                    if (mat == null || !isOrderAllowed(mat)) {
                        p.sendMessage(color("&cUnknown or disallowed item: &f" + args[1]));
                        return true;
                    }
                    template = new ItemStack(mat, 1);
                }
                int amount;
                try {
                    amount = Integer.parseInt(args[2]);
                } catch (NumberFormatException e) {
                    p.sendMessage(color("&cInvalid amount."));
                    return true;
                }
                if (amount < 1 || amount > maxAmount) {
                    p.sendMessage(color("&cAmount must be between 1 and " + maxAmount + "."));
                    return true;
                }
                SuggestedPrice sug = computeSuggestedBuyPrice(p, template);
                double unitPrice = sug.price;
                if (args.length >= 4) {
                    double parsed = parsePrice(args[3]);
                    if (parsed <= 0) {
                        p.sendMessage(color("&cInvalid price."));
                        return true;
                    }
                    unitPrice = clampPrice(parsed);
                }
                openCreateOrderGui(p, template, exact, amount, unitPrice, defaultDurationDays, null);
                return true;
            }
            openCatalogGui(p, 0, "");
            return true;
        }
        if (sub.equals("collect") || sub.equals("pickup") || sub.equals("mailbox")) {
            collectAllWaiting(p);
            return true;
        }
        if (sub.equals("cancel") && args.length >= 2) {
            try {
                long id = Long.parseLong(args[1].replace("#", ""));
                BuyOrder o = orders.get(id);
                if (o == null || !o.ownerUuid.equals(p.getUniqueId())) {
                    p.sendMessage(color("&cNo order of yours with ID #" + id + "."));
                    return true;
                }
                cancelOrder(p, o);
            } catch (NumberFormatException e) {
                p.sendMessage(color("&cInvalid order ID."));
            }
            return true;
        }
        openMyOrdersGui(p, 0);
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command cmd, String alias, String[] args) {
        String name = cmd.getName().toLowerCase(Locale.ROOT);
        if (name.equals("orderadmin")) {
            if (args.length == 1) return filterPrefix(Arrays.asList("reload", "cancel", "list"), args[0]);
            return Collections.emptyList();
        }
        if (name.equals("orders")) {
            if (args.length == 1) return filterPrefix(Arrays.asList("sell", "search", "deliverable", "view", "price", "help"), args[0]);
            if (args.length == 2 && args[0].equalsIgnoreCase("sell")) return filterPrefix(Collections.singletonList("all"), args[1]);
            return Collections.emptyList();
        }
        if (name.equals("order")) {
            if (args.length == 1) return filterPrefix(Arrays.asList("new", "create", "collect", "cancel", "my"), args[0]);
            if (args.length == 2 && args[0].equalsIgnoreCase("create")) return filterPrefix(Arrays.asList("hand", "DIAMOND", "LEATHER", "PUMPKIN", "GOLD_INGOT", "IRON_INGOT"), args[1]);
            return Collections.emptyList();
        }
        return Collections.emptyList();
    }

    // -------------------- GUI 1: Orders Board (/orders) --------------------

    public void openBoardGui(Player p, BoardState st) {
        List<BuyOrder> filtered = getFilteredOrders(p, st);
        int totalPages = Math.max(1, (int) Math.ceil(filtered.size() / (double) PAGE_SIZE));
        if (st.page < 0) st.page = 0;
        if (st.page >= totalPages) st.page = totalPages - 1;

        OrdersBoardHolder holder = new OrdersBoardHolder(st);
        String title = color("&8Buy Orders (" + (st.page + 1) + "/" + totalPages + ")");
        Inventory inv = Bukkit.createInventory(holder, 54, title);
        holder.inv = inv;

        int start = st.page * PAGE_SIZE;
        for (int i = 0; i < PAGE_SIZE; i++) {
            int idx = start + i;
            if (idx >= filtered.size()) break;
            BuyOrder o = filtered.get(idx);
            holder.slotToOrderId.put(i, o.id);
            inv.setItem(i, buildBoardOrderItem(p, o));
        }

        // Bottom toolbar (45..53)
        inv.setItem(45, uiBtn(st.page > 0 ? Material.ARROW : Material.GRAY_STAINED_GLASS_PANE,
            st.page > 0 ? "&e← Previous Page" : "&8First Page",
            Collections.singletonList("&7Page " + (st.page + 1) + " of " + totalPages)));
        inv.setItem(46, uiBtn(Material.HOPPER, "&aSort: &f" + st.sort.label,
            Arrays.asList(
                "&eRight-Click: &7Next sort →",
                "&eLeft-Click: &7← Previous sort"
            )));
        inv.setItem(47, uiBtn(st.deliverableOnly ? Material.LIME_DYE : Material.GRAY_DYE,
            st.deliverableOnly ? "&aFilter: Deliverable Only" : "&7Filter: All Open Orders",
            Collections.singletonList("&7Show only orders matching your inventory")));
        inv.setItem(48, uiBtn(Material.COMPASS, "&eSearch Orders",
            Arrays.asList(
                st.search.isEmpty() ? "&7Search item or buyer name" : "&7Active: &f" + st.search,
                "&aLeft-Click: &7Type search",
                "&cRight-Click: &7Clear search")));
        inv.setItem(49, uiBtn(Material.EMERALD, "&a&lInstant Sell to Orders",
            Arrays.asList("&7Sells matching items in your inventory", "&7to the highest-paying orders first!")));
        inv.setItem(50, uiBtn(Material.GOLD_INGOT, "&6My Orders & Create",
            Arrays.asList("&7Open orders: &f" + countOpenOrders(p.getUniqueId()) + "/" + maxOpenOrders,
                "&7Items waiting: &a" + countWaitingItems(p.getUniqueId()),
                "&eClick to manage or create a new order!")));
        inv.setItem(51, uiBtn(Material.CHEST, "&bSwitch to /flea Market",
            Collections.singletonList("&7Browse player sell listings on /flea")));
        inv.setItem(52, uiBtn(Material.SUNFLOWER, "&eRefresh",
            Collections.singletonList("&7" + filtered.size() + " open order(s)")));
        inv.setItem(53, uiBtn(st.page + 1 < totalPages ? Material.ARROW : Material.GRAY_STAINED_GLASS_PANE,
            st.page + 1 < totalPages ? "&eNext Page →" : "&8Last Page",
            Collections.singletonList("&7Page " + (st.page + 1) + " of " + totalPages)));

        p.openInventory(inv);
    }

    private ItemStack buildBoardOrderItem(Player viewer, BuyOrder o) {
        ItemStack icon = o.template.clone();
        icon.setAmount(1);
        ItemMeta meta = icon.getItemMeta();
        if (meta != null) {
            List<String> lore = meta.hasLore() && meta.getLore() != null
                ? new ArrayList<>(meta.getLore()) : new ArrayList<>();
            int rem = o.getRemaining();
            lore.add(color("&8&m------------------------"));
            lore.add(color("&7Buyer: &f" + o.ownerName));
            lore.add(color("&7Pays: &a&l" + plugin.fmtMoneyPublic(o.unitPrice) + "&7/ea"));
            double shopSell = plugin.getShopSellUnitPublic(viewer, o.template);
            if (shopSell > 0.0) {
                double pct = ((o.unitPrice - shopSell) / shopSell) * 100.0;
                int absPct = (int) Math.round(Math.abs(pct));
                if (o.unitPrice > shopSell + 0.005) {
                    lore.add(color("&7/vendor Sell: &f" + plugin.fmtMoneyPublic(shopSell) + " &a(+" + absPct + "% better!)"));
                } else if (o.unitPrice < shopSell - 0.005) {
                    lore.add(color("&7/vendor Sell: &f" + plugin.fmtMoneyPublic(shopSell) + " &c(-" + absPct + "% below /vendor)"));
                }
            }
            double fleaFloor = plugin.findLowestFleaUnitPricePublic(o.template);
            if (fleaFloor > 0.0) {
                double netPayout = o.unitPrice * (1.0 - sellerTaxPercent / 100.0);
                if (fleaFloor < netPayout - 0.005) {
                    lore.add(color("&7Cheapest /flea: &b" + plugin.fmtMoneyPublic(fleaFloor) + "/ea &a★ Instant Flip!"));
                } else {
                    lore.add(color("&7Cheapest /flea: &b" + plugin.fmtMoneyPublic(fleaFloor) + "/ea"));
                }
            }
            lore.add(color("&7Still Wants: &e" + rem + " &8(" + o.delivered + "/" + o.amount + ")"));
            lore.add(color("&7Escrow Left: &6" + plugin.fmtMoneyPublic(o.escrow)));
            lore.add(color("&7Ends in: &f" + formatRemainingTime(o.expiresAt)));
            if (o.ownerUuid.equals(viewer.getUniqueId())) {
                lore.add(color("&8(Your order — use /order to manage)"));
            } else {
                int have = countMatchingInInventory(viewer, o, unpackShulkerBoxes);
                lore.add(have > 0
                    ? color("&aYou have " + have + " matching! &eClick to deliver")
                    : color("&eClick to deliver items"));
            }
            meta.setLore(lore);
            icon.setItemMeta(meta);
        }
        return icon;
    }

    private List<BuyOrder> getFilteredOrders(Player viewer, BoardState st) {
        List<BuyOrder> out = new ArrayList<>();
        String q = st.search.toLowerCase(Locale.ROOT).trim();
        String ownerQ = st.ownerFilter.toLowerCase(Locale.ROOT).trim();
        for (BuyOrder o : orders.values()) {
            if (o.getRemaining() <= 0) continue;
            if (!ownerQ.isEmpty() && !o.ownerName.toLowerCase(Locale.ROOT).contains(ownerQ)) continue;
            if (!q.isEmpty()) {
                String itemName = prettyItem(o.template).toLowerCase(Locale.ROOT);
                if (!itemName.contains(q) && !o.materialName.toLowerCase(Locale.ROOT).contains(q)
                    && !o.ownerName.toLowerCase(Locale.ROOT).contains(q)) continue;
            }
            if (st.deliverableOnly) {
                if (o.ownerUuid.equals(viewer.getUniqueId())) continue;
                if (countMatchingInInventory(viewer, o, unpackShulkerBoxes) <= 0) continue;
            }
            out.add(o);
        }
        switch (st.sort) {
            case HIGHEST_PRICE -> out.sort(Comparator.comparingDouble((BuyOrder o) -> o.unitPrice).reversed());
            case NEWEST -> out.sort((a, b) -> Long.compare(b.createdAt, a.createdAt));
            case MOST_NEEDED -> out.sort((a, b) -> Integer.compare(b.getRemaining(), a.getRemaining()));
            case ENDING_SOON -> out.sort(Comparator.comparingLong(a -> a.expiresAt));
        }
        return out;
    }

    // -------------------- GUI 2: My Orders (/order) --------------------

    public void openMyOrdersGui(Player p, int page) {
        List<BuyOrder> mine = new ArrayList<>();
        for (BuyOrder o : orders.values()) {
            if (o.ownerUuid.equals(p.getUniqueId())) mine.add(o);
        }
        mine.sort((a, b) -> Long.compare(b.createdAt, a.createdAt));

        int totalPages = Math.max(1, (int) Math.ceil(mine.size() / (double) PAGE_SIZE));
        page = Math.max(0, Math.min(page, totalPages - 1));

        MyOrdersHolder holder = new MyOrdersHolder(page);
        Inventory inv = Bukkit.createInventory(holder, 54, color("&8Your Buy Orders (" + (page + 1) + "/" + totalPages + ")"));
        holder.inv = inv;

        int start = page * PAGE_SIZE;
        for (int i = 0; i < PAGE_SIZE; i++) {
            int idx = start + i;
            if (idx >= mine.size()) break;
            BuyOrder o = mine.get(idx);
            holder.slotToOrderId.put(i, o.id);
            ItemStack icon = o.template.clone();
            icon.setAmount(1);
            ItemMeta meta = icon.getItemMeta();
            if (meta != null) {
                int waiting = o.getPendingCount();
                List<String> lore = meta.hasLore() && meta.getLore() != null
                    ? new ArrayList<>(meta.getLore()) : new ArrayList<>();
                lore.add(color("&8&m------------------------"));
                lore.add(color("&8Order #" + o.id));
                lore.add(color("&7Price: &a" + plugin.fmtMoneyPublic(o.unitPrice) + "&7/ea"));
                lore.add(color("&7Progress: &f" + o.delivered + "/" + o.amount + " &8(" + o.getRemaining() + " left)"));
                lore.add(color("&7Escrow Held: &6" + plugin.fmtMoneyPublic(o.escrow)));
                lore.add(color("&7Ready to Collect: " + (waiting > 0 ? "&a&l" + waiting + " item(s)" : "&70")));
                lore.add(color("&7Ends in: &f" + formatRemainingTime(o.expiresAt)));
                lore.add(color("&8&m------------------------"));
                if (waiting > 0) lore.add(color("&eLeft-Click: &aCollect Items"));
                lore.add(color("&eRight-Click: &bAdjust Price"));
                lore.add(color("&cShift-Right-Click: &7Cancel & Refund"));
                meta.setLore(lore);
                icon.setItemMeta(meta);
            }
            inv.setItem(i, icon);
        }

        inv.setItem(45, uiBtn(page > 0 ? Material.ARROW : Material.GRAY_STAINED_GLASS_PANE,
            page > 0 ? "&e← Previous Page" : "&8First Page", Collections.emptyList()));
        inv.setItem(48, uiBtn(Material.BARREL, "&aCollect All Waiting",
            Collections.singletonList("&7Items waiting: &a" + countWaitingItems(p.getUniqueId()))));
        inv.setItem(49, uiBtn(Material.EMERALD, "&a&l+ New Buy Order",
            Arrays.asList(
                "&7Auto-prices at &a+" + formatPlain(defaultMarkupPercent) + "% &7above /vendor sell!",
                "&eLeft-Click: &7Pick item from catalog",
                "&eShift-Click: &7Order the item in your hand",
                "&8Slots: " + mine.size() + "/" + maxOpenOrders)));
        inv.setItem(50, uiBtn(Material.BOOK, "&bAll Open Orders (/orders)",
            Collections.singletonList("&7Browse and deliver to other players' orders")));
        inv.setItem(53, uiBtn(page + 1 < totalPages ? Material.ARROW : Material.GRAY_STAINED_GLASS_PANE,
            page + 1 < totalPages ? "&eNext Page →" : "&8Last Page", Collections.emptyList()));

        p.openInventory(inv);
    }

    // -------------------- GUI 3: Item Picker Catalog --------------------

    public void openCatalogGui(Player p, int page, String search) {
        List<Material> mats = buildCatalogList(search);
        int totalPages = Math.max(1, (int) Math.ceil(mats.size() / (double) PAGE_SIZE));
        page = Math.max(0, Math.min(page, totalPages - 1));

        OrderCatalogHolder holder = new OrderCatalogHolder(page, search == null ? "" : search);
        Inventory inv = Bukkit.createInventory(holder, 54, color("&8New Order: Pick Item (" + (page + 1) + "/" + totalPages + ")"));
        holder.inv = inv;

        int start = page * PAGE_SIZE;
        for (int i = 0; i < PAGE_SIZE; i++) {
            int idx = start + i;
            if (idx >= mats.size()) break;
            Material m = mats.get(idx);
            holder.slotToMat.put(i, m);
            ItemStack it = new ItemStack(m, 1);
            SuggestedPrice sug = computeSuggestedBuyPrice(p, it);
            ItemMeta meta = it.getItemMeta();
            if (meta != null) {
                List<String> lore = new ArrayList<>();
                if (sug.shopSellUnit > 0) {
                    lore.add(color("&7/vendor Sell: &f" + plugin.fmtMoneyPublic(sug.shopSellUnit) + "/ea"));
                }
                lore.add(color("&7Default Order Price: &a" + plugin.fmtMoneyPublic(sug.price) + "/ea"));
                lore.add(color("&8(" + sug.source + ")"));
                lore.add(color("&eClick to configure order →"));
                meta.setLore(lore);
                it.setItemMeta(meta);
            }
            inv.setItem(i, it);
        }

        ItemStack held = p.getInventory().getItemInMainHand();
        boolean hasHeld = held != null && held.getType() != Material.AIR && isOrderAllowed(held.getType());

        inv.setItem(45, uiBtn(page > 0 ? Material.ARROW : Material.GRAY_STAINED_GLASS_PANE,
            page > 0 ? "&e← Previous Page" : "&8First Page", Collections.emptyList()));
        inv.setItem(48, uiBtn(Material.COMPASS, "&eSearch Catalog",
            Arrays.asList(
                holder.search.isEmpty() ? "&7Find any survival item" : "&7Active: &f" + holder.search,
                "&aLeft-Click: &7Type item name",
                "&cRight-Click: &7Clear search")));
        inv.setItem(49, uiBtn(hasHeld ? held.getType() : Material.PAPER,
            hasHeld ? "&aOrder Held Item: &f" + prettyItem(held) : "&7Order Held Item",
            hasHeld
                ? Arrays.asList("&7Exact item match (supports enchants/books)", "&eClick to order held item!")
                : Collections.singletonList("&7Hold an item in your hand first")));
        inv.setItem(50, uiBtn(Material.OAK_DOOR, "&e← Back to My Orders", Collections.emptyList()));
        inv.setItem(53, uiBtn(page + 1 < totalPages ? Material.ARROW : Material.GRAY_STAINED_GLASS_PANE,
            page + 1 < totalPages ? "&eNext Page →" : "&8Last Page", Collections.emptyList()));

        p.openInventory(inv);
    }

    private List<Material> buildCatalogList(String search) {
        String q = search == null ? "" : search.toLowerCase(Locale.ROOT).trim();
        List<Material> out = new ArrayList<>();
        if (q.isEmpty()) {
            for (Material f : FEATURED_MATERIALS) {
                if (isOrderAllowed(f)) out.add(f);
            }
        }
        for (Material m : Material.values()) {
            if (!isOrderAllowed(m)) continue;
            if (q.isEmpty() && FEATURED_MATERIALS.contains(m)) continue;
            if (!q.isEmpty()) {
                String pretty = prettyMaterialName(m).toLowerCase(Locale.ROOT);
                if (!pretty.contains(q) && !m.name().toLowerCase(Locale.ROOT).contains(q)) continue;
            }
            out.add(m);
        }
        return out;
    }

    // -------------------- GUI 4: Create / Edit Order (Auto-Priced +10%) --------------------

    public void openCreateForItem(Player p, ItemStack sample) {
        if (sample == null || sample.getType() == Material.AIR || !isOrderAllowed(sample.getType())) {
            openCatalogGui(p, 0, "");
            return;
        }
        ItemStack tpl = sample.clone();
        tpl.setAmount(1);
        SuggestedPrice sug = computeSuggestedBuyPrice(p, tpl);
        openCreateOrderGui(p, tpl, hasExactMeta(tpl), 64, sug.price, defaultDurationDays, null, false);
    }

    public void openCreateOrderGui(Player p, ItemStack template, boolean exact, int amount, double unitPrice, int durationDays, Long editOrderId) {
        openCreateOrderGui(p, template, exact, amount, unitPrice, durationDays, editOrderId, false);
    }

    public void openCreateOrderGui(Player p, ItemStack template, boolean exact, int amount, double unitPrice, int durationDays, Long editOrderId, boolean confirmArmed) {
        OrderCreateHolder h = new OrderCreateHolder(template.clone(), exact, amount, clampPrice(unitPrice), durationDays, editOrderId, confirmArmed);
        String title = color(editOrderId != null ? "&8Adjust Order #" + editOrderId + " Price" : "&8New Buy Order");
        Inventory inv = Bukkit.createInventory(h, 54, title);
        h.inv = inv;

        // Fill subtle background
        ItemStack pane = uiBtn(Material.GRAY_STAINED_GLASS_PANE, " ", Collections.emptyList());
        for (int i = 0; i < 54; i++) inv.setItem(i, pane);

        double shopSell = plugin.getShopSellUnitPublic(p, template);
        double shopBuy = plugin.getShopBuyUnitPublic(p, template);
        double fleaFloor = plugin.findLowestFleaUnitPricePublic(template);
        double bestOpen = getBestOpenOrderPrice(template, editOrderId);
        SuggestedPrice sug = computeSuggestedBuyPrice(p, template);

        double totalCost;
        String confirmSub;
        if (editOrderId != null) {
            BuyOrder existing = orders.get(editOrderId);
            int rem = existing != null ? existing.getRemaining() : 0;
            double newEscrow = round2(rem * h.unitPrice);
            double oldEscrow = existing != null ? existing.escrow : 0.0;
            double diff = round2(newEscrow - oldEscrow);
            double extraFee = (diff > 0.005 && listingFeePercent > 0.0) ? round2(diff * (listingFeePercent / 100.0)) : 0.0;
            totalCost = diff > 0.005 ? round2(diff + extraFee) : diff;
            confirmSub = diff > 0.005
                ? "&7Add Escrow: &6" + plugin.fmtMoneyPublic(diff)
                    + (extraFee > 0.0 ? " &8+ &c" + plugin.fmtMoneyPublic(extraFee) + " &8(" + formatPlain(listingFeePercent) + "% fee)" : "")
                : diff < -0.005 ? "&7Refund Escrow: &a" + plugin.fmtMoneyPublic(-diff) : "&7No balance change";
        } else {
            double escrow = round2(h.amount * h.unitPrice);
            double listingFee = listingFeePercent > 0.0 ? round2(escrow * (listingFeePercent / 100.0)) : 0.0;
            totalCost = round2(escrow + listingFee);
            confirmSub = listingFee > 0.0
                ? "&7Escrow: &6" + plugin.fmtMoneyPublic(escrow) + " &8+ &c" + plugin.fmtMoneyPublic(listingFee)
                    + " &8(" + formatPlain(listingFeePercent) + "% fee) &7= &6&l" + plugin.fmtMoneyPublic(totalCost)
                : "&7Total Escrow: &6&l" + plugin.fmtMoneyPublic(totalCost);
        }
        double bal = plugin.getEconomyPublic().getBalance(p);
        String taxLine;
        if (listingFeePercent > 0.0 && sellerTaxPercent <= 0.0) {
            taxLine = "&7Upfront Listing Fee: &c" + formatPlain(listingFeePercent) + "% &8(non-refundable) · &a0% seller tax";
        } else if (listingFeePercent > 0.0) {
            taxLine = "&7Listing Fee: &c" + formatPlain(listingFeePercent) + "% upfront · &7Seller Tax: &e" + formatPlain(sellerTaxPercent) + "%";
        } else if (sellerTaxPercent > 0.0) {
            taxLine = "&7Seller Tax: &e" + formatPlain(sellerTaxPercent) + "%";
        } else {
            taxLine = "&7Fees & Tax: &a0% (Free!)";
        }

        // Slot 4: Item preview WITH inline summary so player never has to look down
        ItemStack preview = template.clone();
        ItemMeta pm = preview.getItemMeta();
        if (pm != null) {
            List<String> plore = pm.hasLore() && pm.getLore() != null
                ? new ArrayList<>(pm.getLore()) : new ArrayList<>();
            plore.add(color("&8&m------------------------"));
            if (editOrderId == null) {
                plore.add(color("&7Amount: &f" + h.amount + "× " + prettyItem(template)));
            } else {
                plore.add(color("&7Editing Order: &f#" + editOrderId));
            }
            plore.add(color("&7Unit Price: &a&l" + plugin.fmtMoneyPublic(h.unitPrice) + "&7/ea"));
            plore.add(color(confirmSub));
            pm.setLore(plore);
            preview.setItemMeta(pm);
        }
        inv.setItem(4, preview);

        // Slot 13: Live Price Insight
        List<String> insightLore = new ArrayList<>();
        if (shopSell > 0) {
            double pct = ((h.unitPrice - shopSell) / shopSell) * 100.0;
            insightLore.add(color("&7/vendor Sell: &f" + plugin.fmtMoneyPublic(shopSell) + "/ea"));
            insightLore.add(color("&7Default (+" + formatPlain(defaultMarkupPercent) + "%): &a" + plugin.fmtMoneyPublic(sug.price) + "/ea"));
            insightLore.add(color("&7Your Bid: " + (h.unitPrice < shopSell - 0.005 ? "&c" : "&a")
                + (pct >= 0 ? "+" : "") + formatPlain(pct) + "% vs /vendor sell"));
            if (h.unitPrice < shopSell - 0.005) {
                insightLore.add(color("&c⚠ Below /vendor sell — unlikely to fill!"));
            }
        } else {
            insightLore.add(color("&7/vendor Sell: &8Not sold in /vendor"));
        }
        if (shopBuy > 0) {
            insightLore.add(color("&7/vendor Buy: &6" + plugin.fmtMoneyPublic(shopBuy) + "/ea"));
        }
        if (fleaFloor > 0) {
            insightLore.add(color("&7Cheapest /flea: &b" + plugin.fmtMoneyPublic(fleaFloor) + "/ea"));
            if (fleaFloor <= h.unitPrice) {
                insightLore.add(color("&e⚠ Already cheaper on /flea right now!"));
            }
        }
        if (bestOpen > 0) {
            insightLore.add(color("&7Best Open /order: &6" + plugin.fmtMoneyPublic(bestOpen) + "/ea"));
        } else {
            insightLore.add(color("&7Best Open /order: &aNone (You'll be #1!)"));
        }
        inv.setItem(13, uiBtn(Material.SPYGLASS, "&b&lMarket Price Insight", insightLore));

        // Slot 15: One-click jump to whichever instant-buy market is cheapest right now (/flea vs /vendor)
        if (fleaFloor > 0 && fleaFloor <= h.unitPrice && (shopBuy <= 0 || fleaFloor <= shopBuy)) {
            h.cheaperTarget = "flea";
            inv.setItem(15, uiBtn(Material.EMERALD, "&a&l★ Buy Cheaper on /flea!",
                Arrays.asList(
                    "&7Cheapest /flea: &a" + plugin.fmtMoneyPublic(fleaFloor) + "/ea",
                    "&7Your Order Bid: &f" + plugin.fmtMoneyPublic(h.unitPrice) + "/ea",
                    "&eClick to jump straight to /flea →"
                )));
        } else if (shopBuy > 0 && shopBuy <= h.unitPrice) {
            h.cheaperTarget = "vendor";
            inv.setItem(15, uiBtn(Material.GOLD_INGOT, "&6&l★ Buy Cheaper at /vendor!",
                Arrays.asList(
                    "&7/vendor Buy: &a" + plugin.fmtMoneyPublic(shopBuy) + "/ea",
                    "&7Your Order Bid: &f" + plugin.fmtMoneyPublic(h.unitPrice) + "/ea",
                    "&eClick to open /vendor →"
                )));
        }

        // Price controls row (slots 19..25)
        inv.setItem(19, uiBtn(Material.RED_STAINED_GLASS_PANE, "&c-10%", Collections.singletonList("&7Lower unit price by 10%")));
        inv.setItem(20, uiBtn(Material.ORANGE_STAINED_GLASS_PANE, "&c-5%", Collections.singletonList("&7Lower unit price by 5%")));
        inv.setItem(21, uiBtn(Material.GOLD_INGOT, "&a&lPrice Each: &f" + plugin.fmtMoneyPublic(h.unitPrice),
            Arrays.asList(
                confirmSub,
                "&7Auto-default: &a" + plugin.fmtMoneyPublic(sug.price) + " &8(" + sug.source + ")",
                "&eClick to type custom price (e.g. 2.5k)")));
        inv.setItem(22, uiBtn(Material.LIME_STAINED_GLASS_PANE, "&a+5%", Collections.singletonList("&7Raise unit price by 5%")));
        inv.setItem(23, uiBtn(Material.GREEN_STAINED_GLASS_PANE, "&a+10%", Collections.singletonList("&7Raise unit price by 10%")));
        inv.setItem(24, uiBtn(Material.EMERALD_BLOCK, "&a&l+25%", Collections.singletonList("&7Raise unit price by 25%")));
        inv.setItem(25, uiBtn(Material.NETHER_STAR,
            bestOpen > 0 ? "&6Outbid Best (+1%)" : "&7Reset to Default (+" + formatPlain(defaultMarkupPercent) + "%)",
            Collections.singletonList(bestOpen > 0
                ? "&7Set to &6" + plugin.fmtMoneyPublic(round2(bestOpen * 1.01)) + "/ea"
                : "&7Reset to &a" + plugin.fmtMoneyPublic(sug.price) + "/ea")));

        // Amount controls row (slots 28..34) — only for new orders
        if (editOrderId == null) {
            inv.setItem(28, uiBtn(Material.RED_CONCRETE, "&c-64", Collections.emptyList()));
            inv.setItem(29, uiBtn(Material.ORANGE_CONCRETE, "&c-16", Collections.emptyList()));
            inv.setItem(31, uiBtn(Material.CHEST, "&b&lAmount: &f" + h.amount,
                Arrays.asList(
                    "&7Total Cost: &6&l" + plugin.fmtMoneyPublic(totalCost),
                    "&eClick to type exact amount in chat")));
            inv.setItem(33, uiBtn(Material.LIME_CONCRETE, "&a+16", Collections.emptyList()));
            inv.setItem(34, uiBtn(Material.GREEN_CONCRETE, "&a+64", Collections.emptyList()));
            inv.setItem(30, uiBtn(Material.CLOCK, "&eDuration: &f" + h.durationDays + " days",
                Arrays.asList(
                    "&eRight-Click: &7Longer → &8(1d / 3d / 7d / 14d / 30d)",
                    "&eLeft-Click: &7← Shorter"
                )));
            inv.setItem(32, uiBtn(Material.EMERALD_ORE, "&a+256", Collections.emptyList()));
        }

        // Bottom Confirm / Cancel row (2-step click-to-confirm)
        double balAfter = round2(bal - Math.max(0.0, totalCost));
        inv.setItem(45, uiBtn(Material.OAK_DOOR, "&c← Cancel", Collections.emptyList()));
        if (confirmArmed) {
            inv.setItem(49, uiBtn(Material.GOLD_BLOCK,
                "&e&l⚠ Click Again to Confirm",
                Arrays.asList(
                    "&f" + (editOrderId != null ? "Update Order #" + editOrderId : h.amount + "× " + prettyItem(template))
                        + " &7@ &a" + plugin.fmtMoneyPublic(h.unitPrice) + "/ea",
                    confirmSub,
                    "&7Balance After: &f" + plugin.fmtMoneyPublic(Math.max(0.0, balAfter)),
                    taxLine,
                    "&8(Adjusting price/amount resets this)"
                )));
        } else {
            inv.setItem(49, uiBtn(Material.LIME_CONCRETE,
                editOrderId != null ? "&a&lSave Price Change" : "&a&lCreate Buy Order",
                Arrays.asList(
                    "&f" + (editOrderId != null ? "Update Order #" + editOrderId : h.amount + "× " + prettyItem(template))
                        + " &7@ &a" + plugin.fmtMoneyPublic(h.unitPrice) + "/ea",
                    confirmSub,
                    "&7Your Balance: &f" + plugin.fmtMoneyPublic(bal),
                    taxLine,
                    "&eClick to verify & confirm"
                )));
        }

        p.openInventory(inv);
    }

    // -------------------- GUI 5: Deliver to Order --------------------

    public void openDeliverGui(Player p, BuyOrder o) {
        OrderDeliverHolder h = new OrderDeliverHolder(o.id);
        Inventory inv = Bukkit.createInventory(h, 54, color("&8Deliver to " + o.ownerName + " (" + o.getRemaining() + " left)"));
        h.inv = inv;

        ItemStack bar = uiBtn(Material.BLACK_STAINED_GLASS_PANE, " ", Collections.emptyList());
        for (int i = 36; i < 53; i++) inv.setItem(i, bar);

        inv.setItem(45, uiBtn(Material.OAK_DOOR, "&c← Cancel", Collections.singletonList("&7Returns any placed items")));
        inv.setItem(47, uiBtn(Material.HOPPER, "&bAdd Matching From Inventory",
            Collections.singletonList("&7Moves matching items (unpacks shulkers!)")));
        inv.setItem(49, uiBtn(Material.LIME_CONCRETE, "&a&lConfirm Delivery",
            Arrays.asList(
                "&7Pays &a" + plugin.fmtMoneyPublic(o.unitPrice) + "&7/ea ("
                    + (sellerTaxPercent > 0.0 ? formatPlain(sellerTaxPercent) + "% tax" : "0% tax") + ")",
                "&7Order needs up to &e" + o.getRemaining() + "x " + prettyItem(o.template),
                "&7Extra items are safely returned")));
        ItemStack preview = o.template.clone();
        preview.setAmount(1);
        ItemMeta pMeta = preview.getItemMeta();
        if (pMeta != null) {
            List<String> pLore = pMeta.hasLore() && pMeta.getLore() != null
                ? new ArrayList<>(pMeta.getLore())
                : new ArrayList<>();
            pLore.add(color("&8&m------------------------"));
            pLore.add(color("&eOrder Template Preview &8(Do not place here)"));
            pMeta.setLore(pLore);
            pMeta.getPersistentDataContainer().set(orderUiKey, PersistentDataType.BYTE, (byte) 1);
            preview.setItemMeta(pMeta);
        }
        inv.setItem(53, preview);

        p.openInventory(inv);
    }

    // -------------------- GUI 6: Instant Sell Confirm (/orders sell [all]) --------------------

    public void openSellConfirmGui(Player p, boolean sellAll) {
        List<SellPlanEntry> plan = computeSellPlan(p, sellAll);
        if (plan.isEmpty()) {
            p.sendMessage(color(sellAll
                ? "&eNo items in your inventory match any open buy orders right now."
                : "&eYour held item doesn't match any open buy orders right now."));
            return;
        }
        int totalQty = 0;
        double totalGross = 0.0;
        for (SellPlanEntry e : plan) {
            totalQty += e.qty;
            totalGross += e.qty * e.order.unitPrice;
        }
        totalGross = round2(totalGross);
        double tax = round2(totalGross * (sellerTaxPercent / 100.0));
        double net = round2(totalGross - tax);

        OrderSellConfirmHolder h = new OrderSellConfirmHolder(sellAll, plan, net);
        Inventory inv = Bukkit.createInventory(h, 27, color("&8Sell " + totalQty + " items to Orders?"));
        h.inv = inv;

        ItemStack pane = uiBtn(Material.GRAY_STAINED_GLASS_PANE, " ", Collections.emptyList());
        for (int i = 0; i < 27; i++) inv.setItem(i, pane);

        inv.setItem(11, uiBtn(Material.RED_CONCRETE, "&cCancel", Collections.emptyList()));
        inv.setItem(13, uiBtn(Material.EMERALD, "&a&lTotal Payout: " + plugin.fmtMoneyPublic(net),
            Arrays.asList(
                "&7Items to deliver: &f" + totalQty,
                "&7Orders matched: &f" + plan.size(),
                tax > 0 ? "&7Tax: &c-" + plugin.fmtMoneyPublic(tax) : "&7Tax: &a0%"
            )));
        inv.setItem(15, uiBtn(Material.LIME_CONCRETE, "&a&lConfirm Sell", Collections.singletonList("&7Highest-paying orders filled first")));

        p.openInventory(inv);
    }

    private List<SellPlanEntry> computeSellPlan(Player p, boolean sellAll) {
        List<SellPlanEntry> plan = new ArrayList<>();
        List<BuyOrder> sorted = new ArrayList<>();
        for (BuyOrder o : orders.values()) {
            if (!o.ownerUuid.equals(p.getUniqueId()) && o.getRemaining() > 0) sorted.add(o);
        }
        sorted.sort(Comparator.comparingDouble((BuyOrder o) -> o.unitPrice).reversed());

        // Track remaining counts per slot so we don't double-sell
        Map<Integer, Integer> availBySlot = new HashMap<>();
        int start = sellAll ? 0 : p.getInventory().getHeldItemSlot();
        int end = sellAll ? 35 : start;
        for (int s = start; s <= end; s++) {
            ItemStack it = p.getInventory().getItem(s);
            if (it != null && it.getType() != Material.AIR) availBySlot.put(s, it.getAmount());
        }
        Map<Long, Integer> remByOrder = new HashMap<>();
        for (BuyOrder o : sorted) remByOrder.put(o.id, o.getRemaining());

        for (BuyOrder o : sorted) {
            int rem = remByOrder.getOrDefault(o.id, 0);
            if (rem <= 0) continue;
            int totalTaken = 0;
            for (int s = start; s <= end && rem > 0; s++) {
                int avail = availBySlot.getOrDefault(s, 0);
                if (avail <= 0) continue;
                ItemStack it = p.getInventory().getItem(s);
                if (!matchesOrderTemplate(o, it)) continue;
                int take = Math.min(avail, rem);
                availBySlot.put(s, avail - take);
                rem -= take;
                totalTaken += take;
            }
            if (totalTaken > 0) {
                remByOrder.put(o.id, rem);
                plan.add(new SellPlanEntry(o, totalTaken));
            }
        }
        return plan;
    }

    // -------------------- Click & Close Event Handlers --------------------

    @EventHandler
    public void onInventoryClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player p)) return;
        InventoryHolder holder = event.getInventory().getHolder();

        if (holder instanceof OrdersBoardHolder bh) {
            event.setCancelled(true);
            int slot = event.getRawSlot();
            if (slot < 0 || slot >= 54) return;
            if (slot == 45 && bh.state.page > 0) { playDown(p); bh.state.page--; openBoardGui(p, bh.state); return; }
            if (slot == 46) {
                playClick(p);
                bh.state.sort = event.isRightClick() ? bh.state.sort.next() : bh.state.sort.prev();
                bh.state.page = 0;
                openBoardGui(p, bh.state);
                return;
            }
            if (slot == 47) { playClick(p); bh.state.deliverableOnly = !bh.state.deliverableOnly; bh.state.page = 0; openBoardGui(p, bh.state); return; }
            if (slot == 48) {
                playClick(p);
                if (event.getClick() == ClickType.RIGHT) { bh.state.search = ""; bh.state.page = 0; openBoardGui(p, bh.state); return; }
                pendingChat.put(p.getUniqueId(), PendingChatInput.forBoardSearch(bh.state));
                p.closeInventory();
                p.sendMessage(color("&8[&aOrders&8] &eType item or buyer name to search (or &ccancel&e):"));
                return;
            }
            if (slot == 49) { playClick(p); openSellConfirmGui(p, true); return; }
            if (slot == 50) { playClick(p); openMyOrdersGui(p, 0); return; }
            if (slot == 51) { playClick(p); plugin.openMarketGuiPublic(p); return; }
            if (slot == 52) { playClick(p); openBoardGui(p, bh.state); return; }
            if (slot == 53) { playUp(p); bh.state.page++; openBoardGui(p, bh.state); return; }
            Long orderId = bh.slotToOrderId.get(slot);
            if (orderId != null) {
                BuyOrder o = orders.get(orderId);
                if (o == null || o.getRemaining() <= 0) { playError(p); openBoardGui(p, bh.state); return; }
                playClick(p);
                if (o.ownerUuid.equals(p.getUniqueId())) { openMyOrdersGui(p, 0); return; }
                openDeliverGui(p, o);
            }
            return;
        }

        if (holder instanceof MyOrdersHolder mh) {
            event.setCancelled(true);
            int slot = event.getRawSlot();
            if (slot < 0 || slot >= 54) return;
            if (slot == 45 && mh.page > 0) { playDown(p); openMyOrdersGui(p, mh.page - 1); return; }
            if (slot == 48) { playClick(p); collectAllWaiting(p); openMyOrdersGui(p, mh.page); return; }
            if (slot == 49) {
                if (countOpenOrders(p.getUniqueId()) >= maxOpenOrders) {
                    playError(p);
                    p.sendMessage(color("&cYou already have " + maxOpenOrders + " open buy orders."));
                    return;
                }
                if (event.isShiftClick()) {
                    ItemStack held = p.getInventory().getItemInMainHand();
                    if (held == null || held.getType() == Material.AIR || !isOrderAllowed(held.getType())) {
                        playError(p);
                        p.sendMessage(color("&cHold a valid item in your hand first."));
                        return;
                    }
                    playClick(p);
                    ItemStack tpl = held.clone(); tpl.setAmount(1);
                    SuggestedPrice sug = computeSuggestedBuyPrice(p, tpl);
                    openCreateOrderGui(p, tpl, hasExactMeta(tpl), 64, sug.price, defaultDurationDays, null);
                } else {
                    playClick(p);
                    openCatalogGui(p, 0, "");
                }
                return;
            }
            if (slot == 50) { playClick(p); openBoardGui(p, new BoardState()); return; }
            if (slot == 53) { playUp(p); openMyOrdersGui(p, mh.page + 1); return; }
            Long orderId = mh.slotToOrderId.get(slot);
            if (orderId != null) {
                BuyOrder o = orders.get(orderId);
                if (o == null || !o.ownerUuid.equals(p.getUniqueId())) { playError(p); openMyOrdersGui(p, mh.page); return; }
                if (event.getClick() == ClickType.SHIFT_RIGHT) {
                    playDown(p);
                    cancelOrder(p, o);
                    openMyOrdersGui(p, mh.page);
                } else if (event.getClick() == ClickType.RIGHT) {
                    playClick(p);
                    openCreateOrderGui(p, o.template, o.exactMatch, o.amount, o.unitPrice, defaultDurationDays, o.id);
                } else {
                    playClick(p);
                    if (o.getPendingCount() > 0) {
                        collectOrderItems(p, o);
                        saveOrders();
                    }
                    openMyOrdersGui(p, mh.page);
                }
            }
            return;
        }

        if (holder instanceof OrderCatalogHolder ch) {
            event.setCancelled(true);
            int slot = event.getRawSlot();
            if (slot < 0 || slot >= 54) return;
            if (slot == 45 && ch.page > 0) { playDown(p); openCatalogGui(p, ch.page - 1, ch.search); return; }
            if (slot == 48) {
                playClick(p);
                if (event.getClick() == ClickType.RIGHT) { openCatalogGui(p, 0, ""); return; }
                pendingChat.put(p.getUniqueId(), PendingChatInput.forCatalogSearch());
                p.closeInventory();
                p.sendMessage(color("&8[&aOrders&8] &eType item name to search catalog (or &ccancel&e):"));
                return;
            }
            if (slot == 49) {
                ItemStack held = p.getInventory().getItemInMainHand();
                if (held == null || held.getType() == Material.AIR || !isOrderAllowed(held.getType())) {
                    playError(p);
                    p.sendMessage(color("&cHold a valid item in your hand first."));
                    return;
                }
                playClick(p);
                ItemStack tpl = held.clone(); tpl.setAmount(1);
                SuggestedPrice sug = computeSuggestedBuyPrice(p, tpl);
                openCreateOrderGui(p, tpl, hasExactMeta(tpl), 64, sug.price, defaultDurationDays, null);
                return;
            }
            if (slot == 50) { playDown(p); openMyOrdersGui(p, 0); return; }
            if (slot == 53) { playUp(p); openCatalogGui(p, ch.page + 1, ch.search); return; }
            Material mat = ch.slotToMat.get(slot);
            if (mat != null) {
                playClick(p);
                ItemStack tpl = new ItemStack(mat, 1);
                SuggestedPrice sug = computeSuggestedBuyPrice(p, tpl);
                openCreateOrderGui(p, tpl, false, 64, sug.price, defaultDurationDays, null);
            }
            return;
        }

        if (holder instanceof OrderCreateHolder ch) {
            event.setCancelled(true);
            int slot = event.getRawSlot();
            if (slot < 0 || slot >= 54) return;
            SuggestedPrice sug = computeSuggestedBuyPrice(p, ch.template);
            double bestOpen = getBestOpenOrderPrice(ch.template, ch.editOrderId);

            if (slot == 15 && ch.cheaperTarget != null) {
                playUp(p);
                if ("flea".equals(ch.cheaperTarget)) {
                    plugin.openMarketFilteredPublic(p, ch.template);
                } else if ("vendor".equals(ch.cheaperTarget)) {
                    p.closeInventory();
                    p.performCommand("vendor");
                }
                return;
            }
            if (slot == 19) { ch.unitPrice = clampPrice(ch.unitPrice * 0.90); ch.confirmArmed = false; playDown(p); reopenCreate(p, ch); return; }
            if (slot == 20) { ch.unitPrice = clampPrice(ch.unitPrice * 0.95); ch.confirmArmed = false; playDown(p); reopenCreate(p, ch); return; }
            if (slot == 21) {
                ch.confirmArmed = false;
                playClick(p);
                pendingChat.put(p.getUniqueId(), PendingChatInput.forCustomPrice(ch));
                p.closeInventory();
                p.sendMessage(color("&8[&aOrders&8] &eType price per item (2.5k, 1m work) or &ccancel&e:"));
                return;
            }
            if (slot == 22) { ch.unitPrice = clampPrice(ch.unitPrice * 1.05); ch.confirmArmed = false; playUp(p); reopenCreate(p, ch); return; }
            if (slot == 23) { ch.unitPrice = clampPrice(ch.unitPrice * 1.10); ch.confirmArmed = false; playUp(p); reopenCreate(p, ch); return; }
            if (slot == 24) { ch.unitPrice = clampPrice(ch.unitPrice * 1.25); ch.confirmArmed = false; playUp(p); reopenCreate(p, ch); return; }
            if (slot == 25) {
                ch.unitPrice = bestOpen > 0 ? clampPrice(bestOpen * 1.01) : sug.price;
                ch.confirmArmed = false;
                playUp(p);
                reopenCreate(p, ch);
                return;
            }
            if (ch.editOrderId == null) {
                if (slot == 28) { ch.amount = Math.max(1, ch.amount - 64); ch.confirmArmed = false; playDown(p); reopenCreate(p, ch); return; }
                if (slot == 29) { ch.amount = Math.max(1, ch.amount - 16); ch.confirmArmed = false; playDown(p); reopenCreate(p, ch); return; }
                if (slot == 30) {
                    int idx = 0;
                    for (int i = 0; i < DURATION_DAYS_OPTIONS.length; i++) {
                        if (DURATION_DAYS_OPTIONS[i] == ch.durationDays) { idx = i; break; }
                    }
                    int len = DURATION_DAYS_OPTIONS.length;
                    ch.durationDays = DURATION_DAYS_OPTIONS[event.isRightClick() ? (idx + 1) % len : (idx - 1 + len) % len];
                    ch.confirmArmed = false;
                    playClick(p);
                    reopenCreate(p, ch);
                    return;
                }
                if (slot == 31) {
                    ch.confirmArmed = false;
                    playClick(p);
                    pendingChat.put(p.getUniqueId(), PendingChatInput.forCustomAmount(ch));
                    p.closeInventory();
                    p.sendMessage(color("&8[&aOrders&8] &eType amount (1 to " + maxAmount + ") or &ccancel&e:"));
                    return;
                }
                if (slot == 32) { ch.amount = Math.min(maxAmount, ch.amount + 256); ch.confirmArmed = false; playUp(p); reopenCreate(p, ch); return; }
                if (slot == 33) { ch.amount = Math.min(maxAmount, ch.amount + 16); ch.confirmArmed = false; playUp(p); reopenCreate(p, ch); return; }
                if (slot == 34) { ch.amount = Math.min(maxAmount, ch.amount + 64); ch.confirmArmed = false; playUp(p); reopenCreate(p, ch); return; }
            }
            if (slot == 45) { playDown(p); openMyOrdersGui(p, 0); return; }
            if (slot == 49) {
                if (!ch.confirmArmed) {
                    if (ch.editOrderId == null) {
                        if (countOpenOrders(p.getUniqueId()) >= maxOpenOrders) {
                            playError(p);
                            p.sendMessage(color("&cYou already have " + maxOpenOrders + " open orders."));
                            return;
                        }
                        double total = round2(ch.amount * ch.unitPrice);
                        if (plugin.getEconomyPublic().getBalance(p) < total) {
                            playError(p);
                            p.sendMessage(color("&cInsufficient funds. Need &6" + plugin.fmtMoneyPublic(total)
                                + "&c, you have &f" + plugin.fmtMoneyPublic(plugin.getEconomyPublic().getBalance(p)) + "&c."));
                            return;
                        }
                    } else {
                        BuyOrder ex = orders.get(ch.editOrderId);
                        if (ex != null) {
                            double diff = round2(round2(ex.getRemaining() * ch.unitPrice) - ex.escrow);
                            if (diff > 0.005 && plugin.getEconomyPublic().getBalance(p) < diff) {
                                playError(p);
                                p.sendMessage(color("&cNeed &6" + plugin.fmtMoneyPublic(diff) + "&c more to raise this order."));
                                return;
                            }
                        }
                    }
                    ch.confirmArmed = true;
                    playArm(p);
                    reopenCreate(p, ch);
                    return;
                }
                if (ch.editOrderId != null) {
                    applyPriceUpdate(p, ch);
                } else {
                    createOrder(p, ch);
                }
            }
            return;
        }

        if (holder instanceof OrderDeliverHolder dh) {
            if (event.getClick() == ClickType.DOUBLE_CLICK || event.getAction() == InventoryAction.COLLECT_TO_CURSOR) {
                event.setCancelled(true);
                return;
            }
            int raw = event.getRawSlot();
            if (raw >= 36 && raw < 54) {
                event.setCancelled(true);
                BuyOrder o = orders.get(dh.orderId);
                if (o == null) { playError(p); p.closeInventory(); return; }
                if (raw == 45) { playDown(p); p.closeInventory(); openBoardGui(p, new BoardState()); return; }
                if (raw == 47) { playUp(p); fillDeliverGuiFromInventory(p, dh, o); return; }
                if (raw == 49) { confirmDelivery(p, dh, o); }
            }
            return;
        }

        if (holder instanceof OrderSellConfirmHolder sh) {
            event.setCancelled(true);
            int slot = event.getRawSlot();
            if (slot == 11) { playDown(p); p.closeInventory(); return; }
            if (slot == 15 && !sh.consumed) {
                sh.consumed = true;
                executeSellPlan(p, sh);
                p.closeInventory();
            }
            return;
        }

        if (holder instanceof SellInterceptHolder ih) {
            event.setCancelled(true);
            int slot = event.getRawSlot();
            if (slot == 11) {
                playDown(p);
                p.closeInventory();
                return;
            }
            if (slot == 15 && !ih.consumed) {
                ih.consumed = true;
                List<SellPlanEntry> fresh = computeSellPlanFiltered(p, ih.targetMaterials, ih.fromSellGui);
                if (fresh.isEmpty()) {
                    playError(p);
                    p.sendMessage(color("&eThose buy orders were just filled! Your items are safe in your inventory."));
                } else {
                    executeSellPlanEntries(p, fresh, ih.fromSellGui);
                }
                p.closeInventory();
                return;
            }
            if (slot == 22 && !ih.consumed) {
                ih.consumed = true;
                sellBypassUntil.put(p.getUniqueId(), System.currentTimeMillis() + 15_000L);
                playClick(p);
                final String cmd = ih.sourceCommand;
                Bukkit.getScheduler().runTask(plugin, () -> {
                    p.closeInventory();
                    p.performCommand(cmd);
                });
            }
            return;
        }

        if (holder instanceof FleaDemandInterceptHolder fh) {
            event.setCancelled(true);
            int slot = event.getRawSlot();
            if (slot == 11) {
                playDown(p);
                p.closeInventory();
                return;
            }
            if (slot == 15 && !fh.consumed) {
                fh.consumed = true;
                List<ItemStack> extracted = extractItemsFromInventory(p, fh.targetMaterials, fh.fromSellAll);
                if (extracted.isEmpty()) {
                    playError(p);
                    p.sendMessage(color("&eThose items are no longer in your inventory."));
                    p.closeInventory();
                    return;
                }
                playUp(p);
                Bukkit.getScheduler().runTask(plugin, () -> plugin.openSellDropGuiPublic(p, extracted));
                return;
            }
            if (slot == 22 && !fh.consumed) {
                fh.consumed = true;
                sellBypassUntil.put(p.getUniqueId(), System.currentTimeMillis() + 15_000L);
                playClick(p);
                final String cmd = fh.sourceCommand;
                Bukkit.getScheduler().runTask(plugin, () -> {
                    p.closeInventory();
                    p.performCommand(cmd);
                });
                return;
            }
            if (slot == 26 && !fh.consumed) {
                fh.consumed = true;
                DemandTracker dt = plugin.getDemandTrackerPublic();
                if (dt != null) {
                    boolean muted = dt.toggleTipsMuted(p.getUniqueId());
                    p.sendMessage(color(muted
                        ? "&8[&6Flea Market&8] &eMuted /flea demand tips. Run &f/flea tips &eto turn them back on."
                        : "&8[&6Flea Market&8] &aEnabled /flea demand tips!"));
                }
                playClick(p);
                p.closeInventory();
            }
        }
    }

    private static boolean isOrdersGuiHolder(InventoryHolder h) {
        return h instanceof OrdersBoardHolder
            || h instanceof MyOrdersHolder
            || h instanceof OrderCatalogHolder
            || h instanceof OrderCreateHolder
            || h instanceof OrderDeliverHolder
            || h instanceof OrderSellConfirmHolder
            || h instanceof SellInterceptHolder
            || h instanceof FleaDemandInterceptHolder;
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onInventoryDrag(InventoryDragEvent event) {
        Inventory top = event.getView().getTopInventory();
        if (top == null) return;
        InventoryHolder holder = top.getHolder();
        if (!isOrdersGuiHolder(holder)) return;
        if (holder instanceof OrderDeliverHolder) {
            for (int raw : event.getRawSlots()) {
                if (raw >= 36 && raw < 54) {
                    event.setCancelled(true);
                    return;
                }
            }
            return;
        }
        int topSize = top.getSize();
        for (int raw : event.getRawSlots()) {
            if (raw >= 0 && raw < topSize) {
                event.setCancelled(true);
                return;
            }
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onSellGuiClose(InventoryCloseEvent event) {
        if (!enabled) return;
        if (!(event.getPlayer() instanceof Player p)) return;
        Inventory top = event.getView().getTopInventory();
        InventoryHolder h = top.getHolder();
        if (h != null && !h.getClass().getName().startsWith("me.gypopo.economyshopgui")) return;
        String stripped = ChatColor.stripColor(event.getView().getTitle());
        if (stripped == null || !stripped.toLowerCase(Locale.ROOT).contains("sellgui")) return;

        // Auto-unload charged crossbows inside /sellgui so both the crossbow and arrow/firework sell
        for (int s = 0; s < top.getSize(); s++) {
            ItemStack it = top.getItem(s);
            if (it == null || it.getType() != Material.CROSSBOW) continue;
            if (!(it.getItemMeta() instanceof CrossbowMeta cm) || !cm.hasChargedProjectiles()) continue;
            List<ItemStack> projs = new ArrayList<>(cm.getChargedProjectiles());
            cm.setChargedProjectiles(null);
            it.setItemMeta(cm);
            top.setItem(s, it);
            for (ItemStack proj : projs) {
                if (proj == null || proj.getType() == Material.AIR) continue;
                int emptySlot = -1;
                for (int es = 0; es < top.getSize(); es++) {
                    ItemStack existing = top.getItem(es);
                    if (existing == null || existing.getType() == Material.AIR) {
                        emptySlot = es;
                        break;
                    }
                }
                if (emptySlot >= 0) top.setItem(emptySlot, proj);
                else plugin.returnItemSafelyPublic(p, proj);
            }
        }

        if (sellBypassUntil.getOrDefault(p.getUniqueId(), 0L) > System.currentTimeMillis()) return;

        List<BuyOrder> candidates = new ArrayList<>();
        Map<Long, Integer> remByOrder = new HashMap<>();
        for (BuyOrder o : orders.values()) {
            if (!o.ownerUuid.equals(p.getUniqueId()) && o.getRemaining() > 0) {
                candidates.add(o);
                remByOrder.put(o.id, o.getRemaining());
            }
        }
        if (candidates.isEmpty()) return;
        candidates.sort(Comparator.comparingDouble((BuyOrder o) -> o.unitPrice).reversed());

        double taxMult = 1.0 - (sellerTaxPercent / 100.0);
        int totalQty = 0;
        double totalVendor = 0.0;
        double totalOrdersNet = 0.0;
        Map<String, Integer> breakdown = new LinkedHashMap<>();
        Set<Material> targetMats = new java.util.HashSet<>();
        List<ItemStack> heldBack = new ArrayList<>();

        for (int s = 0; s < top.getSize(); s++) {
            ItemStack it = top.getItem(s);
            if (it == null || it.getType() == Material.AIR) continue;
            double shopSell = plugin.getShopSellUnitPublic(p, it);
            if (shopSell <= 0.0) continue;

            int avail = it.getAmount();
            int takeTotal = 0;
            for (BuyOrder o : candidates) {
                if (avail <= 0) break;
                int rem = remByOrder.getOrDefault(o.id, 0);
                if (rem <= 0) continue;
                double netOrderUnit = round2(o.unitPrice * taxMult);
                if (netOrderUnit <= shopSell + 0.005) continue;
                if (!matchesOrderTemplate(o, it)) continue;

                int take = Math.min(avail, rem);
                avail -= take;
                remByOrder.put(o.id, rem - take);
                takeTotal += take;
                totalOrdersNet += take * netOrderUnit;
            }

            if (takeTotal > 0) {
                ItemStack piece = it.clone();
                piece.setAmount(takeTotal);
                heldBack.add(piece);
                if (takeTotal >= it.getAmount()) top.setItem(s, null);
                else {
                    it.setAmount(it.getAmount() - takeTotal);
                    top.setItem(s, it);
                }
                totalQty += takeTotal;
                totalVendor += takeTotal * shopSell;
                breakdown.merge(prettyItem(piece), takeTotal, Integer::sum);
                targetMats.add(piece.getType());
            }
        }

        if (totalQty > 0) {
            for (ItemStack hb : heldBack) plugin.returnItemSafelyPublic(p, hb);
            double extra = round2(totalOrdersNet - totalVendor);
            playArm(p);
            p.sendMessage(color("&8[&aOrders&8] &eHeld back &f" + totalQty + " item(s) &efrom /sellgui — Buy Orders pay &a+"
                + plugin.fmtMoneyPublic(extra) + " &emore ("
                + (sellerTaxPercent > 0.0 ? "after " + formatPlain(sellerTaxPercent) + "% tax" : "0% tax") + ")!"));
            final int fQty = totalQty;
            final double fVendor = round2(totalVendor);
            final double fOrders = round2(totalOrdersNet);
            Bukkit.getScheduler().runTask(plugin, () ->
                openSellInterceptGui(p, breakdown, targetMats, fQty, fVendor, fOrders, "sellgui"));
            return;
        }

        // No active Buy Orders beat /vendor — check rolling 7d hot /flea demand
        DemandTracker dt = plugin.getDemandTrackerPublic();
        if (dt == null || !dt.isEnabled() || dt.isTipsMuted(p.getUniqueId()) || !plugin.canListOnFleaPublic(p)) return;

        int fleaQty = 0;
        double fleaVendorTotal = 0.0;
        double fleaEstNetTotal = 0.0;
        int maxDemandEvents = 0;
        Map<String, Integer> fleaBreakdown = new LinkedHashMap<>();
        Set<Material> fleaMats = new java.util.HashSet<>();
        List<ItemStack> fleaHeldBack = new ArrayList<>();
        double fleaTax = plugin.getSaleTaxPercentPublic();

        for (int s = 0; s < top.getSize(); s++) {
            ItemStack it = top.getItem(s);
            if (it == null || it.getType() == Material.AIR) continue;
            double shopSell = plugin.getShopSellUnitPublic(p, it);
            if (shopSell <= 0.0) continue;
            double shopBuy = plugin.getShopBuyUnitPublic(p, it);
            boolean isFir = plugin.isFoundInRaidPublic(it);
            DemandTracker.Recommendation rec = dt.evaluateForFlea(p, it, shopSell, shopBuy, fleaTax, isFir);
            if (rec == null) continue;

            fleaHeldBack.add(it.clone());
            top.setItem(s, null);
            fleaQty += it.getAmount();
            fleaVendorTotal += it.getAmount() * shopSell;
            fleaEstNetTotal += it.getAmount() * rec.estNetUnitPrice;
            if (rec.summary.totalEvents > maxDemandEvents) maxDemandEvents = rec.summary.totalEvents;
            fleaBreakdown.merge(prettyItem(it), it.getAmount(), Integer::sum);
            fleaMats.add(it.getType());
        }

        if (fleaQty > 0) {
            for (ItemStack hb : fleaHeldBack) plugin.returnItemSafelyPublic(p, hb);
            double extra = round2(fleaEstNetTotal - fleaVendorTotal);
            playArm(p);
            p.sendMessage(color("&8[&6Flea Market&8] &eHeld back &f" + fleaQty + " item(s) &efrom /sellgui — high "
                + dt.getWindowDays() + "d demand! Est. &a+" + plugin.fmtMoneyPublic(extra)
                + " &emore on /flea &8(&f/flea tips &8to mute)"));
            final int fq = fleaQty;
            final double fv = round2(fleaVendorTotal);
            final double ff = round2(fleaEstNetTotal);
            final int fEvents = maxDemandEvents;
            final int fWin = dt.getWindowDays();
            Bukkit.getScheduler().runTask(plugin, () ->
                openFleaDemandInterceptGui(p, fleaBreakdown, fleaMats, fq, fv, ff, fEvents, fWin, "sellgui", true));
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onSellHandCommand(PlayerCommandPreprocessEvent event) {
        if (!enabled) return;
        String raw = event.getMessage().trim().toLowerCase(Locale.ROOT);
        boolean isSellHand = raw.equals("/sellhand") || raw.startsWith("/sellhand ")
            || raw.equals("/esgui:sellhand") || raw.startsWith("/esgui:sellhand ")
            || raw.equals("/sellhandall") || raw.startsWith("/sellhandall ")
            || raw.equals("/esgui:sellhandall") || raw.startsWith("/esgui:sellhandall ");
        boolean isSellAll = raw.equals("/sellall") || raw.startsWith("/sellall ")
            || raw.equals("/esgui:sellall") || raw.startsWith("/esgui:sellall ");
        if (!isSellHand && !isSellAll) return;

        Player p = event.getPlayer();
        if (sellBypassUntil.getOrDefault(p.getUniqueId(), 0L) > System.currentTimeMillis()) return;
        boolean isSellHandAll = raw.equals("/sellhandall") || raw.startsWith("/sellhandall ")
            || raw.equals("/esgui:sellhandall") || raw.startsWith("/esgui:sellhandall ");
        String sourceCmd = isSellAll ? "sellall" : (isSellHandAll ? "sellhandall" : "sellhand");

        if (isSellAll) {
            handleSellAllIntercept(event, p, sourceCmd);
            return;
        }

        ItemStack held = p.getInventory().getItemInMainHand();
        if (held == null || held.getType() == Material.AIR) return;
        double shopSell = plugin.getShopSellUnitPublic(p, held);
        if (shopSell <= 0.0) return;

        List<BuyOrder> candidates = new ArrayList<>();
        for (BuyOrder o : orders.values()) {
            if (!o.ownerUuid.equals(p.getUniqueId()) && o.getRemaining() > 0 && matchesOrderTemplate(o, held)) {
                candidates.add(o);
            }
        }
        if (!candidates.isEmpty()) {
            candidates.sort(Comparator.comparingDouble((BuyOrder o) -> o.unitPrice).reversed());
            double taxMult = 1.0 - (sellerTaxPercent / 100.0);
            int avail = held.getAmount();
            int takeQty = 0;
            double ordersNet = 0.0;
            for (BuyOrder o : candidates) {
                if (avail <= 0) break;
                double netUnit = round2(o.unitPrice * taxMult);
                if (netUnit <= shopSell + 0.005) continue;
                int take = Math.min(avail, o.getRemaining());
                avail -= take;
                takeQty += take;
                ordersNet += take * netUnit;
            }
            if (takeQty > 0) {
                event.setCancelled(true);
                double vendorTotal = round2(takeQty * shopSell);
                ordersNet = round2(ordersNet);
                double extra = round2(ordersNet - vendorTotal);
                playArm(p);
                p.sendMessage(color("&8[&aOrders&8] &eStopped /sellhand — Buy Orders pay &a+"
                    + plugin.fmtMoneyPublic(extra) + " &emore for &f" + takeQty + "× " + prettyItem(held) + "&e!"));
                Map<String, Integer> breakdown = new LinkedHashMap<>();
                breakdown.put(prettyItem(held), takeQty);
                Set<Material> mats = Collections.singleton(held.getType());
                openSellInterceptGui(p, breakdown, mats, takeQty, vendorTotal, ordersNet, "sellhand");
                return;
            }
        }

        // Check rolling 7d hot /flea demand for held item
        DemandTracker dt = plugin.getDemandTrackerPublic();
        if (dt == null || !dt.isEnabled() || dt.isTipsMuted(p.getUniqueId()) || !plugin.canListOnFleaPublic(p)) return;
        double shopBuy = plugin.getShopBuyUnitPublic(p, held);
        DemandTracker.Recommendation rec = dt.evaluateForFlea(
            p, held, shopSell, shopBuy, plugin.getSaleTaxPercentPublic(), plugin.isFoundInRaidPublic(held));
        if (rec == null) return;

        event.setCancelled(true);
        int qty = held.getAmount();
        double vendorTotal = round2(qty * shopSell);
        double fleaNet = round2(qty * rec.estNetUnitPrice);
        playArm(p);
        p.sendMessage(color("&8[&6Flea Market&8] &eStopped /sellhand — high " + dt.getWindowDays()
            + "d demand! Est. &a+" + plugin.fmtMoneyPublic(rec.extraProfitTotal)
            + " &emore on /flea for &f" + qty + "× " + prettyItem(held) + "&e!"));
        Map<String, Integer> breakdown = new LinkedHashMap<>();
        breakdown.put(prettyItem(held), qty);
        Set<Material> mats = Collections.singleton(held.getType());
        openFleaDemandInterceptGui(p, breakdown, mats, qty, vendorTotal, fleaNet,
            rec.summary.totalEvents, dt.getWindowDays(), "sellhand", false);
    }

    private void handleSellAllIntercept(PlayerCommandPreprocessEvent event, Player p, String sourceCmd) {
        // 1. Check active Buy Orders first
        List<BuyOrder> candidates = new ArrayList<>();
        Map<Long, Integer> remByOrder = new HashMap<>();
        for (BuyOrder o : orders.values()) {
            if (!o.ownerUuid.equals(p.getUniqueId()) && o.getRemaining() > 0) {
                candidates.add(o);
                remByOrder.put(o.id, o.getRemaining());
            }
        }
        candidates.sort(Comparator.comparingDouble((BuyOrder o) -> o.unitPrice).reversed());

        double taxMult = 1.0 - (sellerTaxPercent / 100.0);
        int orderQty = 0;
        double orderVendor = 0.0;
        double orderNet = 0.0;
        Map<String, Integer> orderBreakdown = new LinkedHashMap<>();
        Set<Material> orderMats = new java.util.HashSet<>();

        for (int s = 0; s < 36; s++) {
            ItemStack it = p.getInventory().getItem(s);
            if (it == null || it.getType() == Material.AIR) continue;
            double shopSell = plugin.getShopSellUnitPublic(p, it);
            if (shopSell <= 0.0) continue;

            int avail = it.getAmount();
            int takeTotal = 0;
            for (BuyOrder o : candidates) {
                if (avail <= 0) break;
                int rem = remByOrder.getOrDefault(o.id, 0);
                if (rem <= 0) continue;
                double netUnit = round2(o.unitPrice * taxMult);
                if (netUnit <= shopSell + 0.005) continue;
                if (!matchesOrderTemplate(o, it)) continue;
                int take = Math.min(avail, rem);
                avail -= take;
                remByOrder.put(o.id, rem - take);
                takeTotal += take;
                orderNet += take * netUnit;
            }
            if (takeTotal > 0) {
                orderQty += takeTotal;
                orderVendor += takeTotal * shopSell;
                orderBreakdown.merge(prettyItem(it), takeTotal, Integer::sum);
                orderMats.add(it.getType());
            }
        }

        if (orderQty > 0) {
            event.setCancelled(true);
            double extra = round2(orderNet - orderVendor);
            playArm(p);
            p.sendMessage(color("&8[&aOrders&8] &eStopped /sellall — Buy Orders pay &a+"
                + plugin.fmtMoneyPublic(extra) + " &emore for &f" + orderQty + " item(s)&e!"));
            openSellInterceptGui(p, orderBreakdown, orderMats, orderQty, round2(orderVendor), round2(orderNet), sourceCmd);
            return;
        }

        // 2. Check rolling 7d hot /flea demand
        DemandTracker dt = plugin.getDemandTrackerPublic();
        if (dt == null || !dt.isEnabled() || dt.isTipsMuted(p.getUniqueId()) || !plugin.canListOnFleaPublic(p)) return;

        int fleaQty = 0;
        double fleaVendor = 0.0;
        double fleaNet = 0.0;
        int maxEvents = 0;
        Map<String, Integer> fleaBreakdown = new LinkedHashMap<>();
        Set<Material> fleaMats = new java.util.HashSet<>();
        double fleaTax = plugin.getSaleTaxPercentPublic();

        for (int s = 0; s < 36; s++) {
            ItemStack it = p.getInventory().getItem(s);
            if (it == null || it.getType() == Material.AIR) continue;
            double shopSell = plugin.getShopSellUnitPublic(p, it);
            if (shopSell <= 0.0) continue;
            double shopBuy = plugin.getShopBuyUnitPublic(p, it);
            DemandTracker.Recommendation rec = dt.evaluateForFlea(
                p, it, shopSell, shopBuy, fleaTax, plugin.isFoundInRaidPublic(it));
            if (rec == null) continue;
            fleaQty += it.getAmount();
            fleaVendor += it.getAmount() * shopSell;
            fleaNet += it.getAmount() * rec.estNetUnitPrice;
            if (rec.summary.totalEvents > maxEvents) maxEvents = rec.summary.totalEvents;
            fleaBreakdown.merge(prettyItem(it), it.getAmount(), Integer::sum);
            fleaMats.add(it.getType());
        }

        if (fleaQty > 0) {
            event.setCancelled(true);
            double extra = round2(fleaNet - fleaVendor);
            playArm(p);
            p.sendMessage(color("&8[&6Flea Market&8] &eStopped /sellall — high " + dt.getWindowDays()
                + "d demand! Est. &a+" + plugin.fmtMoneyPublic(extra) + " &emore on /flea!"));
            openFleaDemandInterceptGui(p, fleaBreakdown, fleaMats, fleaQty, round2(fleaVendor), round2(fleaNet),
                maxEvents, dt.getWindowDays(), sourceCmd, true);
        }
    }

    private void openSellInterceptGui(Player p, Map<String, Integer> breakdown, Set<Material> targetMats,
                                      int totalQty, double vendorTotal, double ordersNet, String sourceCmd) {
        boolean scanWholeInv = "sellgui".equals(sourceCmd) || "sellall".equals(sourceCmd)
            || "vendor".equals(sourceCmd) || "sellhandall".equals(sourceCmd);
        double extra = round2(ordersNet - vendorTotal);
        SellInterceptHolder h = new SellInterceptHolder(targetMats, scanWholeInv, sourceCmd);
        Inventory inv = Bukkit.createInventory(h, 27, color("&8Better Price on /orders!"));
        h.inv = inv;

        ItemStack pane = uiBtn(Material.GRAY_STAINED_GLASS_PANE, " ", Collections.emptyList());
        for (int i = 0; i < 27; i++) inv.setItem(i, pane);

        List<String> lore = new ArrayList<>();
        lore.add("&7Held back &f" + totalQty + " item(s) &7worth more on /orders:");
        int shown = 0;
        for (Map.Entry<String, Integer> e : breakdown.entrySet()) {
            if (shown >= 4) { lore.add("&8  ...and more"); break; }
            lore.add("&8  • &f" + e.getValue() + "× " + e.getKey());
            shown++;
        }
        lore.add("&8&m------------------------");
        lore.add("&7/vendor Payout: &c" + plugin.fmtMoneyPublic(vendorTotal));
        lore.add("&7/orders Net (" + (sellerTaxPercent > 0.0 ? formatPlain(sellerTaxPercent) + "% tax" : "0% tax") + "): &a" + plugin.fmtMoneyPublic(ordersNet));
        lore.add("&7Extra Profit: &a&l+" + plugin.fmtMoneyPublic(extra));

        inv.setItem(11, uiBtn(Material.RED_CONCRETE, "&cKeep Items",
            Collections.singletonList("&7Items are safely back in your inventory")));
        inv.setItem(13, uiBtn(Material.EMERALD, "&a&l★ +" + plugin.fmtMoneyPublic(extra) + " Extra on /orders!", lore));
        inv.setItem(15, uiBtn(Material.LIME_CONCRETE, "&a&l★ Sell to Buy Orders Now!",
            Arrays.asList(
                "&7Fills the highest-paying Buy Orders",
                "&7Payout: &a" + plugin.fmtMoneyPublic(ordersNet) + " &8("
                    + (sellerTaxPercent > 0.0 ? "after " + formatPlain(sellerTaxPercent) + "% tax" : "0% tax") + ")"
            )));
        inv.setItem(22, uiBtn(Material.ORANGE_CONCRETE, "&6Sell to /vendor Anyway",
            Collections.singletonList("&7Grants a 15s bypass and reopens /" + sourceCmd)));

        p.openInventory(inv);
    }

    private void openFleaDemandInterceptGui(Player p, Map<String, Integer> breakdown, Set<Material> targetMats,
                                            int totalQty, double vendorTotal, double fleaNet,
                                            int demandEvents, int windowDays, String sourceCmd, boolean fromSellAll) {
        double extra = round2(fleaNet - vendorTotal);
        FleaDemandInterceptHolder h = new FleaDemandInterceptHolder(targetMats, sourceCmd, fromSellAll);
        Inventory inv = Bukkit.createInventory(h, 27, color("&8Hot Demand on /flea!"));
        h.inv = inv;

        ItemStack pane = uiBtn(Material.GRAY_STAINED_GLASS_PANE, " ", Collections.emptyList());
        for (int i = 0; i < 27; i++) inv.setItem(i, pane);

        List<String> lore = new ArrayList<>();
        lore.add("&7Held back &f" + totalQty + " item(s) &7with strong " + windowDays + "d demand:");
        int shown = 0;
        for (Map.Entry<String, Integer> e : breakdown.entrySet()) {
            if (shown >= 4) { lore.add("&8  ...and more"); break; }
            lore.add("&8  • &f" + e.getValue() + "× " + e.getKey());
            shown++;
        }
        lore.add("&8&m------------------------");
        lore.add("&7Recent Activity: &6\uD83D\uDD25 " + demandEvents + "+ trade(s) in " + windowDays + "d");
        lore.add("&7/vendor Payout: &c" + plugin.fmtMoneyPublic(vendorTotal));
        lore.add("&7Est. /flea Net: &a" + plugin.fmtMoneyPublic(fleaNet));
        lore.add("&7Est. Extra Profit: &a&l+" + plugin.fmtMoneyPublic(extra));

        inv.setItem(11, uiBtn(Material.RED_CONCRETE, "&cKeep Items",
            Collections.singletonList("&7Items are safely back in your inventory")));
        inv.setItem(13, uiBtn(Material.BLAZE_POWDER, "&6&l\uD83D\uDD25 Hot Demand on /flea!", lore));
        inv.setItem(15, uiBtn(Material.LIME_CONCRETE, "&a&l★ List on /flea Now!",
            Arrays.asList(
                "&7Moves these items into /flea sell",
                "&7with auto-pricing ready to confirm!"
            )));
        inv.setItem(22, uiBtn(Material.ORANGE_CONCRETE, "&6Sell to /vendor Anyway",
            Collections.singletonList("&7Grants a 15s bypass and runs /" + sourceCmd)));
        inv.setItem(26, uiBtn(Material.GRAY_DYE, "&7Mute /flea Tips",
            Arrays.asList(
                "&7Hides hot-demand popups when selling.",
                "&7Re-enable anytime with &f/flea tips"
            )));

        p.openInventory(inv);
    }

    private List<ItemStack> extractItemsFromInventory(Player p, Set<Material> targetMats, boolean allSlots) {
        List<ItemStack> out = new ArrayList<>();
        if (!allSlots) {
            ItemStack held = p.getInventory().getItemInMainHand();
            if (held != null && held.getType() != Material.AIR && targetMats.contains(held.getType())) {
                out.add(held.clone());
                p.getInventory().setItemInMainHand(null);
            }
            return out;
        }
        for (int s = 0; s < 36; s++) {
            ItemStack it = p.getInventory().getItem(s);
            if (it == null || it.getType() == Material.AIR || !targetMats.contains(it.getType())) continue;
            DemandTracker dt = plugin.getDemandTrackerPublic();
            if (dt != null && !dt.isPlainDemandItem(it)) continue;
            out.add(it.clone());
            p.getInventory().setItem(s, null);
        }
        return out;
    }

    private List<SellPlanEntry> computeSellPlanFiltered(Player p, Set<Material> targetMats, boolean sellAll) {
        List<SellPlanEntry> full = computeSellPlan(p, sellAll);
        List<SellPlanEntry> out = new ArrayList<>();
        for (SellPlanEntry e : full) {
            if (targetMats.contains(e.order.template.getType())) out.add(e);
        }
        return out;
    }

    @EventHandler
    public void onInventoryClose(InventoryCloseEvent event) {
        if (!(event.getPlayer() instanceof Player p)) return;
        if (event.getInventory().getHolder() instanceof OrderDeliverHolder dh && !dh.consumed) {
            dh.consumed = true;
            for (int i = 0; i < event.getInventory().getSize(); i++) {
                ItemStack it = event.getInventory().getItem(i);
                if (it != null && it.getType() != Material.AIR && !isOrderUi(it)) {
                    event.getInventory().setItem(i, null);
                    plugin.returnItemSafelyPublic(p, it);
                    event.getInventory().setItem(i, null);
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onChat(AsyncPlayerChatEvent event) {
        Player p = event.getPlayer();
        PendingChatInput pending = pendingChat.remove(p.getUniqueId());
        if (pending == null) return;
        event.setCancelled(true);
        String msg = event.getMessage().trim();
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (!p.isOnline()) return;
            if (msg.equalsIgnoreCase("cancel")) {
                p.sendMessage(color("&7Cancelled."));
                if (pending.type == ChatType.BOARD_SEARCH) openBoardGui(p, pending.boardState);
                else if (pending.type == ChatType.CATALOG_SEARCH) openCatalogGui(p, 0, "");
                else if (pending.createHolder != null) reopenCreate(p, pending.createHolder);
                return;
            }
            switch (pending.type) {
                case BOARD_SEARCH -> {
                    pending.boardState.search = msg;
                    pending.boardState.page = 0;
                    openBoardGui(p, pending.boardState);
                }
                case CATALOG_SEARCH -> openCatalogGui(p, 0, msg);
                case CUSTOM_PRICE -> {
                    double parsed = parsePrice(msg);
                    if (parsed <= 0) p.sendMessage(color("&cInvalid price."));
                    else pending.createHolder.unitPrice = clampPrice(parsed);
                    reopenCreate(p, pending.createHolder);
                }
                case CUSTOM_AMOUNT -> {
                    try {
                        int amt = Integer.parseInt(msg.replace(",", ""));
                        if (amt < 1 || amt > maxAmount) p.sendMessage(color("&cAmount must be 1 to " + maxAmount + "."));
                        else pending.createHolder.amount = amt;
                    } catch (NumberFormatException e) {
                        p.sendMessage(color("&cInvalid whole number."));
                    }
                    reopenCreate(p, pending.createHolder);
                }
            }
        });
    }

    private void reopenCreate(Player p, OrderCreateHolder ch) {
        openCreateOrderGui(p, ch.template, ch.exactMatch, ch.amount, ch.unitPrice, ch.durationDays, ch.editOrderId, ch.confirmArmed);
    }

    private void playUp(Player p) {
        p.playSound(p.getLocation(), Sound.UI_BUTTON_CLICK, 0.7f, 1.4f);
    }

    private void playDown(Player p) {
        p.playSound(p.getLocation(), Sound.UI_BUTTON_CLICK, 0.7f, 0.75f);
    }

    private void playClick(Player p) {
        p.playSound(p.getLocation(), Sound.UI_BUTTON_CLICK, 0.7f, 1.1f);
    }

    private void playArm(Player p) {
        p.playSound(p.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 0.6f, 1.2f);
    }

    private void playError(Player p) {
        p.playSound(p.getLocation(), Sound.ENTITY_VILLAGER_NO, 0.7f, 1.0f);
    }

    // -------------------- Order Lifecycle Actions --------------------

    private void createOrder(Player p, OrderCreateHolder ch) {
        if (countOpenOrders(p.getUniqueId()) >= maxOpenOrders) {
            p.sendMessage(color("&cYou already have " + maxOpenOrders + " open orders."));
            return;
        }
        double escrow = round2(ch.amount * ch.unitPrice);
        double listingFee = listingFeePercent > 0.0 ? round2(escrow * (listingFeePercent / 100.0)) : 0.0;
        double totalCharge = round2(escrow + listingFee);
        Economy econ = plugin.getEconomyPublic();
        if (econ.getBalance(p) < totalCharge) {
            p.sendMessage(color("&cInsufficient funds. Need &6" + plugin.fmtMoneyPublic(totalCharge)
                + (listingFee > 0.0 ? " &7(" + plugin.fmtMoneyPublic(escrow) + " escrow + " + plugin.fmtMoneyPublic(listingFee) + " fee)" : "")
                + "&c, you have &f" + plugin.fmtMoneyPublic(econ.getBalance(p)) + "&c."));
            return;
        }
        EconomyResponse resp = econ.withdrawPlayer(p, totalCharge);
        if (!resp.transactionSuccess()) {
            p.sendMessage(color("&cPayment failed: " + resp.errorMessage));
            return;
        }
        BuyOrder o = new BuyOrder();
        o.id = nextOrderId++;
        o.legacyId = "";
        o.ownerUuid = p.getUniqueId();
        o.ownerName = p.getName();
        o.template = ch.template.clone();
        o.template.setAmount(1);
        o.materialName = o.template.getType().name();
        o.exactMatch = ch.exactMatch;
        o.amount = ch.amount;
        o.delivered = 0;
        o.collected = 0;
        o.unitPrice = round2(ch.unitPrice);
        o.escrow = escrow;
        o.createdAt = System.currentTimeMillis();
        o.expiresAt = o.createdAt + (ch.durationDays * 86_400_000L);
        orders.put(o.id, o);
        saveOrders();
        if (listingFee > 0.0) {
            plugin.recordActivityReport(p.getUniqueId(), p.getName(), "order", "listing_fee",
                "Buy Orders", prettyItem(o.template), o.amount, -listingFee, escrow, listingFee,
                "Order #" + o.id + " upfront listing fee");
        }

        p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.7f, 1.2f);
        p.sendMessage(color("&8[&aOrders&8] &aOrder #" + o.id + " created: &f" + o.amount + "× " + prettyItem(o.template)
            + " &a@ &6" + plugin.fmtMoneyPublic(o.unitPrice) + "&a/ea (&6" + plugin.fmtMoneyPublic(escrow) + " escrow"
            + (listingFee > 0.0 ? " &7+ &c" + plugin.fmtMoneyPublic(listingFee) + " fee" : "") + "&a)."));
        if (broadcastNewOrders) {
            long now = System.currentTimeMillis();
            long last = lastBroadcastMs.getOrDefault(p.getUniqueId(), 0L);
            if (now - last >= broadcastCooldownSeconds * 1000L) {
                lastBroadcastMs.put(p.getUniqueId(), now);
                Bukkit.broadcastMessage(color("&8[&aOrders&8] &f" + p.getName() + " &7is buying &e" + o.amount + "× "
                    + prettyItem(o.template) + " &7for &a" + plugin.fmtMoneyPublic(o.unitPrice) + "&7/ea! &8(/orders)"));
            }
        }
        openMyOrdersGui(p, 0);
    }

    private void applyPriceUpdate(Player p, OrderCreateHolder ch) {
        BuyOrder o = orders.get(ch.editOrderId);
        if (o == null || !o.ownerUuid.equals(p.getUniqueId())) {
            p.sendMessage(color("&cThat order is no longer active."));
            openMyOrdersGui(p, 0);
            return;
        }
        int rem = o.getRemaining();
        double newEscrow = round2(rem * ch.unitPrice);
        double diff = round2(newEscrow - o.escrow);
        Economy econ = plugin.getEconomyPublic();
        if (diff > 0.005) {
            double extraFee = listingFeePercent > 0.0 ? round2(diff * (listingFeePercent / 100.0)) : 0.0;
            double totalCharge = round2(diff + extraFee);
            if (econ.getBalance(p) < totalCharge) {
                p.sendMessage(color("&cNeed &6" + plugin.fmtMoneyPublic(totalCharge)
                    + (extraFee > 0.0 ? " &7(" + plugin.fmtMoneyPublic(diff) + " escrow + " + plugin.fmtMoneyPublic(extraFee) + " fee)" : "")
                    + "&c more to raise this order."));
                return;
            }
            EconomyResponse resp = econ.withdrawPlayer(p, totalCharge);
            if (!resp.transactionSuccess()) {
                p.sendMessage(color("&cPayment failed: " + resp.errorMessage));
                return;
            }
            if (extraFee > 0.0) {
                plugin.recordActivityReport(p.getUniqueId(), p.getName(), "order", "listing_fee",
                    "Buy Orders", prettyItem(o.template), o.amount, -extraFee, diff, extraFee,
                    "Order #" + o.id + " raise fee");
            }
        } else if (diff < -0.005) {
            econ.depositPlayer(p, -diff);
        }
        o.unitPrice = round2(ch.unitPrice);
        o.escrow = newEscrow;
        saveOrders();
        p.sendMessage(color("&8[&aOrders&8] &aUpdated Order #" + o.id + " to &6"
            + plugin.fmtMoneyPublic(o.unitPrice) + "&a/ea (escrow: " + plugin.fmtMoneyPublic(o.escrow) + ")."));
        openMyOrdersGui(p, 0);
    }

    private void cancelOrder(Player p, BuyOrder o) {
        orders.remove(o.id);
        double refund = round2(o.escrow);
        if (refund > 0.005) {
            plugin.getEconomyPublic().depositPlayer(p, refund);
        }
        if (!o.pendingItems.isEmpty()) {
            orphanPickup.computeIfAbsent(o.ownerUuid, k -> new ArrayList<>()).addAll(o.pendingItems);
        }
        saveOrders();
        p.sendMessage(color("&8[&aOrders&8] &eCancelled Order #" + o.id + ". Refunded &a"
            + plugin.fmtMoneyPublic(refund) + "&e escrow"
            + (listingFeePercent > 0.0 ? " &7(listing fee is non-refundable)" : "") + "&e."));
        if (!o.pendingItems.isEmpty()) {
            collectAllWaiting(p);
        }
    }

    private void collectOrderItems(Player p, BuyOrder o) {
        List<ItemStack> remaining = new ArrayList<>();
        int taken = 0;
        for (ItemStack it : o.pendingItems) {
            HashMap<Integer, ItemStack> left = p.getInventory().addItem(it.clone());
            if (left.isEmpty()) {
                taken += it.getAmount();
            } else {
                int notFit = 0;
                for (ItemStack l : left.values()) {
                    remaining.add(l);
                    notFit += l.getAmount();
                }
                taken += (it.getAmount() - notFit);
            }
        }
        o.pendingItems.clear();
        o.pendingItems.addAll(remaining);
        o.collected += taken;
        if (taken > 0) {
            p.sendMessage(color("&8[&aOrders&8] &aCollected &f" + taken + "× " + prettyItem(o.template) + "&a."));
            p.playSound(p.getLocation(), Sound.ENTITY_ITEM_PICKUP, 0.8f, 1.1f);
        }
        if (!remaining.isEmpty()) {
            p.sendMessage(color("&eInventory full! Some items remain waiting in /order."));
        }
        if (o.getRemaining() <= 0 && o.pendingItems.isEmpty()) {
            orders.remove(o.id);
        }
    }

    private void collectAllWaiting(Player p) {
        int total = 0;
        List<Long> orderIds = new ArrayList<>(orders.keySet());
        for (Long id : orderIds) {
            BuyOrder o = orders.get(id);
            if (o != null && o.ownerUuid.equals(p.getUniqueId()) && !o.pendingItems.isEmpty()) {
                int before = o.getPendingCount();
                collectOrderItems(p, o);
                total += (before - o.getPendingCount());
            }
        }
        List<ItemStack> orphans = orphanPickup.get(p.getUniqueId());
        if (orphans != null && !orphans.isEmpty()) {
            List<ItemStack> leftAll = new ArrayList<>();
            for (ItemStack it : orphans) {
                HashMap<Integer, ItemStack> left = p.getInventory().addItem(it.clone());
                if (left.isEmpty()) {
                    total += it.getAmount();
                } else {
                    for (ItemStack l : left.values()) leftAll.add(l);
                    int nf = left.values().stream().mapToInt(ItemStack::getAmount).sum();
                    total += (it.getAmount() - nf);
                }
            }
            if (leftAll.isEmpty()) orphanPickup.remove(p.getUniqueId());
            else orphanPickup.put(p.getUniqueId(), leftAll);
        }
        saveOrders();
        if (total == 0) {
            p.sendMessage(color("&8[&aOrders&8] &7No items waiting to collect."));
        }
    }

    private void fillDeliverGuiFromInventory(Player p, OrderDeliverHolder dh, BuyOrder o) {
        int spaceNeeded = o.getRemaining();
        for (int i = 0; i < DELIVER_SLOTS; i++) {
            ItemStack cur = dh.inv.getItem(i);
            if (cur != null && cur.getType() != Material.AIR) spaceNeeded -= cur.getAmount();
        }
        if (spaceNeeded <= 0) return;

        for (int s = 0; s < 36 && spaceNeeded > 0; s++) {
            ItemStack it = p.getInventory().getItem(s);
            if (it == null || it.getType() == Material.AIR) continue;
            if (matchesOrderTemplate(o, it)) {
                int move = Math.min(it.getAmount(), spaceNeeded);
                ItemStack piece = it.clone();
                piece.setAmount(move);
                HashMap<Integer, ItemStack> left = dh.inv.addItem(piece);
                int notAdded = left.values().stream().mapToInt(ItemStack::getAmount).sum();
                int moved = move - notAdded;
                if (moved > 0) {
                    if (moved >= it.getAmount()) p.getInventory().setItem(s, null);
                    else { it.setAmount(it.getAmount() - moved); p.getInventory().setItem(s, it); }
                    spaceNeeded -= moved;
                }
            } else if (unpackShulkerBoxes && it.getType().name().endsWith("SHULKER_BOX")
                && it.getItemMeta() instanceof BlockStateMeta bsm
                && bsm.getBlockState() instanceof ShulkerBox box) {
                Inventory bi = box.getInventory();
                boolean changed = false;
                for (int bs = 0; bs < bi.getSize() && spaceNeeded > 0; bs++) {
                    ItemStack bit = bi.getItem(bs);
                    if (bit == null || bit.getType() == Material.AIR || !matchesOrderTemplate(o, bit)) continue;
                    int move = Math.min(bit.getAmount(), spaceNeeded);
                    ItemStack piece = bit.clone();
                    piece.setAmount(move);
                    HashMap<Integer, ItemStack> left = dh.inv.addItem(piece);
                    int notAdded = left.values().stream().mapToInt(ItemStack::getAmount).sum();
                    int moved = move - notAdded;
                    if (moved > 0) {
                        if (moved >= bit.getAmount()) bi.setItem(bs, null);
                        else { bit.setAmount(bit.getAmount() - moved); bi.setItem(bs, bit); }
                        spaceNeeded -= moved;
                        changed = true;
                    }
                }
                if (changed) {
                    bsm.setBlockState(box);
                    it.setItemMeta(bsm);
                    p.getInventory().setItem(s, it);
                }
            }
        }
    }

    private void confirmDelivery(Player p, OrderDeliverHolder dh, BuyOrder o) {
        int remaining = o.getRemaining();
        int deliveredQty = 0;
        List<ItemStack> accepted = new ArrayList<>();
        List<ItemStack> rejected = new ArrayList<>();

        for (int i = 0; i < DELIVER_SLOTS; i++) {
            ItemStack it = dh.inv.getItem(i);
            if (it == null || it.getType() == Material.AIR) continue;
            dh.inv.setItem(i, null);
            if (remaining > 0 && matchesOrderTemplate(o, it)) {
                int take = Math.min(it.getAmount(), remaining);
                ItemStack acc = it.clone();
                acc.setAmount(take);
                accepted.add(acc);
                deliveredQty += take;
                remaining -= take;
                if (take < it.getAmount()) {
                    ItemStack extra = it.clone();
                    extra.setAmount(it.getAmount() - take);
                    rejected.add(extra);
                }
            } else {
                rejected.add(it);
            }
        }
        dh.consumed = true;
        for (ItemStack r : rejected) plugin.returnItemSafelyPublic(p, r);

        if (deliveredQty <= 0) {
            p.sendMessage(color("&cNo matching items placed to deliver."));
            openBoardGui(p, new BoardState());
            return;
        }
        double payout = settleDelivery(p, o, deliveredQty, accepted);
        p.sendMessage(color("&8[&aOrders&8] &aDelivered &f" + deliveredQty + "× " + prettyItem(o.template)
            + " &afor &6" + plugin.fmtMoneyPublic(payout) + "&a!"));
        p.playSound(p.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 0.5f, 1.6f);
        openBoardGui(p, new BoardState());
    }

    private void executeSellPlan(Player p, OrderSellConfirmHolder sh) {
        executeSellPlanEntries(p, sh.plan, sh.sellAll);
    }

    private void executeSellPlanEntries(Player p, List<SellPlanEntry> plan, boolean sellAll) {
        int totalQty = 0;
        double totalNet = 0.0;
        for (SellPlanEntry entry : plan) {
            BuyOrder o = orders.get(entry.order.id);
            if (o == null || o.getRemaining() <= 0) continue;
            int need = Math.min(entry.qty, o.getRemaining());
            int moved = 0;
            List<ItemStack> taken = new ArrayList<>();
            for (int s = 0; s < 36 && moved < need; s++) {
                if (!sellAll && s != p.getInventory().getHeldItemSlot()) continue;
                ItemStack it = p.getInventory().getItem(s);
                if (!matchesOrderTemplate(o, it)) continue;
                int take = Math.min(it.getAmount(), need - moved);
                ItemStack piece = it.clone();
                piece.setAmount(take);
                taken.add(piece);
                if (take >= it.getAmount()) p.getInventory().setItem(s, null);
                else { it.setAmount(it.getAmount() - take); p.getInventory().setItem(s, it); }
                moved += take;
            }
            if (moved > 0) {
                totalQty += moved;
                totalNet += settleDelivery(p, o, moved, taken);
            }
        }
        if (totalQty > 0) {
            p.playSound(p.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 0.5f, 1.6f);
            p.sendMessage(color("&8[&aOrders&8] &aSold &f" + totalQty + " item(s) &ato open buy orders for &6"
                + plugin.fmtMoneyPublic(totalNet) + "&a!"));
        } else {
            p.sendMessage(color("&eNothing was sold (orders may have been filled first)."));
        }
    }

    /**
     * Read-only preview of matching open Buy Orders for an incoming item stack.
     *
     * @return double[]{matchedQty, totalPaidNet, bestUnitPrice}
     */
    public double[] previewExternalItem(Player seller, ItemStack incoming) {
        if (!enabled || seller == null || incoming == null || incoming.getType() == Material.AIR || incoming.getAmount() <= 0) {
            return new double[]{0.0, 0.0, 0.0};
        }
        double shopSell = plugin.getShopSellUnitPublic(seller, incoming);
        double taxMult = 1.0 - (sellerTaxPercent / 100.0);
        List<BuyOrder> candidates = new ArrayList<>();
        for (BuyOrder o : orders.values()) {
            if (!o.ownerUuid.equals(seller.getUniqueId()) && o.getRemaining() > 0 && matchesOrderTemplate(o, incoming)) {
                if (shopSell > 0.0 && round2(o.unitPrice * taxMult) <= shopSell + 0.005) continue;
                candidates.add(o);
            }
        }
        if (candidates.isEmpty()) {
            return new double[]{0.0, 0.0, 0.0};
        }
        candidates.sort(Comparator.comparingDouble((BuyOrder o) -> o.unitPrice).reversed());

        int remaining = incoming.getAmount();
        int matched = 0;
        double totalNet = 0.0;
        double bestUnit = candidates.get(0).unitPrice;
        for (BuyOrder o : candidates) {
            if (remaining <= 0) break;
            int take = Math.min(remaining, o.getRemaining());
            if (take <= 0) continue;
            totalNet += take * o.unitPrice * taxMult;
            matched += take;
            remaining -= take;
        }
        return new double[]{matched, round2(totalNet), bestUnit};
    }

    /**
     * External hook (used by GrandLandQuarry) to immediately deliver a picked-up ItemStack
     * into the highest-paying matching open Buy Order(s) not owned by the seller.
     *
     * @return double[]{deliveredQty, totalPaidNet}
     */
    public double[] deliverExternalItem(Player seller, ItemStack incoming) {
        if (!enabled || seller == null || incoming == null || incoming.getType() == Material.AIR || incoming.getAmount() <= 0) {
            return new double[]{0.0, 0.0};
        }
        double shopSell = plugin.getShopSellUnitPublic(seller, incoming);
        double taxMult = 1.0 - (sellerTaxPercent / 100.0);
        List<BuyOrder> candidates = new ArrayList<>();
        for (BuyOrder o : orders.values()) {
            if (!o.ownerUuid.equals(seller.getUniqueId()) && o.getRemaining() > 0 && matchesOrderTemplate(o, incoming)) {
                if (shopSell > 0.0 && round2(o.unitPrice * taxMult) <= shopSell + 0.005) continue;
                candidates.add(o);
            }
        }
        if (candidates.isEmpty()) {
            return new double[]{0.0, 0.0};
        }
        candidates.sort(Comparator.comparingDouble((BuyOrder o) -> o.unitPrice).reversed());

        int remaining = incoming.getAmount();
        int delivered = 0;
        double paid = 0.0;
        for (BuyOrder o : candidates) {
            if (remaining <= 0) break;
            int take = Math.min(remaining, o.getRemaining());
            if (take <= 0) continue;
            ItemStack chunk = incoming.clone();
            chunk.setAmount(take);
            List<ItemStack> accepted = Collections.singletonList(chunk);
            paid = round2(paid + settleDelivery(seller, o, take, accepted, true));
            delivered += take;
            remaining -= take;
        }
        if (delivered > 0) {
            saveOrders();
        }
        return new double[]{delivered, paid};
    }

    private double settleDelivery(Player seller, BuyOrder o, int qty, List<ItemStack> accepted) {
        return settleDelivery(seller, o, qty, accepted, false);
    }

    private double settleDelivery(Player seller, BuyOrder o, int qty, List<ItemStack> accepted, boolean batchNotify) {
        double gross = round2(Math.min(o.escrow, qty * o.unitPrice));
        double tax = round2(gross * (sellerTaxPercent / 100.0));
        double net = round2(gross - tax);

        o.delivered += qty;
        o.escrow = round2(Math.max(0.0, o.escrow - gross));
        o.pendingItems.addAll(accepted);
        plugin.getEconomyPublic().depositPlayer(seller, net);
        if (plugin.getDemandTrackerPublic() != null) {
            plugin.getDemandTrackerPublic().recordOrderDelivery(o.template, qty, gross);
        }

        if (batchNotify) {
            long now = System.currentTimeMillis();
            String key = o.ownerUuid + ":" + o.id;
            PendingDeliveryDigest d = pendingDeliveryDigests.get(key);
            if (d == null) {
                d = new PendingDeliveryDigest(o.ownerUuid, o.ownerName, o.id, prettyItem(o.template), o.amount, now);
                pendingDeliveryDigests.put(key, d);
            }
            d.qty += qty;
            d.gross = round2(d.gross + gross);
            d.latestDelivered = o.delivered;
            d.orderAmount = o.amount;
            d.sellers.add(seller.getName());
            d.lastMs = now;
            if (o.getRemaining() <= 0) {
                d.completed = true;
                pendingDeliveryDigests.remove(key);
                flushSingleDigest(d);
            }
            return net;
        }

        boolean reported = plugin.recordActivityReport(
            o.ownerUuid, o.ownerName, "order", "delivery", seller.getName(),
            prettyItem(o.template), qty, -gross, gross, 0.0,
            "Order #" + o.id + " (" + o.delivered + "/" + o.amount + " delivered)"
        );
        if (o.getRemaining() <= 0) {
            plugin.recordActivityReport(
                o.ownerUuid, o.ownerName, "order", "completed", seller.getName(),
                prettyItem(o.template), o.amount, 0.0, 0.0, 0.0,
                "Order #" + o.id + " 100% filled — collect in /order"
            );
        }
        Player onlineOwner = Bukkit.getPlayer(o.ownerUuid);
        if (onlineOwner != null && onlineOwner.isOnline()) {
            onlineOwner.sendMessage(color("&8[&aOrders&8] &f" + seller.getName() + " &adelivered &f" + qty + "× "
                + prettyItem(o.template) + " &ato Order #" + o.id + "! Collect in &e/order&a."));
            if (o.getRemaining() <= 0) {
                onlineOwner.sendMessage(color("&8[&aOrders&8] &6&lOrder #" + o.id + " FILLED! &aCollect all items in &e/order&a."));
            }
        } else if (!reported) {
            addNotice(o.ownerUuid, "&f" + seller.getName() + " &adelivered &f" + qty + "× " + prettyItem(o.template)
                + " &ato Order #" + o.id + "! Collect in &e/order&a.");
            if (o.getRemaining() <= 0) {
                addNotice(o.ownerUuid, "&6&lOrder #" + o.id + " FILLED! &aCollect all items in &e/order&a.");
            }
        }
        saveOrders();
        return net;
    }

    private void flushDeliveryDigests(boolean force) {
        if (pendingDeliveryDigests.isEmpty()) return;
        long now = System.currentTimeMillis();
        List<PendingDeliveryDigest> ready = new ArrayList<>();
        Iterator<Map.Entry<String, PendingDeliveryDigest>> it = pendingDeliveryDigests.entrySet().iterator();
        while (it.hasNext()) {
            PendingDeliveryDigest d = it.next().getValue();
            if (force || (now - d.lastMs >= EXTERNAL_NOTIFY_IDLE_MS) || (now - d.firstMs >= EXTERNAL_NOTIFY_MAX_MS)) {
                it.remove();
                ready.add(d);
            }
        }
        for (PendingDeliveryDigest d : ready) {
            flushSingleDigest(d);
        }
    }

    private void flushSingleDigest(PendingDeliveryDigest d) {
        String sellerLabel = String.join(", ", d.sellers);
        boolean reported = plugin.recordActivityReport(
            d.ownerUuid, d.ownerName, "order", "delivery", sellerLabel,
            d.itemLabel, d.qty, -d.gross, d.gross, 0.0,
            "Order #" + d.orderId + " (" + d.latestDelivered + "/" + d.orderAmount + " delivered)"
        );
        if (d.completed) {
            plugin.recordActivityReport(
                d.ownerUuid, d.ownerName, "order", "completed", sellerLabel,
                d.itemLabel, d.orderAmount, 0.0, 0.0, 0.0,
                "Order #" + d.orderId + " 100% filled — collect in /order"
            );
        }
        Player onlineOwner = Bukkit.getPlayer(d.ownerUuid);
        if (onlineOwner != null && onlineOwner.isOnline()) {
            onlineOwner.sendMessage(color("&8[&aOrders&8] &f" + sellerLabel + " &adelivered &f" + d.qty + "× "
                + d.itemLabel + " &ato Order #" + d.orderId + " &7(" + d.latestDelivered + "/" + d.orderAmount
                + ")&a! Collect in &e/order&a."));
            if (d.completed) {
                onlineOwner.sendMessage(color("&8[&aOrders&8] &6&lOrder #" + d.orderId + " FILLED! &aCollect all items in &e/order&a."));
            }
        } else if (!reported) {
            addNotice(d.ownerUuid, "&f" + sellerLabel + " &adelivered &f" + d.qty + "× " + d.itemLabel
                + " &ato Order #" + d.orderId + " &7(" + d.latestDelivered + "/" + d.orderAmount + ")&a! Collect in &e/order&a.");
            if (d.completed) {
                addNotice(d.ownerUuid, "&6&lOrder #" + d.orderId + " FILLED! &aCollect all items in &e/order&a.");
            }
        }
    }

    // -------------------- Small Utilities --------------------

    private int countOpenOrders(UUID owner) {
        int c = 0;
        for (BuyOrder o : orders.values()) {
            if (o.ownerUuid.equals(owner)) c++;
        }
        return c;
    }

    private int countMatchingInInventory(Player p, BuyOrder o, boolean checkShulkers) {
        int total = 0;
        for (int s = 0; s < 36; s++) {
            ItemStack it = p.getInventory().getItem(s);
            if (it == null || it.getType() == Material.AIR) continue;
            if (matchesOrderTemplate(o, it)) {
                total += it.getAmount();
            } else if (checkShulkers && it.getType().name().endsWith("SHULKER_BOX")
                && it.getItemMeta() instanceof BlockStateMeta bsm
                && bsm.getBlockState() instanceof ShulkerBox box) {
                for (ItemStack bit : box.getInventory().getContents()) {
                    if (bit != null && matchesOrderTemplate(o, bit)) total += bit.getAmount();
                }
            }
        }
        return total;
    }

    private boolean hasExactMeta(ItemStack item) {
        if (!item.hasItemMeta()) return false;
        ItemMeta m = item.getItemMeta();
        if (m == null) return false;
        return m.hasDisplayName() || m.hasCustomModelData() || m.hasEnchants()
            || !m.getPersistentDataContainer().isEmpty() || m instanceof EnchantmentStorageMeta;
    }

    private ItemStack uiBtn(Material mat, String name, List<String> loreLines) {
        ItemStack it = new ItemStack(mat, 1);
        ItemMeta m = it.getItemMeta();
        if (m != null) {
            m.setDisplayName(color(name));
            if (loreLines != null && !loreLines.isEmpty()) {
                List<String> lore = new ArrayList<>();
                for (String l : loreLines) lore.add(color(l));
                m.setLore(lore);
            }
            m.getPersistentDataContainer().set(orderUiKey, PersistentDataType.BYTE, (byte) 1);
            it.setItemMeta(m);
        }
        return it;
    }

    private boolean isOrderUi(ItemStack it) {
        if (it == null || !it.hasItemMeta()) return false;
        return it.getItemMeta().getPersistentDataContainer().has(orderUiKey, PersistentDataType.BYTE);
    }

    private static String prettyItem(ItemStack item) {
        if (item == null) return "Item";
        ItemMeta m = item.getItemMeta();
        if (m != null && m.hasDisplayName()) return ChatColor.stripColor(m.getDisplayName());
        if (m instanceof EnchantmentStorageMeta esm && !esm.getStoredEnchants().isEmpty()) {
            Map.Entry<Enchantment, Integer> first = esm.getStoredEnchants().entrySet().iterator().next();
            String ename = first.getKey().getName().replace('_', ' ');
            return "Book: " + capitalizeWords(ename) + " " + first.getValue();
        }
        return prettyMaterialName(item.getType());
    }

    private static String prettyMaterialName(Material mat) {
        return capitalizeWords(mat.name().replace('_', ' '));
    }

    private static String capitalizeWords(String s) {
        String[] parts = s.toLowerCase(Locale.ROOT).split(" ");
        StringBuilder sb = new StringBuilder();
        for (String part : parts) {
            if (part.isEmpty()) continue;
            if (sb.length() > 0) sb.append(' ');
            sb.append(Character.toUpperCase(part.charAt(0))).append(part.substring(1));
        }
        return sb.toString();
    }

    private static String formatRemainingTime(long expiresAtMs) {
        long diff = Math.max(0L, expiresAtMs - System.currentTimeMillis());
        long mins = diff / 60_000L;
        if (mins < 60) return mins + "m";
        long hrs = mins / 60;
        if (hrs < 48) return hrs + "h";
        return (hrs / 24) + "d";
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static String formatPlain(double v) {
        if (Math.abs(v - Math.rint(v)) < 0.005) return String.valueOf((long) Math.rint(v));
        return String.format(Locale.US, "%.1f", v);
    }

    private static double parsePrice(String raw) {
        if (raw == null) return -1.0;
        String s = raw.trim().toLowerCase(Locale.ROOT).replace(",", "").replace("$", "").replace("\u26C3", "");
        double mult = 1.0;
        if (s.endsWith("k")) { mult = 1_000.0; s = s.substring(0, s.length() - 1); }
        else if (s.endsWith("m")) { mult = 1_000_000.0; s = s.substring(0, s.length() - 1); }
        else if (s.endsWith("b")) { mult = 1_000_000_000.0; s = s.substring(0, s.length() - 1); }
        try {
            double v = Double.parseDouble(s) * mult;
            return Double.isFinite(v) && v > 0 ? round2(v) : -1.0;
        } catch (NumberFormatException e) {
            return -1.0;
        }
    }

    private static String color(String s) {
        return ChatColor.translateAlternateColorCodes('&', s == null ? "" : s);
    }

    private static List<String> filterPrefix(List<String> options, String prefix) {
        String p = prefix == null ? "" : prefix.toLowerCase(Locale.ROOT);
        List<String> out = new ArrayList<>();
        for (String o : options) {
            if (o.toLowerCase(Locale.ROOT).startsWith(p)) out.add(o);
        }
        return out;
    }

    // -------------------- Inner Data & Holder Types --------------------

    private enum BoardSort {
        HIGHEST_PRICE("Highest Price"),
        NEWEST("Newest"),
        MOST_NEEDED("Most Needed"),
        ENDING_SOON("Ending Soon");

        final String label;
        BoardSort(String label) { this.label = label; }
        BoardSort next() {
            BoardSort[] vals = values();
            return vals[(ordinal() + 1) % vals.length];
        }
        BoardSort prev() {
            BoardSort[] vals = values();
            return vals[(ordinal() - 1 + vals.length) % vals.length];
        }
    }

    private static final class BoardState {
        int page = 0;
        BoardSort sort = BoardSort.HIGHEST_PRICE;
        boolean deliverableOnly = false;
        String search = "";
        String ownerFilter = "";
    }

    private static final class SuggestedPrice {
        final double price;
        final String source;
        final double shopSellUnit;
        SuggestedPrice(double price, String source, double shopSellUnit) {
            this.price = price;
            this.source = source;
            this.shopSellUnit = shopSellUnit;
        }
    }

    private static final class BuyOrder {
        long id;
        String legacyId;
        UUID ownerUuid;
        String ownerName;
        String materialName;
        boolean exactMatch;
        ItemStack template;
        int amount;
        int delivered;
        int collected;
        double unitPrice;
        double escrow;
        long createdAt;
        long expiresAt;
        final List<ItemStack> pendingItems = new ArrayList<>();

        int getRemaining() { return Math.max(0, amount - delivered); }
        int getPendingCount() {
            int t = 0;
            for (ItemStack it : pendingItems) t += it.getAmount();
            return t;
        }
    }

    private static final class PendingDeliveryDigest {
        final UUID ownerUuid;
        final String ownerName;
        final long orderId;
        final String itemLabel;
        final Set<String> sellers = new LinkedHashSet<>();
        int qty;
        double gross;
        int latestDelivered;
        int orderAmount;
        boolean completed;
        final long firstMs;
        long lastMs;

        PendingDeliveryDigest(UUID ownerUuid, String ownerName, long orderId, String itemLabel, int orderAmount, long now) {
            this.ownerUuid = ownerUuid;
            this.ownerName = ownerName;
            this.orderId = orderId;
            this.itemLabel = itemLabel;
            this.orderAmount = orderAmount;
            this.firstMs = now;
            this.lastMs = now;
        }
    }

    private static final class SellPlanEntry {
        final BuyOrder order;
        final int qty;
        SellPlanEntry(BuyOrder order, int qty) { this.order = order; this.qty = qty; }
    }

    private static final class OrdersBoardHolder implements InventoryHolder {
        final BoardState state;
        final Map<Integer, Long> slotToOrderId = new HashMap<>();
        Inventory inv;
        OrdersBoardHolder(BoardState state) { this.state = state; }
        @Override public Inventory getInventory() { return inv; }
    }

    private static final class MyOrdersHolder implements InventoryHolder {
        final int page;
        final Map<Integer, Long> slotToOrderId = new HashMap<>();
        Inventory inv;
        MyOrdersHolder(int page) { this.page = page; }
        @Override public Inventory getInventory() { return inv; }
    }

    private static final class OrderCatalogHolder implements InventoryHolder {
        final int page;
        final String search;
        final Map<Integer, Material> slotToMat = new HashMap<>();
        Inventory inv;
        OrderCatalogHolder(int page, String search) { this.page = page; this.search = search; }
        @Override public Inventory getInventory() { return inv; }
    }

    private static final class OrderCreateHolder implements InventoryHolder {
        final ItemStack template;
        final boolean exactMatch;
        int amount;
        double unitPrice;
        int durationDays;
        final Long editOrderId;
        boolean confirmArmed;
        String cheaperTarget;
        Inventory inv;
        OrderCreateHolder(ItemStack template, boolean exactMatch, int amount, double unitPrice, int durationDays, Long editOrderId, boolean confirmArmed) {
            this.template = template;
            this.exactMatch = exactMatch;
            this.amount = amount;
            this.unitPrice = unitPrice;
            this.durationDays = durationDays;
            this.editOrderId = editOrderId;
            this.confirmArmed = confirmArmed;
        }
        @Override public Inventory getInventory() { return inv; }
    }

    private static final class OrderDeliverHolder implements InventoryHolder {
        final long orderId;
        boolean consumed = false;
        Inventory inv;
        OrderDeliverHolder(long orderId) { this.orderId = orderId; }
        @Override public Inventory getInventory() { return inv; }
    }

    private static final class OrderSellConfirmHolder implements InventoryHolder {
        final boolean sellAll;
        final List<SellPlanEntry> plan;
        final double netPayout;
        boolean consumed = false;
        Inventory inv;
        OrderSellConfirmHolder(boolean sellAll, List<SellPlanEntry> plan, double netPayout) {
            this.sellAll = sellAll;
            this.plan = plan;
            this.netPayout = netPayout;
        }
        @Override public Inventory getInventory() { return inv; }
    }

    private static final class SellInterceptHolder implements InventoryHolder {
        final Set<Material> targetMaterials;
        final boolean fromSellGui;
        final String sourceCommand;
        boolean consumed = false;
        Inventory inv;
        SellInterceptHolder(Set<Material> targetMaterials, boolean fromSellGui, String sourceCommand) {
            this.targetMaterials = targetMaterials;
            this.fromSellGui = fromSellGui;
            this.sourceCommand = sourceCommand;
        }
        @Override public Inventory getInventory() { return inv; }
    }

    private static final class FleaDemandInterceptHolder implements InventoryHolder {
        final Set<Material> targetMaterials;
        final String sourceCommand;
        final boolean fromSellAll;
        boolean consumed = false;
        Inventory inv;
        FleaDemandInterceptHolder(Set<Material> targetMaterials, String sourceCommand, boolean fromSellAll) {
            this.targetMaterials = targetMaterials;
            this.sourceCommand = sourceCommand;
            this.fromSellAll = fromSellAll;
        }
        @Override public Inventory getInventory() { return inv; }
    }

    private enum ChatType { BOARD_SEARCH, CATALOG_SEARCH, CUSTOM_PRICE, CUSTOM_AMOUNT }

    private static final class PendingChatInput {
        final ChatType type;
        final BoardState boardState;
        final OrderCreateHolder createHolder;
        private PendingChatInput(ChatType type, BoardState boardState, OrderCreateHolder createHolder) {
            this.type = type;
            this.boardState = boardState;
            this.createHolder = createHolder;
        }
        static PendingChatInput forBoardSearch(BoardState st) { return new PendingChatInput(ChatType.BOARD_SEARCH, st, null); }
        static PendingChatInput forCatalogSearch() { return new PendingChatInput(ChatType.CATALOG_SEARCH, null, null); }
        static PendingChatInput forCustomPrice(OrderCreateHolder ch) { return new PendingChatInput(ChatType.CUSTOM_PRICE, null, ch); }
        static PendingChatInput forCustomAmount(OrderCreateHolder ch) { return new PendingChatInput(ChatType.CUSTOM_AMOUNT, null, ch); }
    }
}
