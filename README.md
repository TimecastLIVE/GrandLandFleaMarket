# GrandLandFleaMarket

Tarkov-style **persistent, property-backed Player Flea Market** for Paper (`1.20.4+` / `26.2`, pure Java 17 / Paper API + Vault + GriefDefender, zero NMS).

## Features
- **Permanent Property-Backed Listings:** Listings **never expire** as long as the seller owns at least one active GriefDefender claim (`require-property: true`). If a seller abandons all land, their listings safely pause (hidden from buyers, reclaimable anytime via `/flea my`).
- **Tarkov Search, Categories & Smart Sorting:**
  - Instant search by item name, custom name, **or enchantments** (via GUI Search button or `/flea search <term>`).
  - 9 Category tabs (`All`, `Weapons & Tools`, `Armor`, `Enchanted Books`, `Ores & Resources`, `Blocks`, `Redstone`, `Potions & Food`, `Misc`).
  - 4 Sort modes (`Lowest Price`, `Lowest Unit Price`, `Highest Price`, `Newest`).
  - Filter by seller (`/flea seller <name>`) or view your own offers (`/flea my`).
- **Trader Rep & Slot Scaling:** Start with `5` Flea slots; every `5` completed sales grants `+1 Trader Rep` (`+2` bonus slots, up to `50` max).
- **Offline Earnings & Safe Pickup Box:** Instant Vault/CMI payouts with login earnings summaries and a Pickup Box (`/flea pickup`) if your inventory is full.
- **100% Java & Bedrock Friendly:** Clean 54-slot chest GUI with zero NMS or client mods required.

## Commands
- `/flea` *(aliases `/fm`, `/fmarket`, `/fleamarket`)* — Open the Flea Market GUI
- `/flea sell <price>` — List the item/stack in your hand (`k`/`m` shorthand supported)
- `/flea search <term>` — Search items & enchantments
- `/flea seller <player>` — Browse a specific player's listings
- `/flea my` — Manage or cancel your active listings
- `/flea pickup` — Claim any returned items from your Pickup Box
- `/flea rep` — Check your Trader Rep, slot cap & sales volume
- `/flea reload` *(Admin)* — Reload `config.yml` live

## Build
```bash
node build.mjs
```
