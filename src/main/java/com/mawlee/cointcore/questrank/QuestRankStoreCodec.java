package com.mawlee.cointcore.questrank;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Map-shaped codec for {@link QuestRankCompletionStore} so unit tests can round-trip
 * the same keys as world SavedData without Minecraft NBT types.
 */
public final class QuestRankStoreCodec {
    private QuestRankStoreCodec() {
    }

    public static Map<String, Object> saveMap(QuestRankCompletionStore store) {
        List<Map<String, Object>> players = new ArrayList<>();
        Map<UUID, Set<Long>> completed = store.snapshot();
        Map<UUID, Set<Long>> revoked = store.revokedSnapshot();
        Set<UUID> ids = new LinkedHashSet<>(completed.keySet());
        ids.addAll(revoked.keySet());
        for (UUID playerId : ids) {
            Map<String, Object> player = new LinkedHashMap<>();
            player.put("player_id", playerId.toString());
            List<String> quests = new ArrayList<>();
            for (long questId : completed.getOrDefault(playerId, Set.of())) {
                quests.add(QuestRankIds.toHex(questId));
            }
            player.put("quests", quests);
            if (revoked.containsKey(playerId)) {
                player.put("revoked", revoked.get(playerId).stream().map(QuestRankIds::toHex).toList());
            }
            players.add(player);
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("players", players);
        return root;
    }

    public static void loadMap(QuestRankCompletionStore store, Map<String, Object> root) {
        Map<UUID, Set<Long>> loaded = new LinkedHashMap<>();
        Map<UUID, Set<Long>> revoked = new LinkedHashMap<>();
        if (root == null) {
            store.replaceAll(loaded);
            return;
        }
        Object rawPlayers = root.get("players");
        if (!(rawPlayers instanceof List<?> players)) {
            store.replaceAll(loaded);
            return;
        }
        for (Object rawPlayer : players) {
            if (!(rawPlayer instanceof Map<?, ?> playerMap)) {
                continue;
            }
            Object rawId = playerMap.get("player_id");
            if (!(rawId instanceof String idText) || idText.isBlank()) {
                continue;
            }
            UUID playerId;
            try {
                playerId = UUID.fromString(idText);
            } catch (IllegalArgumentException ignored) {
                continue;
            }
            Set<Long> quests = new LinkedHashSet<>();
            Object rawQuests = playerMap.get("quests");
            if (rawQuests instanceof List<?> questList) {
                for (Object rawQuest : questList) {
                    if (rawQuest instanceof String hex) {
                        QuestRankIds.parseHex(hex).ifPresent(quests::add);
                    }
                }
            }
            if (!quests.isEmpty()) {
                loaded.put(playerId, quests);
            }
            Set<Long> revokedQuests = new LinkedHashSet<>();
            if (playerMap.get("revoked") instanceof List<?> questList) {
                for (Object value : questList) {
                    if (value instanceof String hex) {
                        QuestRankIds.parseHex(hex).ifPresent(revokedQuests::add);
                    }
                }
            }
            if (!revokedQuests.isEmpty()) {
                revoked.put(playerId, revokedQuests);
            }
        }
        store.replaceAll(loaded);
        store.loadRevoked(revoked);
    }
}
