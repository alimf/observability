package org.alim.product.catalogue.domain;

import java.util.function.Consumer;
import java.util.stream.Stream;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import org.alim.product.shared.domain.Money;
import org.alim.product.shared.domain.Sku;

import static org.alim.product.catalogue.domain.ProductStatus.ACTIVE;
import static org.alim.product.catalogue.domain.ProductStatus.ARCHIVED;
import static org.alim.product.catalogue.domain.ProductStatus.DRAFT;
import static org.alim.product.catalogue.domain.ProductStatus.INACTIVE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProductTest {

    private static final Sku SKU = Sku.of("MUG-001");

    private static final Money PRICE = Money.of("8.50", "EUR");

    private static Product draft() {
        return Product.create(ProductId.newId(), SKU, "Mug", "A white mug", PRICE);
    }

    private static Product draftWithoutPrice() {
        return Product.create(ProductId.newId(), SKU, "Mug", null, null);
    }

    private static Product inStatus(ProductStatus status) {
        return Product.restore(ProductId.newId(), SKU, "Mug", null, PRICE, status);
    }

    @Nested
    class Creation {

        @Test
        void newProductIsADraftWithItsAttributes() {

            ProductId id = ProductId.newId();
            Product product = Product.create(id, SKU, "  Mug  ", "  A white mug \n", PRICE);

            assertThat(product.id()).isEqualTo(id);
            assertThat(product.sku()).isEqualTo(SKU);
            assertThat(product.name()).isEqualTo("Mug");
            assertThat(product.description()).contains("A white mug");
            assertThat(product.price()).contains(PRICE);
            assertThat(product.status()).isEqualTo(DRAFT);
            assertThat(product.isSellable()).isFalse();
        }

        @Test
        void draftMayHaveNoPriceOrDescription() {

            Product product = draftWithoutPrice();

            assertThat(product.price()).isEmpty();
            assertThat(product.description()).isEmpty();
        }

        @Test
        void requiresIdAndSku() {

            assertThatThrownBy(() -> Product.create(null, SKU, "Mug", null, PRICE))
                    .isInstanceOfSatisfying(InvalidProductException.class, e -> assertThat(e.field()).isEqualTo("id"));
            assertThatThrownBy(() -> Product.create(ProductId.newId(), null, "Mug", null, PRICE))
                    .isInstanceOfSatisfying(InvalidProductException.class, e -> assertThat(e.field()).isEqualTo("sku"));
        }

        @Test
        void rejectsInvalidPriceAtCreation() {

            assertThatThrownBy(() -> Product.create(ProductId.newId(), SKU, "Mug", null, Money.of("0", "EUR")))
                    .isInstanceOf(InvalidProductPriceException.class);
        }
    }

    @Nested
    class NameRules {

        @ParameterizedTest
        @NullAndEmptySource
        @ValueSource(strings = {"   ", "\n\t"})
        void nameIsRequired(String name) {

            assertThatThrownBy(() -> Product.create(ProductId.newId(), SKU, name, null, null))
                    .isInstanceOfSatisfying(InvalidProductException.class, e -> {
                        assertThat(e.field()).isEqualTo("name");
                        assertThat(e.code()).isEqualTo("INVALID_PRODUCT");
                    });
        }

        @Test
        void nameMayHaveMaximumLength() {
            assertThat(Product.create(ProductId.newId(), SKU, "n".repeat(200), null, null).name()).hasSize(200);
        }

        @Test
        void nameMustNotExceedMaximumLength() {

            assertThatThrownBy(() -> Product.create(ProductId.newId(), SKU, "n".repeat(201), null, null))
                    .isInstanceOf(InvalidProductException.class)
                    .hasMessage("name must be at most 200 characters");
        }

        @Test
        void lengthIsCheckedAfterTrimming() {
            assertThat(Product.create(ProductId.newId(), SKU, "  " + "n".repeat(200) + "  ", null, null).name())
                    .hasSize(200);
        }

        @ParameterizedTest
        @ValueSource(strings = {"Mu\ng", "Mug\u0000", "Mu\tg", "Mug\u001B[31m"})
        void nameMustNotContainControlCharacters(String name) {

            assertThatThrownBy(() -> Product.create(ProductId.newId(), SKU, name, null, null))
                    .isInstanceOf(InvalidProductException.class)
                    .hasMessage("name must not contain control characters");
        }

        @Test
        void renameAppliesTheSameRules() {

            Product product = draft();

            product.rename("  Big mug ");
            assertThat(product.name()).isEqualTo("Big mug");

            assertThatThrownBy(() -> product.rename(" ")).isInstanceOf(InvalidProductException.class);
            assertThat(product.name()).as("unchanged after a rejected rename").isEqualTo("Big mug");
        }
    }

    @Nested
    class DescriptionRules {

        @ParameterizedTest
        @NullAndEmptySource
        @ValueSource(strings = {"   ", "\n"})
        void blankDescriptionMeansNone(String description) {
            assertThat(Product.create(ProductId.newId(), SKU, "Mug", description, null).description()).isEmpty();
        }

        @Test
        void lineBreaksAndTabsAreAllowed() {

            Product product = Product.create(ProductId.newId(), SKU, "Mug", "Line 1\r\nLine 2\tTabbed", null);

            assertThat(product.description()).contains("Line 1\r\nLine 2\tTabbed");
        }

        @Test
        void otherControlCharactersAreRejected() {

            assertThatThrownBy(() -> Product.create(ProductId.newId(), SKU, "Mug", "Bell\u0007", null))
                    .isInstanceOfSatisfying(InvalidProductException.class,
                            e -> assertThat(e.field()).isEqualTo("description"));
        }

        @Test
        void descriptionHasMaximumLength() {

            assertThat(Product.create(ProductId.newId(), SKU, "Mug", "d".repeat(4000), null).description())
                    .hasValueSatisfying(d -> assertThat(d).hasSize(4000));

            assertThatThrownBy(() -> Product.create(ProductId.newId(), SKU, "Mug", "d".repeat(4001), null))
                    .isInstanceOf(InvalidProductException.class)
                    .hasMessage("description must be at most 4000 characters");
        }

        @Test
        void descriptionCanBeChangedAndCleared() {

            Product product = draft();

            product.changeDescription("New text");
            assertThat(product.description()).contains("New text");

            product.changeDescription("  ");
            assertThat(product.description()).isEmpty();
        }
    }

    @Nested
    class PriceRules {

        @ParameterizedTest
        @CsvSource({"0, EUR", "0.00, EUR", "-1, EUR", "-0.01, EUR"})
        void priceMustBePositive(String amount, String currency) {

            assertThatThrownBy(() -> draft().changePrice(Money.of(amount, currency)))
                    .isInstanceOf(InvalidProductPriceException.class)
                    .hasMessage("price must be greater than zero");
        }

        @ParameterizedTest
        @CsvSource({"19.999, EUR, 2", "1.5, JPY, 0", "0.0001, USD, 2", "1.2345, BHD, 3"})
        void priceMustNotHaveMoreDecimalsThanTheCurrency(String amount, String currency, int allowed) {

            assertThatThrownBy(() -> draft().changePrice(Money.of(amount, currency)))
                    .isInstanceOf(InvalidProductPriceException.class)
                    .hasMessage("price in " + currency + " must have at most " + allowed + " decimal places");
        }

        @ParameterizedTest
        @CsvSource({"19.99, EUR", "19.90, EUR", "1500, JPY", "1.234, BHD", "0.01, USD"})
        void acceptsPricesThatFitTheCurrency(String amount, String currency) {

            Product product = draft();
            product.changePrice(Money.of(amount, currency));

            assertThat(product.price()).contains(Money.of(amount, currency));
        }

        @ParameterizedTest
        @ValueSource(strings = {"XXX", "XAU", "XTS"})
        void pseudoCurrenciesCantBeUsedForPrices(String currency) {

            assertThatThrownBy(() -> draft().changePrice(Money.of("10", currency)))
                    .isInstanceOf(InvalidProductPriceException.class)
                    .hasMessage(currency + " can't be used for prices");
        }

        @Test
        void priceCantBeRemoved() {

            assertThatThrownBy(() -> draft().changePrice(null))
                    .isInstanceOf(InvalidProductPriceException.class)
                    .hasMessage("price is required");
        }

        @Test
        void rejectedPriceLeavesTheOldPrice() {

            Product product = draft();

            assertThatThrownBy(() -> product.changePrice(Money.of("-1", "EUR")))
                    .isInstanceOf(InvalidProductPriceException.class);

            assertThat(product.price()).contains(PRICE);
        }

        @Test
        void activeProductCanBeRepriced() {

            Product product = inStatus(ACTIVE);
            product.changePrice(Money.of("9.99", "EUR"));

            assertThat(product.price()).contains(Money.of("9.99", "EUR"));
            assertThat(product.status()).isEqualTo(ACTIVE);
        }
    }

    @Nested
    class Lifecycle {

        @Test
        void draftWithPriceCanBeActivated() {

            Product product = draft();
            product.activate();

            assertThat(product.status()).isEqualTo(ACTIVE);
            assertThat(product.isSellable()).isTrue();
        }

        @Test
        void draftWithoutPriceCantBeActivated() {

            Product product = draftWithoutPrice();

            assertThatThrownBy(product::activate)
                    .isInstanceOfSatisfying(ProductStateException.class, e -> {
                        assertThat(e.code()).isEqualTo("PRODUCT_STATE_CONFLICT");
                        assertThat(e.status()).isEqualTo(DRAFT);
                        assertThat(e.getMessage()).endsWith("can't be activated without a price");
                    });
            assertThat(product.status()).isEqualTo(DRAFT);
        }

        @Test
        void activeProductCanBeDeactivatedAndReactivated() {

            Product product = inStatus(ACTIVE);

            product.deactivate();
            assertThat(product.status()).isEqualTo(INACTIVE);
            assertThat(product.isSellable()).isFalse();

            product.activate();
            assertThat(product.status()).isEqualTo(ACTIVE);
        }

        @Test
        void draftAndInactiveProductsCanBeArchived() {

            Product fromDraft = draft();
            fromDraft.archive();
            assertThat(fromDraft.status()).isEqualTo(ARCHIVED);

            Product fromInactive = inStatus(INACTIVE);
            fromInactive.archive();
            assertThat(fromInactive.status()).isEqualTo(ARCHIVED);
        }

        @Test
        void fullLifecycle() {

            Product product = draftWithoutPrice();
            product.changePrice(PRICE);
            product.activate();
            product.deactivate();
            product.activate();
            product.deactivate();
            product.archive();

            assertThat(product.status()).isEqualTo(ARCHIVED);
        }

        static Stream<Arguments> invalidTransitions() {
            return Stream.of(
                    Arguments.of(ACTIVE, "activated", (Consumer<Product>) Product::activate),
                    Arguments.of(ACTIVE, "archived", (Consumer<Product>) Product::archive),
                    Arguments.of(DRAFT, "deactivated", (Consumer<Product>) Product::deactivate),
                    Arguments.of(INACTIVE, "deactivated", (Consumer<Product>) Product::deactivate),
                    Arguments.of(ARCHIVED, "activated", (Consumer<Product>) Product::activate),
                    Arguments.of(ARCHIVED, "deactivated", (Consumer<Product>) Product::deactivate),
                    Arguments.of(ARCHIVED, "archived", (Consumer<Product>) Product::archive)
            );
        }

        @ParameterizedTest(name = "{0} can't be {1}")
        @MethodSource("invalidTransitions")
        void invalidTransitionsAreRejectedAndChangeNothing(
                ProductStatus from, String action, Consumer<Product> transition) {

            Product product = inStatus(from);

            assertThatThrownBy(() -> transition.accept(product))
                    .isInstanceOfSatisfying(ProductStateException.class, e -> {
                        assertThat(e.status()).isEqualTo(from);
                        assertThat(e.productId()).isEqualTo(product.id());
                        assertThat(e.getMessage()).contains("is " + from + " and can't be " + action);
                    });

            assertThat(product.status()).isEqualTo(from);
        }
    }

    @Nested
    class ChangeStatus {

        @ParameterizedTest(name = "{0} -> {1}")
        @CsvSource({
                "DRAFT, ACTIVE",
                "DRAFT, ARCHIVED",
                "ACTIVE, INACTIVE",
                "INACTIVE, ACTIVE",
                "INACTIVE, ARCHIVED"
        })
        void movesToTheTargetThroughTheLifecycleOperation(ProductStatus from, ProductStatus target) {

            Product product = inStatus(from);
            product.changeStatus(target);

            assertThat(product.status()).isEqualTo(target);
        }

        @Test
        void appliesTheSameRulesAsTheOperations() {

            Product product = draftWithoutPrice();

            assertThatThrownBy(() -> product.changeStatus(ACTIVE))
                    .isInstanceOfSatisfying(ProductStateException.class,
                            e -> assertThat(e.getMessage()).endsWith("can't be activated without a price"));
            assertThat(product.status()).isEqualTo(DRAFT);
        }

        @ParameterizedTest
        @EnumSource(ProductStatus.class)
        void nothingGoesBackToDraft(ProductStatus from) {

            Product product = inStatus(from);

            assertThatThrownBy(() -> product.changeStatus(DRAFT))
                    .isInstanceOfSatisfying(ProductStateException.class, e -> {
                        assertThat(e.code()).isEqualTo("PRODUCT_STATE_CONFLICT");
                        assertThat(e.getMessage()).endsWith("can't be moved back to DRAFT");
                    });
            assertThat(product.status()).isEqualTo(from);
        }

        @Test
        void targetIsRequired() {

            assertThatThrownBy(() -> draft().changeStatus(null))
                    .isInstanceOfSatisfying(InvalidProductException.class,
                            e -> assertThat(e.field()).isEqualTo("status"));
        }
    }

    @Nested
    class ArchivedProducts {

        static Stream<Arguments> modifications() {
            return Stream.of(
                    Arguments.of("renamed", (Consumer<Product>) p -> p.rename("New name")),
                    Arguments.of("changed", (Consumer<Product>) p -> p.changeDescription("New text")),
                    Arguments.of("repriced", (Consumer<Product>) p -> p.changePrice(Money.of("1", "EUR")))
            );
        }

        @ParameterizedTest(name = "can't be {0}")
        @MethodSource("modifications")
        void areReadOnly(String action, Consumer<Product> modification) {

            Product product = inStatus(ARCHIVED);

            assertThatThrownBy(() -> modification.accept(product))
                    .isInstanceOf(ProductStateException.class)
                    .hasMessageEndingWith("is ARCHIVED and can't be " + action);

            assertThat(product.name()).isEqualTo("Mug");
            assertThat(product.price()).contains(PRICE);
        }

        @Test
        void inactiveProductsCanStillBeEdited() {

            Product product = inStatus(INACTIVE);
            product.rename("Mug v2");
            product.changePrice(Money.of("9", "EUR"));

            assertThat(product.name()).isEqualTo("Mug v2");
            assertThat(product.price()).contains(Money.of("9", "EUR"));
        }
    }

    @Nested
    class Restore {

        @Test
        void restoresEveryStatus() {
            for (ProductStatus status : ProductStatus.values()) {
                assertThat(inStatus(status).status()).isEqualTo(status);
            }
        }

        @Test
        void restoresDraftOrArchivedWithoutPrice() {

            assertThat(Product.restore(ProductId.newId(), SKU, "Mug", null, null, DRAFT).price()).isEmpty();
            assertThat(Product.restore(ProductId.newId(), SKU, "Mug", null, null, ARCHIVED).price()).isEmpty();
        }

        @ParameterizedTest
        @ValueSource(strings = {"ACTIVE", "INACTIVE"})
        void rejectsStoredSellableStatesWithoutPrice(ProductStatus status) {

            assertThatThrownBy(() -> Product.restore(ProductId.newId(), SKU, "Mug", null, null, status))
                    .isInstanceOf(InvalidProductPriceException.class)
                    .hasMessage("A " + status + " product must have a price");
        }

        @Test
        void appliesAttributeRulesToStoredData() {

            assertThatThrownBy(() -> Product.restore(ProductId.newId(), SKU, "", null, PRICE, ACTIVE))
                    .isInstanceOf(InvalidProductException.class);
            assertThatThrownBy(() -> Product.restore(ProductId.newId(), SKU, "Mug", null, Money.of("0", "EUR"), ACTIVE))
                    .isInstanceOf(InvalidProductPriceException.class);
        }

        @Test
        void requiresStatus() {

            assertThatThrownBy(() -> Product.restore(ProductId.newId(), SKU, "Mug", null, PRICE, null))
                    .isInstanceOfSatisfying(InvalidProductException.class,
                            e -> assertThat(e.field()).isEqualTo("status"));
        }
    }

    @Nested
    class Identity {

        @Test
        void productsWithTheSameIdAreEqual() {

            ProductId id = ProductId.newId();
            Product first = Product.create(id, SKU, "Mug", null, PRICE);
            Product second = Product.restore(id, Sku.of("OTHER-1"), "Other", null, PRICE, ACTIVE);

            assertThat(first).isEqualTo(second).hasSameHashCodeAs(second);
        }

        @Test
        void productsWithDifferentIdsAreNotEqualEvenWithSameAttributes() {
            assertThat(draft()).isNotEqualTo(draft());
        }

        @Test
        void skuNeverChanges() {

            Product product = draft();
            product.rename("Renamed");
            product.activate();

            assertThat(product.sku()).isEqualTo(SKU);
        }
    }
}
