# GrandLandFleaMarket (`v1.8.7`)

Tarkov-style **persistent, property-backed Player Flea Market** for Paper (`1.21+` / `26.2+`, pure Java 17 / Paper API + Vault + GriefDefender, zero NMS).

## Features
- **Unlimited Permanent Property-Backed Listings:** Listings **never expire** as long as the seller owns at least one active GriefDefender claim (`require-property: true`). If a seller abandons all land, listings pause safely (hidden from buyers, reclaimable via `/flea my`). Way-overpriced (`>2×` market) items unsold for `10d` auto-return to `/flea pickup`; losing all land for `14d` auto-liquidates shop-sellable items at `85%` `/sell` value and preserves rare items in `/flea pickup`.
- **Catalog Stacking & Partial-Stack FIFO Buying:**
  - Main catalog stacks identical item types into 1 clean slot sorted **cheapest per unit first**.
  - Click any item to view offers pooled by exact unit price (FIFO): **Left-Click** buys the full stack, **Right-Click** buys **1 item**, and **Shift + Left-Click** buys **any custom amount**.
- **Atomic Set Listings (`/flea sellset`):**
  - Bundle **`2–9` items** as a single atomic listing via `/flea sellset <price> [name]` or the **Set Builder GUI** (with automatic armor-set naming).
  - Buyers can inspect every piece read-only before purchasing and must buy the complete bundle (`0%` tax when every item in the set is `✔ Found in Raid`!).
- **Bulk Auto-Price Sell GUI (`/flea sell`) & Rarity-Scaled FiR Gear Pricing:**
  - 2-step Drop Box → Price Review GUI with **supply-share anti-bait filtering**, gentle **`1%` undercut**, **safe upward readjustment**, material-tier multi-enchant gear & book math, player `/xpbottle` XP scaling, batch `±%` adjustment, and an anti-scam `/sell` safety floor.
  - **Rarity-Scaled `✔ Found in Raid` Gear Auto-Pricing (`v1.8.5+`):** Scales uneditable FiR enchanted gear by `grandlandextraction:fir_rarity` (`COMMON 0.18×`, `UNCOMMON 0.30×` + `0.10×` Mending bonus, `RARE 0.65×`, `EPIC 1.50×`, `LEGENDARY 2.25×`, `ULTIMATE 3.50×`) and `fir_set` Raid Set overrides (`RARE 0.85×`, `EPIC 1.85×`, `LEGENDARY 2.75×`, `ULTIMATE 4.25×`), while keeping normal editable non-FiR gear at `1.00×`.
  - **`/flea my` Live Audit & Editing:** **Right-Click any listing** to edit its price in place, **Right-Click the Gold Block** for a full price audit report, or **Left-Click the Gold Block (`↻ Auto-Reprice`)** to reprice undercut, stale, or overpriced listings in 1 click (ignoring your own overpriced listing when you're the sole seller).
- **`✔ Found in Raid` Integration (`0%` Tax!) & Extraction Keys:**
  - Standard player sales carry a **`5%` sale tax** (keeping physical `/warp market` chest shops at `0%` tax competitive).
  - **`✔ Found in Raid` items** (raid gear, Themed Sets, Mythic Elytras, Maces, Spears, unused Extraction Keys & unclaimed Mount Bridles) sell **tax-free (`0%`)** on `/flea` (`Found in Raid` category & `/flea fir`).
  - **Partially-used Extraction Keys (`v1.8.4+`):** Tradeable on `/flea` (`5%` tax, non-FiR), categorized & labeled separately by remaining charges `(<uses>/<max> uses)` and auto-priced proportionally (`uses / max`).
- **Search, Categories & Lore Matching:**
  - `10` category tabs (`All Items`, **`Found in Raid`**, `Weapons & Tools`, `Armor & Elytra`, `Enchanted Books`, `Ores & Resources`, `Building Blocks`, `Redstone & Automation`, `Potions & Food`, `Misc & Collectibles`).
  - `/flea search <term>` matches **item names, custom display names, enchantments, and stripped lore** — search by **Set Name** or **Rarity** (e.g., `/flea search cinderborn`, `/flea search legendary`, `/flea search ultimate`).
  - `4` sort modes (`Lowest Unit Price`, `Lowest Price`, `Highest Price`, `Newest`).
- **Trader Rep, Crafting QoL, Offline Earnings & Pickup Box:** Instant Vault payouts with login earnings summaries, Trader Rep tracking (`+1 ★ Rep` per `5` sales), `/flea pickup` for returned/overflow items, and a built-in **`9 Rotten Flesh → 1 Leather`** `3×3` crafting recipe (auto-unlocked in recipe books on join).
- **100% Java & Bedrock Friendly:** Clean 54-slot chest GUI with zero NMS or client mods required.

## Commands
- `/flea` *(aliases `/fm`, `/fmarket`, `/fleamarket`)* — Open the Flea Market catalog GUI
- `/flea fir` *(aliases `raid`, `foundinraid`)* — Filter directly to **`✔ Found in Raid`** listings (`0%` tax!)
- `/flea sell` — Open the **Bulk Auto-Price Sell GUI**
- `/flea sell <price>` — Quick-list the held item/stack (`k`/`m` shorthand supported)
- `/flea sellset <price> [name]` — Bundle `2–9` items as an atomic set listing
- `/flea search <term>` — Search item names, enchantments, **Set Names**, and **Rarities**
- `/flea seller <player>` — Browse a specific player's listings
- `/flea my` — Manage/cancel listings, Right-Click to edit price, Gold Block audit & **`↻ Auto-Reprice`**
- `/flea pickup` — Claim returned items from your Pickup Box
- `/flea rep` — Check Trader Rep, active listings & total volume sold
- `/flea reload` *(Admin)* — Reload `config.yml` live

## Build
```bash
node build.mjs
```
Produces `dist/GrandLandFleaMarket-1.8.6.jar`.
