package dev.secondpass.llm;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;

/**
 * Every paid call is written here before its answer is used, and no call starts once the cap is reached.
 * The file is shared by all processes on the machine through a file lock, so parallel runs cannot
 * overspend together.
 */
public final class Ledger {
    /** Thrown instead of making a call that could take the total over the cap. */
    public static final class CapReached extends RuntimeException {
        public CapReached(String message) { super(message); }
    }

    private final Path file, lock;
    private final BigDecimal cap;

    public Ledger(Path dir, BigDecimal cap) throws IOException {
        Files.createDirectories(dir);
        this.file = dir.resolve("ledger.tsv");
        this.lock = dir.resolve("ledger.lock");
        this.cap = cap;
    }

    public BigDecimal cap() { return cap; }

    public BigDecimal spent() {
        try {
            return locked(this::total);
        } catch (IOException e) {
            throw new IllegalStateException("The spend ledger cannot be read, so no paid call is allowed.", e);
        }
    }

    /** Refuses when what is already spent plus the worst case of this call would pass the cap. */
    public void reserve(BigDecimal worstCase) {
        BigDecimal spent = spent();
        if (spent.add(worstCase).compareTo(cap) > 0) {
            throw new CapReached("Spend cap of $" + cap + " reached ($" + spent.toPlainString() + " spent).");
        }
    }

    public void record(String purpose, String model, long input, long cached, long output, BigDecimal cost) {
        try {
            locked(() -> {
                String line = String.join("\t", Instant.now().toString(), purpose.replaceAll("\\s", "_"), model,
                        Long.toString(input), Long.toString(cached), Long.toString(output), cost.toPlainString()) + "\n";
                Files.writeString(file, line, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                return null;
            });
        } catch (IOException e) {
            throw new IllegalStateException("A paid call could not be written to the spend ledger.", e);
        }
    }

    private BigDecimal total() throws IOException {
        BigDecimal sum = BigDecimal.ZERO;
        if (!Files.exists(file)) return sum;
        for (String line : Files.readAllLines(file)) {
            String[] cols = line.split("\t");
            if (cols.length >= 7) sum = sum.add(new BigDecimal(cols[6]));
        }
        return sum;
    }

    private interface Work<T> { T run() throws IOException; }

    private <T> T locked(Work<T> work) throws IOException {
        try (FileChannel ch = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock ignored = ch.lock()) {
            return work.run();
        }
    }
}
