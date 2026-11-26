package com.mawlee.cointcore.questrank;

import com.mawlee.cointcore.config.QuestRankConfig;
import com.mawlee.cointcore.luckperms.LuckPermsIntegration;
import com.mawlee.cointcore.luckperms.LuckPermsUsers;
import com.mojang.logging.LogUtils;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Grants mapped quest ranks to every current FTB team member, including offline players.
 * Earned ranks are also stored per player and are never removed by synchronization.
 *
 * <p>Login and sweep reconcile completed team quests as well as stored grants, repairing
 * missed events and granting existing team progress to new members. FTB progress is never reset.
 *
 * <p>Prefix sync path: {@link LuckPermsUsers#addGroups} uses LuckPerms {@code modifyUser}
 * (console-level API, not a player command). That save fires {@code UserDataRecalculateEvent}.
 * {@link com.mawlee.cointcore.prefix.PrefixSelectionService} listens to that event and does
 * not suppress it here ({@code addGroups} does not call RecalcSuppressor), so site prefix
 * sync runs through {@code PrefixReportScheduler}.
 */
public final class QuestRankService {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final AtomicReference<SyncSummary> LAST = new AtomicReference<>(SyncSummary.EMPTY);
    private static final QuestRankGrantCache CACHE = new QuestRankGrantCache();

    private static MinecraftServer server;
    private static int sweepTicks;
    private static int fullPassTicks;
    private static boolean pendingFullPass;

    private QuestRankService() {
    }

    public static void init(MinecraftServer minecraftServer) {
        server = minecraftServer;
        sweepTicks = 0;
        fullPassTicks = 0;
        pendingFullPass = true;
        CACHE.reset();
        QuestRankOnce.reset();
        if (minecraftServer == null) {
            return;
        }
        if (!QuestRankConfig.get().enabled()) {
            LOGGER.info("Quest-rank grants disabled by config");
            return;
        }
        if (!LuckPermsIntegration.isAvailable()) {
            LOGGER.info("Quest-rank grants inactive: LuckPerms is not loaded");
        }
        if (!FtbQuestProgress.isQuestsLoaded()) {
            LOGGER.info("Quest-rank grants inactive until FTB Quests is loaded");
        }
        try {
            FtbQuestCompletionHook.register();
        } catch (Throwable exception) {
            warnOnce("register-hook", exception);
        }
        LOGGER.info(
                "Quest-rank grants ready (mappings={}, sweep={}s, resetTeamProgress={})",
                QuestRankConfig.get().table().size(),
                QuestRankConfig.get().sweepIntervalSeconds(),
                QuestRankConfig.get().resetRankQuestTeamProgress()
        );
    }

    public static void onServerStarted(MinecraftServer minecraftServer) {
        try {
            server = minecraftServer;
            if (!ready()) {
                return;
            }
            sweep(minecraftServer, QuestRankTeamSyncLogic.REASON_SWEEP, true);
            pendingFullPass = false;
            fullPassTicks = 0;
        } catch (Throwable exception) {
            warnOnce("server-started", exception);
        }
    }

    public static void onPlayerJoin(ServerPlayer player) {
        try {
            if (!ready()) {
                return;
            }
            syncPlayer(player, QuestRankTeamSyncLogic.REASON_LOGIN);
        } catch (Throwable exception) {
            warnOnce(playerKey(player == null ? null : player.getUUID()), exception);
        }
    }

    public static void tick(MinecraftServer minecraftServer) {
        try {
            if (!ready()) {
                return;
            }
            int intervalTicks = QuestRankConfig.get().sweepIntervalTicks();
            sweepTicks++;
            fullPassTicks++;
            if (sweepTicks < intervalTicks) {
                return;
            }
            sweepTicks = 0;
            int fullPassIntervalTicks = QuestRankGrantCache.FULL_PASS_INTERVAL_SECONDS * 20;
            boolean fullPass = pendingFullPass || fullPassTicks >= fullPassIntervalTicks;
            sweep(minecraftServer, QuestRankTeamSyncLogic.REASON_SWEEP, fullPass);
            if (fullPass) {
                pendingFullPass = false;
                fullPassTicks = 0;
            }
        } catch (Throwable exception) {
            warnOnce("tick", exception);
        }
    }

    public static void onMappedQuestCompleted(
            long questId,
            UUID currentPlayerId,
            List<UUID> notifiedPlayers,
            List<UUID> onlineMembers,
            UUID teamId
    ) {
        try {
            if (!QuestRankConfig.get().enabled()) {
                return;
            }
            QuestRankTable table = QuestRankConfig.get().table();
            Optional<String> group = table.groupFor(questId);
            if (group.isEmpty()) {
                return;
            }
            Set<UUID> members = FtbQuestProgress.members(teamId);
            Optional<UUID> fallback = QuestRankAttribution.completingPlayer(
                    currentPlayerId, notifiedPlayers, onlineMembers);
            Set<UUID> recipients = QuestRankTeamSyncLogic.recipients(members, fallback.orElse(null));
            if (recipients.isEmpty()) {
                LOGGER.debug(
                        "Quest-rank skip unattributed completion quest={}",
                        QuestRankIds.toHex(questId)
                );
                return;
            }
            MinecraftServer minecraftServer = server != null ? server : FtbQuestProgress.questServer();
            if (minecraftServer == null) {
                return;
            }
            QuestRankSavedData saved = QuestRankSavedData.get(minecraftServer);
            for (UUID playerId : recipients) {
                saved.record(playerId, questId);
                CACHE.invalidatePlayer(playerId);
            }
            if (LuckPermsIntegration.isAvailable()) {
                grantPlayers(minecraftServer, recipients, QuestRankTeamSyncLogic.REASON_QUEST_COMPLETE);
            }
        } catch (Throwable exception) {
            warnOnce(playerKey(currentPlayerId), exception);
        }
    }

    public static SyncSummary sweep(MinecraftServer minecraftServer, String reason) {
        return sweep(minecraftServer, reason, true);
    }

    public static SyncSummary sweep(MinecraftServer minecraftServer, String reason, boolean fullPass) {
        try {
            if (minecraftServer == null || !ready()) {
                return remember(SyncSummary.unavailable(reason));
            }
            Set<UUID> players = new LinkedHashSet<>();
            for (ServerPlayer player : minecraftServer.getPlayerList().getPlayers()) {
                if (player != null) {
                    players.add(player.getUUID());
                    if (fullPass) {
                        CACHE.invalidatePlayer(player.getUUID());
                    }
                }
            }
            if (fullPass) {
                players.addAll(FtbQuestProgress.allMembers());
                if (QuestRankTeamSyncLogic.REASON_COMMAND.equals(reason)) {
                    CACHE.reset();
                }
                LOGGER.debug("Quest-rank full-pass sweep of {} players", players.size());
            }
            return remember(grantPlayers(minecraftServer, players, reason));
        } catch (Throwable exception) {
            warnOnce("sweep", exception);
            return remember(SyncSummary.failed(reason));
        }
    }

    public static SyncSummary syncPlayer(ServerPlayer player, String reason) {
        try {
            if (player == null || !ready()) {
                return player == null ? SyncSummary.EMPTY : remember(SyncSummary.unavailable(reason));
            }
            Set<UUID> recipients = QuestRankTeamSyncLogic.recipients(
                    FtbQuestProgress.membersForPlayer(player.getUUID()), player.getUUID());
            return remember(grantPlayers(player.server, recipients, reason));
        } catch (Throwable exception) {
            UUID playerId = player == null ? null : player.getUUID();
            warnOnce(playerKey(playerId), exception);
            return remember(SyncSummary.failed(reason));
        }
    }

    public static SyncSummary syncPlayers(Collection<ServerPlayer> players, String reason) {
        try {
            if (!ready() || players == null || players.isEmpty()) {
                return SyncSummary.unavailable(reason);
            }
            MinecraftServer minecraftServer = serverOf(players);
            List<UUID> ids = new ArrayList<>();
            for (ServerPlayer player : players) {
                if (player != null) {
                    ids.add(player.getUUID());
                }
            }
            return remember(grantPlayers(minecraftServer, ids, reason));
        } catch (Throwable exception) {
            warnOnce("sync-players", exception);
            return remember(SyncSummary.failed(reason));
        }
    }

    private static SyncSummary grantPlayers(
            MinecraftServer minecraftServer,
            Collection<UUID> playerIds,
            String reason
    ) {
        if (minecraftServer == null || playerIds == null || playerIds.isEmpty()) {
            return new SyncSummary(reason, 0, 0, 0, 0, List.of(), "ok");
        }
        int granted = 0;
        int already = 0;
        int failed = 0;
        int scanned = 0;
        List<String> grantedNames = new ArrayList<>();
        for (UUID playerId : playerIds) {
            if (playerId == null) {
                continue;
            }
            try {
                if (!QuestRankTeamSyncLogic.shouldBackoff(QuestRankTeamSyncLogic.grantReason(reason))) {
                    CACHE.invalidatePlayer(playerId);
                }
                SyncSummary part = grantRecorded(minecraftServer, playerId, reason);
                scanned += part.scanned();
                granted += part.granted();
                already += part.already();
                failed += part.failed();
                grantedNames.addAll(part.grantedNames());
            } catch (Throwable exception) {
                failed++;
                scanned++;
                warnOnce(playerKey(playerId), exception);
            }
        }
        SyncSummary summary = new SyncSummary(reason, scanned, granted, already, failed, grantedNames, "ok");
        LOGGER.debug("Quest-rank {} scanned={} granted={} already={}", reason, scanned, granted, already);
        return summary;
    }

    private static SyncSummary grantRecorded(MinecraftServer minecraftServer, UUID playerId, String callerReason) {
        QuestRankTable table = QuestRankConfig.get().table();
        if (minecraftServer == null || playerId == null || table.isEmpty()) {
            return new SyncSummary(callerReason, 0, 0, 0, 0, List.of(), table.isEmpty() ? "no mappings" : "ok");
        }
        QuestRankSavedData saved = QuestRankSavedData.get(minecraftServer);
        for (long questId : FtbQuestProgress.completedMapped(playerId, table.questIds())) {
            saved.record(playerId, questId);
        }
        Set<Long> recorded = mappedCompletions(saved.completed(playerId), table);
        int hash = QuestRankGrantCache.hashCompleted(recorded);
        String reason = QuestRankTeamSyncLogic.grantReason(callerReason);
        boolean cacheHit = CACHE.alreadyGranted(playerId, hash);
        int mapped = QuestRankGrantLogic.groupsToGrant(recorded, Set.of(), table).size();
        if (!QuestRankTeamSyncLogic.needsLuckPermsLoad(cacheHit, recorded, table)) {
            if (!cacheHit && mapped == 0) {
                CACHE.markGranted(playerId, hash);
            }
            return new SyncSummary(reason, 1, 0, mapped, 0, List.of(), "ok");
        }
        ServerPlayer onlinePlayer = minecraftServer.getPlayerList().getPlayer(playerId);
        boolean online = onlinePlayer != null;
        String fallbackName = online ? onlinePlayer.getGameProfile().getName() : "offline";
        if (online) {
            Set<String> held = LuckPermsUsers.directGroupNames(playerId);
            List<String> missing = QuestRankGrantLogic.groupsToGrant(recorded, held, table);
            int already = Math.max(0, mapped - missing.size());
            if (missing.isEmpty()) {
                CACHE.markGranted(playerId, hash);
                return new SyncSummary(reason, 1, 0, already, 0, List.of(), "ok");
            }
            if (QuestRankTeamSyncLogic.shouldBackoff(reason)) {
                missing = QuestRankGrantBackoff.filter(playerId, missing);
            }
            if (missing.isEmpty()) {
                return new SyncSummary(reason, 1, 0, already, 0, List.of(), "ok");
            }
            scheduleGrant(minecraftServer, playerId, recorded, hash, table, reason, missing, fallbackName);
            return new SyncSummary(
                    reason,
                    1,
                    missing.size(),
                    already,
                    0,
                    List.of(fallbackName + "=" + String.join(",", missing)),
                    "ok"
            );
        }
        scheduleGrant(minecraftServer, playerId, recorded, hash, table, reason, null, fallbackName);
        return new SyncSummary(reason, 1, 0, 0, 0, List.of(), "ok");
    }

    private static Set<Long> mappedCompletions(Set<Long> recorded, QuestRankTable table) {
        if (recorded == null || recorded.isEmpty() || table == null || table.isEmpty()) {
            return Set.of();
        }
        Set<Long> mapped = new LinkedHashSet<>();
        for (long questId : recorded) {
            if (table.groupFor(questId).isPresent()) {
                mapped.add(questId);
            }
        }
        return Set.copyOf(mapped);
    }

    private static void scheduleGrant(
            MinecraftServer minecraftServer,
            UUID playerId,
            Set<Long> completed,
            int completedHash,
            QuestRankTable table,
            String reason,
            List<String> knownMissing,
            String fallbackName
    ) {
        LuckPermsUsers.loadUser(playerId).thenCompose(user -> {
            if (user == null) {
                return CompletableFuture.failedFuture(new IllegalStateException("LuckPerms user did not load"));
            }
            Set<String> held = LuckPermsUsers.directGroupNamesOf(user);
            List<String> missing = knownMissing != null
                    ? knownMissing
                    : QuestRankGrantLogic.groupsToGrant(completed, held, table);
            if (missing.isEmpty()) {
                CACHE.markGranted(playerId, completedHash);
                cleanupIfOffline(minecraftServer, playerId, user);
                return CompletableFuture.completedFuture(null);
            }
            if (knownMissing == null && QuestRankTeamSyncLogic.shouldBackoff(reason)) {
                missing = QuestRankGrantBackoff.filter(playerId, missing);
            }
            if (missing.isEmpty()) {
                cleanupIfOffline(minecraftServer, playerId, user);
                return CompletableFuture.completedFuture(null);
            }
            String name = LuckPermsUsers.loadedUsername(playerId).orElse(fallbackName);
            List<String> toGrant = missing;
            return LuckPermsUsers.addGroups(playerId, toGrant).whenComplete((ignored, error) -> {
                try {
                    boolean granted = finishGrant(playerId, name, toGrant, completed, table, reason, error);
                    if (granted && QuestRankGrantLogic.groupsToGrant(
                            completed, LuckPermsUsers.directGroupNamesOf(user), table).isEmpty()) {
                        CACHE.markGranted(playerId, completedHash);
                    }
                } finally {
                    cleanupIfOffline(minecraftServer, playerId, user);
                }
            });
        }).exceptionally(error -> {
            LOGGER.info(
                    "Quest rank grant failed: player={} uuid={} group=? quest=? reason={}: {}",
                    fallbackName,
                    playerId,
                    reason,
                    error.toString()
            );
            return null;
        });
    }

    private static boolean finishGrant(
            UUID playerId,
            String name,
            List<String> groups,
            Set<Long> completed,
            QuestRankTable table,
            String reason,
            Throwable error
    ) {
        if (error != null) {
            for (String group : groups) {
                LOGGER.info(
                        "Quest rank grant failed: player={} uuid={} group={} quest={} reason={}: {}",
                        name,
                        playerId,
                        group,
                        questHex(group, completed, table),
                        reason,
                        error.toString()
                );
            }
            return false;
        }
        Set<String> held = LuckPermsUsers.directGroupNames(playerId);
        boolean complete = true;
        for (String group : groups) {
            if (held.contains(group)) {
                QuestRankGrantBackoff.clear(playerId, group);
                LOGGER.info(
                        "Quest rank granted: player={} uuid={} group={} quest={} reason={}",
                        name,
                        playerId,
                        group,
                        questHex(group, completed, table),
                        reason
                );
                continue;
            }
            complete = false;
            if (QuestRankGrantBackoff.markMissingAfterWrite(playerId, group)) {
                LOGGER.warn(
                        "Quest rank grant wrote no inheritance node: player={} uuid={} group={} quest={} reason={}",
                        name,
                        playerId,
                        group,
                        questHex(group, completed, table),
                        reason
                );
            }
        }
        return complete;
    }

    private static void cleanupIfOffline(MinecraftServer minecraftServer, UUID playerId, Object user) {
        if (minecraftServer == null || playerId == null || user == null) {
            return;
        }
        if (minecraftServer.getPlayerList().getPlayer(playerId) == null) {
            LuckPermsUsers.cleanupUser(user);
        }
    }

    private static MinecraftServer serverOf(Collection<ServerPlayer> players) {
        if (server != null) {
            return server;
        }
        for (ServerPlayer player : players) {
            if (player != null && player.server != null) {
                return player.server;
            }
        }
        return FtbQuestProgress.questServer();
    }

    /**
     * Takes a quest rank away for good: forgets the player's recorded completions of every quest that grants
     * {@code group} (otherwise the next sync grants it again) and removes the group in LuckPerms.
     * Returns how many recorded completions were dropped; the future completes when LuckPerms saved the user.
     */
    public static RevokeResult revoke(MinecraftServer minecraftServer, UUID playerId, String group) {
        String name = QuestRankTable.normalizeGroup(group);
        Set<Long> quests = new LinkedHashSet<>();
        for (long questId : QuestRankConfig.get().table().questIds()) {
            if (QuestRankConfig.get().table().groupFor(questId).filter(name::equals).isPresent()) {
                quests.add(questId);
            }
        }
        int forgotten = QuestRankSavedData.get(minecraftServer).forget(playerId, quests);
        CACHE.invalidatePlayer(playerId);
        QuestRankGrantBackoff.clear(playerId, name);
        LOGGER.info("Quest rank revoked: uuid={} group={} forgotten completions={}", playerId, name, forgotten);
        return new RevokeResult(quests.size(), forgotten, LuckPermsUsers.removeGroup(playerId, name));
    }

    /** {@code mappedQuests}: quests granting the group in quest-ranks.json; 0 means the group is not a quest rank. */
    public record RevokeResult(int mappedQuests, int forgotten, CompletableFuture<Void> luckPerms) {
    }

    public static SyncSummary lastSummary() {
        return LAST.get();
    }

    public static String statusLine() {
        QuestRankSettings settings = QuestRankConfig.get();
        SyncSummary last = lastSummary();
        return "enabled=" + settings.enabled()
                + " scope=team"
                + " mappings=" + settings.table().size()
                + " sweep=" + settings.sweepIntervalSeconds() + "s"
                + " resetTeamProgress=" + settings.resetRankQuestTeamProgress()
                + " ftbquests=" + (FtbQuestProgress.isQuestsLoaded() ? "yes" : "no")
                + " luckperms=" + (LuckPermsIntegration.isAvailable() ? "yes" : "no")
                + " last=[" + last.reason()
                + " scanned=" + last.scanned()
                + " granted=" + last.granted()
                + " already=" + last.already()
                + "]";
    }

    public static boolean ready() {
        return QuestRankConfig.get().enabled()
                && LuckPermsIntegration.isAvailable()
                && !QuestRankConfig.get().table().isEmpty();
    }

    public static void warnOnce(String key, Throwable error) {
        if (!QuestRankOnce.first(key)) {
            return;
        }
        if (error == null) {
            LOGGER.warn("Quest-rank {} failed", key);
            return;
        }
        LOGGER.warn("Quest-rank {} failed: {}", key, error.toString(), error);
    }

    private static String playerKey(UUID playerId) {
        return "player:" + (playerId == null ? "unknown" : playerId);
    }

    private static String questHex(String group, Set<Long> completed, QuestRankTable table) {
        for (var entry : table.questToGroup().entrySet()) {
            if (group.equals(entry.getValue()) && completed.contains(entry.getKey())) {
                return QuestRankIds.toHex(entry.getKey());
            }
        }
        return "?";
    }

    private static SyncSummary remember(SyncSummary summary) {
        LAST.set(summary);
        return summary;
    }

    public record SyncSummary(
            String reason,
            int scanned,
            int granted,
            int already,
            int failed,
            List<String> grantedNames,
            String note
    ) {
        static final SyncSummary EMPTY = new SyncSummary("none", 0, 0, 0, 0, List.of(), "none");

        public SyncSummary {
            reason = reason == null ? "" : reason;
            grantedNames = grantedNames == null ? List.of() : List.copyOf(grantedNames);
            note = note == null ? "" : note;
        }

        static SyncSummary unavailable(String reason) {
            String note;
            if (!QuestRankConfig.get().enabled()) {
                note = "disabled";
            } else if (!LuckPermsIntegration.isAvailable()) {
                note = "luckperms missing";
            } else {
                note = "unavailable";
            }
            return new SyncSummary(reason, 0, 0, 0, 0, List.of(), note);
        }

        static SyncSummary failed(String reason) {
            return new SyncSummary(reason, 0, 0, 0, 1, List.of(), "error");
        }
    }
}
