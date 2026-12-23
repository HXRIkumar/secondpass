package dev.secondpass.llm;

import dev.secondpass.rules.Validator;

/** One very small paid call, to check that the key, the model name, the answer shape and the ledger all work. */
public final class Ping {
    public static void main(String[] args) throws Exception {
        Llm llm = Llm.fromEnv(Validator.defaultHome());
        Llm.Reply r = llm.ask("ping", "Answer in the given JSON shape.", "What is 17 + 25? Give the number as text.",
                Schemas.object("answer", Schemas.string(), "note", Schemas.nullable()), args.length > 0 ? args[0] : "low", 200);
        System.out.println(r.json() + " in=" + r.inputTokens() + " cached=" + r.cachedTokens() + " out=" + r.outputTokens()
                + " cost=$" + r.cost().toPlainString() + " ms=" + r.millis() + " replayed=" + r.replayed()
                + " spent=$" + llm.ledger().spent().toPlainString());
    }
}
