package dev.secondpass.store;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;

/**
 * Invoices the company already sent and that pass, kept in the company's own file next to its cases.
 * They are what a proposed change at the source is replayed against: a change that would alter one of
 * them is harm. Because they live in the tenant's file, one company's archive cannot be read from
 * another company's room.
 */
public final class Archive {
    /** One archived invoice: the company's own id for it and its exact bytes. */
    public record Item(String id, byte[] xml) {}

    private final TenantStore store;
    private final Blobs blobs;

    public Archive(TenantStore store, Blobs blobs) {
        this.store = store;
        this.blobs = blobs;
        store.write(tx -> {
            try (var s = tx.connection().createStatement()) {
                s.execute("CREATE TABLE IF NOT EXISTS sent_archive(id TEXT PRIMARY KEY, sha256 TEXT NOT NULL, added_at TEXT NOT NULL)");
            }
            return null;
        });
    }

    /**
     * Keeps a sent invoice. Adding the same bytes under the same id again changes nothing; different
     * bytes under an id already kept are refused, since the archive is a record of what went out.
     *
     * @return true when it was not there before
     */
    public boolean add(String id, byte[] xml) {
        String sha = Canonical.sha256(xml);
        return store.write(tx -> {
            try (PreparedStatement p = tx.connection().prepareStatement("SELECT sha256 FROM sent_archive WHERE id = ?")) {
                p.setString(1, id);
                try (ResultSet r = p.executeQuery()) {
                    if (r.next()) {
                        if (r.getString(1).equals(sha)) return false;
                        throw new IllegalArgumentException("The archive already holds a different invoice under " + id + ".");
                    }
                }
            }
            Blobs.put(tx, xml);
            try (PreparedStatement p = tx.connection().prepareStatement("INSERT INTO sent_archive(id, sha256, added_at) VALUES (?, ?, ?)")) {
                p.setString(1, id);
                p.setString(2, sha);
                p.setString(3, tx.now().toString());
                p.executeUpdate();
            }
            return true;
        });
    }

    /** How many invoices are kept. Rows are only ever added, so the count changes whenever the archive does. */
    public int size() {
        return store.query(c -> {
            try (PreparedStatement p = c.prepareStatement("SELECT COUNT(*) FROM sent_archive");
                 ResultSet r = p.executeQuery()) {
                r.next();
                return r.getInt(1);
            }
        });
    }

    /** Every kept invoice, by id. The bytes are checked against their hash on the way out. */
    public List<Item> all() {
        List<String[]> rows = store.query(c -> {
            List<String[]> out = new ArrayList<>();
            try (PreparedStatement p = c.prepareStatement("SELECT id, sha256 FROM sent_archive ORDER BY id");
                 ResultSet r = p.executeQuery()) {
                while (r.next()) out.add(new String[]{r.getString(1), r.getString(2)});
            }
            return out;
        });
        List<Item> items = new ArrayList<>();
        for (String[] row : rows) items.add(new Item(row[0], blobs.get(row[1])));
        return items;
    }
}
