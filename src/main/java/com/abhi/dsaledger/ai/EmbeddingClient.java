package com.abhi.dsaledger.ai;

import java.util.List;

public interface EmbeddingClient {

    /** Unit-length vectors, one per input, each {@link #dimensions()} long. */
    List<float[]> embed(List<String> texts);

    int dimensions();

    String name();
}
