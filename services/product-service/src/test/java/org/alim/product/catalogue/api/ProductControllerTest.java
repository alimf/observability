package org.alim.product.catalogue.api;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The HTTP contract of {@code /api/v1/products}: status codes, error {@code code}s, JSON shape and authorization,
 * through the real application service and an H2 database. Every product gets its own random SKU, so tests don't
 * depend on order or cleanup.
 */
@SpringBootTest
@AutoConfigureMockMvc
class ProductControllerTest {

    private static final String PRODUCTS = "/api/v1/products";

    private static final String EUR_19_99 = "{\"amount\": 19.99, \"currency\": \"EUR\"}";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    // The application's own claim mapping (roles -> ROLE_*); jwt() alone would only map the "scope" claim.
    @Autowired
    private JwtAuthenticationConverter jwtAuthenticationConverter;

    private RequestPostProcessor tokenWithRole(String role) {
        return jwt()
                .jwt(token -> token.subject(UUID.randomUUID().toString()).claim("roles", List.of(role)))
                .authorities(token -> jwtAuthenticationConverter.convert(token).getAuthorities());
    }

    private RequestPostProcessor admin() {
        return tokenWithRole("ADMIN");
    }

    private RequestPostProcessor customer() {
        return tokenWithRole("USER");
    }

    private static String uniqueSku() {
        return "API-" + Long.toString(ThreadLocalRandom.current().nextLong(Long.MAX_VALUE), 36).toUpperCase();
    }

    private static String productJson(String sku, String price) {
        return """
                {"sku": "%s", "name": "Coffee mug", "description": "White, 330 ml", "price": %s}
                """.formatted(sku, price);
    }

    private ResultActions postProduct(String json, RequestPostProcessor caller) throws Exception {
        return mockMvc.perform(post(PRODUCTS).with(caller).contentType(MediaType.APPLICATION_JSON).content(json));
    }

    private ResultActions patchProduct(String id, String json, RequestPostProcessor caller) throws Exception {
        return mockMvc.perform(patch(PRODUCTS + "/" + id).with(caller)
                .contentType(MediaType.APPLICATION_JSON).content(json));
    }

    private String idOf(MockHttpServletResponse response) throws Exception {
        return objectMapper.readTree(response.getContentAsString()).get("id").asString();
    }

    private String createDraft(String price) throws Exception {
        return idOf(postProduct(productJson(uniqueSku(), price), admin())
                .andExpect(status().isCreated())
                .andReturn().getResponse());
    }

    private String createDraft() throws Exception {
        return createDraft(EUR_19_99);
    }

    private String createActive() throws Exception {
        String id = createDraft();
        patchProduct(id, "{\"status\": \"ACTIVE\"}", admin()).andExpect(status().isOk());
        return id;
    }

    private static ResultActions expectProblem(ResultActions result, int status, String code) throws Exception {
        return result.andExpect(status().is(status))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.timestamp").exists());
    }

    @Nested
    class Create {

        @Test
        void adminCreatesADraftAndGetsItsLocation() throws Exception {

            String sku = uniqueSku();

            MockHttpServletResponse response =
                    postProduct(productJson(sku.toLowerCase(), "{\"amount\": 19.9, \"currency\": \"EUR\"}"), admin())
                            .andExpect(status().isCreated())
                            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                            .andExpect(jsonPath("$.sku").value(sku))
                            .andExpect(jsonPath("$.name").value("Coffee mug"))
                            .andExpect(jsonPath("$.description").value("White, 330 ml"))
                            .andExpect(jsonPath("$.price.amount").value(19.90))
                            .andExpect(jsonPath("$.price.currency").value("EUR"))
                            .andExpect(jsonPath("$.status").value("DRAFT"))
                            .andExpect(jsonPath("$.sellable").value(false))
                            .andReturn().getResponse();

            assertThat(response.getHeader("Location")).endsWith(PRODUCTS + "/" + idOf(response));
        }

        @Test
        void priceAndDescriptionAreOptional() throws Exception {

            postProduct("{\"sku\": \"" + uniqueSku() + "\", \"name\": \"Mug\"}", admin())
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.price").isEmpty())
                    .andExpect(jsonPath("$.description").isEmpty());
        }

        @Test
        void malformedRequestIsAValidationError() throws Exception {

            String json = "{\"name\": \" \", \"price\": {\"amount\": -1, \"currency\": \"eur\"}}";

            expectProblem(postProduct(json, admin()), 400, "VALIDATION_ERROR")
                    .andExpect(jsonPath("$.errors[*].field", hasItem("sku")))
                    .andExpect(jsonPath("$.errors[*].field", hasItem("name")))
                    .andExpect(jsonPath("$.errors[*].field", hasItem("price.amount")))
                    .andExpect(jsonPath("$.errors[*].field", hasItem("price.currency")));
        }

        @Test
        void invalidSkuFormatIsRejectedByTheDomain() throws Exception {

            expectProblem(postProduct(productJson("NOT A SKU", EUR_19_99), admin()), 422, "INVALID_SKU")
                    .andExpect(jsonPath("$.errors[0].field").value("sku"));
        }

        @Test
        void priceWithMoreDecimalsThanTheCurrencyIsRejected() throws Exception {

            String json = productJson(uniqueSku(), "{\"amount\": 1500.5, \"currency\": \"JPY\"}");

            expectProblem(postProduct(json, admin()), 422, "INVALID_PRODUCT_PRICE")
                    .andExpect(jsonPath("$.errors[0].field").value("price"));
        }

        @Test
        void unknownCurrencyIsRejected() throws Exception {

            String json = productJson(uniqueSku(), "{\"amount\": 10, \"currency\": \"ZZZ\"}");

            expectProblem(postProduct(json, admin()), 422, "INVALID_MONEY")
                    .andExpect(jsonPath("$.errors[0].field").value("price"));
        }

        @Test
        void skuCantBeUsedTwiceNotEvenInAnotherCase() throws Exception {

            String sku = uniqueSku();
            postProduct(productJson(sku, EUR_19_99), admin()).andExpect(status().isCreated());

            expectProblem(postProduct(productJson(sku.toLowerCase(), EUR_19_99), admin()), 409, "SKU_ALREADY_EXISTS");
        }

        @Test
        void needsAToken() throws Exception {

            mockMvc.perform(post(PRODUCTS).contentType(MediaType.APPLICATION_JSON)
                            .content(productJson(uniqueSku(), EUR_19_99)))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
        }

        @Test
        void customersCantCreateProducts() throws Exception {

            expectProblem(postProduct(productJson(uniqueSku(), EUR_19_99), customer()), 403, "FORBIDDEN");
        }
    }

    @Nested
    class Update {

        @Test
        void changesOnlyTheGivenAttributes() throws Exception {

            String id = createDraft();

            patchProduct(id, "{\"name\": \"Big mug\", \"price\": {\"amount\": 24.5, \"currency\": \"EUR\"}}", admin())
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.name").value("Big mug"))
                    .andExpect(jsonPath("$.description").value("White, 330 ml"))
                    .andExpect(jsonPath("$.price.amount").value(24.50))
                    .andExpect(jsonPath("$.status").value("DRAFT"));
        }

        @Test
        void emptyDescriptionRemovesIt() throws Exception {

            patchProduct(createDraft(), "{\"description\": \"\"}", admin())
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.description").isEmpty());
        }

        @Test
        void activatesDeactivatesAndArchives() throws Exception {

            String id = createDraft();

            patchProduct(id, "{\"status\": \"ACTIVE\"}", admin())
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("ACTIVE"))
                    .andExpect(jsonPath("$.sellable").value(true));
            patchProduct(id, "{\"status\": \"INACTIVE\"}", admin())
                    .andExpect(jsonPath("$.status").value("INACTIVE"))
                    .andExpect(jsonPath("$.sellable").value(false));
            patchProduct(id, "{\"status\": \"ACTIVE\"}", admin())
                    .andExpect(jsonPath("$.status").value("ACTIVE"));
            patchProduct(id, "{\"status\": \"INACTIVE\"}", admin())
                    .andExpect(jsonPath("$.status").value("INACTIVE"));
            patchProduct(id, "{\"status\": \"ARCHIVED\"}", admin())
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("ARCHIVED"));
        }

        @Test
        void draftCanBePricedAndActivatedInOneRequest() throws Exception {

            String id = createDraft("null");

            patchProduct(id, "{\"price\": " + EUR_19_99 + ", \"status\": \"ACTIVE\"}", admin())
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("ACTIVE"))
                    .andExpect(jsonPath("$.price.amount").value(19.99));
        }

        @Test
        void activatingWithoutAPriceIsAStateConflictAndChangesNothing() throws Exception {

            String id = createDraft("null");

            expectProblem(patchProduct(id, "{\"name\": \"Renamed\", \"status\": \"ACTIVE\"}", admin()),
                    409, "PRODUCT_STATE_CONFLICT");

            // One transaction: the rename in the same request was rolled back too.
            mockMvc.perform(get(PRODUCTS + "/" + id).with(admin()))
                    .andExpect(jsonPath("$.name").value("Coffee mug"))
                    .andExpect(jsonPath("$.status").value("DRAFT"));
        }

        @Test
        void activeProductMustBeDeactivatedBeforeArchiving() throws Exception {

            expectProblem(patchProduct(createActive(), "{\"status\": \"ARCHIVED\"}", admin()),
                    409, "PRODUCT_STATE_CONFLICT");
        }

        @Test
        void archivedProductIsReadOnly() throws Exception {

            String id = createDraft();
            patchProduct(id, "{\"status\": \"ARCHIVED\"}", admin()).andExpect(status().isOk());

            expectProblem(patchProduct(id, "{\"name\": \"Renamed\"}", admin()), 409, "PRODUCT_STATE_CONFLICT");
            expectProblem(patchProduct(id, "{\"status\": \"ACTIVE\"}", admin()), 409, "PRODUCT_STATE_CONFLICT");
        }

        @Test
        void draftIsNotATargetStatus() throws Exception {

            // DRAFT isn't one of the accepted values, so the body can't be read.
            expectProblem(patchProduct(createActive(), "{\"status\": \"DRAFT\"}", admin()), 400, "BAD_REQUEST");
        }

        @Test
        void blankNameIsRejectedByTheDomain() throws Exception {

            expectProblem(patchProduct(createDraft(), "{\"name\": \"   \"}", admin()), 422, "INVALID_PRODUCT")
                    .andExpect(jsonPath("$.errors[0].field").value("name"));
        }

        @Test
        void oversizedNameIsAValidationError() throws Exception {

            expectProblem(patchProduct(createDraft(), "{\"name\": \"" + "x".repeat(201) + "\"}", admin()),
                    400, "VALIDATION_ERROR")
                    .andExpect(jsonPath("$.errors[0].field").value("name"));
        }

        @Test
        void unknownProductIsNotFound() throws Exception {

            expectProblem(patchProduct(UUID.randomUUID().toString(), "{\"name\": \"Mug\"}", admin()),
                    404, "PRODUCT_NOT_FOUND");
        }

        @Test
        void customersCantChangeProducts() throws Exception {

            String id = createDraft();

            expectProblem(patchProduct(id, "{\"status\": \"ACTIVE\"}", customer()), 403, "FORBIDDEN");
            mockMvc.perform(get(PRODUCTS + "/" + id).with(admin())).andExpect(jsonPath("$.status").value("DRAFT"));
        }

        @Test
        void needsAToken() throws Exception {

            mockMvc.perform(patch(PRODUCTS + "/" + UUID.randomUUID())
                            .contentType(MediaType.APPLICATION_JSON).content("{\"name\": \"Mug\"}"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
        }
    }

    @Nested
    class Read {

        @Test
        void anyoneCanReadASellableProductWithoutAToken() throws Exception {

            String id = createActive();

            mockMvc.perform(get(PRODUCTS + "/" + id))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.id").value(id))
                    .andExpect(jsonPath("$.status").value("ACTIVE"));
            mockMvc.perform(get(PRODUCTS + "/" + id).with(customer())).andExpect(status().isOk());
        }

        @Test
        void productsThatArentSellableAreHiddenFromCustomers() throws Exception {

            String draft = createDraft();

            expectProblem(mockMvc.perform(get(PRODUCTS + "/" + draft)), 404, "PRODUCT_NOT_FOUND");
            expectProblem(mockMvc.perform(get(PRODUCTS + "/" + draft).with(customer())), 404, "PRODUCT_NOT_FOUND");
            mockMvc.perform(get(PRODUCTS + "/" + draft).with(admin()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("DRAFT"));
        }

        @Test
        void unknownProductIsNotFound() throws Exception {

            expectProblem(mockMvc.perform(get(PRODUCTS + "/" + UUID.randomUUID()).with(admin())),
                    404, "PRODUCT_NOT_FOUND");
        }

        @Test
        void malformedIdIsABadRequest() throws Exception {

            expectProblem(mockMvc.perform(get(PRODUCTS + "/not-a-uuid")), 400, "BAD_REQUEST");
        }

        @Test
        void customersBrowseOnlySellableProducts() throws Exception {

            String active = createActive();
            String draft = createDraft();

            // ?status is an admin filter; for everyone else it is ignored.
            mockMvc.perform(get(PRODUCTS).param("size", "100").param("status", "DRAFT"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.content[*].id", hasItem(active)))
                    .andExpect(jsonPath("$.content[*].id", not(hasItem(draft))))
                    .andExpect(jsonPath("$.content[*].status", everyItem(is("ACTIVE"))))
                    .andExpect(jsonPath("$.page").value(0))
                    .andExpect(jsonPath("$.size").value(100));
        }

        @Test
        void adminsBrowseEveryProductAndCanFilterByStatus() throws Exception {

            String active = createActive();
            String draft = createDraft();

            mockMvc.perform(get(PRODUCTS).with(admin()).param("size", "100").param("status", "DRAFT"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.content[*].id", hasItem(draft)))
                    .andExpect(jsonPath("$.content[*].id", not(hasItem(active))))
                    .andExpect(jsonPath("$.content[*].status", everyItem(is("DRAFT"))));
        }

        @Test
        void listsArePaged() throws Exception {

            createActive();
            createActive();

            mockMvc.perform(get(PRODUCTS).param("page", "1").param("size", "1"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.content.length()").value(1))
                    .andExpect(jsonPath("$.page").value(1))
                    .andExpect(jsonPath("$.size").value(1))
                    .andExpect(jsonPath("$.totalPages").value(greaterThanOrEqualTo(2)));
        }

        @Test
        void pageSizeIsLimited() throws Exception {

            mockMvc.perform(get(PRODUCTS).param("size", "101")).andExpect(status().isBadRequest());
            mockMvc.perform(get(PRODUCTS).param("size", "0")).andExpect(status().isBadRequest());
            mockMvc.perform(get(PRODUCTS).param("page", "-1")).andExpect(status().isBadRequest());
        }
    }
}
