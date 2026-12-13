package dev.pillowmc.capacity;

import com.extendedclip.deluxemenus.menu.Menu;
import de.tr7zw.nbtapi.NBT;
import dev.aurelium.auraskills.api.AuraSkillsApi;
import dev.aurelium.auraskills.api.skill.Skills;
import eu.decentsoftware.holograms.api.DHAPI;
import eu.decentsoftware.holograms.api.holograms.Hologram;
import java.util.List;
import me.neznamy.tab.api.TabAPI;
import me.pikamug.quests.Quests;
import net.milkbowl.vault.economy.Economy;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Player;

/** Additional transactions only available with the full plugin stack. */
final class FullWork implements CapacityProbe.ExtraWork {
    private final Hologram[] boards;
    private final Economy economy = Bukkit.getServicesManager().load(Economy.class);
    private final Quests quests = (Quests) Bukkit.getPluginManager().getPlugin("Quests");
    private int payments, skillXp, questChecks, tabUpdates, holograms, menus;

    FullWork(World world, int stations) {
        boards = new Hologram[stations];
        for (int g = 0; g < stations; g++) {
            boards[g] = DHAPI.createHologram("station" + g,
                    new Location(world, 4.5, 263, g * 16 + 13.5), List.of("Opening"));
        }
        check(economy != null && economy.getName().contains("Diamond"), "DiamondEconomy provider");
    }

    private static void check(boolean ok, String action) {
        if (!ok) throw new AssertionError(action);
    }

    @Override public void tick(Player[] players, int step, boolean measuring) throws Exception {
        // Stagger player actions and station updates across each 20-tick window.
        for (int i = step % 20; i < players.length; i += 20) {
            Player p = players[i];
            var id = p.getUniqueId();
            double before = economy.getBalance(p);
            check(economy.depositPlayer(p, 1).transactionSuccess() && economy.getBalance(p) == before + 1, "credit");
            check(economy.withdrawPlayer(p, 1).transactionSuccess() && economy.getBalance(p) == before, "debit");
            if (measuring) payments++;

            var skills = AuraSkillsApi.get().getUser(id);
            check(skills != null && skills.isLoaded(), "skills user");
            double xp = skills.getSkillXp(Skills.MINING);
            skills.addSkillXp(Skills.MINING, 0.25);
            check(skills.getSkillXp(Skills.MINING) == xp + 0.25, "mining xp");
            if (measuring) skillXp++;

            var quester = quests.getQuester(id);
            check(quester != null && id.equals(quester.getUUID()) && quester.getCurrentQuests() != null, "quest profile");
            if (measuring) questChecks++;

            var tab = TabAPI.getInstance();
            var user = tab.getPlayer(id);
            check(user != null && user.isLoaded() && p.getName().equals(user.getName()), "tab user");
            var names = tab.getTabListFormatManager();
            String suffix = " [" + quester.getQuestPoints() + "/" + (step / 20) + "]";
            names.setSuffix(user, suffix);
            check(suffix.equals(names.getCustomSuffix(user)), "tab suffix");
            if (measuring) tabUpdates++;
        }
        for (int g = step % 20; g < boards.length; g += 20) {
            String label = "Station " + g + " - " + (step / 20);
            DHAPI.setHologramLine(boards[g], 0, label);
            check(label.equals(boards[g].getPage(0).getLine(0).getContent()), "station display");
            if (measuring) holograms++;
        }
        for (int i = 0; i < players.length; i++) {
            int phase = step % 100 - i % 80;
            Player p = players[i];
            if (phase == 0) Menu.getMenuByName("capacity").orElseThrow().openMenu(p);
            if (phase == 10) {
                check(Menu.isInMenu(p, "capacity"), "market did not open");
                var view = p.getOpenInventory();
                var item = view.getTopInventory().getItem(4);
                check(view.getTitle().contains(p.getName()) && item != null && item.getType() == Material.EMERALD, "player menu");
                check(item.equals(NBT.itemStackFromNBT(NBT.itemStackToNBT(item))), "market item NBT round trip");
                p.closeInventory();
                if (measuring) menus++;
            }
        }
    }

    @Override public String counters() {
        return " payments=" + payments + " skillXp=" + skillXp + " questChecks=" + questChecks
                + " tabUpdates=" + tabUpdates + " holograms=" + holograms + " menus=" + menus;
    }
}
