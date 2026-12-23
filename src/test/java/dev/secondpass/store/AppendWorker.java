package dev.secondpass.store;

import java.nio.file.Path;

/** Run as a separate process by the tests: appends N events to one tenant's log. */
public final class AppendWorker {
    public static void main(String[] args) {
        int n = Integer.parseInt(args[3]);
        try (TenantStore s = Stores.open(Path.of(args[0]), args[1])) {
            for (int i = 0; i < n; i++) s.append("step", args[2], TenantStoreTest.body("i", i));
        }
    }
}
