package io.github.tootertutor.ModularPacks.data;

import java.io.File;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.logging.Logger;

import io.github.tootertutor.ModularPacks.ModularPacksPlugin;
import io.github.tootertutor.ModularPacks.resource.PlayerResourcePackPreference;

public final class SQLiteBackpackRepository {

    private final File databaseFile;
    private final Logger logger;
    private final Function<BackpackData, byte[]> encodeContents;
    private final SQLiteWorkQueue queue;
    private final ModuleTickEligibilityCache moduleTickEligibility = new ModuleTickEligibilityCache();
    private final ModuleTickStateCache moduleTickStates = new ModuleTickStateCache();
    private Connection connection;

    public SQLiteBackpackRepository(ModularPacksPlugin plugin) {
        this(new File(plugin.getDataFolder(), "backpacks.db"), plugin.getLogger(),
                plugin.backpackStorage()::encodedContents);
    }

    SQLiteBackpackRepository(File databaseFile, Logger logger, Function<BackpackData, byte[]> encodeContents) {
        this.databaseFile = databaseFile;
        this.logger = logger;
        this.encodeContents = encodeContents;
        this.queue = new SQLiteWorkQueue(logger);
    }

    public void init() {
        queue.write(this::initOnWorker);
    }

    private void initOnWorker() {
        moduleTickEligibility.clear();
        moduleTickStates.clear();
        try {
            String url = "jdbc:sqlite:" + databaseFile.getAbsolutePath();

            // Enable connection pooling optimizations for SQLite
            url += "?journal_mode=WAL&synchronous=NORMAL&cache_size=10000&temp_store=MEMORY";

            connection = DriverManager.getConnection(url);

            // Enable Write-Ahead Logging for better concurrency
            try (Statement st = connection.createStatement()) {
                st.execute("PRAGMA journal_mode=WAL;");
                st.execute("PRAGMA synchronous=NORMAL;");
                st.execute("PRAGMA cache_size=10000;");
                st.execute("PRAGMA temp_store=MEMORY;");
                st.execute("PRAGMA busy_timeout=5000;"); // 5 second timeout for locked databases
            }

            try (Statement st = connection.createStatement()) {
                st.executeUpdate("""
                            CREATE TABLE IF NOT EXISTS backpacks (
                              backpack_id TEXT PRIMARY KEY,
                              backpack_type TEXT NOT NULL,
                              contents BLOB,
                              owner_uuid TEXT,
                              owner_name TEXT,
                              created_at INTEGER,
                              updated_at INTEGER
                            );
                        """);
                // Schema migrations with logging
                migrateColumn(st, "backpacks", "owner_uuid", "TEXT");
                migrateColumn(st, "backpacks", "owner_name", "TEXT");
                migrateColumn(st, "backpacks", "created_at", "INTEGER");
                migrateColumn(st, "backpacks", "updated_at", "INTEGER");
                migrateColumn(st, "backpacks", "is_shared", "BOOLEAN DEFAULT 0");
                migrateColumn(st, "backpacks", "placed_public", "BOOLEAN NOT NULL DEFAULT 1");
                migrateColumn(st, "backpacks", "module_access_owner", "TEXT");
                migrateColumn(st, "backpacks", "share_password", "TEXT");
                migrateColumn(st, "backpacks", "share_host_id", "TEXT");
                migrateColumn(st, "backpacks", "sort_locked", "BOOLEAN DEFAULT 0");
                migrateColumn(st, "backpacks", "backpack_name", "TEXT DEFAULT ''");

                st.executeUpdate("""
                            CREATE TABLE IF NOT EXISTS backpack_modules (
                              backpack_id TEXT NOT NULL,
                              slot_index INTEGER NOT NULL,
                              module_id TEXT NOT NULL,
                              module_snapshot BLOB,
                              module_state BLOB,
                              PRIMARY KEY (backpack_id, slot_index)
                            );
                        """);
                migrateColumn(st, "backpack_modules", "module_state", "BLOB");

                // Void module audit + recovery log (full item bytes preserved)
                st.executeUpdate("""
                            CREATE TABLE IF NOT EXISTS voided_items (
                              id INTEGER PRIMARY KEY AUTOINCREMENT,
                              created_at INTEGER NOT NULL,
                              player_uuid TEXT,
                              player_name TEXT,
                              backpack_id TEXT NOT NULL,
                              backpack_type TEXT,
                              void_module_id TEXT,
                              item_type TEXT,
                              amount INTEGER,
                              item_bytes BLOB NOT NULL,
                              world TEXT,
                              x REAL,
                              y REAL,
                              z REAL,
                              recovered_at INTEGER,
                              recovered_by TEXT,
                              recovered_by_name TEXT
                            );
                        """);
                st.executeUpdate("""
                            CREATE INDEX IF NOT EXISTS idx_voided_items_player_time
                            ON voided_items(player_uuid, created_at DESC);
                        """);
                st.executeUpdate("""
                            CREATE INDEX IF NOT EXISTS idx_voided_items_backpack_time
                            ON voided_items(backpack_id, created_at DESC);
                        """);
                st.executeUpdate("""
                            CREATE INDEX IF NOT EXISTS idx_voided_items_recovered
                            ON voided_items(recovered_at);
                        """);

                st.executeUpdate("""
                            CREATE TABLE IF NOT EXISTS player_resource_pack_preferences (
                              player_uuid TEXT NOT NULL,
                              pack_id TEXT NOT NULL,
                              sort_order INTEGER NOT NULL,
                              PRIMARY KEY (player_uuid, pack_id)
                            );
                        """);

            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to init SQLite", e);
        }
    }

    public ModuleTickEligibilityCache moduleTickEligibility() {
        return moduleTickEligibility;
    }

    public void close() {
        queue.close(this::closeOnWorker);
        moduleTickEligibility.clear();
        moduleTickStates.clear();
    }

    private void closeOnWorker() {
        try {
            if (connection != null && !connection.isClosed()) {
                // Checkpoint WAL file before closing
                try (Statement st = connection.createStatement()) {
                    st.execute("PRAGMA wal_checkpoint(TRUNCATE);");
                } catch (SQLException e) {
                    logger.warning("Failed to checkpoint WAL: " + e.getMessage());
                }
                connection.close();
            }
        } catch (SQLException e) {
            logger.warning("Failed to close database connection: " + e.getMessage());
        }
    }

    /**
     * Get the current connection, reconnecting if necessary.
     * This helps recover from connection failures.
     */
    private Connection getConnection() throws SQLException {
        if (connection == null || connection.isClosed()) {
            logger.warning("Database connection lost, reconnecting...");
            initOnWorker();
        }
        return connection;
    }

    public BackpackData loadOrCreate(UUID backpackId, String backpackType) {
        return queue.call(() -> loadOrCreateOnWorker(backpackId, backpackType));
    }

    private BackpackData loadOrCreateOnWorker(UUID backpackId, String backpackType) {
        BackpackData data = new BackpackData(backpackId, backpackType);

        try {
            Connection conn = getConnection();
            // Load share metadata from the requesting backpackId
            UUID effectiveId = backpackId;
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT share_host_id, share_password, is_shared, placed_public FROM backpacks WHERE backpack_id = ?")) {
                ps.setString(1, backpackId.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        String hostIdStr = rs.getString("share_host_id");
                        String password = rs.getString("share_password");
                        boolean isShared = rs.getBoolean("is_shared");
                        data.placedPublic(rs.getBoolean("placed_public"));

                        if (hostIdStr != null) {
                            // This is a joined backpack; load host's data
                            effectiveId = UUID.fromString(hostIdStr);
                            data.setShared(isShared);
                            data.sharePassword(password);
                            data.shareHostId(UUID.fromString(hostIdStr));
                        } else if (isShared) {
                            // This is a host backpack (shared but no host_id)
                            data.setShared(isShared);
                            data.sharePassword(password);
                        }
                    } else {
                        // Own backpack doesn't exist yet; ensure it will be created
                        // This is necessary to have the share columns initialized
                        try (PreparedStatement ins = getConnection().prepareStatement(
                                "INSERT INTO backpacks(backpack_id, backpack_type, contents, is_shared, share_password, share_host_id) VALUES(?,?,?,?,?,?)")) {
                            ins.setString(1, backpackId.toString());
                            ins.setString(2, backpackType);
                            ins.setBytes(3, null);
                            ins.setBoolean(4, false);
                            ins.setString(5, "");
                            ins.setString(6, null);
                            ins.executeUpdate();
                        }
                    }
                }
            }

            // Load contents from effective backpack ID
            try (PreparedStatement ps = getConnection().prepareStatement(
                    "SELECT backpack_type, contents, sort_locked, backpack_name, module_access_owner FROM backpacks WHERE backpack_id = ?")) {
                ps.setString(1, effectiveId.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        data.backpackType(rs.getString("backpack_type"));
                        data.contentsBytes(rs.getBytes("contents"));
                        data.sortLocked(rs.getBoolean("sort_locked"));
                        String moduleOwner = rs.getString("module_access_owner");
                        data.moduleAccessOwner(moduleOwner == null ? null : UUID.fromString(moduleOwner));
                        String name = rs.getString("backpack_name");
                        if (name != null)
                            data.backpackName(name);
                    } else {
                        // insert new host backpack if it doesn't exist
                        try (PreparedStatement ins = getConnection().prepareStatement(
                                "INSERT INTO backpacks(backpack_id, backpack_type, contents, is_shared, share_password, share_host_id, backpack_name) VALUES(?,?,?,?,?,?,?)")) {
                            ins.setString(1, effectiveId.toString());
                            ins.setString(2, backpackType);
                            ins.setBytes(3, null);
                            ins.setBoolean(4, false);
                            ins.setString(5, "");
                            ins.setString(6, null);
                            ins.setString(7, "");
                            ins.executeUpdate();
                        }
                    }
                }
            }

            // modules from effective backpack ID
            try (PreparedStatement ps = getConnection().prepareStatement(
                    "SELECT slot_index, module_id, module_snapshot, module_state FROM backpack_modules WHERE backpack_id = ?")) {
                ps.setString(1, effectiveId.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        readModuleRow(rs, data);
                    }
                }
            }

            return data;
        } catch (SQLException e) {
            throw new RuntimeException("Failed to load backpack " + backpackId, e);
        }
    }

    /**
     * Loads effective module data and backpack metadata without reading the
     * inventory blob.
     * Callers that need inventory contents must load them separately before editing
     * or saving them.
     */
    public BackpackData loadModuleTickData(UUID backpackId, String backpackType) {
        BackpackData cached = queue.readCacheIfIdle(() -> moduleTickStates.find(backpackId));
        if (cached != null)
            return cached;

        return queue.call(() -> {
            BackpackData current = moduleTickStates.find(backpackId);
            if (current != null)
                return current;

            current = loadModuleTickDataOnWorker(backpackId, backpackType);
            moduleTickStates.remember(current);
            return current;
        });
    }

    private BackpackData loadModuleTickDataOnWorker(UUID backpackId, String backpackType) {
        BackpackData data = new BackpackData(backpackId, backpackType);
        try (PreparedStatement ps = getConnection().prepareStatement("""
                SELECT own.share_host_id, own.share_password, own.is_shared,
                       host.backpack_type, host.sort_locked,
                       host.backpack_name, modules.slot_index, modules.module_id,
                       modules.module_snapshot, modules.module_state
                FROM backpacks own
                JOIN backpacks host ON host.backpack_id = COALESCE(own.share_host_id, own.backpack_id)
                LEFT JOIN backpack_modules modules ON modules.backpack_id = host.backpack_id
                WHERE own.backpack_id = ?
                ORDER BY modules.slot_index
                """)) {
            ps.setString(1, backpackId.toString());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String hostId = rs.getString("share_host_id");
                    boolean shared = rs.getBoolean("is_shared");
                    if (hostId != null || shared) {
                        data.setShared(shared);
                        data.sharePassword(rs.getString("share_password"));
                        if (hostId != null) {
                            data.shareHostId(UUID.fromString(hostId));
                        }
                    }
                    data.backpackType(rs.getString("backpack_type"));
                    data.sortLocked(rs.getBoolean("sort_locked"));
                    String name = rs.getString("backpack_name");
                    if (name != null) {
                        data.backpackName(name);
                    }
                    if (rs.getString("module_id") != null) {
                        do {
                            readModuleRow(rs, data);
                        } while (rs.next());
                    }
                    return data;
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to load modules for backpack " + backpackId, e);
        }

        // Keep the existing initialization behavior for missing backpack or host rows.
        return loadOrCreateOnWorker(backpackId, backpackType);
    }

    /**
     * Loads the contents belonging to the effective owner resolved by the module
     * read.
     */
    public void loadModuleTickContents(BackpackData data) {
        queue.write(() -> loadModuleTickContentsOnWorker(data));
    }

    private void loadModuleTickContentsOnWorker(BackpackData data) {
        UUID storageId = data.shareHostId() == null ? data.backpackId() : data.shareHostId();
        try (PreparedStatement ps = getConnection().prepareStatement(
                "SELECT contents FROM backpacks WHERE backpack_id = ?")) {
            ps.setString(1, storageId.toString());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException("Missing backpack " + storageId);
                }
                data.contentsBytes(rs.getBytes("contents"));
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to load contents for backpack " + storageId, e);
        }
    }

    private static void readModuleRow(ResultSet rs, BackpackData data) throws SQLException {
        int slotIndex = rs.getInt("slot_index");
        UUID moduleId = UUID.fromString(rs.getString("module_id"));
        byte[] snapshot = rs.getBytes("module_snapshot");
        byte[] state = rs.getBytes("module_state");

        data.installedModules().put(slotIndex, moduleId);
        if (snapshot != null) {
            data.installedSnapshots().put(moduleId, snapshot);
        }
        if (state != null) {
            data.moduleStates().put(moduleId, state);
        }
    }

    public String findBackpackType(UUID backpackId) {
        return queue.call(() -> findBackpackTypeOnWorker(backpackId));
    }

    private String findBackpackTypeOnWorker(UUID backpackId) {
        if (backpackId == null)
            return null;
        try (PreparedStatement ps = getConnection().prepareStatement(
                "SELECT backpack_type FROM backpacks WHERE backpack_id = ?")) {
            ps.setString(1, backpackId.toString());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getString("backpack_type");
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to query backpack type " + backpackId, e);
        }
        return null;
    }

    public boolean isPlayerValidShareMember(UUID playerId, UUID backpackId) {
        return queue.call(() -> isPlayerValidShareMemberOnWorker(playerId, backpackId));
    }

    private boolean isPlayerValidShareMemberOnWorker(UUID playerId, UUID backpackId) {
        // Check if a player is authorized to access a shared backpack
        // This includes: being a participant in a shared host, or having joined as a
        // player
        if (playerId == null || backpackId == null)
            return false;

        try {
            // Load the backpack to check its share state
            BackpackData data = loadOrCreateOnWorker(backpackId, null);
            if (data == null)
                return false;

            // If it's not shared, only the owner can access (not our concern here)
            if (!data.isShared())
                return false;

            // If loadOrCreate succeeded, this player has a row and is allowed
            return true;

        } catch (Exception e) {
            return false;
        }
    }

    public BackpackData loadJoinerContents(UUID joinerId) {
        return queue.call(() -> loadJoinerContentsOnWorker(joinerId));
    }

    private BackpackData loadJoinerContentsOnWorker(UUID joinerId) {
        // Load ONLY the joiner's original contents from their own row
        // Used when leaving a shared host to restore the joiner's items
        BackpackData data = new BackpackData(joinerId, null);

        try (PreparedStatement ps = getConnection().prepareStatement(
                "SELECT backpack_type, contents FROM backpacks WHERE backpack_id = ?")) {
            ps.setString(1, joinerId.toString());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String type = rs.getString("backpack_type");
                    byte[] contents = rs.getBytes("contents");
                    data.backpackType(type);
                    data.contentsBytes(contents);
                    return data;
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to load joiner contents " + joinerId, e);
        }
        return null;
    }

    public UUID findBackpackByUuidPrefix(String uuidPrefix) {
        return queue.call(() -> findBackpackByUuidPrefixOnWorker(uuidPrefix));
    }

    private UUID findBackpackByUuidPrefixOnWorker(String uuidPrefix) {
        if (uuidPrefix == null || uuidPrefix.isEmpty())
            return null;
        try (PreparedStatement ps = getConnection().prepareStatement(
                "SELECT backpack_id FROM backpacks WHERE backpack_id LIKE ? LIMIT 1")) {
            ps.setString(1, uuidPrefix + "%");
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String idStr = rs.getString("backpack_id");
                    try {
                        return UUID.fromString(idStr);
                    } catch (IllegalArgumentException ex) {
                        return null;
                    }
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to query backpack by prefix " + uuidPrefix, e);
        }
        return null;
    }

    public void ensureBackpackExists(UUID backpackId, String backpackType, UUID ownerUuid, String ownerName) {
        queue.write(() -> {
            moduleTickStates.invalidateStorage(backpackId);
            ensureBackpackExistsOnWorker(backpackId, backpackType, ownerUuid, ownerName);
        });
    }

    private void ensureBackpackExistsOnWorker(UUID backpackId, String backpackType, UUID ownerUuid, String ownerName) {
        if (backpackId == null || backpackType == null)
            return;

        long now = System.currentTimeMillis();

        try (PreparedStatement ins = getConnection().prepareStatement(
                """
                        INSERT OR IGNORE INTO backpacks(backpack_id, backpack_type, contents, owner_uuid, owner_name, created_at, updated_at)
                        VALUES(?,?,?,?,?,?,?)
                        """)) {
            ins.setString(1, backpackId.toString());
            ins.setString(2, backpackType);
            ins.setBytes(3, null);
            ins.setString(4, ownerUuid == null ? null : ownerUuid.toString());
            ins.setString(5, ownerName);
            ins.setLong(6, now);
            ins.setLong(7, now);
            ins.executeUpdate();
        } catch (SQLException e) {
            throw new RuntimeException("Failed to ensure backpack exists " + backpackId, e);
        }

        try (PreparedStatement upd = getConnection().prepareStatement("""
                UPDATE backpacks
                   SET backpack_type = ?,
                       owner_uuid = COALESCE(?, owner_uuid),
                       owner_name = COALESCE(?, owner_name),
                       updated_at = ?
                 WHERE backpack_id = ?
                """)) {
            upd.setString(1, backpackType);
            upd.setString(2, ownerUuid == null ? null : ownerUuid.toString());
            upd.setString(3, ownerName);
            upd.setLong(4, now);
            upd.setString(5, backpackId.toString());
            upd.executeUpdate();
        } catch (SQLException e) {
            throw new RuntimeException("Failed to update backpack metadata " + backpackId, e);
        }
    }

    public List<BackpackSummary> listBackpacksByOwner(UUID ownerUuid) {
        return queue.call(() -> listBackpacksByOwnerOnWorker(ownerUuid));
    }

    private List<BackpackSummary> listBackpacksByOwnerOnWorker(UUID ownerUuid) {
        if (ownerUuid == null)
            return List.of();
        try (PreparedStatement ps = getConnection().prepareStatement("""
                SELECT backpack_id, backpack_type, owner_uuid, owner_name, created_at, updated_at
                  FROM backpacks
                 WHERE owner_uuid = ?
                 ORDER BY COALESCE(created_at, 0) ASC, backpack_id ASC
                """)) {
            ps.setString(1, ownerUuid.toString());
            try (ResultSet rs = ps.executeQuery()) {
                List<BackpackSummary> out = new ArrayList<>();
                while (rs.next()) {
                    UUID id = UUID.fromString(rs.getString("backpack_id"));
                    String type = rs.getString("backpack_type");
                    String owner = rs.getString("owner_uuid");
                    String ownerName = rs.getString("owner_name");
                    long createdAt = rs.getLong("created_at");
                    long updatedAt = rs.getLong("updated_at");
                    out.add(new BackpackSummary(id, type, owner, ownerName, createdAt, updatedAt));
                }
                return out;
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to list backpacks for owner " + ownerUuid, e);
        }
    }

    public void saveBackpack(BackpackData data) {
        submitBackpackSave(data, true);
    }

    /** Copies all mutable data before handing the save to the SQLite worker. */
    public void saveBackpackAsync(BackpackData data) {
        submitBackpackSave(data, false);
    }

    private void submitBackpackSave(BackpackData data, boolean wait) {
        var snapshot = new SaveSnapshot(data.backpackId(), data.getEffectiveBackpackId(), data.backpackType(),
                copyBytes(encodeContents.apply(data)), data.sortLocked(), data.isShared(), data.sharePassword(),
                data.backpackName(), Map.copyOf(data.installedModules()), copyBlobs(data.installedSnapshots()),
                copyBlobs(data.moduleStates()));
        invalidateFor(snapshot);
        queue.save(snapshot.backpackId(), snapshot.storageId(), () -> {
            invalidateFor(snapshot);
            moduleTickStates.invalidateAlias(snapshot.backpackId());
            moduleTickStates.invalidateStorage(snapshot.storageId());
            writeBackpack(snapshot);
        }, wait);
    }

    private void invalidateFor(SaveSnapshot snapshot) {
        moduleTickEligibility.beforeFullWrite(snapshot.backpackId(), snapshot.storageId(), snapshot.modules(),
                snapshot.snapshots());
    }

    private record SaveSnapshot(UUID backpackId, UUID storageId, String type, byte[] contents, boolean sortLocked,
            boolean shared, String password, String name, Map<Integer, UUID> modules, Map<UUID, byte[]> snapshots,
            Map<UUID, byte[]> states) {
    }

    private static byte[] copyBytes(byte[] bytes) {
        return bytes == null ? null : bytes.clone();
    }

    private static Map<UUID, byte[]> copyBlobs(Map<UUID, byte[]> blobs) {
        Map<UUID, byte[]> copy = new HashMap<>();
        blobs.forEach((id, bytes) -> copy.put(id, copyBytes(bytes)));
        return copy;
    }

    private void writeBackpack(SaveSnapshot snapshot) {
        try {
            Connection conn = getConnection();
            conn.setAutoCommit(false);
            try {
                writeBackpackRows(conn, snapshot);
                replaceModules(conn, snapshot.storageId(), snapshot.modules(), snapshot.snapshots(), snapshot.states());
                conn.commit();
            } catch (SQLException | RuntimeException ex) {
                try {
                    conn.rollback();
                } catch (SQLException rollbackFailure) {
                    ex.addSuppressed(rollbackFailure);
                    // Never turn auto-commit back on after a failed rollback.
                    try {
                        conn.close();
                    } catch (SQLException closeFailure) {
                        ex.addSuppressed(closeFailure);
                    }
                    connection = null;
                }
                throw ex;
            } finally {
                if (connection == conn) {
                    conn.setAutoCommit(true);
                }
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to save backpack " + snapshot.backpackId(), ex);
        }
    }

    private static void writeBackpackRows(Connection conn, SaveSnapshot snapshot) throws SQLException {
        boolean linked = !snapshot.storageId().equals(snapshot.backpackId());
        long now = System.currentTimeMillis();
        String storageSql = linked
                ? "UPDATE backpacks SET backpack_type = ?, contents = ?, sort_locked = ?, updated_at = ? WHERE backpack_id = ?"
                : """
                        UPDATE backpacks SET backpack_type = ?, contents = ?, sort_locked = ?, updated_at = ?,
                            is_shared = ?, share_password = ?, share_host_id = NULL, backpack_name = ? WHERE backpack_id = ?
                        """;
        try (PreparedStatement ps = conn.prepareStatement(storageSql)) {
            ps.setString(1, snapshot.type());
            ps.setBytes(2, snapshot.contents());
            ps.setBoolean(3, snapshot.sortLocked());
            ps.setLong(4, now);
            if (linked) {
                ps.setString(5, snapshot.storageId().toString());
            } else {
                ps.setBoolean(5, snapshot.shared());
                ps.setString(6, snapshot.password());
                ps.setString(7, snapshot.name());
                ps.setString(8, snapshot.storageId().toString());
            }
            if (ps.executeUpdate() != 1)
                throw new SQLException("Missing backpack storage row " + snapshot.storageId());
        }

        if (linked) {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE backpacks SET is_shared = ?, share_password = ?, share_host_id = ?, updated_at = ?
                    WHERE backpack_id = ?
                    """)) {
                ps.setBoolean(1, snapshot.shared());
                ps.setString(2, snapshot.password());
                ps.setString(3, snapshot.storageId().toString());
                ps.setLong(4, now);
                ps.setString(5, snapshot.backpackId().toString());
                if (ps.executeUpdate() != 1)
                    throw new SQLException("Missing linked backpack row " + snapshot.backpackId());
            }
        }
    }

    /** Saves module snapshots and state for the backpack that owns them. */
    public void saveModules(BackpackData data) {
        UUID storageId = data.shareHostId() == null ? data.backpackId() : data.shareHostId();
        saveModules(storageId, data.installedModules(), data.installedSnapshots(), data.moduleStates());
    }

    /** Updates access for the physical backpack without changing any linked row. */
    public void savePlacedAccess(UUID backpackId, boolean publicAccess) {
        queue.write(() -> {
            try (PreparedStatement ps = getConnection().prepareStatement(
                    "UPDATE backpacks SET placed_public = ? WHERE backpack_id = ?")) {
                ps.setBoolean(1, publicAccess);
                ps.setString(2, backpackId.toString());
                if (ps.executeUpdate() != 1)
                    throw new IllegalStateException("Missing backpack " + backpackId);
            } catch (SQLException ex) {
                throw new IllegalStateException("Could not save placed access for backpack " + backpackId, ex);
            }
        });
    }

    public void saveBackpackName(UUID storageId, String name) {
        saveMenuSetting(storageId, "UPDATE backpacks SET backpack_name = ? WHERE backpack_id = ?", name);
    }

    public void saveSortLock(UUID storageId, boolean locked) {
        saveMenuSetting(storageId, "UPDATE backpacks SET sort_locked = ? WHERE backpack_id = ?", locked);
    }

    private void saveMenuSetting(UUID storageId, String sql, Object value) {
        queue.write(() -> {
            try (PreparedStatement ps = getConnection().prepareStatement(sql)) {
                ps.setObject(1, value);
                ps.setString(2, storageId.toString());
                if (ps.executeUpdate() != 1)
                    throw new IllegalStateException("Missing storage backpack " + storageId);
                moduleTickStates.invalidateStorage(storageId);
            } catch (SQLException ex) {
                throw new IllegalStateException("Could not save settings for backpack " + storageId, ex);
            }
        });
    }

    public void saveModuleAccess(UUID backpackId, UUID owner) {
        queue.write(() -> {
            try (PreparedStatement ps = getConnection().prepareStatement(
                    "UPDATE backpacks SET module_access_owner = ? WHERE backpack_id = ? AND share_host_id IS NULL")) {
                ps.setString(1, owner == null ? null : owner.toString());
                ps.setString(2, backpackId.toString());
                if (ps.executeUpdate() != 1)
                    throw new IllegalStateException("Missing module policy owner backpack " + backpackId);
            } catch (SQLException ex) {
                throw new IllegalStateException("Could not save module access for backpack " + backpackId, ex);
            }
        });
    }

    public void saveShareMetadataOnly(BackpackData data) {
        UUID requestId = data.backpackId();
        UUID storageId = data.getEffectiveBackpackId();
        moduleTickEligibility.beforeLinkWrite(requestId, storageId);
        queue.write(() -> {
            moduleTickEligibility.beforeLinkWrite(requestId, storageId);
            moduleTickStates.invalidateAlias(requestId);
            saveShareMetadataOnlyOnWorker(data);
        });
    }

    private void saveShareMetadataOnlyOnWorker(BackpackData data) {
        // Save ONLY the share metadata without touching contents
        // Used when joining/leaving to avoid overwriting backpack contents
        try (PreparedStatement ps = getConnection().prepareStatement(
                "UPDATE backpacks SET is_shared = ?, share_password = ?, share_host_id = ?, updated_at = ? WHERE backpack_id = ?")) {
            ps.setBoolean(1, data.isShared());
            ps.setString(2, data.sharePassword());
            ps.setString(3, data.shareHostId() != null ? data.shareHostId().toString() : null);
            ps.setLong(4, System.currentTimeMillis());
            ps.setString(5, data.backpackId().toString());
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new RuntimeException("Failed to save share metadata for " + data.backpackId(), e);
        }
    }

    /** Persists a storage-only change to the backpack that owns the contents. */
    public void saveContents(BackpackData data) {
        byte[] contents = encodeContents.apply(data);
        queue.write(() -> writeContents(data.backpackId(), contents, true));
    }

    /**
     * Saves the group's storage without replacing module state or changing links.
     */
    public void saveMenuContents(BackpackData data, boolean wait) {
        UUID storageId = data.getEffectiveBackpackId();
        byte[] contents = copyBytes(encodeContents.apply(data));
        queue.save(storageId, storageId, () -> writeContents(storageId, contents, true), wait, true);
    }

    private void writeContents(UUID backpackId, byte[] contents, boolean requireRow) {
        try (PreparedStatement ps = getConnection().prepareStatement(
                "UPDATE backpacks SET contents = ?, updated_at = ? WHERE backpack_id = ?")) {
            ps.setBytes(1, contents);
            ps.setLong(2, System.currentTimeMillis());
            ps.setString(3, backpackId.toString());
            if (ps.executeUpdate() != 1 && requireRow)
                throw new IllegalStateException("Missing backpack " + backpackId);
        } catch (SQLException e) {
            throw new RuntimeException("Failed to save contents for " + backpackId, e);
        }
    }

    /**
     * Saves the joiner's personal contents without modifying the host's row or
     * share metadata.
     */
    public void saveJoinerBackup(UUID joinerId, BackpackData data) {
        byte[] contents = encodeContents.apply(data);
        queue.write(() -> writeContents(joinerId, contents, false));
    }

    /**
     * Disconnect all backpacks that have joined the specified host.
     * Sets their is_shared=false, share_host_id=null, share_password=''.
     * Called when a host backpack goes back to private mode.
     */
    public java.util.List<UUID> disconnectAllJoinedBackpacks(UUID hostId) {
        if (hostId == null)
            return List.of();
        moduleTickEligibility.beforeDisconnect(hostId);
        return queue.call(() -> {
            moduleTickEligibility.beforeDisconnect(hostId);
            moduleTickStates.disconnect(hostId);
            return disconnectAllJoinedBackpacksOnWorker(hostId);
        });
    }

    private java.util.List<UUID> disconnectAllJoinedBackpacksOnWorker(UUID hostId) {
        if (hostId == null)
            return java.util.List.of();

        java.util.List<UUID> joinedIds = new java.util.ArrayList<>();

        // Collect joined backpack IDs first (so we can close their sessions)
        try (PreparedStatement find = getConnection()
                .prepareStatement("SELECT backpack_id FROM backpacks WHERE share_host_id = ?")) {
            find.setString(1, hostId.toString());
            try (ResultSet rs = find.executeQuery()) {
                while (rs.next()) {
                    String idStr = rs.getString("backpack_id");
                    try {
                        joinedIds.add(UUID.fromString(idStr));
                    } catch (IllegalArgumentException ignored) {
                    }
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to list joined backpacks for host " + hostId, e);
        }

        // Flip them back to private
        try (PreparedStatement ps = getConnection().prepareStatement(
                "UPDATE backpacks SET is_shared = 0, share_host_id = NULL, share_password = '', updated_at = ? WHERE share_host_id = ?")) {
            ps.setLong(1, System.currentTimeMillis());
            ps.setString(2, hostId.toString());
            int updated = ps.executeUpdate();
            if (updated > 0) {
                logger.info(
                        "[ModularPacks] Disconnected " + updated + " joined backpack(s) from host " + hostId);
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to disconnect joined backpacks from host " + hostId, e);
        }

        return joinedIds;
    }

    /**
     * List backpack IDs that are currently joined to the given host.
     */
    public java.util.List<UUID> listJoinedBackpacks(UUID hostId) {
        return queue.call(() -> listJoinedBackpacksOnWorker(hostId));
    }

    private java.util.List<UUID> listJoinedBackpacksOnWorker(UUID hostId) {
        if (hostId == null)
            return java.util.List.of();

        java.util.List<UUID> out = new java.util.ArrayList<>();
        try (PreparedStatement ps = getConnection()
                .prepareStatement("SELECT backpack_id FROM backpacks WHERE share_host_id = ?")) {
            ps.setString(1, hostId.toString());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String idStr = rs.getString("backpack_id");
                    try {
                        out.add(UUID.fromString(idStr));
                    } catch (IllegalArgumentException ignored) {
                    }
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to list joined backpacks for host " + hostId, e);
        }
        return out;
    }

    /**
     * Helper method for schema migrations with logging.
     */
    private void migrateColumn(Statement st, String table, String column, String definition) {
        try {
            st.executeUpdate("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition);
            logger.info("Added column " + column + " to table " + table);
        } catch (SQLException e) {
            // Column already exists, ignore
        }
    }

    public PlayerResourcePackPreference loadResourcePackPreference(UUID playerId) {
        return queue.call(() -> loadResourcePackPreferenceOnWorker(playerId));
    }

    private PlayerResourcePackPreference loadResourcePackPreferenceOnWorker(UUID playerId) {
        List<String> packIds = new ArrayList<>();
        boolean found = false;
        try (PreparedStatement ps = getConnection().prepareStatement("""
                SELECT pack_id
                  FROM player_resource_pack_preferences
                 WHERE player_uuid = ?
                 ORDER BY sort_order ASC
                """)) {
            ps.setString(1, playerId.toString());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    found = true;
                    String packId = rs.getString("pack_id");
                    if (packId != null && !packId.isBlank()) {
                        packIds.add(packId);
                    }
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to load resource-pack preference for " + playerId, e);
        }
        return found ? new PlayerResourcePackPreference(playerId, packIds) : null;
    }

    public void saveResourcePackPreference(PlayerResourcePackPreference preference) {
        queue.write(() -> saveResourcePackPreferenceOnWorker(preference));
    }

    private void saveResourcePackPreferenceOnWorker(PlayerResourcePackPreference preference) {
        try {
            Connection conn = getConnection();
            boolean previousAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try (PreparedStatement delete = conn.prepareStatement(
                    "DELETE FROM player_resource_pack_preferences WHERE player_uuid = ?")) {
                delete.setString(1, preference.playerId().toString());
                delete.executeUpdate();
            }
            try (PreparedStatement insert = conn.prepareStatement("""
                    INSERT INTO player_resource_pack_preferences(player_uuid, pack_id, sort_order)
                    VALUES(?, ?, ?)
                    """)) {
                if (preference.enabledPackIds().isEmpty()) {
                    insert.setString(1, preference.playerId().toString());
                    insert.setString(2, "");
                    insert.setInt(3, 0);
                    insert.addBatch();
                } else {
                    for (int i = 0; i < preference.enabledPackIds().size(); i++) {
                        insert.setString(1, preference.playerId().toString());
                        insert.setString(2, preference.enabledPackIds().get(i));
                        insert.setInt(3, i);
                        insert.addBatch();
                    }
                }
                insert.executeBatch();
            }
            conn.commit();
            conn.setAutoCommit(previousAutoCommit);
        } catch (SQLException e) {
            try {
                getConnection().rollback();
                getConnection().setAutoCommit(true);
            } catch (SQLException ignored) {
            }
            throw new RuntimeException("Failed to save resource-pack preference for " + preference.playerId(), e);
        }
    }

    /**
     * Persists one socket's visual/settings snapshot without replacing its running
     * state.
     */
    public void saveModuleSnapshotAsync(UUID storageId, int socket, UUID moduleId, byte[] bytes) {
        Map<UUID, byte[]> snapshots = Map.of(moduleId, bytes.clone());
        Set<UUID> changed = Set.of(moduleId);
        moduleTickEligibility.beforeModuleUpdate(storageId, changed, snapshots);
        queue.saveModuleSnapshot(storageId, moduleId, () -> {
            moduleTickEligibility.beforeModuleUpdate(storageId, changed, snapshots);
            try (PreparedStatement ps = getConnection().prepareStatement("""
                    UPDATE backpack_modules SET module_snapshot = ?
                    WHERE backpack_id = ? AND slot_index = ? AND module_id = ?
                    """)) {
                ps.setBytes(1, snapshots.get(moduleId));
                ps.setString(2, storageId.toString());
                ps.setInt(3, socket);
                ps.setString(4, moduleId.toString());
                if (ps.executeUpdate() != 1)
                    throw new IllegalStateException("Missing module " + moduleId + " in backpack " + storageId);
                moduleTickStates.updateSnapshot(storageId, moduleId, snapshots.get(moduleId));
            } catch (SQLException | RuntimeException ex) {
                moduleTickStates.invalidateStorage(storageId);
                throw new IllegalStateException("Failed to save module settings " + moduleId, ex);
            }
        });
    }

    /**
     * Persists changes to existing module rows without rewriting the installed
     * slots.
     */
    public void saveChangedModules(BackpackData data, Set<UUID> changedModuleIds) {
        if (changedModuleIds.isEmpty())
            return;

        UUID storageId = data.getEffectiveBackpackId();
        moduleTickEligibility.beforeModuleUpdate(storageId, changedModuleIds, data.installedSnapshots());
        queue.write(() -> {
            moduleTickEligibility.beforeModuleUpdate(storageId, changedModuleIds, data.installedSnapshots());
            try {
                saveChangedModulesOnWorker(data, changedModuleIds);
                moduleTickStates.updateModules(data, changedModuleIds);
            } catch (RuntimeException ex) {
                moduleTickStates.invalidateStorage(storageId);
                throw ex;
            }
        });
    }

    private void saveChangedModulesOnWorker(BackpackData data, Set<UUID> changedModuleIds) {
        if (changedModuleIds.isEmpty()) {
            return;
        }

        UUID storageId = data.shareHostId() == null ? data.backpackId() : data.shareHostId();
        try {
            Connection conn = getConnection();
            conn.setAutoCommit(false);
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE backpack_modules
                    SET module_state = ?, module_snapshot = ?
                    WHERE backpack_id = ? AND module_id = ?
                    """)) {
                ps.setString(3, storageId.toString());
                for (UUID moduleId : changedModuleIds) {
                    ps.setBytes(1, data.moduleStates().get(moduleId));
                    ps.setBytes(2, data.installedSnapshots().get(moduleId));
                    ps.setString(4, moduleId.toString());
                    ps.addBatch();
                }
                ps.executeBatch();
                conn.commit();
            } catch (SQLException | RuntimeException ex) {
                try {
                    conn.rollback();
                } catch (SQLException rollbackFailure) {
                    ex.addSuppressed(rollbackFailure);
                }
                throw ex;
            } finally {
                conn.setAutoCommit(true);
            }
        } catch (SQLException ex) {
            throw new RuntimeException("Failed to update module state for backpack " + storageId, ex);
        }
    }

    public void saveModules(UUID backpackId, Map<Integer, UUID> slotToModule, Map<UUID, byte[]> snapshots,
            Map<UUID, byte[]> states) {
        moduleTickEligibility.beforeModuleReplacement(backpackId, slotToModule, snapshots);
        queue.write(() -> {
            moduleTickEligibility.beforeModuleReplacement(backpackId, slotToModule, snapshots);
            moduleTickStates.invalidateStorage(backpackId);
            saveModulesOnWorker(backpackId, slotToModule, snapshots, states);
        });
    }

    private void saveModulesOnWorker(UUID backpackId, Map<Integer, UUID> slotToModule, Map<UUID, byte[]> snapshots,
            Map<UUID, byte[]> states) {
        try {
            Connection conn = getConnection();
            conn.setAutoCommit(false);
            try {
                replaceModules(conn, backpackId, slotToModule, snapshots, states);
                conn.commit();
            } catch (SQLException | RuntimeException ex) {
                conn.rollback();
                throw ex;
            } finally {
                conn.setAutoCommit(true);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to save modules for " + backpackId, ex);
        }
    }

    private static void replaceModules(Connection conn, UUID backpackId, Map<Integer, UUID> slotToModule,
            Map<UUID, byte[]> snapshots, Map<UUID, byte[]> states) throws SQLException {
        try (PreparedStatement del = conn.prepareStatement("DELETE FROM backpack_modules WHERE backpack_id = ?")) {
            del.setString(1, backpackId.toString());
            del.executeUpdate();
        }

        try (PreparedStatement ins = conn.prepareStatement(
                "INSERT INTO backpack_modules(backpack_id, slot_index, module_id, module_snapshot, module_state) VALUES(?,?,?,?,?)")) {
            for (Map.Entry<Integer, UUID> entry : slotToModule.entrySet()) {
                UUID moduleId = entry.getValue();
                ins.setString(1, backpackId.toString());
                ins.setInt(2, entry.getKey());
                ins.setString(3, moduleId.toString());
                ins.setBytes(4, snapshots.get(moduleId));
                ins.setBytes(5, states.get(moduleId));
                ins.addBatch();
            }
            ins.executeBatch();
        }
    }

    public List<BackpackSummary> listUnownedBackpacks(int limit) {
        return queue.call(() -> listUnownedBackpacksOnWorker(limit));
    }

    private List<BackpackSummary> listUnownedBackpacksOnWorker(int limit) {
        limit = Math.max(1, Math.min(500, limit));
        try (PreparedStatement ps = getConnection().prepareStatement("""
                SELECT backpack_id, backpack_type, owner_uuid, owner_name, created_at, updated_at
                  FROM backpacks
                 WHERE owner_uuid IS NULL
                 ORDER BY COALESCE(created_at, 0) ASC, backpack_id ASC
                 LIMIT ?
                """)) {
            ps.setInt(1, limit);
            try (ResultSet rs = ps.executeQuery()) {
                List<BackpackSummary> out = new ArrayList<>();
                while (rs.next()) {
                    UUID id = UUID.fromString(rs.getString("backpack_id"));
                    String type = rs.getString("backpack_type");
                    String owner = rs.getString("owner_uuid");
                    String ownerName = rs.getString("owner_name");
                    long createdAt = rs.getLong("created_at");
                    long updatedAt = rs.getLong("updated_at");
                    out.add(new BackpackSummary(id, type, owner, ownerName, createdAt, updatedAt));
                }
                return out;
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to list unowned backpacks", e);
        }
    }

    public record BackpackSummary(
            UUID backpackId,
            String backpackType,
            String ownerUuid,
            String ownerName,
            long createdAt,
            long updatedAt) {
    }

    public long logVoidedItem(VoidedItemRecord rec) {
        return queue.call(() -> logVoidedItemOnWorker(rec));
    }

    private long logVoidedItemOnWorker(VoidedItemRecord rec) {
        if (rec == null || rec.itemBytes == null)
            return -1;

        try (PreparedStatement ps = getConnection().prepareStatement("""
                INSERT INTO voided_items(
                    created_at,
                    player_uuid,
                    player_name,
                    backpack_id,
                    backpack_type,
                    void_module_id,
                    item_type,
                    amount,
                    item_bytes,
                    world,
                    x,
                    y,
                    z,
                    recovered_at,
                    recovered_by,
                    recovered_by_name
                ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, Statement.RETURN_GENERATED_KEYS)) {
            ps.setLong(1, rec.createdAt);
            ps.setString(2, rec.playerUuid);
            ps.setString(3, rec.playerName);
            ps.setString(4, rec.backpackId);
            ps.setString(5, rec.backpackType);
            ps.setString(6, rec.voidModuleId);
            ps.setString(7, rec.itemType);
            ps.setInt(8, rec.amount);
            ps.setBytes(9, rec.itemBytes);
            ps.setString(10, rec.world);
            ps.setObject(11, rec.x);
            ps.setObject(12, rec.y);
            ps.setObject(13, rec.z);
            ps.setObject(14, rec.recoveredAt);
            ps.setString(15, rec.recoveredBy);
            ps.setString(16, rec.recoveredByName);
            ps.executeUpdate();

            try (ResultSet rs = ps.getGeneratedKeys()) {
                if (rs.next()) {
                    return rs.getLong(1);
                }
            }
            return -1;
        } catch (SQLException e) {
            throw new RuntimeException("Failed to log voided item", e);
        }
    }

    public List<VoidedItemSummary> listVoidedItemsByPlayer(UUID playerUuid, int limit, boolean includeRecovered) {
        return queue.call(() -> listVoidedItemsByPlayerOnWorker(playerUuid, limit, includeRecovered));
    }

    private List<VoidedItemSummary> listVoidedItemsByPlayerOnWorker(UUID playerUuid, int limit,
            boolean includeRecovered) {
        if (playerUuid == null)
            return List.of();
        limit = Math.max(1, Math.min(200, limit));

        String sql = includeRecovered
                ? """
                        SELECT id, created_at, player_uuid, player_name, backpack_id, backpack_type, void_module_id,
                               item_type, amount, world, x, y, z, recovered_at, recovered_by, recovered_by_name
                          FROM voided_items
                         WHERE player_uuid = ?
                         ORDER BY created_at DESC, id DESC
                         LIMIT ?
                        """
                : """
                        SELECT id, created_at, player_uuid, player_name, backpack_id, backpack_type, void_module_id,
                               item_type, amount, world, x, y, z, recovered_at, recovered_by, recovered_by_name
                          FROM voided_items
                         WHERE player_uuid = ? AND recovered_at IS NULL
                         ORDER BY created_at DESC, id DESC
                         LIMIT ?
                        """;

        try (PreparedStatement ps = getConnection().prepareStatement(sql)) {
            ps.setString(1, playerUuid.toString());
            ps.setInt(2, limit);
            try (ResultSet rs = ps.executeQuery()) {
                List<VoidedItemSummary> out = new ArrayList<>();
                while (rs.next()) {
                    out.add(VoidedItemSummary.from(rs));
                }
                return out;
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to list voided items for " + playerUuid, e);
        }
    }

    public VoidedItemRecord getVoidedItem(long id) {
        return queue.call(() -> getVoidedItemOnWorker(id));
    }

    private VoidedItemRecord getVoidedItemOnWorker(long id) {
        if (id <= 0)
            return null;
        try (PreparedStatement ps = getConnection().prepareStatement("""
                SELECT id, created_at, player_uuid, player_name, backpack_id, backpack_type, void_module_id,
                       item_type, amount, item_bytes, world, x, y, z, recovered_at, recovered_by, recovered_by_name
                  FROM voided_items
                 WHERE id = ?
                """)) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next())
                    return null;
                return VoidedItemRecord.from(rs);
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to get voided item " + id, e);
        }
    }

    public boolean markVoidedItemRecovered(long id, UUID recoveredBy, String recoveredByName) {
        return queue.call(() -> markVoidedItemRecoveredOnWorker(id, recoveredBy, recoveredByName));
    }

    private boolean markVoidedItemRecoveredOnWorker(long id, UUID recoveredBy, String recoveredByName) {
        if (id <= 0)
            return false;
        long now = System.currentTimeMillis();

        try (PreparedStatement ps = getConnection().prepareStatement("""
                UPDATE voided_items
                   SET recovered_at = ?,
                       recovered_by = ?,
                       recovered_by_name = ?
                 WHERE id = ? AND recovered_at IS NULL
                """)) {
            ps.setLong(1, now);
            ps.setString(2, recoveredBy == null ? null : recoveredBy.toString());
            ps.setString(3, recoveredByName);
            ps.setLong(4, id);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new RuntimeException("Failed to mark voided item recovered " + id, e);
        }
    }

    public static final class VoidedItemSummary {
        public final long id;
        public final long createdAt;
        public final String playerUuid;
        public final String playerName;
        public final String backpackId;
        public final String backpackType;
        public final String voidModuleId;
        public final String itemType;
        public final int amount;
        public final String world;
        public final Double x;
        public final Double y;
        public final Double z;
        public final Long recoveredAt;
        public final String recoveredBy;
        public final String recoveredByName;

        private VoidedItemSummary(
                long id,
                long createdAt,
                String playerUuid,
                String playerName,
                String backpackId,
                String backpackType,
                String voidModuleId,
                String itemType,
                int amount,
                String world,
                Double x,
                Double y,
                Double z,
                Long recoveredAt,
                String recoveredBy,
                String recoveredByName) {
            this.id = id;
            this.createdAt = createdAt;
            this.playerUuid = playerUuid;
            this.playerName = playerName;
            this.backpackId = backpackId;
            this.backpackType = backpackType;
            this.voidModuleId = voidModuleId;
            this.itemType = itemType;
            this.amount = amount;
            this.world = world;
            this.x = x;
            this.y = y;
            this.z = z;
            this.recoveredAt = recoveredAt;
            this.recoveredBy = recoveredBy;
            this.recoveredByName = recoveredByName;
        }

        private static VoidedItemSummary from(ResultSet rs) throws SQLException {
            return new VoidedItemSummary(
                    rs.getLong("id"),
                    rs.getLong("created_at"),
                    rs.getString("player_uuid"),
                    rs.getString("player_name"),
                    rs.getString("backpack_id"),
                    rs.getString("backpack_type"),
                    rs.getString("void_module_id"),
                    rs.getString("item_type"),
                    rs.getInt("amount"),
                    rs.getString("world"),
                    (Double) rs.getObject("x"),
                    (Double) rs.getObject("y"),
                    (Double) rs.getObject("z"),
                    (Long) rs.getObject("recovered_at"),
                    rs.getString("recovered_by"),
                    rs.getString("recovered_by_name"));
        }
    }

    public static final class VoidedItemRecord {
        public final Long id;
        public final long createdAt;
        public final String playerUuid;
        public final String playerName;
        public final String backpackId;
        public final String backpackType;
        public final String voidModuleId;
        public final String itemType;
        public final int amount;
        public final byte[] itemBytes;
        public final String world;
        public final Double x;
        public final Double y;
        public final Double z;
        public final Long recoveredAt;
        public final String recoveredBy;
        public final String recoveredByName;

        public VoidedItemRecord(
                Long id,
                long createdAt,
                String playerUuid,
                String playerName,
                String backpackId,
                String backpackType,
                String voidModuleId,
                String itemType,
                int amount,
                byte[] itemBytes,
                String world,
                Double x,
                Double y,
                Double z,
                Long recoveredAt,
                String recoveredBy,
                String recoveredByName) {
            this.id = id;
            this.createdAt = createdAt;
            this.playerUuid = playerUuid;
            this.playerName = playerName;
            this.backpackId = backpackId;
            this.backpackType = backpackType;
            this.voidModuleId = voidModuleId;
            this.itemType = itemType;
            this.amount = amount;
            this.itemBytes = itemBytes;
            this.world = world;
            this.x = x;
            this.y = y;
            this.z = z;
            this.recoveredAt = recoveredAt;
            this.recoveredBy = recoveredBy;
            this.recoveredByName = recoveredByName;
        }

        private static VoidedItemRecord from(ResultSet rs) throws SQLException {
            return new VoidedItemRecord(
                    rs.getLong("id"),
                    rs.getLong("created_at"),
                    rs.getString("player_uuid"),
                    rs.getString("player_name"),
                    rs.getString("backpack_id"),
                    rs.getString("backpack_type"),
                    rs.getString("void_module_id"),
                    rs.getString("item_type"),
                    rs.getInt("amount"),
                    rs.getBytes("item_bytes"),
                    rs.getString("world"),
                    (Double) rs.getObject("x"),
                    (Double) rs.getObject("y"),
                    (Double) rs.getObject("z"),
                    (Long) rs.getObject("recovered_at"),
                    rs.getString("recovered_by"),
                    rs.getString("recovered_by_name"));
        }
    }
}
