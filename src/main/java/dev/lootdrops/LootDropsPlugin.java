package dev.lootdrops;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.SoundCategory;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.Barrel;
import org.bukkit.block.BlockFace;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * Loot drops: a barrel on a 3x3 obsidian platform with a large mystical particle aura and a beacon sound.
 * Everything (center, radius, intervals, loot) is editable through the /lootdrop GUI.
 * The coordinates are revealed step by step in chat: X, then Z, then Y.
 */
public final class LootDropsPlugin extends JavaPlugin implements Listener, TabExecutor {

    private static final String ADMIN = "lootdrops.admin";
    private static final int REVEAL_STEPS = 3;
    private static final Particle.DustOptions PURPLE = new Particle.DustOptions(Color.fromRGB(160, 32, 240), 1.3f);
    private static final Particle.DustTransition MYSTIC =
            new Particle.DustTransition(Color.fromRGB(170, 40, 255), Color.fromRGB(60, 220, 255), 1.2f);

    private enum Kind { MAIN, LOOT }

    private static final class Holder implements InventoryHolder {
        private final Kind kind;
        private Inventory inventory;

        private Holder(Kind kind) {
            this.kind = kind;
        }

        @Override
        public Inventory getInventory() {
            return inventory;
        }
    }

    private static final class Drop {
        private int id;
        private String world;
        private int x;       // barrel position
        private int y;
        private int z;
        private int lowY;    // y of the obsidian platform (barrel y - 1)
        private int step;    // 0..3 coordinates revealed
        private long nextRevealAt;
    }

    // settings stored in data.yml (editable in the GUI)
    private String worldName;
    private double centerX;
    private double centerZ;
    private int radius;
    private int autoMinutes;
    private int revealMinutes;
    private int nextId = 1;
    private long nextAutoAt = 0L;
    private final List<ItemStack> loot = new ArrayList<>();
    private final List<Drop> drops = new ArrayList<>();

    private final Random random = new Random();
    private File dataFile;
    private double phase = 0;
    private int effectTick = 0;

    // ------------------------------------------------------------------ lifecycle

    @Override
    public void onEnable() {
        saveDefaultConfig();
        dataFile = new File(getDataFolder(), "data.yml");
        loadData();
        Bukkit.getPluginManager().registerEvents(this, this);
        var command = getCommand("lootdrop");
        if (command != null) {
            command.setExecutor(this);
            command.setTabCompleter(this);
        }
        Bukkit.getScheduler().runTaskTimer(this, this::tick, 40L, 20L);
        Bukkit.getScheduler().runTaskTimer(this, this::effects, 40L, 4L);
    }

    @Override
    public void onDisable() {
        saveData();
    }

    // ------------------------------------------------------------------ data

    private void loadData() {
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(dataFile);
        worldName = yaml.getString("world");
        if (worldName == null || Bukkit.getWorld(worldName) == null) {
            World first = Bukkit.getWorlds().get(0);
            worldName = first.getName();
            centerX = first.getSpawnLocation().getX();
            centerZ = first.getSpawnLocation().getZ();
        } else {
            centerX = yaml.getDouble("center.x");
            centerZ = yaml.getDouble("center.z");
        }
        radius = yaml.getInt("radius", getConfig().getInt("defaults.radius", 500));
        autoMinutes = yaml.getInt("auto-interval-minutes", getConfig().getInt("defaults.auto-interval-minutes", 30));
        revealMinutes = yaml.getInt("reveal-interval-minutes", getConfig().getInt("defaults.reveal-interval-minutes", 10));
        nextId = yaml.getInt("next-id", 1);

        loot.clear();
        for (String encoded : yaml.getStringList("loot")) {
            try {
                loot.add(ItemStack.deserializeBytes(Base64.getDecoder().decode(encoded)));
            } catch (Exception exception) {
                getLogger().warning("Skipped an unreadable loot item: " + exception.getMessage());
            }
        }

        drops.clear();
        for (String line : yaml.getStringList("drops")) {
            try {
                String[] p = line.split(";");
                Drop drop = new Drop();
                drop.id = Integer.parseInt(p[0]);
                drop.world = p[1];
                drop.x = Integer.parseInt(p[2]);
                drop.y = Integer.parseInt(p[3]);
                drop.z = Integer.parseInt(p[4]);
                drop.lowY = Integer.parseInt(p[5]);
                drop.step = Integer.parseInt(p[6]);
                drop.nextRevealAt = Long.parseLong(p[7]);
                drops.add(drop);
            } catch (Exception exception) {
                getLogger().warning("Skipped an unreadable drop entry: " + line);
            }
        }
    }

    private void saveData() {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("world", worldName);
        yaml.set("center.x", centerX);
        yaml.set("center.z", centerZ);
        yaml.set("radius", radius);
        yaml.set("auto-interval-minutes", autoMinutes);
        yaml.set("reveal-interval-minutes", revealMinutes);
        yaml.set("next-id", nextId);
        List<String> encoded = new ArrayList<>();
        for (ItemStack item : loot) {
            encoded.add(Base64.getEncoder().encodeToString(item.serializeAsBytes()));
        }
        yaml.set("loot", encoded);
        List<String> lines = new ArrayList<>();
        for (Drop d : drops) {
            lines.add(String.join(";", String.valueOf(d.id), d.world, String.valueOf(d.x), String.valueOf(d.y),
                    String.valueOf(d.z), String.valueOf(d.lowY), String.valueOf(d.step), String.valueOf(d.nextRevealAt)));
        }
        yaml.set("drops", lines);
        try {
            getDataFolder().mkdirs();
            yaml.save(dataFile);
        } catch (IOException exception) {
            getLogger().severe("Could not save data.yml: " + exception.getMessage());
        }
    }

    // ------------------------------------------------------------------ messages

    private Component comp(String text) {
        return LegacyComponentSerializer.legacyAmpersand().deserialize(text);
    }

    private Component label(String text) {
        return comp(text).decoration(TextDecoration.ITALIC, false);
    }

    private String fmt(String path, String... replacements) {
        String text = getConfig().getString("messages." + path, path);
        for (int i = 0; i + 1 < replacements.length; i += 2) {
            text = text.replace(replacements[i], replacements[i + 1]);
        }
        return text;
    }

    private void tell(CommandSender sender, String path, String... replacements) {
        if (sender != null) {
            sender.sendMessage(comp(fmt(path, replacements)));
        }
    }

    private void broadcast(String path, String... replacements) {
        Bukkit.broadcast(comp(fmt(path, replacements)));
    }

    // ------------------------------------------------------------------ main loop

    private void tick() {
        long now = System.currentTimeMillis();
        boolean changed = false;

        if (autoMinutes > 0) {
            if (nextAutoAt == 0L) {
                nextAutoAt = now + autoMinutes * 60_000L;
            }
            if (now >= nextAutoAt) {
                nextAutoAt = now + autoMinutes * 60_000L;
                if (drops.size() < getConfig().getInt("max-active-drops", 5)) {
                    spawnDrop(null);
                }
            }
        }

        Iterator<Drop> iterator = drops.iterator();
        while (iterator.hasNext()) {
            Drop drop = iterator.next();
            World world = Bukkit.getWorld(drop.world);
            if (world == null) {
                continue;
            }
            if (world.isChunkLoaded(drop.x >> 4, drop.z >> 4)) {
                Block block = world.getBlockAt(drop.x, drop.y, drop.z);
                boolean gone = block.getType() != Material.BARREL;
                boolean empty = !gone && block.getState() instanceof Barrel barrel && isEmpty(barrel.getInventory());
                if (gone || empty) {
                    if (empty) {
                        clearBlocks(world, drop);
                        broadcast("looted", "%id%", String.valueOf(drop.id));
                    }
                    iterator.remove();
                    changed = true;
                    continue;
                }
            }
            if (drop.step < REVEAL_STEPS && now >= drop.nextRevealAt) {
                drop.step++;
                drop.nextRevealAt = now + revealMinutes * 60_000L;
                announceReveal(drop);
                changed = true;
            }
        }
        if (changed) {
            saveData();
        }
    }

    private boolean isEmpty(Inventory inventory) {
        for (ItemStack item : inventory.getContents()) {
            if (item != null && !item.getType().isAir()) {
                return false;
            }
        }
        return true;
    }

    private void announceReveal(Drop drop) {
        String unknown = fmt("unknown");
        broadcast(drop.step >= REVEAL_STEPS ? "fully-revealed" : "reveal",
                "%id%", String.valueOf(drop.id),
                "%x%", drop.step >= 1 ? String.valueOf(drop.x) : unknown,
                "%z%", drop.step >= 2 ? String.valueOf(drop.z) : unknown,
                "%y%", drop.step >= 3 ? String.valueOf(drop.y) : unknown,
                "%step%", String.valueOf(drop.step),
                "%steps%", String.valueOf(REVEAL_STEPS),
                "%world%", drop.world);
    }

    private void clearBlocks(World world, Drop drop) {
        world.getBlockAt(drop.x, drop.y, drop.z).setType(Material.AIR, false);
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                Block platform = world.getBlockAt(drop.x + dx, drop.lowY, drop.z + dz);
                if (platform.getType() == Material.OBSIDIAN) {
                    platform.setType(Material.AIR, false);
                }
            }
        }
    }

    private int removeAllDrops() {
        int count = 0;
        for (Drop drop : drops) {
            World world = Bukkit.getWorld(drop.world);
            if (world != null && world.isChunkLoaded(drop.x >> 4, drop.z >> 4)) {
                clearBlocks(world, drop);
            }
            count++;
        }
        drops.clear();
        saveData();
        return count;
    }

    // ------------------------------------------------------------------ particles and sound

    private float soundVolume() {
        double range = Math.max(1.0, getConfig().getDouble("sound.range-blocks", 10.0));
        return (float) Math.min(4.0, range / 16.0);   // volume 1.0 is audible up to 16 blocks
    }

    private void effects() {
        if (drops.isEmpty()) {
            return;
        }
        phase += 0.4;
        effectTick++;
        boolean particles = getConfig().getBoolean("particles", true);
        boolean sound = getConfig().getBoolean("sound.enabled", true);
        long soundEvery = Math.max(1, getConfig().getLong("sound.interval-ticks", 80L) / 4);
        double aura = Math.max(1.5, getConfig().getDouble("aura-radius", 3.5));

        for (Drop drop : drops) {
            World world = Bukkit.getWorld(drop.world);
            if (world == null || !world.isChunkLoaded(drop.x >> 4, drop.z >> 4)) {
                continue;
            }
            double cx = drop.x + 0.5;
            double cy = drop.y + 0.1;
            double cz = drop.z + 0.5;

            if (sound && effectTick % soundEvery == 0) {
                world.playSound(new Location(world, cx, cy, cz), Sound.BLOCK_BEACON_AMBIENT,
                        SoundCategory.BLOCKS, soundVolume(), 1.0f);
            }
            if (!particles) {
                continue;
            }
            boolean near = false;
            for (Player player : world.getPlayers()) {
                Location location = player.getLocation();
                double dx = location.getX() - cx;
                double dy = location.getY() - cy;
                double dz = location.getZ() - cz;
                if (dx * dx + dy * dy + dz * dz < 40 * 40) {
                    near = true;
                    break;
                }
            }
            if (!near) {
                continue;
            }

            // large outer purple ring, wobbling up and down
            int outer = 20;
            for (int i = 0; i < outer; i++) {
                double angle = phase + i * (Math.PI * 2 / outer);
                double lift = 0.8 + 0.7 * Math.sin(phase * 1.5 + i * 0.6);
                world.spawnParticle(Particle.DUST, cx + Math.cos(angle) * aura, cy + lift,
                        cz + Math.sin(angle) * aura, 1, 0, 0, 0, 0, PURPLE);
            }
            // smaller counter-rotating ring of sparks
            int middle = 10;
            for (int i = 0; i < middle; i++) {
                double angle = -phase * 1.3 + i * (Math.PI * 2 / middle);
                world.spawnParticle(Particle.END_ROD, cx + Math.cos(angle) * (aura * 0.6),
                        cy + 1.4 + 0.3 * Math.sin(phase * 2 + i), cz + Math.sin(angle) * (aura * 0.6), 1, 0, 0, 0, 0);
            }
            // two rising helix strands in the middle
            for (int strand = 0; strand < 2; strand++) {
                for (int i = 0; i < 8; i++) {
                    double height = i * 0.55;
                    double angle = phase * 1.6 + height * 1.8 + strand * Math.PI;
                    world.spawnParticle(Particle.DUST_COLOR_TRANSITION, cx + Math.cos(angle) * 0.9,
                            cy + height, cz + Math.sin(angle) * 0.9, 1, 0, 0, 0, 0, MYSTIC);
                }
            }
            if (effectTick % 3 == 0) {
                world.spawnParticle(Particle.ENCHANT, cx, cy + 1.8, cz, 24, aura * 0.5, 0.8, aura * 0.5, 0.6);
            }
        }
    }

    // ------------------------------------------------------------------ spawning

    private void spawnDrop(CommandSender requester) {
        World world = Bukkit.getWorld(worldName);
        if (world == null) {
            tell(requester, "world-missing");
            return;
        }
        if (world.getEnvironment() != World.Environment.NORMAL) {
            tell(requester, "wrong-world-type");
            return;
        }
        if (loot.isEmpty()) {
            tell(requester, "loot-empty");
            return;
        }
        tell(requester, "spawn-started");
        attemptSpawn(world, 20, requester);
    }

    private void attemptSpawn(World world, int attemptsLeft, CommandSender requester) {
        if (attemptsLeft <= 0) {
            tell(requester, "no-location");
            return;
        }
        int minY = Math.max(world.getMinHeight() + 6, getConfig().getInt("min-y", -64));
        int maxY = Math.min(world.getMaxHeight() - 6, getConfig().getInt("max-y", 320));
        if (maxY <= minY) {
            tell(requester, "no-location");
            return;
        }
        double minRadius = Math.max(0, Math.min(getConfig().getDouble("min-radius", 0), radius - 1));
        double distance = minRadius + Math.sqrt(random.nextDouble()) * (radius - minRadius);
        double angle = random.nextDouble() * Math.PI * 2;
        int x = (int) Math.floor(centerX + Math.cos(angle) * distance);
        int z = (int) Math.floor(centerZ + Math.sin(angle) * distance);
        int y = minY + random.nextInt(maxY - minY + 1);

        Set<Long> seen = new LinkedHashSet<>();
        List<CompletableFuture<?>> loading = new ArrayList<>();
        for (int cxk = (x - 2) >> 4; cxk <= (x + 2) >> 4; cxk++) {
            for (int czk = (z - 2) >> 4; czk <= (z + 2) >> 4; czk++) {
                if (seen.add(((long) cxk << 32) ^ (czk & 0xFFFFFFFFL))) {
                    loading.add(world.getChunkAtAsync(cxk, czk));
                }
            }
        }
        CompletableFuture.allOf(loading.toArray(new CompletableFuture[0]))
                .thenRun(() -> Bukkit.getScheduler().runTask(this, () -> {
                    Drop drop = tryPlace(world, x, y, z);
                    if (drop == null) {
                        attemptSpawn(world, attemptsLeft - 1, requester);
                    } else {
                        announceSpawn(world, drop);
                    }
                }));
    }

    /**
     * Builds a 3x3 obsidian platform with the barrel in the middle of it and turns the rest of the
     * surrounding 3x3x3 cube into air (so it also works inside solid rock or caves).
     */
    private Drop tryPlace(World world, int x, int y, int z) {
        if (!world.getWorldBorder().isInside(new Location(world, x - 1, y, z - 1))
                || !world.getWorldBorder().isInside(new Location(world, x + 1, y, z + 1))) {
            return null;
        }
        // do not build next to water or lava, it would flood the room
        for (int dx = -2; dx <= 2; dx++) {
            for (int dy = -2; dy <= 2; dy++) {
                for (int dz = -2; dz <= 2; dz++) {
                    if (world.getBlockAt(x + dx, y + dy, z + dz).isLiquid()) {
                        return null;
                    }
                }
            }
        }

        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                world.getBlockAt(x + dx, y - 1, z + dz).setType(Material.OBSIDIAN, false);
                world.getBlockAt(x + dx, y, z + dz).setType(Material.AIR, false);
                world.getBlockAt(x + dx, y + 1, z + dz).setType(Material.AIR, false);
            }
        }

        org.bukkit.block.data.type.Barrel data =
                (org.bukkit.block.data.type.Barrel) Material.BARREL.createBlockData();
        data.setFacing(BlockFace.UP);
        data.setOpen(false);
        Block block = world.getBlockAt(x, y, z);
        block.setBlockData(data, false);

        Barrel named = (Barrel) block.getState();
        named.customName(label("&5&lMysterious Loot Drop"));
        named.update();
        Barrel filled = (Barrel) block.getState();
        Inventory inventory = filled.getInventory();
        List<Integer> slots = new ArrayList<>();
        for (int i = 0; i < inventory.getSize(); i++) {
            slots.add(i);
        }
        Collections.shuffle(slots, random);
        for (int i = 0; i < loot.size() && i < slots.size(); i++) {
            inventory.setItem(slots.get(i), loot.get(i).clone());
        }

        Drop drop = new Drop();
        drop.id = nextId++;
        drop.world = world.getName();
        drop.x = x;
        drop.y = y;
        drop.z = z;
        drop.lowY = y - 1;
        drop.step = 0;
        drop.nextRevealAt = System.currentTimeMillis() + revealMinutes * 60_000L;
        drops.add(drop);
        saveData();
        return drop;
    }

    private void announceSpawn(World world, Drop drop) {
        if (getConfig().getBoolean("spawn-effects", true)) {
            Location location = new Location(world, drop.x + 0.5, drop.y + 0.5, drop.z + 0.5);
            world.playSound(location, Sound.BLOCK_BEACON_ACTIVATE, SoundCategory.BLOCKS, soundVolume(), 0.6f);
        }
        broadcast("spawned", "%id%", String.valueOf(drop.id), "%world%", world.getName(),
                "%minutes%", String.valueOf(revealMinutes),
                "%center_x%", String.valueOf((int) centerX), "%center_z%", String.valueOf((int) centerZ),
                "%radius%", String.valueOf(radius));
    }

    // ------------------------------------------------------------------ GUI

    private ItemStack button(Material material, String name, String... lore) {
        ItemStack item = new ItemStack(material);
        ItemMeta meta = item.getItemMeta();
        meta.displayName(label(name));
        List<Component> lines = new ArrayList<>();
        for (String line : lore) {
            lines.add(label(line));
        }
        meta.lore(lines);
        item.setItemMeta(meta);
        return item;
    }

    private String formatTime(long millis) {
        long seconds = Math.max(0, millis / 1000);
        return String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60);
    }

    private void fillMain(Inventory inventory) {
        ItemStack filler = new ItemStack(Material.BLACK_STAINED_GLASS_PANE);
        ItemMeta fillerMeta = filler.getItemMeta();
        fillerMeta.displayName(Component.text(" "));
        filler.setItemMeta(fillerMeta);
        for (int i = 0; i < inventory.getSize(); i++) {
            inventory.setItem(i, filler);
        }

        inventory.setItem(10, button(Material.ENDER_CHEST, "&d&lSpawn Loot Drop",
                "&7Spawns a drop at a random spot within",
                "&f" + radius + " &7blocks of the center, at any height.",
                loot.isEmpty() ? "&cThe loot is empty!" : "&eClick to spawn"));
        inventory.setItem(11, button(Material.CHEST, "&6&lEdit Loot",
                "&7Items in the loot: &f" + loot.size() + " &8(max. 27)",
                "&eClick to open the loot editor"));

        long untilNext = nextAutoAt - System.currentTimeMillis();
        inventory.setItem(12, button(Material.CLOCK, "&b&lAuto-Spawn Interval",
                "&7Current: &f" + (autoMinutes == 0 ? "Off" : autoMinutes + " min"),
                autoMinutes > 0 && nextAutoAt > 0 ? "&7Next drop in: &f" + formatTime(untilNext) : "&7Automatic drops are off",
                "&eLeft-click: +5 min  &8| &eRight-click: -5 min",
                "&eShift-click: +/-1 min",
                "&7Set to 0 to turn it off."));
        inventory.setItem(13, button(Material.REPEATER, "&a&lReveal Interval",
                "&7Current: &f" + revealMinutes + " min",
                "&7Time between revealing X, Z and Y.",
                "&eLeft-click: +1 min  &8| &eRight-click: -1 min",
                "&eShift-click: +/-5 min"));
        inventory.setItem(14, button(Material.COMPASS, "&e&lRadius",
                "&7Current: &f" + radius + " blocks",
                "&eLeft-click: +50  &8| &eRight-click: -50",
                "&eShift-click: +/-10"));
        inventory.setItem(15, button(Material.LODESTONE, "&c&lSet Center",
                "&7World: &f" + worldName,
                "&7X: &f" + (int) centerX + " &7Z: &f" + (int) centerZ,
                "&eClick to use your current position"));

        List<String> active = new ArrayList<>();
        active.add("&7Active drops: &f" + drops.size());
        for (int i = 0; i < drops.size() && i < 5; i++) {
            Drop d = drops.get(i);
            active.add("&8- &7#" + d.id + " &8(&7" + d.step + "/" + REVEAL_STEPS + " revealed&8)");
        }
        active.add("&eShift-click to remove all");
        inventory.setItem(16, button(Material.OBSIDIAN, "&5&lActive Drops", active.toArray(new String[0])));
    }

    private void openMain(Player player) {
        Holder holder = new Holder(Kind.MAIN);
        Inventory inventory = Bukkit.createInventory(holder, 27, label("&5&lLoot Drops"));
        holder.inventory = inventory;
        fillMain(inventory);
        player.openInventory(inventory);
    }

    private void openEditor(Player player) {
        Holder holder = new Holder(Kind.LOOT);
        Inventory inventory = Bukkit.createInventory(holder, 27, label("&6&lLoot Editor &8(max. 27, close to save)"));
        holder.inventory = inventory;
        for (int i = 0; i < loot.size() && i < 27; i++) {
            inventory.setItem(i, loot.get(i).clone());
        }
        player.openInventory(inventory);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onClick(InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder() instanceof Holder holder)
                || !(event.getWhoClicked() instanceof Player player)) {
            return;
        }
        if (!player.hasPermission(ADMIN)) {
            event.setCancelled(true);
            return;
        }
        if (holder.kind == Kind.LOOT) {
            return; // free editing
        }
        event.setCancelled(true);
        if (event.getRawSlot() < 0 || event.getRawSlot() >= event.getView().getTopInventory().getSize()) {
            return;
        }

        int direction = event.isLeftClick() ? 1 : -1;
        boolean shift = event.isShiftClick();
        switch (event.getRawSlot()) {
            case 10 -> Bukkit.getScheduler().runTask(this, () -> {
                player.closeInventory();
                spawnDrop(player);
            });
            case 11 -> Bukkit.getScheduler().runTask(this, () -> openEditor(player));
            case 12 -> {
                autoMinutes = Math.max(0, Math.min(1440, autoMinutes + direction * (shift ? 1 : 5)));
                nextAutoAt = autoMinutes > 0 ? System.currentTimeMillis() + autoMinutes * 60_000L : 0L;
                saveData();
            }
            case 13 -> {
                revealMinutes = Math.max(1, Math.min(240, revealMinutes + direction * (shift ? 5 : 1)));
                saveData();
            }
            case 14 -> {
                radius = Math.max(10, Math.min(10000, radius + direction * (shift ? 10 : 50)));
                saveData();
            }
            case 15 -> {
                Location location = player.getLocation();
                worldName = location.getWorld().getName();
                centerX = location.getX();
                centerZ = location.getZ();
                saveData();
                tell(player, "center-set", "%x%", String.valueOf((int) centerX),
                        "%z%", String.valueOf((int) centerZ), "%world%", worldName);
            }
            case 16 -> {
                if (shift) {
                    tell(player, "removed-all", "%count%", String.valueOf(removeAllDrops()));
                }
            }
            default -> { }
        }
        fillMain(holder.inventory);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDrag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder() instanceof Holder holder && holder.kind == Kind.MAIN) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onClose(InventoryCloseEvent event) {
        if (!(event.getInventory().getHolder() instanceof Holder holder) || holder.kind != Kind.LOOT
                || !(event.getPlayer() instanceof Player player) || !player.hasPermission(ADMIN)) {
            return;
        }
        loot.clear();
        for (ItemStack item : event.getInventory().getContents()) {
            if (item != null && !item.getType().isAir()) {
                loot.add(item.clone());
            }
        }
        saveData();
        tell(player, "loot-saved", "%count%", String.valueOf(loot.size()));
    }

    // ------------------------------------------------------------------ command

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission(ADMIN)) {
            tell(sender, "no-permission");
            return true;
        }
        if (args.length >= 1 && args[0].equalsIgnoreCase("reload")) {
            reloadConfig();
            tell(sender, "reloaded");
            return true;
        }
        if (args.length >= 1 && args[0].equalsIgnoreCase("spawn")) {
            spawnDrop(sender);
            return true;
        }
        if (!(sender instanceof Player player)) {
            tell(sender, "player-only");
            return true;
        }
        openMain(player);
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        List<String> result = new ArrayList<>();
        if (args.length == 1 && sender.hasPermission(ADMIN)) {
            for (String option : List.of("spawn", "reload")) {
                if (option.startsWith(args[0].toLowerCase(Locale.ROOT))) {
                    result.add(option);
                }
            }
        }
        return result;
    }
}
