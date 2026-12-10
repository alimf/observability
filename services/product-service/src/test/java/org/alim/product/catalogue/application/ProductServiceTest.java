package org.alim.product.catalogue.application;

import java.math.BigDecimal;
import java.util.UUID;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import org.alim.product.catalogue.domain.DuplicateSkuException;
import org.alim.product.catalogue.domain.InvalidProductPriceException;
import org.alim.product.catalogue.domain.ProductNotFoundException;
import org.alim.product.catalogue.domain.ProductStateException;
import org.alim.product.shared.domain.InvalidMoneyException;
import org.alim.product.shared.domain.InvalidSkuException;

import static org.alim.product.catalogue.application.ProductState.ACTIVE;
import static org.alim.product.catalogue.application.ProductState.ARCHIVED;
import static org.alim.product.catalogue.application.ProductState.DRAFT;
import static org.alim.product.catalogue.application.ProductState.INACTIVE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The use cases without Spring: orchestration, mapping and visibility. The business rules themselves are covered by
 * the domain tests; here it is enough that they are applied and that a rejected change isn't stored.
 */
class ProductServiceTest {

    private static final ProductPrice EUR_8_50 = new ProductPrice(new BigDecimal("8.50"), "EUR");

    private final InMemoryProductRepository repository = new InMemoryProductRepository();

    private final ProductService service = new ProductService(repository);

    private ProductResult createMug() {
        return service.create(new CreateProductCommand("mug-001", "  Mug ", "A white mug", EUR_8_50));
    }

    private ProductResult update(UUID id, String name, String description, ProductPrice price, ProductState status) {
        return service.update(id, new UpdateProductCommand(name, description, price, status));
    }

    @Nested
    class Create {

        @Test
        void createsADraftWithNormalizedValues() {

            ProductResult created = createMug();

            assertThat(created.id()).isNotNull();
            assertThat(created.sku()).isEqualTo("MUG-001");
            assertThat(created.name()).isEqualTo("Mug");
            assertThat(created.description()).isEqualTo("A white mug");
            assertThat(created.status()).isEqualTo(DRAFT);
            assertThat(created.sellable()).isFalse();
            assertThat(service.get(created.id())).isEqualTo(created);
        }

        @Test
        void returnsThePriceWithTheCurrencysDecimalPlaces() {

            ProductResult euro = service.create(new CreateProductCommand(
                    "EUR-1", "Euro", null, new ProductPrice(new BigDecimal("19.9"), "EUR")));
            ProductResult yen = service.create(new CreateProductCommand(
                    "JPY-1", "Yen", null, new ProductPrice(new BigDecimal("1500.0000"), "JPY")));

            assertThat(euro.price().amount()).isEqualByComparingTo("19.90").hasToString("19.90");
            assertThat(yen.price().amount()).hasToString("1500");
        }

        @Test
        void priceIsOptional() {

            ProductResult created = service.create(new CreateProductCommand("MUG-002", "Mug", null, null));

            assertThat(created.price()).isNull();
            assertThat(created.description()).isNull();
        }

        @Test
        void rejectsAReusedSku() {

            createMug();

            assertThatThrownBy(() -> service.create(new CreateProductCommand("MUG-001", "Other", null, null)))
                    .isInstanceOf(DuplicateSkuException.class);
        }

        @Test
        void invalidValuesAreRejectedByTheDomain() {

            assertThatThrownBy(() -> service.create(new CreateProductCommand("no spaces", "Mug", null, null)))
                    .isInstanceOf(InvalidSkuException.class);
            assertThatThrownBy(() -> service.create(new CreateProductCommand(
                    "MUG-003", "Mug", null, new ProductPrice(BigDecimal.ONE, "ZZZ"))))
                    .isInstanceOf(InvalidMoneyException.class);
            assertThatThrownBy(() -> service.create(new CreateProductCommand(
                    "MUG-004", "Mug", null, new ProductPrice(new BigDecimal("1.234"), "EUR"))))
                    .isInstanceOf(InvalidProductPriceException.class);
        }
    }

    @Nested
    class Update {

        @Test
        void changesOnlyTheGivenAttributes() {

            ProductResult created = createMug();

            ProductResult updated = update(created.id(), "Big mug", null, null, null);

            assertThat(updated.name()).isEqualTo("Big mug");
            assertThat(updated.description()).isEqualTo("A white mug");
            assertThat(updated.price()).isEqualTo(created.price());
            assertThat(service.get(created.id())).isEqualTo(updated);
        }

        @Test
        void anEmptyDescriptionRemovesIt() {

            ProductResult created = createMug();

            assertThat(update(created.id(), null, "", null, null).description()).isNull();
        }

        @Test
        void anEmptyUpdateChangesNothing() {

            ProductResult created = createMug();

            assertThat(update(created.id(), null, null, null, null)).isEqualTo(created);
        }

        @Test
        void attributesAreChangedBeforeTheStatusSoADraftCanBePricedAndActivatedAtOnce() {

            ProductResult draft = service.create(new CreateProductCommand("MUG-005", "Mug", null, null));

            ProductResult active = update(draft.id(), null, null, EUR_8_50, ACTIVE);

            assertThat(active.status()).isEqualTo(ACTIVE);
            assertThat(active.sellable()).isTrue();
            assertThat(active.price().amount()).isEqualByComparingTo("8.50");
        }

        @Test
        void drivesTheWholeLifecycle() {

            UUID id = createMug().id();

            assertThat(update(id, null, null, null, ACTIVE).status()).isEqualTo(ACTIVE);
            assertThat(update(id, null, null, null, INACTIVE).status()).isEqualTo(INACTIVE);
            assertThat(update(id, null, null, null, ACTIVE).status()).isEqualTo(ACTIVE);
            assertThat(update(id, null, null, null, INACTIVE).status()).isEqualTo(INACTIVE);
            assertThat(update(id, null, null, null, ARCHIVED).status()).isEqualTo(ARCHIVED);
            assertThat(service.get(id).status()).isEqualTo(ARCHIVED);
        }

        @Test
        void aRejectedUpdateStoresNothing() {

            ProductResult archived = createMug();
            update(archived.id(), null, null, null, ARCHIVED);

            // The rename would be valid on its own; the archived product rejects it, and nothing is saved.
            assertThatThrownBy(() -> update(archived.id(), "Renamed", null, null, null))
                    .isInstanceOf(ProductStateException.class);
            assertThat(service.get(archived.id()).name()).isEqualTo("Mug");
        }

        @Test
        void aRejectedStatusChangeAlsoDiscardsTheAttributeChanges() {

            ProductResult draft = service.create(new CreateProductCommand("MUG-006", "Mug", null, null));

            // The rename is applied in memory, then activation fails (no price): the whole update is discarded.
            assertThatThrownBy(() -> update(draft.id(), "Renamed", null, null, ACTIVE))
                    .isInstanceOf(ProductStateException.class);
            assertThat(service.get(draft.id()).name()).isEqualTo("Mug");
        }

        @Test
        void unknownProductIsNotFound() {

            assertThatThrownBy(() -> update(UUID.randomUUID(), "Mug", null, null, null))
                    .isInstanceOf(ProductNotFoundException.class);
        }
    }

    @Nested
    class Visibility {

        @Test
        void customersOnlySeeSellableProducts() {

            UUID draft = createMug().id();
            UUID active = service.create(new CreateProductCommand("MUG-007", "Mug", null, EUR_8_50)).id();
            update(active, null, null, null, ACTIVE);

            assertThat(service.getSellable(active).id()).isEqualTo(active);
            assertThatThrownBy(() -> service.getSellable(draft)).isInstanceOf(ProductNotFoundException.class);
            assertThat(service.get(draft).id()).isEqualTo(draft);
        }

        @Test
        void customerListHasOnlySellableProductsAndManagementListCanFilter() {

            UUID draft = service.create(new CreateProductCommand("A-1", "Apple", null, EUR_8_50)).id();
            UUID active = service.create(new CreateProductCommand("B-1", "Banana", null, EUR_8_50)).id();
            update(active, null, null, null, ACTIVE);

            assertThat(service.listSellable(0, 20).content()).extracting(ProductResult::id).containsExactly(active);
            assertThat(service.list(null, 0, 20).content()).extracting(ProductResult::id)
                    .containsExactly(draft, active);
            assertThat(service.list(DRAFT, 0, 20).content()).extracting(ProductResult::id).containsExactly(draft);
        }

        @Test
        void listsArePaged() {

            for (String name : new String[] {"C", "A", "B"}) {
                service.create(new CreateProductCommand("SKU-" + name, name, null, null));
            }

            ProductPageResult second = service.list(null, 1, 2);

            assertThat(second.content()).extracting(ProductResult::name).containsExactly("C");
            assertThat(second.page()).isEqualTo(1);
            assertThat(second.size()).isEqualTo(2);
            assertThat(second.totalElements()).isEqualTo(3);
            assertThat(second.totalPages()).isEqualTo(2);
        }
    }
}
