package me.trade;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.ArrayList;
import java.util.List;

/**
 * 창 배치 (6줄): 왼쪽 4칸 = 내 템, 가운데 = 벽, 오른쪽 4칸 = 상대 템
 * 맨 아랫줄: 46 수락, 48 거절, 52 상대 상태
 */
class TradeSession {

    record Holder(TradeSession session) implements InventoryHolder {
        @Override
        public Inventory getInventory() { return null; }
    }

    private static final int SIZE = 20;          // 한 사람이 올릴 수 있는 칸
    private static final int ACCEPT = 46, REJECT = 48, STATUS = 52;
    private static final long LOCK_TIME = 3_000; // 템 변경 후 3초간 수락 불가 (사기 방지)

    private final TradePlugin plugin;
    private final Player[] players;
    private final Inventory[] gui = new Inventory[2];
    private final ItemStack[][] offer = new ItemStack[2][SIZE];
    private final boolean[] ready = new boolean[2];
    private long lastChange = 0;
    private boolean finished = false;

    TradeSession(TradePlugin plugin, Player a, Player b) {
        this.plugin = plugin;
        this.players = new Player[]{a, b};
        for (int i = 0; i < 2; i++) {
            gui[i] = Bukkit.createInventory(new Holder(this), 54,
                    Component.text("나  |  " + players[1 - i].getName()));
        }
    }

    void open() {
        for (Player p : players) plugin.sessions.put(p.getUniqueId(), this);
        render();
        for (int i = 0; i < 2; i++) {
            if (finished) return;
            if (players[i].openInventory(gui[i]) == null) {
                cancel("거래창을 열 수 없어 취소되었습니다.", true);
            }
        }
    }

    private int indexOf(Player p) {
        return players[0].getUniqueId().equals(p.getUniqueId()) ? 0 : 1;
    }

    void click(Player p, InventoryClickEvent e) {
        if (finished || e.getClickedInventory() == null) return;
        if (!e.isLeftClick() && !e.isRightClick()) return;
        int me = indexOf(p);
        boolean one = e.isRightClick();

        if (e.getClickedInventory().equals(p.getInventory())) {
            putItem(me, e.getSlot(), one);
            return;
        }
        int slot = e.getRawSlot();
        if (slot == ACCEPT) accept(me);
        else if (slot == REJECT) cancel(p.getName() + "님이 거래를 거절했습니다.", true);
        else if (slot / 9 < 5 && slot % 9 < 4) takeBack(me, slot / 9 * 4 + slot % 9, one);
    }

    // 인벤토리 -> 거래창 (좌클릭: 전부, 우클릭: 1개)
    private void putItem(int me, int invSlot, boolean one) {
        Player p = players[me];
        ItemStack item = p.getInventory().getItem(invSlot);
        if (item == null || item.getType().isAir()) return;
        int amount = one ? 1 : item.getAmount();

        int target = -1;
        for (int i = 0; i < SIZE; i++) { // 같은 템에 합치기
            ItemStack o = offer[me][i];
            if (o != null && o.isSimilar(item) && o.getAmount() + amount <= o.getMaxStackSize()) {
                target = i;
                break;
            }
        }
        for (int i = 0; target == -1 && i < SIZE; i++) {
            if (offer[me][i] == null) target = i;
        }
        if (target == -1) {
            p.sendMessage(Component.text("거래창이 가득 찼습니다.", NamedTextColor.RED));
            return;
        }

        ItemStack moved = item.clone();
        moved.setAmount(amount + (offer[me][target] == null ? 0 : offer[me][target].getAmount()));
        offer[me][target] = moved;

        if (amount >= item.getAmount()) p.getInventory().setItem(invSlot, null);
        else {
            ItemStack rest = item.clone();
            rest.setAmount(item.getAmount() - amount);
            p.getInventory().setItem(invSlot, rest);
        }
        changed();
    }

    // 거래창 -> 인벤토리
    private void takeBack(int me, int index, boolean one) {
        ItemStack item = offer[me][index];
        if (item == null) return;
        ItemStack back = item.clone();
        if (one) back.setAmount(1);
        if (back.getAmount() >= item.getAmount()) offer[me][index] = null;
        else item.setAmount(item.getAmount() - back.getAmount());
        give(players[me], back);
        changed();
    }

    private void changed() {
        ready[0] = ready[1] = false; // 템이 바뀌면 수락 모두 해제
        lastChange = System.currentTimeMillis();
        render();
    }

    private void accept(int me) {
        if (!ready[me] && System.currentTimeMillis() - lastChange < LOCK_TIME) {
            players[me].sendMessage(Component.text("템이 방금 바뀌었습니다. 확인하고 3초 뒤에 수락하세요.", NamedTextColor.RED));
            return;
        }
        ready[me] = !ready[me];
        render();
        if (ready[0] && ready[1]) complete();
    }

    private void complete() {
        for (int i = 0; i < 2; i++) {
            if (!fits(players[i], offer[1 - i])) {
                for (Player p : players) {
                    p.sendMessage(Component.text(players[i].getName() + "님의 인벤토리 공간이 부족합니다.", NamedTextColor.RED));
                }
                ready[0] = ready[1] = false;
                render();
                return;
            }
        }
        finished = true;
        for (int i = 0; i < 2; i++) {
            for (ItemStack item : offer[1 - i]) {
                if (item != null) give(players[i], item.clone());
            }
        }
        end(Component.text("거래가 완료되었습니다!", NamedTextColor.GREEN), true);
    }

    private boolean fits(Player p, ItemStack[] incoming) {
        Inventory test = Bukkit.createInventory(null, 36);
        ItemStack[] contents = p.getInventory().getStorageContents();
        for (int i = 0; i < contents.length; i++) {
            if (contents[i] != null) test.setItem(i, contents[i].clone());
        }
        for (ItemStack item : incoming) {
            if (item != null && !test.addItem(item.clone()).isEmpty()) return false;
        }
        return true;
    }

    // 올린 템을 꺼내서 반환 (사망 처리용)
    List<ItemStack> takeOffer(Player p) {
        int me = indexOf(p);
        List<ItemStack> items = new ArrayList<>();
        for (int i = 0; i < SIZE; i++) {
            if (offer[me][i] != null) items.add(offer[me][i]);
            offer[me][i] = null;
        }
        return items;
    }

    void cancel(String reason, boolean closeLater) {
        if (finished) return;
        finished = true;
        for (Player p : players) {
            for (ItemStack item : takeOffer(p)) give(p, item);
        }
        end(Component.text(reason, NamedTextColor.RED), closeLater);
    }

    private void end(Component message, boolean closeLater) {
        for (int i = 0; i < 2; i++) {
            plugin.sessions.remove(players[i].getUniqueId());
            gui[i].clear();
            players[i].sendMessage(message);
        }
        Runnable close = () -> {
            for (int i = 0; i < 2; i++) {
                if (players[i].getOpenInventory().getTopInventory().equals(gui[i])) {
                    players[i].closeInventory();
                }
            }
        };
        // 이벤트 안에서는 바로 창을 닫지 않고 다음 틱에 닫음
        if (closeLater) Bukkit.getScheduler().runTask(plugin, close);
        else close.run();
    }

    private void give(Player p, ItemStack item) {
        for (ItemStack left : p.getInventory().addItem(item).values()) {
            Item dropped = p.getWorld().dropItem(p.getLocation(), left);
            dropped.setOwner(p.getUniqueId()); // 본인만 주울 수 있음
        }
    }

    private void render() {
        for (int v = 0; v < 2; v++) {
            Inventory inv = gui[v];
            int other = 1 - v;
            ItemStack wall = icon(Material.BLACK_STAINED_GLASS_PANE, " ", NamedTextColor.GRAY);
            for (int row = 0; row < 6; row++) inv.setItem(row * 9 + 4, wall);
            for (int i = 45; i < 54; i++) inv.setItem(i, wall);

            for (int i = 0; i < SIZE; i++) {
                int slot = i / 4 * 9 + i % 4;
                inv.setItem(slot, offer[v][i] == null ? null : offer[v][i].clone());
                inv.setItem(slot + 5, offer[other][i] == null ? null : offer[other][i].clone());
            }
            inv.setItem(ACCEPT, ready[v]
                    ? icon(Material.EMERALD_BLOCK, "수락함 (다시 누르면 해제)", NamedTextColor.GREEN)
                    : icon(Material.LIME_CONCRETE, "수락하기", NamedTextColor.GREEN));
            inv.setItem(REJECT, icon(Material.RED_CONCRETE, "거절하기", NamedTextColor.RED));
            inv.setItem(STATUS, ready[other]
                    ? icon(Material.LIME_DYE, "상대: 수락함", NamedTextColor.GREEN)
                    : icon(Material.GRAY_DYE, "상대: 확인 중", NamedTextColor.GRAY));
        }
    }

    private ItemStack icon(Material type, String name, NamedTextColor color) {
        ItemStack item = new ItemStack(type);
        ItemMeta meta = item.getItemMeta();
        meta.displayName(Component.text(name, color).decoration(TextDecoration.ITALIC, false));
        item.setItemMeta(meta);
        return item;
    }
}
