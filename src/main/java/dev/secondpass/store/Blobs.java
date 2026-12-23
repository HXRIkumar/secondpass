package dev.secondpass.store;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * The exact bytes of every invoice version, kept in the tenant's own file under the hash of their
 * content. Events name a version by that hash, so the hash chain also commits to the bytes: a
 * changed byte no longer matches the name it is stored under, and {@link #get} refuses to return it.
 */
public final class Blobs {
    private final TenantStore store;

    public Blobs(TenantStore store) {
        this.store = store;
        store.write(tx -> {
            try (var s = tx.connection().createStatement()) {
                s.execute("CREATE TABLE IF NOT EXISTS blobs(sha256 TEXT PRIMARY KEY, bytes BLOB NOT NULL) WITHOUT ROWID");
            }
            return null;
        });
    }

    /** Stores the bytes inside the caller's transaction and returns their name. Storing the same bytes twice changes nothing. */
    public static String put(TenantStore.Tx tx, byte[] bytes) throws SQLException {
        String sha = Canonical.sha256(bytes);
        try (PreparedStatement p = tx.connection().prepareStatement("INSERT OR IGNORE INTO blobs(sha256, bytes) VALUES (?, ?)")) {
            p.setString(1, sha);
            p.setBytes(2, bytes);
            p.executeUpdate();
        }
        return sha;
    }

    /** The bytes stored under this name, or null when there are none. */
    public byte[] get(String sha256) {
        byte[] bytes = store.query(c -> {
            try (PreparedStatement p = c.prepareStatement("SELECT bytes FROM blobs WHERE sha256 = ?")) {
                p.setString(1, sha256);
                try (ResultSet r = p.executeQuery()) {
                    return r.next() ? r.getBytes(1) : null;
                }
            }
        });
        if (bytes != null && !Canonical.sha256(bytes).equals(sha256)) {
            throw new StoreException("Stored bytes no longer match their hash " + sha256 + " in the store of tenant " + store.tenantId());
        }
        return bytes;
    }
}
