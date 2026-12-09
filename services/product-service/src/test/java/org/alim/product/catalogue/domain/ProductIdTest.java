package org.alim.product.catalogue.domain;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProductIdTest {

    @Test
    void newIdsAreUnique() {
        assertThat(ProductId.newId()).isNotEqualTo(ProductId.newId());
    }

    @Test
    void parsesUuidString() {

        UUID uuid = UUID.randomUUID();

        assertThat(ProductId.of(" " + uuid + " ")).isEqualTo(ProductId.of(uuid));
        assertThat(ProductId.of(uuid)).hasToString(uuid.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "not-a-uuid", "123"})
    void rejectsMalformedId(String value) {

        assertThatThrownBy(() -> ProductId.of(value))
                .isInstanceOfSatisfying(InvalidProductException.class, exception -> {
                    assertThat(exception.field()).isEqualTo("id");
                    assertThat(exception.getMessage()).isEqualTo("product id must be a UUID");
                });
    }

    @Test
    void rejectsMissingId() {

        assertThatThrownBy(() -> ProductId.of((String) null)).isInstanceOf(InvalidProductException.class);
        assertThatThrownBy(() -> ProductId.of((UUID) null)).isInstanceOf(InvalidProductException.class);
    }
}
