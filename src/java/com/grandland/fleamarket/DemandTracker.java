package com.grandland.fleamarket;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.inventory.meta.EnchantmentStorageMeta;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.EventExecutor;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Lightweight rolling 7-day demand tracker persisted to demand.yml.
 * Tracks:
 *  - Completed /flea sales (FLEA)
 *  - Completed /orders deliveries (ORDER)
 *  - Player /vendor purchases via reflected EconomyShopGUI PostTransactionEvent (VENDOR_BUY)
 *
 * Pure Java 17 / Paper API with zero compile-time dependency on EconomyShopGUI-Premium.
 */
public final class DemandTracker implements Listener {

    public static final int MAX_EVENTS_PER_MATERIAL = 200;

    private final GrandLandFleaMarketPlugin plugin;
    private File demandFile;

    // Config
    private boolean enabled = true;
    private int windowDays = 7;
    private int minEvents = 2;
    private double minProfitPercent = 25.0;
    private double minExtraProfit = 15.0;
    private double vendorUndercutPercent = 15.0;

    // Runtime state
    private final Map<Material, Deque<DemandEvent>> eventsByMat = new HashMap<>();
    private final Set<UUID> mutedTips = new HashSet<>();
    private boolean dirty = false;
    private boolean esguiTxHooked = false;

    public DemandTracker(GrandLandFleaMarketPlugin plugin) {
        this.plugin = plugin;
    }

    public void enable() {
        this.demandFile = new File(plugin.getDataFolder(), "demand.yml");
        reload();
        load();
        hookEconomyShopGuiTransactions();

        // Prune & persist every 30 minutes
        Bukkit.getScheduler().runTaskTimer(plugin, () -> {
            pruneOldEvents();
            if (dirty) save();
        }, 36_000L, 36_000L);

        plugin.getLogger().info("[Demand] Rolling " + windowDays + "d demand tracker enabled ("
            + eventsByMat.size() + " material(s), ESGUI tx hook=" + esguiTxHooked + ").");
    }

    public void disable() {
        pruneOldEvents();
        save();
    }

    public void reload() {
        this.enabled = plugin.getConfig().getBoolean("demand.enabled", true);
        this.windowDays = Math.max(1, Math.min(30, plugin.getConfig().getInt("demand.window-days", 7)));
        this.minEvents = Math.max(1, plugin.getConfig().getInt("demand.min-events", 2));
        this.minProfitPercent = Math.max(0.0, Math.min(500.0, plugin.getConfig().getDouble("demand.min-profit-percent", 25.0)));
        this.minExtraProfit = Math.max(0.0, plugin.getConfig().getDouble("demand.min-extra-profit", 15.0));
        this.vendorUndercutPercent = Math.max(0.0, Math.min(60.0, plugin.getConfig().getDouble("demand.vendor-undercut-percent", 15.0)));
    }

    public boolean isEnabled() {
        return enabled;
    }

    public int getWindowDays() {
        return windowDays;
    }

    public int getMinEvents() {
        return minEvents;
    }

    public boolean isTipsMuted(UUID uuid) {
        return uuid != null && mutedTips.contains(uuid);
    }

    public boolean toggleTipsMuted(UUID uuid) {
        if (uuid == null) return false;
        boolean nowMuted;
        if (mutedTips.contains(uuid)) {
            mutedTips.remove(uuid);
            nowMuted = false;
        } else {
            mutedTips.add(uuid);
            nowMuted = true;
        }
        dirty = true;
        save();
        return nowMuted;
    }

    // -------------------- Recording --------------------

    public void recordFleaSale(ItemStack sample, int qty, double totalPrice) {
        if (!enabled || sample == null || sample.getType() == Material.AIR || qty <= 0 || totalPrice <= 0) return;
        if (!isPlainDemandItem(sample)) return;
        recordEvent(sample.getType(), EventType.FLEA, qty, totalPrice / qty);
    }

    public void recordOrderDelivery(ItemStack sample, int qty, double totalPrice) {
        if (!enabled || sample == null || sample.getType() == Material.AIR || qty <= 0 || totalPrice <= 0) return;
        if (!isPlainDemandItem(sample)) return;
        recordEvent(sample.getType(), EventType.ORDER, qty, totalPrice / qty);
    }

    private void recordVendorBuy(Material mat, int qty, double totalPrice) {
        if (!enabled || mat == null || mat == Material.AIR || qty <= 0 || totalPrice <= 0) return;
        recordEvent(mat, EventType.VENDOR_BUY, qty, totalPrice / qty);
    }

    private synchronized void recordEvent(Material mat, EventType type, int qty, double unitPrice) {
        if (!(unitPrice > 0.0) || !Double.isFinite(unitPrice)) return;
        long now = System.currentTimeMillis();
        Deque<DemandEvent> q = eventsByMat.computeIfAbsent(mat, k -> new ArrayDeque<>());
        q.addLast(new DemandEvent(type, qty, round4(unitPrice), now));
        while (q.size() > MAX_EVENTS_PER_MATERIAL) {
            q.removeFirst();
        }
        dirty = true;
    }

    // -------------------- Reflection Hook: EconomyShopGUI PostTransactionEvent --------------------

    @SuppressWarnings("unchecked")
    private void hookEconomyShopGuiTransactions() {
        try {
            Class<?> eventClass = Class.forName("me.gypopo.economyshopgui.api.events.PostTransactionEvent");
            if (!Event.class.isAssignableFrom(eventClass)) return;

            final Method getTxType = findMethod(eventClass, "getTransactionType");
            final Method getShopItem = findMethod(eventClass, "getShopItem");
            final Method getItemStack = findMethod(eventClass, "getItemStack");
            final Method getAmount = findMethod(eventClass, "getAmount");
            final Method getPrice = findMethod(eventClass, "getPrice");

            EventExecutor executor = (listener, event) -> {
                if (!eventClass.isInstance(event)) return;
                try {
                    Object txType = getTxType != null ? getTxType.invoke(event) : null;
                    if (txType == null) return;
                    String typeName = String.valueOf(txType).toUpperCase(Locale.ROOT);
                    if (!typeName.contains("BUY")) return;

                    ItemStack stack = null;
                    if (getItemStack != null) {
                        Object o = getItemStack.invoke(event);
                        if (o instanceof ItemStack is) stack = is;
                    }
                    if ((stack == null || stack.getType() == Material.AIR) && getShopItem != null) {
                        Object si = getShopItem.invoke(event);
                        if (si != null) {
                            Method toItem = findMethod(si.getClass(), "getItemToGive", "getShopItem");
                            if (toItem != null) {
                                Object res = toItem.invoke(si);
                                if (res instanceof ItemStack is) stack = is;
                            }
                        }
                    }
                    if (stack == null || stack.getType() == Material.AIR || !isPlainDemandItem(stack)) return;

                    int qty = stack.getAmount();
                    if (getAmount != null) {
                        Object a = getAmount.invoke(event);
                        if (a instanceof Number n && n.intValue() > 0) qty = n.intValue();
                    }
                    double price = 0.0;
                    if (getPrice != null) {
                        Object pr = getPrice.invoke(event);
                        if (pr instanceof Number n) price = n.doubleValue();
                    }
                    if (qty > 0 && price > 0.0) {
                        recordVendorBuy(stack.getType(), qty, price);
                    }
                } catch (Throwable ignored) {
                    // Never disrupt EconomyShopGUI transactions
                }
            };

            Bukkit.getPluginManager().registerEvent(
                (Class<? extends Event>) eventClass,
                this,
                EventPriority.MONITOR,
                executor,
                plugin,
                true
            );
            esguiTxHooked = true;
        } catch (ClassNotFoundException ignored) {
            esguiTxHooked = false;
        } catch (Throwable t) {
            esguiTxHooked = false;
            plugin.getLogger().warning("[Demand] Could not hook EconomyShopGUI PostTransactionEvent: " + t.getMessage());
        }
    }

    private Method findMethod(Class<?> cls, String... names) {
        for (String name : names) {
            try {
                return cls.getMethod(name);
            } catch (NoSuchMethodException ignored) {}
        }
        return null;
    }

    // -------------------- Queries & Evaluation --------------------

    public synchronized DemandSummary getSummary(Material mat) {
        if (mat == null || mat == Material.AIR) return null;
        Deque<DemandEvent> q = eventsByMat.get(mat);
        if (q == null || q.isEmpty()) return null;

        long cutoff = System.currentTimeMillis() - (windowDays * 86_400_000L);
        int fleaEvents = 0, orderEvents = 0, vendorBuyEvents = 0;
        int totalQty = 0;
        double fleaPriceSum = 0.0;
        int fleaQtySum = 0;
        double allPriceSum = 0.0;

        for (DemandEvent e : q) {
            if (e.ts < cutoff) continue;
            totalQty += e.qty;
            allPriceSum += e.unitPrice * e.qty;
            switch (e.type) {
                case FLEA -> {
                    fleaEvents++;
                    fleaPriceSum += e.unitPrice * e.qty;
                    fleaQtySum += e.qty;
                }
                case ORDER -> orderEvents++;
                case VENDOR_BUY -> vendorBuyEvents++;
            }
        }
        int totalEvents = fleaEvents + orderEvents + vendorBuyEvents;
        if (totalEvents == 0 || totalQty == 0) return null;

        double avgFleaUnit = fleaQtySum > 0 ? round2(fleaPriceSum / fleaQtySum) : 0.0;
        double avgAllUnit = round2(allPriceSum / totalQty);
        return new DemandSummary(totalEvents, fleaEvents, orderEvents, vendorBuyEvents, totalQty, avgFleaUnit, avgAllUnit);
    }

    public Recommendation evaluateForFlea(Player p, ItemStack stack, double shopSellUnit, double shopBuyUnit,
                                          double saleTaxPercent, boolean isFir) {
        if (!enabled || stack == null || stack.getType() == Material.AIR) return null;
        if (shopSellUnit <= 0.0) return null;
        if (!isPlainDemandItem(stack)) return null;

        DemandSummary sum = getSummary(stack.getType());
        if (sum == null || sum.totalEvents < minEvents) return null;

        double suggestedUnit;
        if (sum.avgFleaUnitPrice > 0.0) {
            suggestedUnit = sum.avgFleaUnitPrice;
            if (shopBuyUnit > 0.0) {
                suggestedUnit = Math.min(suggestedUnit, round2(shopBuyUnit * 0.95));
            }
        } else if (shopBuyUnit > 0.0) {
            suggestedUnit = round2(shopBuyUnit * (1.0 - (vendorUndercutPercent / 100.0)));
        } else {
            suggestedUnit = sum.avgAllUnitPrice;
        }
        if (suggestedUnit <= 0.0) return null;

        double taxMult = isFir ? 1.0 : (1.0 - (saleTaxPercent / 100.0));
        double estNetUnit = round2(suggestedUnit * taxMult);
        double minReqUnit = shopSellUnit * (1.0 + (minProfitPercent / 100.0));
        if (estNetUnit < minReqUnit) return null;

        int qty = Math.max(1, stack.getAmount());
        double vendorTotal = round2(shopSellUnit * qty);
        double estFleaNetTotal = round2(estNetUnit * qty);
        double extraProfit = round2(estFleaNetTotal - vendorTotal);
        if (extraProfit < minExtraProfit) return null;

        return new Recommendation(stack.getType(), sum, suggestedUnit, estNetUnit, extraProfit);
    }

    public boolean isPlainDemandItem(ItemStack stack) {
        if (stack == null || stack.getType() == Material.AIR) return false;
        if (!stack.hasItemMeta()) return true;
        ItemMeta meta = stack.getItemMeta();
        if (meta == null) return true;
        if (meta.hasDisplayName()) return false;
        if (meta.hasLore()) return false;
        if (meta.hasEnchants()) return false;
        if (meta instanceof EnchantmentStorageMeta esm && esm.hasStoredEnchants()) return false;
        if (meta instanceof Damageable dmg && dmg.getDamage() > 0) return false;
        return meta.getPersistentDataContainer().isEmpty();
    }

    public double getMinExtraProfit() {
        return minExtraProfit;
    }

    // -------------------- Persistence --------------------

    private synchronized void pruneOldEvents() {
        long cutoff = System.currentTimeMillis() - (windowDays * 86_400_000L);
        List<Material> empty = new ArrayList<>();
        for (Map.Entry<Material, Deque<DemandEvent>> e : eventsByMat.entrySet()) {
            Deque<DemandEvent> q = e.getValue();
            while (!q.isEmpty() && q.peekFirst().ts < cutoff) {
                q.removeFirst();
                dirty = true;
            }
            if (q.isEmpty()) empty.add(e.getKey());
        }
        for (Material m : empty) eventsByMat.remove(m);
    }

    private synchronized void load() {
        eventsByMat.clear();
        mutedTips.clear();
        if (demandFile == null || !demandFile.exists()) return;
        YamlConfiguration yml = YamlConfiguration.loadConfiguration(demandFile);

        for (String u : yml.getStringList("muted-tips")) {
            try {
                mutedTips.add(UUID.fromString(u));
            } catch (Exception ignored) {}
        }

        ConfigurationSection sec = yml.getConfigurationSection("events");
        if (sec != null) {
            long cutoff = System.currentTimeMillis() - (windowDays * 86_400_000L);
            for (String matName : sec.getKeys(false)) {
                Material mat = Material.matchMaterial(matName);
                if (mat == null || mat == Material.AIR) continue;
                List<String> lines = sec.getStringList(matName);
                Deque<DemandEvent> q = new ArrayDeque<>();
                for (String line : lines) {
                    // Format: TYPE|qty|unitPrice|ts
                    String[] parts = line.split("\\|");
                    if (parts.length < 4) continue;
                    try {
                        EventType type = EventType.valueOf(parts[0]);
                        int qty = Integer.parseInt(parts[1]);
                        double unit = Double.parseDouble(parts[2]);
                        long ts = Long.parseLong(parts[3]);
                        if (ts >= cutoff && qty > 0 && unit > 0) {
                            q.addLast(new DemandEvent(type, qty, unit, ts));
                        }
                    } catch (Exception ignored) {}
                }
                while (q.size() > MAX_EVENTS_PER_MATERIAL) q.removeFirst();
                if (!q.isEmpty()) eventsByMat.put(mat, q);
            }
        }
        dirty = false;
    }

    public synchronized void save() {
        if (demandFile == null) return;
        YamlConfiguration yml = new YamlConfiguration();
        List<String> muted = new ArrayList<>();
        for (UUID u : mutedTips) muted.add(u.toString());
        yml.set("muted-tips", muted);

        for (Map.Entry<Material, Deque<DemandEvent>> e : eventsByMat.entrySet()) {
            List<String> lines = new ArrayList<>();
            for (DemandEvent ev : e.getValue()) {
                lines.add(ev.type.name() + "|" + ev.qty + "|" + ev.unitPrice + "|" + ev.ts);
            }
            if (!lines.isEmpty()) {
                yml.set("events." + e.getKey().name(), lines);
            }
        }
        try {
            if (!plugin.getDataFolder().exists()) plugin.getDataFolder().mkdirs();
            yml.save(demandFile);
            dirty = false;
        } catch (IOException ex) {
            plugin.getLogger().warning("[Demand] Failed to save demand.yml: " + ex.getMessage());
        }
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }

    // -------------------- Models --------------------

    public enum EventType { FLEA, ORDER, VENDOR_BUY }

    private static final class DemandEvent {
        final EventType type;
        final int qty;
        final double unitPrice;
        final long ts;

        DemandEvent(EventType type, int qty, double unitPrice, long ts) {
            this.type = type;
            this.qty = qty;
            this.unitPrice = unitPrice;
            this.ts = ts;
        }
    }

    public static final class DemandSummary {
        public final int totalEvents;
        public final int fleaEvents;
        public final int orderEvents;
        public final int vendorBuyEvents;
        public final int totalQty;
        public final double avgFleaUnitPrice;
        public final double avgAllUnitPrice;

        DemandSummary(int totalEvents, int fleaEvents, int orderEvents, int vendorBuyEvents,
                      int totalQty, double avgFleaUnitPrice, double avgAllUnitPrice) {
            this.totalEvents = totalEvents;
            this.fleaEvents = fleaEvents;
            this.orderEvents = orderEvents;
            this.vendorBuyEvents = vendorBuyEvents;
            this.totalQty = totalQty;
            this.avgFleaUnitPrice = avgFleaUnitPrice;
            this.avgAllUnitPrice = avgAllUnitPrice;
        }
    }

    public static final class Recommendation {
        public final Material material;
        public final DemandSummary summary;
        public final double suggestedUnitPrice;
        public final double estNetUnitPrice;
        public final double extraProfitTotal;

        Recommendation(Material material, DemandSummary summary, double suggestedUnitPrice,
                       double estNetUnitPrice, double extraProfitTotal) {
            this.material = material;
            this.summary = summary;
            this.suggestedUnitPrice = suggestedUnitPrice;
            this.estNetUnitPrice = estNetUnitPrice;
            this.extraProfitTotal = extraProfitTotal;
        }
    }
}
