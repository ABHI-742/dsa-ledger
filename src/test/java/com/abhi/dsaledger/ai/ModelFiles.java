package com.abhi.dsaledger.ai;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Assumptions;

/**
 * Where tests find the MiniLM files. Locally a missing model skips the model tests; in CI
 * (DSALEDGER_REQUIRE_MODEL=true) it fails them, so CI can never pass without exercising the real model.
 */
public final class ModelFiles {

    private ModelFiles() {
    }

    public static Path dir() {
        String env = System.getenv("EMBEDDING_MODEL_DIR");
        return env != null && !env.isBlank() ? Path.of(env)
            : Path.of(System.getProperty("user.home"), ".cache", "dsa-ledger", "models", "all-MiniLM-L6-v2");
    }

    public static boolean present() {
        return Files.isRegularFile(dir().resolve("model.onnx")) && Files.isRegularFile(dir().resolve("tokenizer.json"));
    }

    public static Path requireOrSkip() {
        if (!present() && "true".equalsIgnoreCase(System.getenv("DSALEDGER_REQUIRE_MODEL"))) {
            throw new IllegalStateException("model files missing from " + dir() + " but DSALEDGER_REQUIRE_MODEL=true");
        }
        Assumptions.assumeTrue(present(), "MiniLM model not downloaded (scripts/fetch-model.sh)");
        return dir();
    }
}
