package dev.stashfinder;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.WorldBorder;
import org.bukkit.block.BlockState;
import org.bukkit.block.Chest;
import org.bukkit.block.Container;
import org.bukkit.block.ShulkerBox;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BlockStateMeta;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitRunnable;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;

/**
 * StashFinder
 *   /stash item [hand|<material>] [exact] [r:<blocks>] [owner:<player>] [world:<name>]
 *   /stash claims <player>
 *   /stash stop
 */
public final class StashFinder extends JavaPlugin implements TabExecutor {

    private static final int MAX_PENDING = 8;        // async chunk loads in flight at once
    private static final int MAX_SHOWN = 25;         // lines printed per result list
    private static final long MAX_CHUNKS = 400_000L; // safety cap
    private static final double HUGE_BORDER = 10_000; // above this, r:<blocks> is required

    private ScanTask scan;

    // GriefPrevention, hooked by reflection so there is no compile-time dependency
    private Object gpStore;
    private Method gpGetClaimAt;
    private Method gpGetClaims;
    private Method claimOwnerName;
    private Method claimLesser;
    private Method claimGreater;
    private Method claimArea;

    private record Hit(int x, int y, int z, Material type, int count, String owner) { }

    @Override
    public void onEnable() {
        PluginCommand cmd = getCommand("stash");
        if (cmd != null) {
            cmd.setExecutor(this);
            cmd.setTabCompleter(this);
        }
        hookGriefPrevention();
    }

    private void hookGriefPrevention() {
        Plugin gp = getServer().getPluginManager().getPlugin("GriefPrevention");
        if (gp == null || !gp.isEnabled()) {
            return;
        }
        try {
            gpStore = gp.getClass().getField("dataStore").get(gp);
            ClassLoader cl = gp.getClass().getClassLoader();
            Class<?> claimClass = Class.forName("me.ryanhamshire.GriefPrevention.Claim", true, cl);
            gpGetClaimAt = gpStore.getClass().getMethod("getClaimAt", Location.class, boolean.class, claimClass);
            claimOwnerName = claimClass.getMethod("getOwnerName");
            claimLesser = claimClass.getMethod("getLesserBoundaryCorner");
            claimGreater = claimClass.getMethod("getGreaterBoundaryCorner");
            claimArea = claimClass.getMethod("getArea");
            try {
                gpGetClaims = gpStore.getClass().getMethod("getClaims");
            } catch (NoSuchMethodException ignored) {
                gpGetClaims = null;
            }
            getLogger().info("Hooked into GriefPrevention.");
        } catch (Throwable t) {
            gpStore = null;
            getLogger().warning("Could not hook GriefPrevention (claim info disabled): " + t);
        }
    }

    private String ownerAt(Location loc) {
        if (gpStore == null) {
            return null;
        }
        try {
            Object claim = gpGetClaimAt.invoke(gpStore, loc, true, null);
            return claim == null ? null : (String) claimOwnerName.invoke(claim);
        } catch (Throwable t) {
            return null;
        }
    }

    // ------------------------------------------------------------------ commands

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 0) {
            help(sender);
            return true;
        }
        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "item" -> startScan(sender, args);
            case "claims" -> listClaims(sender, args);
            case "stop" -> {
                if (scan == null) {
                    msg(sender, "No scan is running.", NamedTextColor.GRAY);
                } else {
                    scan.stop();
                    scan = null;
                    msg(sender, "Scan stopped.", NamedTextColor.YELLOW);
                }
            }
            default -> help(sender);
        }
        return true;
    }

    private void help(CommandSender s) {
        msg(s, "/stash item [hand|<material>] [exact] [r:<blocks>] [owner:<player>] [world:<name>]", NamedTextColor.YELLOW);
        msg(s, "/stash claims <player>", NamedTextColor.YELLOW);
        msg(s, "/stash stop", NamedTextColor.YELLOW);
    }

    private static void msg(CommandSender s, String text, NamedTextColor color) {
        s.sendMessage(Component.text(text, color));
    }

    private static boolean isOption(String s) {
        String l = s.toLowerCase(Locale.ROOT);
        return l.equals("exact") || l.startsWith("r:") || l.startsWith("owner:") || l.startsWith("world:");
    }

    private static String dimension(World w) {
        return switch (w.getEnvironment()) {
            case NETHER -> "minecraft:the_nether";
            case THE_END -> "minecraft:the_end";
            default -> "minecraft:overworld";
        };
    }

    private static String tpCommand(World w, int x, int y, int z) {
        return "/execute in " + dimension(w) + " run tp @s " + x + " " + y + " " + z;
    }

    // ------------------------------------------------------------------ /stash item

    private void startScan(CommandSender sender, String[] args) {
        if (scan != null) {
            msg(sender, "A scan is already running. Use /stash stop first.", NamedTextColor.RED);
            return;
        }
        Player player = (sender instanceof Player pl) ? pl : null;

        boolean specGiven = args.length > 1 && !isOption(args[1]);
        String spec = specGiven ? args[1] : "hand";
        boolean exact = false;
        int radius = -1;
        String owner = null;
        World world = null;

        for (int i = specGiven ? 2 : 1; i < args.length; i++) {
            String t = args[i];
            String l = t.toLowerCase(Locale.ROOT);
            if (l.equals("exact")) {
                exact = true;
            } else if (l.startsWith("r:")) {
                try {
                    radius = Integer.parseInt(t.substring(2));
                } catch (NumberFormatException e) {
                    msg(sender, "Bad radius: " + t, NamedTextColor.RED);
                    return;
                }
            } else if (l.startsWith("owner:")) {
                owner = t.substring(6);
            } else if (l.startsWith("world:")) {
                world = Bukkit.getWorld(t.substring(6));
                if (world == null) {
                    msg(sender, "Unknown world: " + t.substring(6), NamedTextColor.RED);
                    return;
                }
            } else {
                msg(sender, "Unknown option: " + t, NamedTextColor.RED);
                return;
            }
        }

        Material mat;
        ItemStack exactStack = null;
        if (spec.equalsIgnoreCase("hand")) {
            if (player == null) {
                msg(sender, "From the console, give a material name (e.g. /stash item diamond_sword).", NamedTextColor.RED);
                return;
            }
            ItemStack hand = player.getInventory().getItemInMainHand();
            if (hand.getType().isAir()) {
                msg(sender, "Hold the stolen item in your main hand, or give a material name.", NamedTextColor.RED);
                return;
            }
            mat = hand.getType();
            if (exact) {
                exactStack = hand.clone();
                exactStack.setAmount(1);
            }
        } else {
            mat = Material.matchMaterial(spec);
            if (mat == null || mat.isAir() || !mat.isItem()) {
                msg(sender, "Unknown item: " + spec, NamedTextColor.RED);
                return;
            }
            if (exact) {
                msg(sender, "'exact' only works with 'hand' (it compares name, enchants and lore).", NamedTextColor.RED);
                return;
            }
        }

        if (world == null) {
            world = player != null ? player.getWorld() : Bukkit.getWorlds().get(0);
        }

        WorldBorder wb = world.getWorldBorder();
        double cx;
        double cz;
        double half;
        if (radius > 0) {
            Location base = (player != null && player.getWorld().equals(world)) ? player.getLocation() : wb.getCenter();
            cx = base.getX();
            cz = base.getZ();
            half = radius;
        } else if (wb.getSize() > HUGE_BORDER) {
            msg(sender, "World border is huge (" + (long) wb.getSize() + " blocks). Add r:<blocks> to scan around you.", NamedTextColor.RED);
            return;
        } else {
            cx = wb.getCenter().getX();
            cz = wb.getCenter().getZ();
            half = wb.getSize() / 2.0;
        }

        int minCX = Math.floorDiv((int) Math.floor(cx - half), 16);
        int maxCX = Math.floorDiv((int) Math.floor(cx + half), 16);
        int minCZ = Math.floorDiv((int) Math.floor(cz - half), 16);
        int maxCZ = Math.floorDiv((int) Math.floor(cz + half), 16);
        long total = (long) (maxCX - minCX + 1) * (long) (maxCZ - minCZ + 1);
        if (total > MAX_CHUNKS) {
            msg(sender, "Area too large (" + total + " chunks). Use a smaller r:<blocks>.", NamedTextColor.RED);
            return;
        }

        scan = new ScanTask(sender, world, mat, exactStack, owner, minCX, maxCX, minCZ, maxCZ, total);
        scan.runTaskTimer(this, 1L, 1L);
        msg(sender, "Scanning " + total + " chunks in " + world.getName() + " for "
                + (exactStack != null ? "exact " : "") + mat.name().toLowerCase(Locale.ROOT)
                + (owner != null ? " inside " + owner + "'s claims" : "") + " ...", NamedTextColor.GREEN);
    }

    private final class ScanTask extends BukkitRunnable {
        private final CommandSender sender;
        private final World world;
        private final Material mat;
        private final ItemStack exact;
        private final String ownerFilter;
        private final int minCZ;
        private final int maxCZ;
        private final long total;
        private int nextX;
        private int nextZ;
        private long submitted;
        private long finished;
        private long skipped;
        private int pending;
        private boolean stopped;
        private long lastProgress = System.currentTimeMillis();
        private final List<Hit> hits = new ArrayList<>();

        ScanTask(CommandSender sender, World world, Material mat, ItemStack exact, String ownerFilter,
                 int minCX, int maxCX, int minCZ, int maxCZ, long total) {
            this.sender = sender;
            this.world = world;
            this.mat = mat;
            this.exact = exact;
            this.ownerFilter = ownerFilter;
            this.minCZ = minCZ;
            this.maxCZ = maxCZ;
            this.total = total;
            this.nextX = minCX;
            this.nextZ = minCZ;
        }

        void stop() {
            stopped = true;
            try {
                cancel();
            } catch (IllegalStateException ignored) {
                // not scheduled
            }
        }

        @Override
        public void run() {
            if (stopped) {
                return;
            }
            while (pending < MAX_PENDING && submitted < total) {
                final int cx = nextX;
                final int cz = nextZ;
                if (++nextZ > maxCZ) {
                    nextZ = minCZ;
                    nextX++;
                }
                submitted++;
                pending++;
                world.getChunkAtAsync(cx, cz, false).whenComplete((chunk, err) ->
                        Bukkit.getScheduler().runTask(StashFinder.this, () -> handle(chunk, err)));
            }
            long now = System.currentTimeMillis();
            if (now - lastProgress > 10_000 && finished < total) {
                lastProgress = now;
                msg(sender, "Scanning... " + (finished * 100 / total) + "%", NamedTextColor.GRAY);
            }
        }

        private void handle(Chunk chunk, Throwable err) {
            if (stopped) {
                return;
            }
            pending--;
            finished++;
            if (chunk == null || err != null) {
                skipped++;
            } else {
                for (BlockState st : chunk.getTileEntities()) {
                    if (!(st instanceof Container cont)) {
                        continue;
                    }
                    Inventory inv = (cont instanceof Chest chest) ? chest.getBlockInventory() : cont.getInventory();
                    int count = countIn(inv, 0);
                    if (count <= 0) {
                        continue;
                    }
                    Location loc = st.getLocation();
                    String owner = ownerAt(loc);
                    if (ownerFilter != null && (owner == null || !owner.equalsIgnoreCase(ownerFilter))) {
                        continue;
                    }
                    hits.add(new Hit(loc.getBlockX(), loc.getBlockY(), loc.getBlockZ(), st.getType(), count, owner));
                }
            }
            if (finished >= total) {
                finish();
            }
        }

        /** Counts matching items, including ones inside shulker boxes. */
        private int countIn(Inventory inv, int depth) {
            int n = 0;
            for (ItemStack it : inv.getContents()) {
                if (it == null || it.getType().isAir()) {
                    continue;
                }
                boolean match = (exact != null) ? it.isSimilar(exact) : it.getType() == mat;
                if (match) {
                    n += it.getAmount();
                }
                if (depth == 0 && it.getItemMeta() instanceof BlockStateMeta bsm
                        && bsm.hasBlockState() && bsm.getBlockState() instanceof ShulkerBox box) {
                    n += countIn(box.getInventory(), 1);
                }
            }
            return n;
        }

        private void finish() {
            stop();
            if (scan == this) {
                scan = null;
            }
            hits.sort((a, b) -> Integer.compare(b.count(), a.count()));
            msg(sender, "Done: " + hits.size() + " container(s) hold it (" + (finished - skipped)
                    + " chunks scanned, " + skipped + " never generated).",
                    hits.isEmpty() ? NamedTextColor.YELLOW : NamedTextColor.GREEN);

            int shown = Math.min(hits.size(), MAX_SHOWN);
            for (int i = 0; i < shown; i++) {
                Hit h = hits.get(i);
                Component line = Component.text(h.count() + "x ", NamedTextColor.YELLOW)
                        .append(Component.text(h.type().name().toLowerCase(Locale.ROOT) + " ", NamedTextColor.GRAY))
                        .append(Component.text(h.x() + " " + h.y() + " " + h.z(), NamedTextColor.WHITE))
                        .append(Component.text(h.owner() == null ? "" : "  claim: " + h.owner(), NamedTextColor.AQUA))
                        .append(Component.text("  [TP]", NamedTextColor.GREEN)
                                .clickEvent(ClickEvent.runCommand(tpCommand(world, h.x(), h.y() + 1, h.z())))
                                .hoverEvent(HoverEvent.showText(Component.text("Teleport next to this container"))));
                sender.sendMessage(line);
            }
            if (hits.size() > shown) {
                msg(sender, "... and " + (hits.size() - shown) + " more. Narrow with owner:<player> or r:<blocks>.", NamedTextColor.GRAY);
            }
        }
    }

    // ------------------------------------------------------------------ /stash claims

    private void listClaims(CommandSender sender, String[] args) {
        if (args.length < 2) {
            help(sender);
            return;
        }
        if (gpStore == null || gpGetClaims == null) {
            msg(sender, "GriefPrevention isn't hooked, so claims can't be listed.", NamedTextColor.RED);
            return;
        }
        String name = args[1];
        int found = 0;
        List<Component> lines = new ArrayList<>();
        try {
            Collection<?> all = (Collection<?>) gpGetClaims.invoke(gpStore);
            for (Object claim : all) {
                String owner = (String) claimOwnerName.invoke(claim);
                if (owner == null || !owner.equalsIgnoreCase(name)) {
                    continue;
                }
                Location lo = (Location) claimLesser.invoke(claim);
                Location hi = (Location) claimGreater.invoke(claim);
                World w = lo.getWorld();
                if (w == null) {
                    continue;
                }
                found++;
                if (lines.size() >= MAX_SHOWN) {
                    continue;
                }
                int x = (lo.getBlockX() + hi.getBlockX()) / 2;
                int z = (lo.getBlockZ() + hi.getBlockZ()) / 2;
                int y = w.getHighestBlockYAt(x, z) + 1;
                int area = (int) claimArea.invoke(claim);
                int sx = hi.getBlockX() - lo.getBlockX() + 1;
                int sz = hi.getBlockZ() - lo.getBlockZ() + 1;
                lines.add(Component.text(sx + "x" + sz + " (" + area + " blocks)  ", NamedTextColor.YELLOW)
                        .append(Component.text(w.getName() + " " + x + " " + z, NamedTextColor.WHITE))
                        .append(Component.text("  [TP]", NamedTextColor.GREEN)
                                .clickEvent(ClickEvent.runCommand(tpCommand(w, x, y, z)))
                                .hoverEvent(HoverEvent.showText(Component.text("Teleport to the middle of this claim")))));
            }
        } catch (Throwable t) {
            msg(sender, "Claim lookup failed: " + t, NamedTextColor.RED);
            getLogger().warning("Claim lookup failed: " + t);
            return;
        }
        if (found == 0) {
            msg(sender, "No claims found for " + name + ".", NamedTextColor.YELLOW);
            return;
        }
        msg(sender, name + " owns " + found + " claim(s):", NamedTextColor.GREEN);
        lines.forEach(sender::sendMessage);
        if (found > lines.size()) {
            msg(sender, "... and " + (found - lines.size()) + " more.", NamedTextColor.GRAY);
        }
    }

    // ------------------------------------------------------------------ tab complete

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            return filter(List.of("item", "claims", "stop"), args[0]);
        }
        String sub = args[0].toLowerCase(Locale.ROOT);
        if (sub.equals("claims") && args.length == 2) {
            return filter(knownNames(), args[1]);
        }
        if (sub.equals("item")) {
            String last = args[args.length - 1];
            List<String> opts = new ArrayList<>(List.of("exact", "r:", "owner:", "world:"));
            if (last.toLowerCase(Locale.ROOT).startsWith("owner:")) {
                for (String n : knownNames()) {
                    opts.add("owner:" + n);
                }
            }
            if (args.length == 2) {
                opts.add("hand");
                if (last.length() >= 2) {
                    for (Material m : Material.values()) {
                        if (m.isItem() && !m.isLegacy()) {
                            opts.add(m.name().toLowerCase(Locale.ROOT));
                        }
                    }
                }
            }
            return filter(opts, last);
        }
        return List.of();
    }

    /** Everyone who has ever joined, online or offline. */
    private static List<String> knownNames() {
        List<String> names = new ArrayList<>();
        for (OfflinePlayer p : Bukkit.getOfflinePlayers()) {
            if (p.getName() != null) {
                names.add(p.getName());
            }
        }
        return names;
    }

    private static List<String> filter(List<String> options, String prefix) {
        String p = prefix.toLowerCase(Locale.ROOT);
        List<String> out = new ArrayList<>();
        for (String o : options) {
            if (o.toLowerCase(Locale.ROOT).startsWith(p)) {
                out.add(o);
                if (out.size() >= 40) {
                    break;
                }
            }
        }
        return out;
    }
}
