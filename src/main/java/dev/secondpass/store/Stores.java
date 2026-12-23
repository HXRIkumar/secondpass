package dev.secondpass.store;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Clock;
import java.util.regex.Pattern;

/**
 * Opens one tenant's store. Every tenant has its own file, {@code <dataDir>/tenants/<tenantId>/log.db},
 * and a handle can only ever reach that one file: no method anywhere takes a tenant id per query.
 */
public final class Stores {
    public static final Pattern TENANT_ID = Pattern.compile("[a-z0-9][a-z0-9-]{1,40}");

    private Stores() {}

    public static TenantStore open(Path dataDir, String tenantId) {
        return open(dataDir, tenantId, Clock.systemUTC());
    }

    public static TenantStore open(Path dataDir, String tenantId, Clock clock) {
        return new TenantStore(tenantId, file(dataDir, tenantId), clock);
    }

    /** The file a tenant's store lives in. Refuses ids that could point anywhere else. */
    public static Path file(Path dataDir, String tenantId) {
        if (tenantId == null || !TENANT_ID.matcher(tenantId).matches()) {
            throw new IllegalArgumentException("Bad tenant id: must match " + TENANT_ID.pattern());
        }
        try {
            Path tenants = dataDir.toAbsolutePath().resolve("tenants");
            Files.createDirectories(tenants);
            Path dir = tenants.resolve(tenantId);
            if (Files.isSymbolicLink(dir)) {
                throw new IllegalArgumentException("Tenant folder " + tenantId + " is a link; refusing to follow it");
            }
            Files.createDirectories(dir);
            // The real location must still be <tenants>/<tenantId>, whatever links sit higher up.
            Path real = dir.toRealPath();
            if (!real.getParent().equals(tenants.toRealPath()) || !real.getFileName().toString().equals(tenantId)) {
                throw new IllegalArgumentException("Tenant folder " + tenantId + " resolves outside its place");
            }
            Path db = real.resolve("log.db");
            if (Files.exists(db, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(db)) {
                throw new IllegalArgumentException("Store file of " + tenantId + " is a link; refusing to follow it");
            }
            return db;
        } catch (IOException e) {
            throw new StoreException("Cannot prepare the folder of tenant " + tenantId, e);
        }
    }
}
