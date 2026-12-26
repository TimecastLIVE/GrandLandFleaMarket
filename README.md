# GrandLandFleaMarket (`v1.7.3`)

Tarkov-style **persistent, property-backed Player Flea Market** for Paper (`1.21+` / `26.2+`, pure Java 17 / Paper API + Vault + GriefDefender, zero NMS).

## Features
- **Unlimited Permanent Property-Backed Listings:** Listings **never expire** as long as the seller owns at least one active GriefDefender claim (`require-property: true`). If a seller abandons all land, listings pause safely (hidden from buyers, reclaimable via `/flea my`). Way-overpriced (`>2×` market) items unsold for `10d` auto-return to `/flea pickup`; losing all land for `14d` auto-liquidates shop-sellable items at `85%` `/sell` value and preserves rare items in `/flea pickup`.
- **Catalog Stacking & Partial-Stack FIFO Buying:**
  - Main catalog stacks identical item types into 1 clean slot sorted **cheapest per unit first**.
  - Click any item to view offers pooled by exact unit price (FIFO): **Left-Click** buys the full stack, **Right-Click** buys **1 item**, and **Shift + Left-Click** buys **any custom amount**.
- **Bulk Auto-Price Sell GUI (`/flea sell`):**
  - 2-step Drop Box → Price Review GUI with auto-undercutting against live `/flea` and `/vendor` prices, multi-enchant book/gear math, player `/xpbottle` XP scaling, batch `±%` adjustment, and an anti-scam `/sell` safety floor.
  - **`/flea my`** highlights undercut/stale offers with a **1-click `↻ Auto-Reprice`** button + login nudges.
- **`✔ Found in Raid` Integration (`0%` Tax!):**
  - Standard player sales carry a **`5%` sale tax** (keeping physical `/warp market` chest shops at `0%` tax competitive).
  - **`✔ Found in Raid` items** (detected via `grandlandextraction:found_in_raid` PDC tag with lore fallback) sell **tax-free (`0%`)** on `/flea` — including raid gear, Themed Sets, Mythic Elytras, Maces, Spears, and unclaimed Mount Bridles!
  - Dedicated **`Found in Raid` (`FiR`) category** and **`/flea fir`** shortcut.
- **Search, Categories & Lore Matching:**
  - `10` category tabs (`All Items`, **`Found in Raid`**, `Weapons & Tools`, `Armor & Elytra`, `Enchanted Books`, `Ores & Resources`, `Building Blocks`, `Redstone & Automation`, `Potions & Food`, `Misc & Collectibles`).
  - `/flea search <term>` matches **item names, custom display names, enchantments, and stripped lore** — search by **Set Name** or **Rarity** (e.g., `/flea search cinderborn`, `/flea search legendary`, `/flea search ultimate`).
  - `4` sort modes (`Lowest Unit Price`, `Lowest Price`, `Highest Price`, `Newest`).
- **Trader Rep, Offline Earnings & Pickup Box:** Instant Vault payouts with login earnings summaries, Trader Rep tracking (`+1 ★ Rep` per `5` sales), and `/flea pickup` for returned/overflow items.
- **100% Java & Bedrock Friendly:** Clean 54-slot chest GUI with zero NMS or client mods required.

## Commands
- `/flea` *(aliases `/fm`, `/fmarket`, `/fleamarket`)* — Open the Flea Market catalog GUI
- `/flea fir` *(aliases `raid`, `foundinraid`)* — Filter directly to **`✔ Found in Raid`** listings (`0%` tax!)
- `/flea sell` — Open the **Bulk Auto-Price Sell GUI**
- `/flea sell <price>` — Quick-list the held item/stack (`k`/`m` shorthand supported)
- `/flea search <term>` — Search item names, enchantments, **Set Names**, and **Rarities**
- `/flea seller <player>` — Browse a specific player's listings
- `/flea my` — Manage/cancel listings & 1-click **`↻ Auto-Reprice`**
- `/flea pickup` — Claim returned items from your Pickup Box
- `/flea rep` — Check Trader Rep, active listings & total volume sold
- `/flea reload` *(Admin)* — Reload `config.yml` live

## Build
```bash
node build.mjs
```
