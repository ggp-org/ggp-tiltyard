package org.ggp.tiltyard;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.cloud.Timestamp;
import com.google.cloud.datastore.Blob;
import com.google.cloud.datastore.BlobValue;
import com.google.cloud.datastore.Datastore;
import com.google.cloud.datastore.DatastoreException;
import com.google.cloud.datastore.Entity;
import com.google.cloud.datastore.Key;
import com.google.cloud.datastore.ListValue;
import com.google.cloud.datastore.Query;
import com.google.cloud.datastore.QueryResults;
import com.google.cloud.datastore.StringValue;
import com.google.cloud.datastore.StructuredQuery;
import com.google.cloud.datastore.Transaction;
import com.google.cloud.datastore.Value;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.ggp.cloud.datastore.DatastoreClients;

/**
 * Cloud Datastore implementation reading/writing legacy Tiltyard entity kinds in place
 * ({@code Player}, {@code TournamentData}, {@code SchedulerConfig}).
 */
public final class DatastoreTiltyardStore implements TiltyardStore {
    public static final String PLAYER_KIND = "Player";
    public static final String TOURNAMENT_KIND = "TournamentData";
    public static final String SCHEDULER_KIND = "SchedulerConfig";
    public static final String SCHEDULER_KEY = "SchedulerConfig";
    public static final String SCHEDULER_LEASE_KIND = "SchedulerLease";
    public static final String SCHEDULER_LEASE_KEY = "default";
    public static final String ACTIVE_PLAYER_BUSY_KIND = "ActivePlayerBusy";
    public static final String MATCH_CHECKPOINT_KIND = "MatchCheckpoint";
    public static final String BUG_REPORT_CONTACT_KIND = "BugReportContact";
    private static final long CHECKPOINT_TTL_MS = 24L * 60L * 60L * 1000L;
    private static final int MAX_TX_ATTEMPTS = 5;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Datastore datastore;

    public DatastoreTiltyardStore(Datastore datastore) {
        this.datastore = datastore;
    }

    @Override
    public List<PlayerRecord> listPlayers() {
        Query<Entity> query = Query.newEntityQueryBuilder().setKind(PLAYER_KIND).build();
        QueryResults<Entity> results = datastore.run(query);
        List<PlayerRecord> players = new ArrayList<>();
        while (results.hasNext()) {
            players.add(fromPlayerEntity(results.next()));
        }
        players.sort(Comparator.comparing(PlayerRecord::name, String.CASE_INSENSITIVE_ORDER));
        return players;
    }

    @Override
    public List<PlayerRecord> listEnabledPlayers() {
        Query<Entity> query = Query.newEntityQueryBuilder()
            .setKind(PLAYER_KIND)
            .setFilter(StructuredQuery.PropertyFilter.eq("isEnabled", true))
            .build();
        QueryResults<Entity> results = datastore.run(query);
        List<PlayerRecord> players = new ArrayList<>();
        while (results.hasNext()) {
            players.add(fromPlayerEntity(results.next()));
        }
        players.sort(Comparator.comparing(PlayerRecord::name, String.CASE_INSENSITIVE_ORDER));
        return players;
    }

    @Override
    public Optional<PlayerRecord> getPlayer(String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        Key key = datastore.newKeyFactory().setKind(PLAYER_KIND).newKey(name);
        Entity entity = datastore.get(key);
        return entity == null ? Optional.empty() : Optional.of(fromPlayerEntity(entity));
    }

    @Override
    public void savePlayer(PlayerRecord p) {
        datastore.put(buildPlayerEntity(p));
    }

    private Entity buildPlayerEntity(PlayerRecord p) {
        Key key = datastore.newKeyFactory().setKind(PLAYER_KIND).newKey(p.name());
        return Entity.newBuilder(key)
            .set("theName", p.name())
            .set("theURL", nullToEmpty(p.url()))
            .set("isEnabled", p.enabled())
            .set("isPingable", p.pingable())
            .set("isRegisteredForTourney", p.registeredForTourney())
            .set("gdlVersion", nullToEmpty(p.gdlVersion()))
            .set("visibleEmail", nullToEmpty(p.visibleEmail()))
            .set("visibleWebsite", nullToEmpty(p.visibleWebsite()))
            .set("exponentURL", nullToEmpty(p.exponentUrl()))
            .set("exponentVizURL", nullToEmpty(p.exponentVizUrl()))
            .set("theCountryCode", nullToEmpty(p.countryCode()))
            .set("infoStatus", nullToEmpty(p.infoStatus()))
            .set("infoError", nullToEmpty(p.infoError()))
            .set("infoFull", StringValue.newBuilder(nullToEmpty(p.infoFull())).setExcludeFromIndexes(true).build())
            .set("nStrikes", (long) p.strikes())
            .set("nPingStrikes", (long) p.pingStrikes())
            .set("imageLargeURL", nullToEmpty(p.imageLargeUrl()))
            .set("imageThumbURL", nullToEmpty(p.imageThumbUrl()))
            .set("avatarObjectKey", nullToEmpty(p.avatarObjectKey()))
            .set("theOwnerEmails", toStringListValue(p.ownerEmails()))
            .set("theOwnerLocalIds", toStringListValue(p.ownerLocalIds()))
            .set("lastActiveAt", p.lastActiveAt())
            .build();
    }

    @Override
    public boolean createPlayerIfAbsent(PlayerRecord record) {
        if (record == null || record.name() == null || record.name().isBlank()) {
            return false;
        }
        Key key = datastore.newKeyFactory().setKind(PLAYER_KIND).newKey(record.name());
        for (int attempt = 1; attempt <= MAX_TX_ATTEMPTS; attempt++) {
            Transaction tx = datastore.newTransaction();
            try {
                if (tx.get(key) != null) {
                    tx.rollback();
                    return false;
                }
                tx.put(buildPlayerEntity(record));
                tx.commit();
                return true;
            } catch (DatastoreException e) {
                if (tx.isActive()) tx.rollback();
                if (!isRetryable(e) || attempt == MAX_TX_ATTEMPTS) throw e;
                sleepBackoff(attempt);
            } finally {
                if (tx.isActive()) tx.rollback();
            }
        }
        return false;
    }

    @Override
    public Optional<PlayerRecord> updatePlayer(String name, java.util.function.UnaryOperator<PlayerRecord> mutator) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        Key key = datastore.newKeyFactory().setKind(PLAYER_KIND).newKey(name);
        for (int attempt = 1; attempt <= MAX_TX_ATTEMPTS; attempt++) {
            Transaction tx = datastore.newTransaction();
            try {
                Entity existing = tx.get(key);
                if (existing == null) {
                    tx.rollback();
                    return Optional.empty();
                }
                PlayerRecord current = fromPlayerEntity(existing);
                PlayerRecord updated = mutator.apply(current);
                if (updated == null) {
                    tx.rollback();
                    return Optional.of(current);
                }
                tx.put(buildPlayerEntity(updated));
                tx.commit();
                return Optional.of(updated);
            } catch (DatastoreException e) {
                if (tx.isActive()) tx.rollback();
                if (!isRetryable(e) || attempt == MAX_TX_ATTEMPTS) throw e;
                sleepBackoff(attempt);
            } finally {
                if (tx.isActive()) tx.rollback();
            }
        }
        return Optional.empty();
    }

    @Override
    public Set<String> listBusyPlayerNames(long nowMs) {
        Query<Entity> query = Query.newEntityQueryBuilder()
            .setKind(ACTIVE_PLAYER_BUSY_KIND)
            .build();
        QueryResults<Entity> results = datastore.run(query);
        Set<String> busy = new HashSet<>();
        while (results.hasNext()) {
            Entity entity = results.next();
            long expiresAtMs = DatastoreClients.getLongOrDefault(entity, "expiresAtMs", 0L);
            if (expiresAtMs > nowMs && entity.getKey().hasName()) {
                busy.add(entity.getKey().getName());
            }
        }
        return busy;
    }

    @Override
    public boolean tryMarkPlayerBusy(String playerName, String matchKey, long nowMs, long ttlMs) {
        if (playerName == null || playerName.isBlank() || matchKey == null || matchKey.isBlank() || ttlMs <= 0L) {
            return false;
        }
        Key key = datastore.newKeyFactory().setKind(ACTIVE_PLAYER_BUSY_KIND).newKey(playerName);
        Transaction tx = datastore.newTransaction();
        try {
            Entity existing = tx.get(key);
            if (existing != null) {
                String existingMatch = DatastoreClients.getStringOrDefault(existing, "matchKey", "");
                long expiresAtMs = DatastoreClients.getLongOrDefault(existing, "expiresAtMs", 0L);
                if (!matchKey.equals(existingMatch) && expiresAtMs > nowMs) {
                    tx.rollback();
                    return false;
                }
            }
            long expiresAtMs = nowMs + ttlMs;
            com.google.cloud.Timestamp expireTs = com.google.cloud.Timestamp.ofTimeSecondsAndNanos(
                expiresAtMs / 1000L, (int) ((expiresAtMs % 1000L) * 1_000_000L)
            );
            Entity marker = Entity.newBuilder(key)
                .set("matchKey", matchKey)
                .set("expiresAtMs", expiresAtMs)
                .set("updatedAtMs", nowMs)
                .set("expireAt", expireTs)
                .build();
            tx.put(marker);
            tx.commit();
            return true;
        } catch (DatastoreException e) {
            if (tx.isActive()) tx.rollback();
            return false;
        }
    }

    @Override
    public void clearPlayerBusy(String playerName, String matchKey) {
        if (playerName == null || playerName.isBlank() || matchKey == null || matchKey.isBlank()) {
            return;
        }
        Key key = datastore.newKeyFactory().setKind(ACTIVE_PLAYER_BUSY_KIND).newKey(playerName);
        Transaction tx = datastore.newTransaction();
        try {
            Entity existing = tx.get(key);
            if (existing != null && matchKey.equals(DatastoreClients.getStringOrDefault(existing, "matchKey", ""))) {
                tx.delete(key);
                tx.commit();
            } else {
                tx.rollback();
            }
        } catch (DatastoreException e) {
            if (tx.isActive()) tx.rollback();
        }
    }

    @Override
    public void saveMatchCheckpoint(MatchCheckpoint checkpoint) {
        if (checkpoint == null || checkpoint.matchKey() == null || checkpoint.matchKey().isBlank()) {
            return;
        }
        try {
            byte[] jsonBytes = MAPPER.writeValueAsBytes(checkpoint);
            byte[] gzipped = gzip(jsonBytes);
            long expireAtMs = System.currentTimeMillis() + CHECKPOINT_TTL_MS;
            Timestamp expireTs = Timestamp.ofTimeSecondsAndNanos(
                expireAtMs / 1000L, (int) ((expireAtMs % 1000L) * 1_000_000L)
            );
            Key key = datastore.newKeyFactory().setKind(MATCH_CHECKPOINT_KIND).newKey(checkpoint.matchKey());
            Entity entity = Entity.newBuilder(key)
                .set("payloadGzip", BlobValue.newBuilder(Blob.copyFrom(gzipped)).setExcludeFromIndexes(true).build())
                .set("continuationSeq", (long) checkpoint.continuationSeq())
                .set("updatedAtMs", checkpoint.updatedAtMs())
                .set("expireAt", expireTs)
                .build();
            datastore.put(entity);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed serializing match checkpoint " + checkpoint.matchKey(), e);
        }
    }

    @Override
    public Optional<MatchCheckpoint> getMatchCheckpoint(String matchKey) {
        if (matchKey == null || matchKey.isBlank()) {
            return Optional.empty();
        }
        Key key = datastore.newKeyFactory().setKind(MATCH_CHECKPOINT_KIND).newKey(matchKey);
        Entity entity = datastore.get(key);
        if (entity == null || !entity.contains("payloadGzip")) {
            return Optional.empty();
        }
        try {
            byte[] gzipped = entity.getBlob("payloadGzip").toByteArray();
            byte[] jsonBytes = gunzip(gzipped);
            return Optional.of(MAPPER.readValue(jsonBytes, MatchCheckpoint.class));
        } catch (IOException e) {
            throw new UncheckedIOException("Failed deserializing match checkpoint " + matchKey, e);
        }
    }

    @Override
    public void deleteMatchCheckpoint(String matchKey) {
        if (matchKey == null || matchKey.isBlank()) {
            return;
        }
        try {
            Key key = datastore.newKeyFactory().setKind(MATCH_CHECKPOINT_KIND).newKey(matchKey);
            datastore.delete(key);
        } catch (DatastoreException ignored) {
            // Best-effort cleanup; TTL removes expired checkpoints automatically.
        }
    }

    private static byte[] gzip(byte[] raw) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(64, raw.length / 3));
        try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
            gz.write(raw);
        }
        return out.toByteArray();
    }

    private static byte[] gunzip(byte[] compressed) throws IOException {
        try (GZIPInputStream gz = new GZIPInputStream(new ByteArrayInputStream(compressed));
             ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(128, compressed.length * 3))) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = gz.read(buf)) >= 0) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    private static boolean isRetryable(DatastoreException e) {
        return e.getCode() == 10 || e.getCode() == 4; // ABORTED or DEADLINE_EXCEEDED
    }

    private static void sleepBackoff(int attempt) {
        try {
            Thread.sleep(25L * attempt);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public List<TournamentRecord> listTournaments() {
        Query<Entity> query = Query.newEntityQueryBuilder().setKind(TOURNAMENT_KIND).build();
        QueryResults<Entity> results = datastore.run(query);
        List<TournamentRecord> list = new ArrayList<>();
        while (results.hasNext()) {
            list.add(fromTournamentEntity(results.next()));
        }
        list.sort(Comparator.comparing(TournamentRecord::tournamentKey).reversed());
        return list;
    }

    @Override
    public Optional<TournamentRecord> getTournament(String tournamentKey) {
        if (tournamentKey == null || tournamentKey.isBlank()) {
            return Optional.empty();
        }
        Key key = datastore.newKeyFactory().setKind(TOURNAMENT_KIND).newKey(tournamentKey);
        Entity entity = datastore.get(key);
        return entity == null ? Optional.empty() : Optional.of(fromTournamentEntity(entity));
    }

    @Override
    public void saveTournament(TournamentRecord t) {
        Key key = datastore.newKeyFactory().setKind(TOURNAMENT_KIND).newKey(t.tournamentKey());
        Entity.Builder b = Entity.newBuilder(key)
            .set("tournamentKey", t.tournamentKey())
            .set("hasBegun", t.hasBegun())
            .set("hasFinished", t.hasFinished())
            .set("playersInvolved", toStringListValue(t.playersInvolved()))
            .set("persistedAdminActions", toStringListValue(t.adminActions()))
            .set("cachedDisplayData", StringValue.newBuilder(nullToEmpty(t.cachedDisplayDataJson())).setExcludeFromIndexes(true).build())
            .set("tournamentConfigYAML", StringValue.newBuilder(nullToEmpty(t.configYaml())).setExcludeFromIndexes(true).build());
        datastore.put(b.build());
    }

    @Override
    public SchedulerState getSchedulerState() {
        Key key = datastore.newKeyFactory().setKind(SCHEDULER_KIND).newKey(SCHEDULER_KEY);
        Entity entity = datastore.get(key);
        if (entity == null) {
            return SchedulerState.pausedDefault();
        }
        boolean drained = DatastoreClients.getBooleanOrDefault(entity, "isDrained", true);
        boolean drainedExcept = DatastoreClients.getBooleanOrDefault(entity, "isDrainedExceptTournament", false);
        return new SchedulerState(drained, drainedExcept);
    }

    @Override
    public void saveSchedulerState(SchedulerState state) {
        Key key = datastore.newKeyFactory().setKind(SCHEDULER_KIND).newKey(SCHEDULER_KEY);
        Entity entity = Entity.newBuilder(key)
            .set("thePrimaryKey", SCHEDULER_KEY)
            .set("isDrained", state.isDrained())
            .set("isDrainedExceptTournament", state.isDrainedExceptTournament())
            .build();
        datastore.put(entity);
    }

    @Override
    public boolean tryAcquireSchedulingLease(String ownerId, long nowMs, long ttlMs) {
        if (ownerId == null || ownerId.isBlank() || ttlMs <= 0L) {
            return false;
        }
        Transaction tx = datastore.newTransaction();
        try {
            Key key = datastore.newKeyFactory().setKind(SCHEDULER_LEASE_KIND).newKey(SCHEDULER_LEASE_KEY);
            Entity existing = tx.get(key);
            if (existing != null) {
                String existingOwner = DatastoreClients.getStringOrDefault(existing, "ownerId", "");
                long expiresAtMs = DatastoreClients.getLongOrDefault(existing, "expiresAtMs", 0L);
                if (!ownerId.equals(existingOwner) && expiresAtMs > nowMs) {
                    tx.rollback();
                    return false;
                }
            }
            Entity updated = Entity.newBuilder(key)
                .set("ownerId", ownerId)
                .set("acquiredAtMs", nowMs)
                .set("expiresAtMs", nowMs + ttlMs)
                .build();
            tx.put(updated);
            tx.commit();
            return true;
        } catch (DatastoreException e) {
            if (tx.isActive()) {
                tx.rollback();
            }
            return false;
        }
    }

    @Override
    public boolean renewSchedulingLease(String ownerId, long nowMs, long ttlMs) {
        if (ownerId == null || ownerId.isBlank() || ttlMs <= 0L) {
            return false;
        }
        Transaction tx = datastore.newTransaction();
        try {
            Key key = datastore.newKeyFactory().setKind(SCHEDULER_LEASE_KIND).newKey(SCHEDULER_LEASE_KEY);
            Entity existing = tx.get(key);
            if (existing == null) {
                tx.rollback();
                return false;
            }
            String existingOwner = DatastoreClients.getStringOrDefault(existing, "ownerId", "");
            if (!ownerId.equals(existingOwner)) {
                tx.rollback();
                return false;
            }
            long acquiredAtMs = DatastoreClients.getLongOrDefault(existing, "acquiredAtMs", nowMs);
            Entity updated = Entity.newBuilder(key)
                .set("ownerId", ownerId)
                .set("acquiredAtMs", acquiredAtMs)
                .set("expiresAtMs", nowMs + ttlMs)
                .build();
            tx.put(updated);
            tx.commit();
            return true;
        } catch (DatastoreException e) {
            if (tx.isActive()) {
                tx.rollback();
            }
            return false;
        }
    }

    @Override
    public void releaseSchedulingLease(String ownerId) {
        if (ownerId == null || ownerId.isBlank()) {
            return;
        }
        Transaction tx = datastore.newTransaction();
        try {
            Key key = datastore.newKeyFactory().setKind(SCHEDULER_LEASE_KIND).newKey(SCHEDULER_LEASE_KEY);
            Entity existing = tx.get(key);
            if (existing != null && ownerId.equals(DatastoreClients.getStringOrDefault(existing, "ownerId", ""))) {
                tx.delete(key);
                tx.commit();
            } else {
                tx.rollback();
            }
        } catch (DatastoreException e) {
            if (tx.isActive()) {
                tx.rollback();
            }
        }
    }

    @Override
    public void saveBugReportContact(BugReportContact record) {
        if (record == null || record.id() == null || record.id().isBlank()) {
            return;
        }
        Key key = datastore.newKeyFactory().setKind(BUG_REPORT_CONTACT_KIND).newKey(record.id());
        Entity entity = Entity.newBuilder(key)
            .set("repo", nullToEmpty(record.repo()))
            .set("issueNumber", (long) record.issueNumber())
            .set("issueUrl", nullToEmpty(record.issueUrl()))
            .set("contactEmail", nullToEmpty(record.contactEmail()))
            .set("pageUrl", StringValue.newBuilder(nullToEmpty(record.pageUrl())).setExcludeFromIndexes(true).build())
            .set("createdAtMs", record.createdAtMs())
            .build();
        datastore.put(entity);
    }

    private static PlayerRecord fromPlayerEntity(Entity e) {
        String name = e.getKey().getName();
        if (name == null || name.isBlank()) {
            name = DatastoreClients.getStringOrDefault(e, "theName", "");
        }
        Set<String> ownerEmails = new HashSet<>(DatastoreClients.getStringList(e, "theOwnerEmails"));
        Set<String> ownerLocalIds = new HashSet<>(DatastoreClients.getStringList(e, "theOwnerLocalIds"));
        return new PlayerRecord(
            name,
            DatastoreClients.getStringOrDefault(e, "theURL", ""),
            DatastoreClients.getBooleanOrDefault(e, "isEnabled", false),
            DatastoreClients.getBooleanOrDefault(e, "isPingable", true),
            DatastoreClients.getBooleanOrDefault(e, "isRegisteredForTourney", false),
            DatastoreClients.getStringOrDefault(e, "gdlVersion", "GDLv1"),
            DatastoreClients.getStringOrDefault(e, "visibleEmail", ""),
            DatastoreClients.getStringOrDefault(e, "visibleWebsite", ""),
            DatastoreClients.getStringOrDefault(e, "exponentURL", ""),
            DatastoreClients.getStringOrDefault(e, "exponentVizURL", ""),
            DatastoreClients.getStringOrDefault(e, "theCountryCode", ""),
            DatastoreClients.getStringOrDefault(e, "infoStatus", "waiting"),
            DatastoreClients.getStringOrDefault(e, "infoError", ""),
            DatastoreClients.getStringOrDefault(e, "infoFull", ""),
            (int) DatastoreClients.getLongOrDefault(e, "nStrikes", 0L),
            (int) DatastoreClients.getLongOrDefault(e, "nPingStrikes", 0L),
            DatastoreClients.getStringOrDefault(e, "imageLargeURL", ""),
            DatastoreClients.getStringOrDefault(e, "imageThumbURL", ""),
            DatastoreClients.getStringOrDefault(e, "avatarObjectKey", ""),
            Set.copyOf(ownerEmails),
            Set.copyOf(ownerLocalIds),
            DatastoreClients.getLongOrDefault(e, "lastActiveAt", 0L)
        );
    }

    private static TournamentRecord fromTournamentEntity(Entity e) {
        String key = e.getKey().getName();
        if (key == null || key.isBlank()) {
            key = DatastoreClients.getStringOrDefault(e, "tournamentKey", "");
        }
        return new TournamentRecord(
            key,
            DatastoreClients.getBooleanOrDefault(e, "hasBegun", false),
            DatastoreClients.getBooleanOrDefault(e, "hasFinished", false),
            DatastoreClients.getStringList(e, "playersInvolved"),
            DatastoreClients.getStringList(e, "persistedAdminActions"),
            DatastoreClients.getStringOrDefault(e, "cachedDisplayData", "{}"),
            DatastoreClients.getStringOrDefault(e, "tournamentConfigYAML", "")
        );
    }

    private static ListValue toStringListValue(Iterable<String> items) {
        List<Value<?>> values = new ArrayList<>();
        if (items != null) {
            for (String item : items) {
                if (item != null && !item.isBlank()) {
                    values.add(StringValue.of(item));
                }
            }
        }
        return ListValue.of(values);
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }
}
