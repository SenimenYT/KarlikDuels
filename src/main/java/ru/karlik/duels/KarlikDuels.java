package ru.karlik.duels;

import org.bukkit.*;
import org.bukkit.command.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.inventory.PrepareAnvilEvent;
import org.bukkit.event.player.*;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.view.AnvilView;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.IOException;
import java.util.*;

public final class KarlikDuels extends JavaPlugin implements Listener, CommandExecutor, TabCompleter {
    private YamlConfiguration arenas, spawns, messages;
    private File arenasFile, spawnsFile, messagesFile;
    private final Map<UUID, Selection> selections = new HashMap<>();
    private final Map<UUID, Setup> setups = new HashMap<>();
    private final Map<UUID, Invitation> invitationsByTarget = new HashMap<>();
    private final Map<UUID, Invitation> invitationsBySender = new HashMap<>();
    private final Map<UUID, Duel> duels = new HashMap<>();
    private final Map<UUID, PlayerState> savedStates = new HashMap<>();
    private final Set<String> occupiedArenas = new HashSet<>();
    private final String MENU_KIT = color("&8Выбор комплекта");
    private final String MENU_MAP = color("&8Выбор карты");
    private final String MENU_ARENA = color("&8Выбор арены");
    private final String MENU_ANVIL = color("&8Вызов игрока");

    @Override
    public void onEnable() {
        saveDefaultConfig();
        arenasFile = new File(getDataFolder(), "arenas.yml");
        spawnsFile = new File(getDataFolder(), "spawns.yml");
        messagesFile = new File(getDataFolder(), "messages.yml");
        createIfMissing(arenasFile, "arenas.yml");
        createIfMissing(spawnsFile, "spawns.yml");
        createIfMissing(messagesFile, "messages.yml");
        arenas = YamlConfiguration.loadConfiguration(arenasFile);
        spawns = YamlConfiguration.loadConfiguration(spawnsFile);
        messages = YamlConfiguration.loadConfiguration(messagesFile);
        getServer().getPluginManager().registerEvents(this, this);
        Objects.requireNonNull(getCommand("arena")).setExecutor(this);
        Objects.requireNonNull(getCommand("duel")).setExecutor(this);
        Objects.requireNonNull(getCommand("arena")).setTabCompleter(this);
        Objects.requireNonNull(getCommand("duel")).setTabCompleter(this);
        getLogger().info("KarlikDuels enabled.");
    }

    @Override
    public void onDisable() {
        for (Duel duel : new HashSet<>(duels.values())) finishDuel(duel, null, true);
        saveFiles();
    }

    private void createIfMissing(File file, String resource) {
        if (!file.exists()) {
            try {
                getDataFolder().mkdirs();
                saveResource(resource, false);
            } catch (IllegalArgumentException ignored) {
                try {
                    file.createNewFile();
                } catch (IOException e) {
                    getLogger().severe(e.getMessage());
                }
            }
        }
    }

    private void saveFiles() {
        try {
            arenas.save(arenasFile);
            spawns.save(spawnsFile);
            messages.save(messagesFile);
        } catch (IOException ex) {
            getLogger().severe("Не удалось сохранить файлы: " + ex.getMessage());
        }
    }

    private void reloadAll(CommandSender sender) {
        try {
            reloadConfig();
            arenas = YamlConfiguration.loadConfiguration(arenasFile);
            spawns = YamlConfiguration.loadConfiguration(spawnsFile);
            messages = YamlConfiguration.loadConfiguration(messagesFile);
            sender.sendMessage(color("&a[KarlikDuels] Конфигурации успешно перезагружены."));
            getLogger().info("Configuration files reloaded by " + sender.getName());
        } catch (Exception ex) {
            sender.sendMessage(color("&c[KarlikDuels] Ошибка при перезагрузке конфигураций: " + ex.getMessage()));
            getLogger().severe("Не удалось перезагрузить конфигурации: " + ex.getMessage());
        }
    }

    private String color(String s) {
        return ChatColor.translateAlternateColorCodes('&', s == null ? "" : s);
    }

    private void msg(CommandSender sender, String key) {
        sender.sendMessage(color(messages.getString("prefix", "") + messages.getString(key, "&cMissing message: " + key)));
    }

    private void msg(Player p, String key, Map<String, String> replacements) {
        String s = messages.getString("prefix", "") + messages.getString(key, "&cMissing message: " + key);
        for (var e : replacements.entrySet()) s = s.replace("%" + e.getKey() + "%", e.getValue());
        p.sendMessage(color(s));
    }

    private boolean has(CommandSender s, String perm) {
        if (s.hasPermission(perm) || s.hasPermission("karlikduels.admin")) return true;
        msg(s, "no-permission");
        return false;
    }

    private ItemStack item(Material material, String name, List<String> lore) {
        ItemStack i = new ItemStack(material);
        ItemMeta m = i.getItemMeta();
        if (m != null) {
            m.setDisplayName(color(name));
            if (lore != null) m.setLore(lore.stream().map(this::color).toList());
            i.setItemMeta(m);
        }
        return i;
    }

    private NamespacedKey duelItemKey() {
        return new NamespacedKey(this, "duel_item");
    }

    private boolean isDuelItem(ItemStack it) {
        return it != null && it.getType() == Material.DIAMOND_SWORD && it.hasItemMeta()
                && Objects.equals(it.getItemMeta().getPersistentDataContainer().get(duelItemKey(), PersistentDataType.BYTE), (byte) 1);
    }

    private void removeDuelItems(Player p) {
        for (int slot = 0; slot < p.getInventory().getSize(); slot++) {
            if (isDuelItem(p.getInventory().getItem(slot))) p.getInventory().setItem(slot, null);
        }
    }

    private void giveDuelItem(Player p) {
        if (duels.containsKey(p.getUniqueId())) {
            removeDuelItems(p);
            return;
        }
        String allowedWorld = getConfig().getString("settings.duel-item-world", "DUELS");
        if (allowedWorld == null || !p.getWorld().getName().equalsIgnoreCase(allowedWorld)) {
            removeDuelItems(p);
            return;
        }
        if (!getConfig().getBoolean("settings.duel-item-give-on-join", true)) return;
        for (ItemStack it : p.getInventory().getContents()) if (isDuelItem(it)) return;

        ItemStack i = item(Material.DIAMOND_SWORD,
                getConfig().getString("settings.duel-item-name", "&bДуэли"),
                List.of("&7ПКМ — открыть меню дуэлей"));
        ItemMeta m = i.getItemMeta();
        if (m != null) {
            m.getPersistentDataContainer().set(duelItemKey(), PersistentDataType.BYTE, (byte) 1);
            i.setItemMeta(m);
        }
        p.getInventory().addItem(i);
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        giveDuelItem(e.getPlayer());
    }

    @EventHandler
    public void onWorldChange(PlayerChangedWorldEvent e) {
        giveDuelItem(e.getPlayer());
    }

    @EventHandler
    public void onInteract(PlayerInteractEvent e) {
        if (e.getHand() != EquipmentSlot.HAND) return;
        if (e.getAction() != Action.RIGHT_CLICK_AIR && e.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        ItemStack it = e.getItem();
        if (it == null) return;

        if (isDuelItem(it)) {
            e.setCancelled(true);
            String allowedWorld = getConfig().getString("settings.duel-item-world", "DUELS");
            if (allowedWorld == null || !e.getPlayer().getWorld().getName().equalsIgnoreCase(allowedWorld)) {
                removeDuelItems(e.getPlayer());
                return;
            }
            if (!e.getPlayer().hasPermission("karlikduels.use")) {
                msg(e.getPlayer(), "no-permission");
                return;
            }
            openAnvil(e.getPlayer());
        }

        if (it.getType() == Material.WOODEN_AXE && it.hasItemMeta() && it.getItemMeta().hasDisplayName()
                && it.getItemMeta().getDisplayName().equals(color("&bKarlikDuels Wand"))) {
            e.setCancelled(true);
            Selection s = selections.computeIfAbsent(e.getPlayer().getUniqueId(), k -> new Selection());
            if (e.getAction() == Action.RIGHT_CLICK_BLOCK && e.getClickedBlock() != null) {
                s.pos2 = e.getClickedBlock().getLocation();
                e.getPlayer().sendMessage(color("&aТочка 2 установлена: &f" + loc(s.pos2)));
            }
        }
    }

    @EventHandler
    public void onBreak(org.bukkit.event.block.BlockBreakEvent e) {
        ItemStack it = e.getPlayer().getInventory().getItemInMainHand();
        if (it.getType() == Material.WOODEN_AXE && it.hasItemMeta()
                && color("&bKarlikDuels Wand").equals(it.getItemMeta().getDisplayName())) {
            e.setCancelled(true);
            Selection s = selections.computeIfAbsent(e.getPlayer().getUniqueId(), k -> new Selection());
            s.pos1 = e.getBlock().getLocation();
            e.getPlayer().sendMessage(color("&aТочка 1 установлена: &f" + loc(s.pos1)));
        }
    }

    private void openAnvil(Player p) {
        Inventory inv = Bukkit.createInventory(null, InventoryType.ANVIL, MENU_ANVIL);
        inv.setItem(0, item(Material.NAME_TAG, "&eВведи ник игрока",
                List.of("&7Переименуй бирку в наковальне", "&7и нажми на результат.")));
        p.openInventory(inv);
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (p.getOpenInventory() instanceof AnvilView av) av.setRepairCost(0);
        }, 1L);
    }

    @EventHandler
    public void onPrepareAnvil(PrepareAnvilEvent e) {
        if (!(e.getView() instanceof AnvilView av)) return;
        if (!e.getView().getTitle().equals(MENU_ANVIL)) return;

        String name = av.getRenameText();
        if (name == null || name.isBlank()) {
            e.setResult(null);
            av.setRepairCost(0);
            av.setMaximumRepairCost(0);
            return;
        }

        ItemStack result = new ItemStack(Material.NAME_TAG);
        ItemMeta meta = result.getItemMeta();
        if (meta != null) {
            meta.setDisplayName(name.trim());
            result.setItemMeta(meta);
        }
        e.setResult(result);
        // Переименование в меню вызова не должно требовать уровни опыта.
        av.setRepairCost(0);
        av.setMaximumRepairCost(0);
    }

    @EventHandler
    public void onInventoryClick(InventoryClickEvent e) {
        if (!(e.getWhoClicked() instanceof Player p)) return;
        String title = e.getView().getTitle();
        if (title.equals(MENU_ANVIL)) {
            // Запрещаем перемещение предметов из/в нашу наковальню.
            if (e.getRawSlot() != 2) {
                e.setCancelled(true);
                return;
            }

            e.setCancelled(true);
            if (!(e.getView() instanceof AnvilView av)) return;

            ItemStack result = e.getView().getTopInventory().getItem(2);
            String name = null;
            if (result != null && result.hasItemMeta()) {
                ItemMeta resultMeta = result.getItemMeta();
                if (resultMeta != null && resultMeta.hasDisplayName()) {
                    name = ChatColor.stripColor(resultMeta.getDisplayName());
                }
            }
            if (name == null || name.isBlank()) name = av.getRenameText();
            final String enteredName = name == null ? "" : name.trim();

            // Обрабатываем после завершения InventoryClickEvent, чтобы наковальня
            // не успела забрать результат и меню гарантированно открылось.
            Bukkit.getScheduler().runTask(this, () -> {
                p.closeInventory();
                if (enteredName.isBlank()) {
                    p.sendMessage(color("&cСначала введи ник игрока."));
                    return;
                }

                Player target = Bukkit.getPlayerExact(enteredName);
                if (target == null) {
                    p.sendMessage(color("&cИгрок &f" + enteredName + " &cне найден или не в сети."));
                    return;
                }
                if (target.equals(p)) {
                    msg(p, "self-duel");
                    return;
                }
                if (isBusy(p.getUniqueId()) || isBusy(target.getUniqueId())) {
                    msg(p, "already-busy");
                    return;
                }

                setups.put(p.getUniqueId(), new Setup(target.getUniqueId()));
                openKitMenu(p);
            });
            return;
        }
        if (title.equals(MENU_KIT)) {
            e.setCancelled(true);
            if (e.getCurrentItem() == null || !e.getCurrentItem().hasItemMeta()) return;
            String kit = e.getCurrentItem().getItemMeta().getLocalizedName();
            if (kit == null || !getConfig().isConfigurationSection("kits." + kit)) return;
            Setup st = setups.get(p.getUniqueId());
            if (st == null) return;
            st.kit = kit;
            p.closeInventory();
            openMapMenu(p);
            return;
        }
        if (title.equals(MENU_MAP)) {
            e.setCancelled(true);
            if (e.getCurrentItem() == null || !e.getCurrentItem().hasItemMeta()) return;
            String map = e.getCurrentItem().getItemMeta().getLocalizedName();
            if (map == null || !getConfig().isConfigurationSection("maps." + map)) return;
            Setup st = setups.get(p.getUniqueId());
            if (st == null) return;
            st.map = map;
            p.closeInventory();
            openArenaMenu(p);
            return;
        }
        if (title.equals(MENU_ARENA)) {
            e.setCancelled(true);
            if (e.getCurrentItem() == null || !e.getCurrentItem().hasItemMeta()) return;
            String arena = e.getCurrentItem().getItemMeta().getLocalizedName();
            if (arena == null) return;
            Setup st = setups.get(p.getUniqueId());
            if (st == null) return;
            if (occupiedArenas.contains(arena)) {
                p.sendMessage(color("&cАрена занята."));
                return;
            }
            if (!Objects.equals(arenas.getString("arenas." + arena + ".map", "default"), st.map)) return;
            if (!hasSpawns(arena)) {
                p.sendMessage(color("&cУ арены не настроены обе точки появления."));
                return;
            }
            occupiedArenas.add(arena);
            Player target = Bukkit.getPlayer(st.target);
            if (target == null) {
                occupiedArenas.remove(arena);
                setups.remove(p.getUniqueId());
                msg(p, "not-online");
                return;
            }
            Invitation invite = new Invitation(p.getUniqueId(), target.getUniqueId(), arena, st.kit, st.map);
            invitationsByTarget.put(target.getUniqueId(), invite);
            invitationsBySender.put(p.getUniqueId(), invite);
            p.closeInventory();
            msg(p, "invite-sent", Map.of("player", target.getName()));
            msg(target, "invite-received", Map.of(
                    "player", p.getName(),
                    "kit", getConfig().getString("kits." + st.kit + ".display-name", st.kit),
                    "map", getConfig().getString("maps." + st.map + ".display-name", st.map),
                    "arena", arena));
            setups.remove(p.getUniqueId());
            invite.timeout = Bukkit.getScheduler().runTaskLater(this,
                    () -> cancelInvite(invite, true), getConfig().getLong("settings.invitation-seconds", 30) * 20L);
        }
    }

    private void openKitMenu(Player p) {
        Inventory inv = Bukkit.createInventory(null, 27, MENU_KIT);
        ConfigurationSection sec = getConfig().getConfigurationSection("kits");
        if (sec != null) {
            int slot = 10;
            for (String key : sec.getKeys(false)) {
                Material mat = Material.matchMaterial(sec.getString(key + ".icon", "NETHERITE_CHESTPLATE"));
                ItemStack it = item(mat == null ? Material.NETHERITE_CHESTPLATE : mat,
                        sec.getString(key + ".display-name", key), List.of("&7Нажми, чтобы выбрать"));
                ItemMeta m = it.getItemMeta();
                if (m != null) {
                    m.setLocalizedName(key);
                    it.setItemMeta(m);
                }
                if (slot < inv.getSize()) inv.setItem(slot++, it);
            }
        }
        p.openInventory(inv);
    }

    private void openMapMenu(Player p) {
        Inventory inv = Bukkit.createInventory(null, 27, MENU_MAP);
        ConfigurationSection sec = getConfig().getConfigurationSection("maps");
        if (sec != null) {
            int slot = 10;
            for (String key : sec.getKeys(false)) {
                Material mat = Material.matchMaterial(sec.getString(key + ".icon", "GRASS_BLOCK"));
                ItemStack it = item(mat == null ? Material.GRASS_BLOCK : mat,
                        sec.getString(key + ".display-name", key), List.of("&7Выбрать карту"));
                ItemMeta m = it.getItemMeta();
                if (m != null) {
                    m.setLocalizedName(key);
                    it.setItemMeta(m);
                }
                if (slot < inv.getSize()) inv.setItem(slot++, it);
            }
        }
        p.openInventory(inv);
    }

    private void openArenaMenu(Player p) {
        Setup st = setups.get(p.getUniqueId());
        if (st == null) return;
        Inventory inv = Bukkit.createInventory(null, 54, MENU_ARENA);
        ConfigurationSection sec = arenas.getConfigurationSection("arenas");
        if (sec != null) {
            int slot = 0;
            for (String key : sec.getKeys(false)) {
                if (!Objects.equals(arenas.getString("arenas." + key + ".map", "default"), st.map)) continue;
                if (slot >= inv.getSize()) break;
                boolean busy = occupiedArenas.contains(key);
                ItemStack it = item(busy ? Material.BARRIER : Material.IRON_SWORD,
                        (busy ? "&cЗанята: " : "&aСвободна: ") + key,
                        List.of(busy ? "&cНедоступна" : "&eНажми, чтобы выбрать"));
                ItemMeta m = it.getItemMeta();
                if (m != null) {
                    m.setLocalizedName(key);
                    it.setItemMeta(m);
                }
                inv.setItem(slot++, it);
            }
        }
        p.openInventory(inv);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] a) {
        if (command.getName().equalsIgnoreCase("arena")) return arenaCommand(sender, a);
        if (command.getName().equalsIgnoreCase("duel")) return duelCommand(sender, a);
        return true;
    }

    private boolean arenaCommand(CommandSender sender, String[] a) {
        if (a.length == 0) {
            sender.sendMessage(color("&e/arena wand, set <name>, setspawn1 <name>, setspawn2 <name>, delete <name>, list, info <name>, setmap <arena> <map>"));
            return true;
        }
        if (!(sender instanceof Player p)) {
            msg(sender, "player-only");
            return true;
        }
        if (!has(p, "karlikduels.arena")) return true;
        switch (a[0].toLowerCase(Locale.ROOT)) {
            case "wand" -> {
                ItemStack w = item(Material.WOODEN_AXE, "&bKarlikDuels Wand", List.of("&7ЛКМ — точка 1", "&7ПКМ — точка 2"));
                p.getInventory().addItem(w);
                msg(p, "wand-given");
            }
            case "set" -> {
                if (a.length < 2) {
                    p.sendMessage(color("&c/arena set <название>"));
                    return true;
                }
                String n = a[1].toLowerCase(Locale.ROOT);
                if (arenas.contains("arenas." + n)) {
                    msg(p, "arena-exists");
                    return true;
                }
                Selection s = selections.get(p.getUniqueId());
                if (s == null || s.pos1 == null || s.pos2 == null) {
                    msg(p, "selection-needed");
                    return true;
                }
                if (!s.pos1.getWorld().equals(s.pos2.getWorld())) {
                    p.sendMessage(color("&cТочки должны быть в одном мире."));
                    return true;
                }
                String path = "arenas." + n;
                arenas.set(path + ".world", s.pos1.getWorld().getName());
                arenas.set(path + ".pos1", vec(s.pos1));
                arenas.set(path + ".pos2", vec(s.pos2));
                arenas.set(path + ".map", "default");
                saveFiles();
                msg(p, "arena-created", Map.of("arena", n));
            }
            case "setspawn1", "setspawn2" -> {
                if (a.length < 2) {
                    p.sendMessage(color("&c/arena " + a[0] + " <название>"));
                    return true;
                }
                String n = a[1].toLowerCase(Locale.ROOT);
                if (!arenas.contains("arenas." + n)) {
                    msg(p, "unknown-arena", Map.of("arena", n));
                    return true;
                }
                saveLocation("spawns." + n + "." + (a[0].equalsIgnoreCase("setspawn1") ? "spawn1" : "spawn2"), p.getLocation());
                saveFiles();
                msg(p, "spawn-set", Map.of("spawn", a[0].equalsIgnoreCase("setspawn1") ? "1" : "2", "arena", n));
            }
            case "delete" -> {
                if (a.length < 2) return true;
                String n = a[1].toLowerCase(Locale.ROOT);
                if (occupiedArenas.contains(n)) {
                    msg(p, "arena-busy");
                    return true;
                }
                arenas.set("arenas." + n, null);
                spawns.set("spawns." + n, null);
                saveFiles();
                msg(p, "arena-deleted", Map.of("arena", n));
            }
            case "list" -> {
                p.sendMessage(color(messages.getString("list-header", "&eСписок арен:")));
                ConfigurationSection sec = arenas.getConfigurationSection("arenas");
                if (sec != null) for (String n : sec.getKeys(false)) {
                    p.sendMessage(color(messages.getString("list-entry", "&7- %arena%")
                            .replace("%arena%", n).replace("%map%", arenas.getString("arenas." + n + ".map", "default"))));
                }
            }
            case "info" -> {
                if (a.length < 2) return true;
                String n = a[1].toLowerCase(Locale.ROOT);
                if (!arenas.contains("arenas." + n)) {
                    msg(p, "unknown-arena", Map.of("arena", n));
                    return true;
                }
                p.sendMessage(color("&eАрена: &f" + n + "\n&eМир: &f" + arenas.getString("arenas." + n + ".world")
                        + "\n&eКарта: &f" + arenas.getString("arenas." + n + ".map", "default")
                        + "\n&eСпавны: &f" + (hasSpawns(n) ? "настроены" : "не настроены")
                        + "\n&eСтатус: &f" + (occupiedArenas.contains(n) ? "занята" : "свободна")));
            }
            case "setmap" -> {
                if (a.length < 3) return true;
                String n = a[1].toLowerCase(Locale.ROOT), map = a[2].toLowerCase(Locale.ROOT);
                if (!arenas.contains("arenas." + n)) {
                    msg(p, "unknown-arena", Map.of("arena", n));
                    return true;
                }
                if (!getConfig().isConfigurationSection("maps." + map)) {
                    p.sendMessage(color("&cТакой карты нет в config.yml (maps)."));
                    return true;
                }
                arenas.set("arenas." + n + ".map", map);
                saveFiles();
                p.sendMessage(color("&aДля арены &e" + n + " &aустановлена карта &e" + map));
            }
            default -> p.sendMessage(color("&e/arena wand, set <name>, setspawn1 <name>, setspawn2 <name>, delete <name>, list, info <name>, setmap <arena> <map>"));
        }
        return true;
    }

    private boolean duelCommand(CommandSender sender, String[] a) {
        if (a.length == 0) {
            sender.sendMessage(color("&e/duel accept, /duel deny, /duel item, /duel reload"));
            return true;
        }
        if (a[0].equalsIgnoreCase("reload")) {
            if (!has(sender, "karlikduels.admin")) return true;
            reloadAll(sender);
            return true;
        }
        if (!(sender instanceof Player p)) {
            msg(sender, "player-only");
            return true;
        }
        switch (a[0].toLowerCase(Locale.ROOT)) {
            case "accept" -> {
                if (!has(p, "karlikduels.accept")) return true;
                Invitation in = invitationsByTarget.get(p.getUniqueId());
                if (in == null) {
                    msg(p, "invite-none");
                    return true;
                }
                Player from = Bukkit.getPlayer(in.sender);
                if (from == null) {
                    cancelInvite(in, false);
                    msg(p, "not-online");
                    return true;
                }
                if (in.timeout != null) in.timeout.cancel();
                invitationsByTarget.remove(in.target);
                invitationsBySender.remove(in.sender);
                msg(p, "invite-accepted");
                startDuel(in, from, p);
            }
            case "deny" -> {
                if (!has(p, "karlikduels.deny")) return true;
                Invitation in = invitationsByTarget.get(p.getUniqueId());
                if (in == null) {
                    msg(p, "invite-none");
                    return true;
                }
                cancelInvite(in, false);
                msg(p, "invite-denied");
                Player from = Bukkit.getPlayer(in.sender);
                if (from != null) from.sendMessage(color("&cИгрок " + p.getName() + " отклонил приглашение."));
            }
            case "item" -> {
                if (!has(p, "karlikduels.admin")) return true;
                giveDuelItem(p);
                p.sendMessage(color("&aПредмет дуэлей выдан (если ты находишься в разрешённом мире)."));
            }
            default -> p.sendMessage(color("&e/duel accept, /duel deny, /duel item, /duel reload"));
        }
        return true;
    }

    private void startDuel(Invitation in, Player one, Player two) {
        String a = in.arena;
        Location l1 = readLocation(spawns.getConfigurationSection("spawns." + a + ".spawn1"));
        Location l2 = readLocation(spawns.getConfigurationSection("spawns." + a + ".spawn2"));
        if (l1 == null || l2 == null) {
            occupiedArenas.remove(a);
            one.sendMessage(color("&cУ арены не настроены точки."));
            two.sendMessage(color("&cУ арены не настроены точки."));
            return;
        }
        savedStates.put(one.getUniqueId(), new PlayerState(one));
        savedStates.put(two.getUniqueId(), new PlayerState(two));
        one.teleport(l1);
        two.teleport(l2);
        one.getInventory().clear();
        two.getInventory().clear();
        one.setHealth(20);
        two.setHealth(20);
        one.setFoodLevel(20);
        two.setFoodLevel(20);
        String kit = in.kit;
        Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "kit " + kit + " " + one.getName());
        Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "kit " + kit + " " + two.getName());
        Duel d = new Duel(one.getUniqueId(), two.getUniqueId(), a);
        duels.put(one.getUniqueId(), d);
        duels.put(two.getUniqueId(), d);
        // На время боя предмет открытия меню дуэлей недоступен.
        removeDuelItems(one);
        removeDuelItems(two);
        countdown(d, one, two, getConfig().getInt("settings.countdown-seconds", 5));
    }

    private void countdown(Duel d, Player one, Player two, int seconds) {
        if (seconds <= 0) {
            one.sendMessage(color("&aБой начался!"));
            two.sendMessage(color("&aБой начался!"));
            d.started = true;
            return;
        }
        String s = messages.getString("duel-start", "&aНачало через %seconds%").replace("%seconds%", String.valueOf(seconds));
        one.sendMessage(color(s));
        two.sendMessage(color(s));
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (duels.containsKey(one.getUniqueId())) countdown(d, one, two, seconds - 1);
        }, 20L);
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent e) {
        Duel d = duels.get(e.getEntity().getUniqueId());
        if (d == null) return;
        e.getDrops().clear();
        UUID winner = d.other(e.getEntity().getUniqueId());
        Bukkit.getScheduler().runTask(this, () -> finishDuel(d, winner, false));
    }

    @EventHandler
    public void onRespawn(PlayerRespawnEvent e) {
        PlayerState st = savedStates.get(e.getPlayer().getUniqueId());
        if (st != null) {
            e.setRespawnLocation(st.location);
            Bukkit.getScheduler().runTaskLater(this, () -> restore(e.getPlayer().getUniqueId()), 1L);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        Duel d = duels.get(e.getPlayer().getUniqueId());
        if (d != null) finishDuel(d, d.other(e.getPlayer().getUniqueId()), false);
        Invitation in = invitationsBySender.get(e.getPlayer().getUniqueId());
        if (in != null) cancelInvite(in, true);
        in = invitationsByTarget.get(e.getPlayer().getUniqueId());
        if (in != null) cancelInvite(in, true);
        savedStates.remove(e.getPlayer().getUniqueId());
    }

    private void finishDuel(Duel d, UUID winner, boolean silent) {
        duels.remove(d.one);
        duels.remove(d.two);
        occupiedArenas.remove(d.arena);
        Player p1 = Bukkit.getPlayer(d.one), p2 = Bukkit.getPlayer(d.two);
        if (winner != null && !silent) {
            Player w = Bukkit.getPlayer(winner), l = Bukkit.getPlayer(d.other(winner));
            String line = messages.getString("duel-win", "&a%winner% победил %loser%")
                    .replace("%winner%", w == null ? "Игрок" : w.getName())
                    .replace("%loser%", l == null ? "Игрок" : l.getName());
            if (p1 != null) p1.sendMessage(color(line));
            if (p2 != null) p2.sendMessage(color(line));
        }
        restore(d.one);
        restore(d.two);
    }

    private void restore(UUID id) {
        Player p = Bukkit.getPlayer(id);
        PlayerState st = savedStates.get(id);
        if (p == null || st == null || p.isDead()) return;
        savedStates.remove(id);
        p.getInventory().setContents(st.contents);
        p.getInventory().setArmorContents(st.armor);
        p.getInventory().setItemInOffHand(st.offhand);
        p.setExp(st.exp);
        p.setLevel(st.level);
        p.setFoodLevel(st.food);
        p.setHealth(Math.max(1, Math.min(st.health, p.getMaxHealth())));
        p.setGameMode(st.mode);
        p.teleport(st.location);
    }

    private void cancelInvite(Invitation in, boolean expired) {
        if (in.timeout != null) in.timeout.cancel();
        invitationsByTarget.remove(in.target);
        invitationsBySender.remove(in.sender);
        occupiedArenas.remove(in.arena);
        Player a = Bukkit.getPlayer(in.sender), b = Bukkit.getPlayer(in.target);
        if (expired) {
            if (a != null) msg(a, "invite-expired");
            if (b != null) msg(b, "invite-expired");
        }
    }

    private boolean isBusy(UUID id) {
        return duels.containsKey(id) || invitationsBySender.containsKey(id) || invitationsByTarget.containsKey(id);
    }

    private boolean hasSpawns(String n) {
        return spawns.contains("spawns." + n + ".spawn1") && spawns.contains("spawns." + n + ".spawn2");
    }

    private String loc(Location l) {
        return l.getWorld().getName() + " " + l.getBlockX() + " " + l.getBlockY() + " " + l.getBlockZ();
    }

    private List<Double> vec(Location l) {
        return List.of(l.getX(), l.getY(), l.getZ(), (double) l.getYaw(), (double) l.getPitch());
    }

    private Location readLocation(ConfigurationSection sec) {
        if (sec == null) return null;
        World w = Bukkit.getWorld(sec.getString("world", ""));
        if (w == null) return null;
        List<Double> v = sec.getDoubleList("coords");
        if (v.size() < 3) return null;
        return new Location(w, v.get(0), v.get(1), v.get(2),
                v.size() > 3 ? v.get(3).floatValue() : 0,
                v.size() > 4 ? v.get(4).floatValue() : 0);
    }

    private void saveLocation(String path, Location l) {
        spawns.set(path + ".world", l.getWorld().getName());
        spawns.set(path + ".coords", vec(l));
    }

    private boolean inside(Location loc, String arena) {
        String world = arenas.getString("arenas." + arena + ".world");
        if (loc.getWorld() == null || !loc.getWorld().getName().equals(world)) return false;
        List<Double> a = arenas.getDoubleList("arenas." + arena + ".pos1");
        List<Double> b = arenas.getDoubleList("arenas." + arena + ".pos2");
        if (a.size() < 3 || b.size() < 3) return false;
        return loc.getX() >= Math.min(a.get(0), b.get(0)) && loc.getX() <= Math.max(a.get(0), b.get(0)) + 1
                && loc.getY() >= Math.min(a.get(1), b.get(1)) && loc.getY() <= Math.max(a.get(1), b.get(1)) + 1
                && loc.getZ() >= Math.min(a.get(2), b.get(2)) && loc.getZ() <= Math.max(a.get(2), b.get(2)) + 1;
    }

    @EventHandler
    public void onMove(PlayerMoveEvent e) {
        Duel d = duels.get(e.getPlayer().getUniqueId());
        if (d == null || !d.started || e.getTo() == null) return;
        if (!inside(e.getTo(), d.arena)) {
            Location back = e.getFrom().clone();
            back.setDirection(e.getFrom().getDirection());
            e.getPlayer().teleport(back);
            e.getPlayer().sendMessage(color("&cНельзя покидать территорию арены!"));
        }
    }

    @Override
    public List<String> onTabComplete(CommandSender s, Command c, String alias, String[] args) {
        if (c.getName().equalsIgnoreCase("arena") && args.length == 1)
            return Arrays.asList("wand", "set", "setspawn1", "setspawn2", "delete", "list", "info", "setmap");
        if (c.getName().equalsIgnoreCase("duel") && args.length == 1)
            return Arrays.asList("accept", "deny", "item", "reload");
        return Collections.emptyList();
    }

    private static final class Selection { Location pos1, pos2; }
    private static final class Setup {
        UUID target;
        String kit, map;
        Setup(UUID t) { target = t; }
    }
    private static final class Invitation {
        UUID sender, target;
        String arena, kit, map;
        BukkitTask timeout;
        Invitation(UUID s, UUID t, String a, String k, String m) {
            sender = s; target = t; arena = a; kit = k; map = m;
        }
    }
    private static final class Duel {
        UUID one, two;
        String arena;
        boolean started;
        Duel(UUID a, UUID b, String ar) { one = a; two = b; arena = ar; }
        UUID other(UUID u) { return one.equals(u) ? two : one; }
    }
    private static final class PlayerState {
        ItemStack[] contents, armor;
        ItemStack offhand;
        float exp;
        int level, food;
        double health;
        GameMode mode;
        Location location;
        PlayerState(Player p) {
            contents = p.getInventory().getContents().clone();
            armor = p.getInventory().getArmorContents().clone();
            offhand = p.getInventory().getItemInOffHand().clone();
            exp = p.getExp();
            level = p.getLevel();
            food = p.getFoodLevel();
            health = p.getHealth();
            mode = p.getGameMode();
            location = p.getLocation().clone();
        }
    }
}
