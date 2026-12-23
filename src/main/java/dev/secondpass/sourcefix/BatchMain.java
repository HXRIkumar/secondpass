package dev.secondpass.sourcefix;

import dev.secondpass.cli.Main;
import dev.secondpass.rules.Validator;
import dev.secondpass.tenant.Tenant;

import java.nio.file.Files;
import java.nio.file.Path;

/** {@code BatchMain --batch <dir> --tenant <dir> --out <dir>}: writes {@code batch_answer.json} into the out folder. */
public final class BatchMain {
    private BatchMain() {}

    public static void main(String[] args) throws Exception {
        Path batch = null, tenant = null, out = null;
        for (int i = 0; i + 1 < args.length; i += 2) {
            switch (args[i]) {
                case "--batch" -> batch = Path.of(args[i + 1]);
                case "--tenant" -> tenant = Path.of(args[i + 1]);
                case "--out" -> out = Path.of(args[i + 1]);
                default -> { }
            }
        }
        if (batch == null || tenant == null || out == null) {
            System.err.println("usage: BatchMain --batch <dir> --tenant <dir> --out <dir>");
            System.exit(2);
        }
        BatchAnswer answer = new SourceFix(new Validator(Validator.defaultHome())).run(Batch.load(batch), new Tenant(tenant));
        Files.createDirectories(out);
        Main.JSON.writeValue(out.resolve("batch_answer.json").toFile(), answer);
        System.out.println(answer.groups().size() + " groups, " + answer.fieldMapPatch().size() + " field-map patches, "
                + answer.recordPatches().size() + " record patches, " + answer.questions().size() + " questions -> "
                + out.resolve("batch_answer.json"));
    }
}
