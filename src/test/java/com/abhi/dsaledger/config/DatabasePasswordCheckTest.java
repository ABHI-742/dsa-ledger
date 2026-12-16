package com.abhi.dsaledger.config;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class DatabasePasswordCheckTest {

    @Test
    void theDevelopmentPasswordIsFineLocallyAndRefusedOnARealServer() {
        assertThatCode(() -> DatabasePasswordCheck.check("jdbc:postgresql://localhost:5432/dsaledger", "dsaledger"))
            .doesNotThrowAnyException();
        assertThatCode(() -> DatabasePasswordCheck.check("jdbc:postgresql://postgres:5432/dsaledger", "dsaledger"))
            .doesNotThrowAnyException();
        assertThatThrownBy(() -> DatabasePasswordCheck.check(
                "jdbc:postgresql://db.prod.internal:5432/dsaledger?sslmode=require", "dsaledger"))
            .hasMessageContaining("db.prod.internal");
        assertThatCode(() -> DatabasePasswordCheck.check("jdbc:postgresql://db.prod.internal:5432/x", "s3cret-value"))
            .doesNotThrowAnyException();
    }
}
