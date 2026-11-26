package com.mawlee.cointcore.questrank;

import com.mojang.logging.LogUtils;
import dev.ftb.mods.ftbquests.quest.Quest;
import dev.ftb.mods.ftbquests.quest.ServerQuestFile;
import dev.ftb.mods.ftbquests.quest.TeamData;
import dev.ftb.mods.ftbteams.api.FTBTeamsAPI;
import dev.ftb.mods.ftbteams.api.Team;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.neoforged.fml.ModList;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Typed FTB Quests 2101.1.36 / FTB Teams access for shared rank progress.
 *
 * <p>{@link ServerQuestFile} signatures used here:
 * <ul>
 *   <li>{@code getNullableTeamData(UUID)} / {@code getOrCreateTeamData(UUID)} — team id</li>
 *   <li>{@code getOrCreateTeamData(Team)} — FTB Team, not UUID</li>
 *   <li>{@code getTeamData(Player)} — Optional, player only; there is no {@code getTeamData(UUID)}</li>
 *   <li>{@code getCurrentPlayer()} / {@code withPlayerContext} — player who submitted the task</li>
 * </ul>
 */
public final class FtbQuestProgress {
    private static final Logger LOGGER = LogUtils.getLogger();

    private FtbQuestProgress() {
    }

    public static boolean isQuestsLoaded() {
        return ModList.get().isLoaded("ftbquests");
    }

    public static boolean isTeamsLoaded() {
        return ModList.get().isLoaded("ftbteams");
    }

    public static boolean isAvailable() {
        return isQuestsLoaded() && isTeamsLoaded();
    }

    public static boolean isServerSideFile() {
        ServerQuestFile file = serverFile();
        return file != null && file.isServerSide();
    }

    public static MinecraftServer questServer() {
        ServerQuestFile file = serverFile();
        return file == null ? null : file.server;
    }

    public static UUID currentPlayerId() {
        ServerPlayer player = currentPlayer();
        return player == null ? null : player.getUUID();
    }

    public static ServerPlayer currentPlayer() {
        ServerQuestFile file = serverFile();
        if (file == null) {
            return null;
        }
        try {
            return file.getCurrentPlayer();
        } catch (RuntimeException exception) {
            LOGGER.debug("ServerQuestFile.getCurrentPlayer failed", exception);
            return null;
        }
    }

    public static Set<UUID> members(UUID teamId) {
        if (teamId == null || !isManagerLoaded()) {
            return Set.of();
        }
        return FTBTeamsAPI.api().getManager().getTeamByID(teamId)
                .map(team -> Set.copyOf(team.getMembers())).orElse(Set.of());
    }

    public static Set<UUID> membersForPlayer(UUID playerId) {
        return teamOf(playerId).map(team -> Set.copyOf(team.getMembers())).orElse(Set.of());
    }

    public static Set<UUID> allMembers() {
        if (!isManagerLoaded()) {
            return Set.of();
        }
        Set<UUID> members = new LinkedHashSet<>();
        for (Team team : FTBTeamsAPI.api().getManager().getTeams()) {
            members.addAll(team.getMembers());
        }
        return Set.copyOf(members);
    }

    /** Read only: a sync must not reset progress, tasks or reward claims. */
    public static Set<Long> completedMapped(UUID playerId, Set<Long> mappedIds) {
        ServerQuestFile file = serverFile();
        Optional<Team> team = teamOf(playerId);
        if (file == null || team.isEmpty() || mappedIds == null || mappedIds.isEmpty()) {
            return Set.of();
        }
        TeamData data = teamData(file, team.get().getId());
        if (data == null) {
            return Set.of();
        }
        Set<Long> completed = new LinkedHashSet<>();
        for (long questId : mappedIds) {
            Quest quest = file.getQuest(questId);
            if (quest != null && data.isCompleted(quest)) {
                completed.add(questId);
            }
        }
        return Set.copyOf(completed);
    }

    private static Optional<Team> teamOf(UUID playerId) {
        if (playerId == null || !isManagerLoaded()) {
            return Optional.empty();
        }
        return FTBTeamsAPI.api().getManager().getTeamForPlayerID(playerId);
    }

    private static boolean isManagerLoaded() {
        return isTeamsLoaded() && FTBTeamsAPI.api().isManagerLoaded();
    }

    public static List<UUID> playerIds(Collection<?> players) {
        if (players == null || players.isEmpty()) {
            return List.of();
        }
        List<UUID> ids = new ArrayList<>();
        for (Object value : players) {
            if (value instanceof Player player && !ids.contains(player.getUUID())) {
                ids.add(player.getUUID());
            }
        }
        return List.copyOf(ids);
    }

    /**
     * Team progress lookup uses UUID overloads only. Never {@code getTeamData(UUID)}:
     * that method takes {@link Player} and a UUID argument crashes with
     * {@code IllegalArgumentException: argument type mismatch}.
     */
    static TeamData teamData(ServerQuestFile file, UUID teamId) {
        if (file == null || teamId == null) {
            return null;
        }
        return file.getNullableTeamData(teamId);
    }

    private static ServerQuestFile serverFile() {
        if (!isQuestsLoaded()) {
            return null;
        }
        try {
            return ServerQuestFile.INSTANCE;
        } catch (Throwable exception) {
            LOGGER.debug("ServerQuestFile.INSTANCE unavailable", exception);
            return null;
        }
    }
}
