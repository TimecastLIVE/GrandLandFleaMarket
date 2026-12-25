package com.grandland.fleamarket;

import com.griefdefender.api.GriefDefender;
import com.griefdefender.api.claim.Claim;
import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Material;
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
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.EnchantmentStorageMeta;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class GrandLandFleaMarketPlugin extends JavaPlugin implements Listener, TabCompleter {

    private static final int PAGE_SIZE = 45;

    private Economy economy;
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

    // Data
    private long nextListingId = 1L;
    private final Map<Long, Listing> listings = new LinkedHashMap<>();
    private final Map<UUID, TraderProfile> traders = new HashMap<>();
    private final Map<UUID, List<ItemStack>> pickupBoxes = new HashMap<>();

    // Players currently typing a search term in chat
    private final Map<UUID, GuiState> pendingSearch = new ConcurrentHashMap<>();

    // Short 15-second cache of property ownership (UUID -> hasActiveProperty)
    private final Map<UUID, Long> propCacheTime = new HashMap<>();
    private final Map<UUID, Boolean> propCacheVal = new HashMap<>();

    @Override
    public void onEnable() {
        saveDefaultConfig();
        loadSettings();

        if (!setupVault()) {
            getLogger().severe("Vault Economy not found! Disabling GrandLandFleaMarket.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        this.listingsFile = new File(getDataFolder(), "listings.yml");
        this.tradersFile = new File(getDataFolder(), "traders.yml");
        loadData();

        getServer().getPluginManager().registerEvents(this, this);
        if (getCommand("flea") != null) {
            getCommand("flea").setExecutor(this);
            getCommand("flea").setTabCompleter(this);
        }

        getLogger().info("GrandLandFleaMarket v" + getDescription().getVersion()
            + " enabled (" + listings.size() + " persistent listings loaded).");
    }

    @Override
    public void onDisable() {
        saveData();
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
        propCacheTime.clear();
        propCacheVal.clear();
    }

    private boolean setupVault() {
        if (getServer().getPluginManager().getPlugin("Vault") == null) return false;
        RegisteredServiceProvider<Economy> rsp = getServer().getServicesManager().getRegistration(Economy.class);
        if (rsp == null) return false;
        this.economy = rsp.getProvider();
        return this.economy != null;
    }

    // -------------------- Property Ownership Check (GriefDefender) --------------------

    private boolean hasActiveProperty(UUID owner) {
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

        if (sub.equals("sell") || sub.equals("list")) {
            if (!p.hasPermission("grandlandfleamarket.sell") && !p.hasPermission("grandlandfleamarket.admin")) {
                p.sendMessage(color("&cYou don't have permission to list items on the Flea Market."));
                return true;
            }
            if (args.length < 2) {
                p.sendMessage(color("&8[&6Flea Market&8] &eUsage: /flea sell <price> &7(lists the item/stack in your hand; supports k/m, e.g. 2.5k)"));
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
            p.sendMessage(color("&7• Listing Slots: &e" + used + " / " + cap + " &8(max " + maxSlots + ")"));
            p.sendMessage(color("&7• Total Volume Sold: &a" + formatMoney(prof.totalVolume)));
            p.sendMessage(color("&7• Property Status: " + (ownsProp ? "&aActive Claim (Listings Permanent!)" : "&cNo Claim (Claim land to activate listings)")));
            p.sendMessage(color("&8&m-----------------------------------------------------"));
            return true;
        }

        p.sendMessage(color("&8&m-----------------------------------------------------"));
        p.sendMessage(color("&6&lGrand Land Flea Market &7(/flea)"));
        p.sendMessage(color("&7• &e/flea &7— Open searchable Flea Market GUI"));
        p.sendMessage(color("&7• &e/flea sell <price> &7— List held item permanently (requires active claim)"));
        p.sendMessage(color("&7• &e/flea search <term> &7— Search items & enchantments"));
        p.sendMessage(color("&7• &e/flea seller <name> &7— Filter by seller &8| &e/flea my &7— Manage your listings"));
        p.sendMessage(color("&7• &e/flea pickup &7— Claim returned items &8| &e/flea rep &7— View Trader Rep & slots"));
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

        if (listingFeePercent > 0.0) {
            double fee = round2(price * (listingFeePercent / 100.0));
            if (fee > 0.0) {
                if (!economy.has(p, fee)) {
                    p.sendMessage(color("&8[&6Flea Market&8] &cYou need &e" + formatMoney(fee) + " &cfor the listing fee."));
                    return;
                }
                economy.withdrawPlayer(p, fee);
            }
        }

        ItemStack listed = hand.clone();
        p.getInventory().setItemInMainHand(null);

        long id = nextListingId++;
        Listing l = new Listing(id, p.getUniqueId(), p.getName(), listed, price, System.currentTimeMillis());
        listings.put(id, l);
        saveData();

        p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.7f, 1.3f);
        p.sendMessage(color("&8[&6Flea Market&8] &aListed &e" + listed.getAmount() + "x " + friendlyItemName(listed)
            + " &afor &e" + formatMoney(price) + " &7(Permanent while you own property! Slots: " + (used + 1) + "/" + cap + ")"));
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
            List<String> opts = new ArrayList<>(Arrays.asList("sell", "search", "seller", "my", "pickup", "rep"));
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
        int totalPages = Math.max(1, (int) Math.ceil((double) filtered.size() / PAGE_SIZE));
        if (state.page >= totalPages) state.page = totalPages - 1;
        if (state.page < 0) state.page = 0;

        String title;
        if (state.myListingsOnly) {
            title = color("&6My Flea Listings &8(" + (state.page + 1) + "/" + totalPages + ")");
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
        int end = Math.min(filtered.size(), start + PAGE_SIZE);
        for (int i = start; i < end; i++) {
            Listing l = filtered.get(i);
            int slot = i - start;
            holder.slotToListingId.put(slot, l.id);
            gui.setItem(slot, buildListingDisplayItem(l, p));
        }

        // Control Bar (Row 6: slots 45..53)
        gui.setItem(45, makeButton(state.page > 0 ? Material.ARROW : Material.GRAY_STAINED_GLASS_PANE,
            state.page > 0 ? "&e← Previous Page" : "&8First Page",
            Collections.singletonList("&7Page " + (state.page + 1) + " of " + totalPages)));

        gui.setItem(46, makeButton(state.category.icon,
            "&bCategory: &f" + state.category.displayName,
            Arrays.asList("&7Click to cycle category filter", "&8(" + filtered.size() + " matching offers)")));

        gui.setItem(47, makeButton(Material.HOPPER,
            "&aSort: &f" + state.sortMode.displayName,
            Collections.singletonList("&7Click to cycle sort order")));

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
            "&6Your Trader Profile &8(&6★ Rep " + rep + "&8)",
            Arrays.asList(
                "&7Listing Slots: &e" + used + " / " + cap,
                "&7Total Sold: &a" + formatMoney(prof.totalVolume) + " &8(" + prof.completedSales + " sales)",
                "&7Property: " + (ownsProp ? "&aActive (Listings Permanent)" : "&cNo Claim (Listings Paused)"),
                "&8List held item: &e/flea sell <price>"
            )));

        gui.setItem(50, makeButton(state.myListingsOnly ? Material.LIME_DYE : Material.CHEST,
            state.myListingsOnly ? "&aViewing: Your Listings" : "&eMy Listings (" + used + ")",
            Collections.singletonList("&7Click to view or cancel your active offers")));

        int pickupCount = pickupBoxes.getOrDefault(p.getUniqueId(), Collections.emptyList()).size();
        gui.setItem(51, makeButton(pickupCount > 0 ? Material.ENDER_CHEST : Material.BARREL,
            pickupCount > 0 ? "&aPickup Box (" + pickupCount + " items!)" : "&7Pickup Box (Empty)",
            Collections.singletonList("&7Click to collect returned/cancelled items")));

        gui.setItem(52, makeButton(Material.BARRIER,
            "&cClear All Filters",
            Collections.singletonList("&7Reset search, category & seller filters")));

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
            if (state.category != Category.ALL && categorize(l.item) != state.category) continue;
            if (!q.isEmpty() && !matchesSearch(l, q)) continue;

            out.add(l);
        }

        switch (state.sortMode) {
            case LOWEST_PRICE -> out.sort(Comparator.comparingDouble(l -> l.price));
            case LOWEST_UNIT -> out.sort(Comparator.comparingDouble(l -> l.price / Math.max(1, l.item.getAmount())));
            case HIGHEST_PRICE -> out.sort((a, b) -> Double.compare(b.price, a.price));
            case NEWEST -> out.sort((a, b) -> Long.compare(b.createdAtMs, a.createdAtMs));
        }
        return out;
    }

    private boolean matchesSearch(Listing l, String q) {
        String typeName = l.item.getType().name().toLowerCase(Locale.ROOT).replace('_', ' ');
        if (typeName.contains(q)) return true;
        ItemMeta meta = l.item.getItemMeta();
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
        }
        return false;
    }

    private ItemStack buildListingDisplayItem(Listing l, Player viewer) {
        ItemStack display = l.item.clone();
        ItemMeta meta = display.getItemMeta();
        if (meta != null) {
            List<String> lore = meta.hasLore() && meta.getLore() != null
                ? new ArrayList<>(meta.getLore())
                : new ArrayList<>();
            lore.add(color("&8&m------------------------"));
            lore.add(color("&7Price: &a&l" + formatMoney(l.price)
                + (l.item.getAmount() > 1 ? (" &8(" + formatMoney(l.price / l.item.getAmount()) + "/ea)") : "")));
            lore.add(color("&7Seller: &e" + l.sellerName + " &8(&6★ Rep " + getRepLevel(l.seller) + "&8)"));
            boolean mine = l.seller.equals(viewer.getUniqueId());
            if (mine) {
                boolean active = !requireProperty || hasActiveProperty(l.seller);
                if (!active) {
                    lore.add(color("&cPAUSED — Claim land to re-activate!"));
                }
                lore.add(color("&cClick to Cancel & Reclaim"));
            } else {
                lore.add(color("&aClick to Buy Now"));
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
            st.category = st.category.next();
            st.page = 0;
            openMarketGui(p, st);
            return;
        }
        if (slot == 47) {
            st.sortMode = st.sortMode.next();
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
            openMarketGui(p, new GuiState());
            return;
        }
        if (slot >= 45) return;

        // Listing Slot Click (0..44)
        Long listingId = holder.slotToListingId.get(slot);
        if (listingId == null) return;

        Listing l = listings.get(listingId);
        if (l == null) {
            p.sendMessage(color("&8[&6Flea Market&8] &cThat listing was just purchased or removed!"));
            openMarketGui(p, st);
            return;
        }

        // Seller cancelling their own listing (or Admin Shift+Right-Click removing it)
        boolean isOwner = l.seller.equals(p.getUniqueId());
        boolean adminRemove = !isOwner && p.hasPermission("grandlandfleamarket.admin") && event.isShiftClick() && event.isRightClick();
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

        // Purchase Flow
        if (p.getInventory().firstEmpty() == -1) {
            p.sendMessage(color("&8[&6Flea Market&8] &cClear at least 1 empty inventory slot before buying!"));
            return;
        }

        if (!economy.has(p, l.price)) {
            p.sendMessage(color("&8[&6Flea Market&8] &cYou need &e" + formatMoney(l.price) + " &cto buy this."));
            return;
        }

        EconomyResponse withdraw = economy.withdrawPlayer(p, l.price);
        if (!withdraw.transactionSuccess()) {
            p.sendMessage(color("&cPayment failed: " + withdraw.errorMessage));
            return;
        }

        double sellerGets = round2(l.price * (1.0 - (saleTaxPercent / 100.0)));
        OfflinePlayer seller = Bukkit.getOfflinePlayer(l.seller);
        EconomyResponse deposit = economy.depositPlayer(seller, sellerGets);
        if (!deposit.transactionSuccess()) {
            economy.depositPlayer(p, l.price);
            p.sendMessage(color("&cTransaction failed — your payment was refunded."));
            return;
        }

        // Remove listing atomically & transfer item
        listings.remove(listingId);
        p.getInventory().addItem(l.item.clone());

        TraderProfile prof = getProfile(l.seller);
        prof.completedSales++;
        prof.totalVolume = round2(prof.totalVolume + l.price);

        Player onlineSeller = Bukkit.getPlayer(l.seller);
        if (onlineSeller != null && onlineSeller.isOnline()) {
            onlineSeller.sendMessage(color("&8[&6Flea Market&8] &e" + p.getName() + " &abought your &e"
                + l.item.getAmount() + "x " + friendlyItemName(l.item) + " &afor &e+" + formatMoney(sellerGets) + "&a!"));
            onlineSeller.playSound(onlineSeller.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.7f, 1.2f);
        } else {
            prof.offlineEarned = round2(prof.offlineEarned + sellerGets);
            prof.offlineSales++;
        }

        saveData();
        p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.8f, 1.3f);
        p.sendMessage(color("&8[&6Flea Market&8] &aBought &e" + l.item.getAmount() + "x " + friendlyItemName(l.item)
            + " &afrom &e" + l.sellerName + " &afor &e" + formatMoney(l.price) + "&a!"));
        openMarketGui(p, st);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onGuiDrag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder() instanceof FleaHolder) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onChatSearch(AsyncPlayerChatEvent event) {
        Player p = event.getPlayer();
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

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player p = event.getPlayer();
        TraderProfile prof = traders.get(p.getUniqueId());
        if (prof != null && prof.offlineSales > 0) {
            int sales = prof.offlineSales;
            double earned = prof.offlineEarned;
            prof.offlineSales = 0;
            prof.offlineEarned = 0.0;
            saveData();
            Bukkit.getScheduler().runTaskLater(this, () -> {
                if (p.isOnline()) {
                    p.sendMessage(color("&8[&6Flea Market&8] &aWhile you were away, you completed &e" + sales
                        + " &asale(s) earning &e+" + formatMoney(earned) + "&a!"));
                }
            }, 60L);
        }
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
                        Listing l = new Listing(
                            id,
                            UUID.fromString(c.getString("seller", "")),
                            c.getString("seller-name", "Unknown"),
                            item,
                            c.getDouble("price", 1.0),
                            c.getLong("created-at", System.currentTimeMillis())
                        );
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
                        traders.put(UUID.fromString(u), prof);
                    } catch (Exception ignored) {
                    }
                }
            }
        }
    }

    private void saveData() {
        try {
            if (!getDataFolder().exists()) getDataFolder().mkdirs();

            YamlConfiguration lYml = new YamlConfiguration();
            lYml.set("next-id", nextListingId);
            for (Listing l : listings.values()) {
                String base = "listings." + l.id + ".";
                lYml.set(base + "seller", l.seller.toString());
                lYml.set(base + "seller-name", l.sellerName);
                lYml.set(base + "price", l.price);
                lYml.set(base + "created-at", l.createdAtMs);
                lYml.set(base + "item", l.item);
            }
            for (Map.Entry<UUID, List<ItemStack>> e : pickupBoxes.entrySet()) {
                lYml.set("pickup-boxes." + e.getKey(), e.getValue());
            }
            lYml.save(listingsFile);

            YamlConfiguration tYml = new YamlConfiguration();
            for (Map.Entry<UUID, TraderProfile> e : traders.entrySet()) {
                String base = "traders." + e.getKey() + ".";
                TraderProfile prof = e.getValue();
                tYml.set(base + "sales", prof.completedSales);
                tYml.set(base + "volume", prof.totalVolume);
                tYml.set(base + "offline-sales", prof.offlineSales);
                tYml.set(base + "offline-earned", prof.offlineEarned);
            }
            tYml.save(tradersFile);
        } catch (IOException e) {
            getLogger().severe("Failed to save Flea Market data: " + e.getMessage());
        }
    }

    // -------------------- Utilities --------------------

    private static ItemStack makeButton(Material mat, String name, List<String> loreLines) {
        ItemStack it = new ItemStack(mat);
        ItemMeta meta = it.getItemMeta();
        if (meta != null) {
            meta.setDisplayName(color(name));
            List<String> colored = new ArrayList<>();
            for (String line : loreLines) colored.add(color(line));
            meta.setLore(colored);
            meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES);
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
        if (item.hasItemMeta()) {
            ItemMeta meta = item.getItemMeta();
            if (meta != null && meta.hasDisplayName()) {
                return ChatColor.stripColor(meta.getDisplayName());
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
        return sb.toString();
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

    private enum Category {
        ALL("All Items", "All", Material.NETHER_STAR),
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
    }

    private enum SortMode {
        LOWEST_PRICE("Lowest Price"),
        LOWEST_UNIT("Lowest Unit Price"),
        HIGHEST_PRICE("Highest Price"),
        NEWEST("Newest Listed");

        final String displayName;

        SortMode(String displayName) {
            this.displayName = displayName;
        }

        SortMode next() {
            SortMode[] v = values();
            return v[(ordinal() + 1) % v.length];
        }
    }

    private static final class GuiState {
        int page = 0;
        Category category = Category.ALL;
        SortMode sortMode = SortMode.LOWEST_PRICE;
        String searchQuery = "";
        String sellerFilter = "";
        boolean myListingsOnly = false;
    }

    private static final class FleaHolder implements InventoryHolder {
        final GuiState state;
        final Map<Integer, Long> slotToListingId = new HashMap<>();
        Inventory gui;

        FleaHolder(GuiState state) {
            this.state = state;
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
        final double price;
        final long createdAtMs;

        Listing(long id, UUID seller, String sellerName, ItemStack item, double price, long createdAtMs) {
            this.id = id;
            this.seller = seller;
            this.sellerName = sellerName;
            this.item = item;
            this.price = price;
            this.createdAtMs = createdAtMs;
        }
    }

    private static final class TraderProfile {
        int completedSales;
        double totalVolume;
        int offlineSales;
        double offlineEarned;
    }
}
