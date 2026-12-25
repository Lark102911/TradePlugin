package me.trade;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.*;

public class TradePlugin extends JavaPlugin implements Listener {

    private static final long REQUEST_TIME = 60_000; // 신청 유효시간 60초

    // 받는 사람 -> (신청한 사람 -> 만료 시각)
    private final Map<UUID, LinkedHashMap<UUID, Long>> requests = new HashMap<>();
    // 거래 중인 사람 -> 거래
    final Map<UUID, TradeSession> sessions = new HashMap<>();

    @Override
    public void onEnable() {
        getServer().getPluginManager().registerEvents(this, this);
    }

    @Override
    public void onDisable() {
        // 서버 종료/리로드 시 올려둔 아이템 돌려주기
        for (TradeSession s : new HashSet<>(sessions.values())) {
            s.cancel("서버가 종료되어 거래가 취소되었습니다.", false);
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player p)) {
            sender.sendMessage("플레이어만 사용할 수 있습니다.");
            return true;
        }
        switch (command.getName()) {
            case "거래" -> request(p, args);
            case "거래수락" -> answer(p, args, true);
            case "거래거절" -> answer(p, args, false);
        }
        return true;
    }

    private void request(Player p, String[] args) {
        if (args.length != 1) { error(p, "사용법: /거래 <닉네임>"); return; }
        Player target = Bukkit.getPlayerExact(args[0]);
        if (target == null || !p.canSee(target)) { error(p, "접속 중인 플레이어가 아닙니다."); return; }
        if (target.equals(p)) { error(p, "자기 자신과는 거래할 수 없습니다."); return; }
        if (sessions.containsKey(p.getUniqueId()) || sessions.containsKey(target.getUniqueId())) {
            error(p, "이미 거래 중입니다."); return;
        }
        var list = requests.computeIfAbsent(target.getUniqueId(), k -> new LinkedHashMap<>());
        Long expire = list.get(p.getUniqueId());
        if (expire != null && expire > System.currentTimeMillis()) {
            error(p, "이미 거래를 신청했습니다."); return;
        }
        list.remove(p.getUniqueId());
        list.put(p.getUniqueId(), System.currentTimeMillis() + REQUEST_TIME);

        p.sendMessage(Component.text(target.getName() + "님에게 거래를 신청했습니다.", NamedTextColor.YELLOW));
        target.sendMessage(Component.text(p.getName() + "님이 거래를 신청했습니다. (60초)", NamedTextColor.YELLOW));
        target.sendMessage(Component.text()
                .append(button("[수락하기]", NamedTextColor.GREEN, "/거래수락 " + p.getName()))
                .append(Component.text("   "))
                .append(button("[거절하기]", NamedTextColor.RED, "/거래거절 " + p.getName()))
                .build());
    }

    private Component button(String text, NamedTextColor color, String cmd) {
        return Component.text(text, color, TextDecoration.BOLD)
                .clickEvent(ClickEvent.runCommand(cmd))
                .hoverEvent(HoverEvent.showText(Component.text("클릭: " + cmd)));
    }

    private void answer(Player p, String[] args, boolean accept) {
        var list = requests.get(p.getUniqueId());
        if (list != null) list.values().removeIf(t -> t < System.currentTimeMillis());
        if (list == null || list.isEmpty()) { error(p, "받은 거래 신청이 없습니다."); return; }

        UUID fromId = null;
        if (args.length >= 1) {
            Player named = Bukkit.getPlayerExact(args[0]);
            if (named != null && list.containsKey(named.getUniqueId())) fromId = named.getUniqueId();
        } else {
            for (UUID id : list.keySet()) fromId = id; // 가장 최근 신청
        }
        if (fromId == null) { error(p, "해당 플레이어의 거래 신청이 없습니다."); return; }

        list.remove(fromId);
        Player from = Bukkit.getPlayer(fromId);
        if (from == null) { error(p, "상대가 접속을 종료했습니다."); return; }

        if (!accept) {
            error(p, from.getName() + "님의 거래를 거절했습니다.");
            error(from, p.getName() + "님이 거래를 거절했습니다.");
            return;
        }
        if (sessions.containsKey(p.getUniqueId()) || sessions.containsKey(fromId)) {
            error(p, "이미 거래 중입니다."); return;
        }
        if (p.isDead() || from.isDead()) { error(p, "지금은 거래할 수 없습니다."); return; }
        new TradeSession(this, from, p).open();
    }

    private void error(Player p, String msg) {
        p.sendMessage(Component.text(msg, NamedTextColor.RED));
    }

    // ---------- 이벤트 ----------

    @EventHandler
    public void onClick(InventoryClickEvent e) {
        if (!(e.getView().getTopInventory().getHolder() instanceof TradeSession.Holder h)) return;
        e.setCancelled(true); // 모든 이동은 플러그인이 직접 처리 (복사 방지)
        if (e.getWhoClicked() instanceof Player p) h.session().click(p, e);
    }

    @EventHandler
    public void onDrag(InventoryDragEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof TradeSession.Holder) e.setCancelled(true);
    }

    @EventHandler
    public void onClose(InventoryCloseEvent e) {
        if (e.getInventory().getHolder() instanceof TradeSession.Holder h) {
            h.session().cancel(e.getPlayer().getName() + "님이 창을 닫아 거래가 취소되었습니다.", true);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        UUID id = e.getPlayer().getUniqueId();
        TradeSession s = sessions.get(id);
        if (s != null) s.cancel("상대가 나가서 거래가 취소되었습니다.", true);
        requests.remove(id);
        requests.values().forEach(m -> m.remove(id));
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent e) {
        TradeSession s = sessions.get(e.getPlayer().getUniqueId());
        if (s == null) return;
        // 인벤세이브가 꺼져 있으면 올려둔 템도 같이 떨어짐
        if (!e.getKeepInventory()) e.getDrops().addAll(s.takeOffer(e.getPlayer()));
        s.cancel("사망하여 거래가 취소되었습니다.", true);
    }
}
