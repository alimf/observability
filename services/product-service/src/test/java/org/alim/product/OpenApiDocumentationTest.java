package org.alim.product;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The OpenAPI document is public and describes the product API: operations, bearer security on admin operations,
 * and every error response as a problem document.
 */
@SpringBootTest
@AutoConfigureMockMvc
class OpenApiDocumentationTest {

    private static final String PROBLEM = "application/problem+json";

    @Autowired
    private MockMvc mockMvc;

    @Test
    void documentIsPublicAndDescribesTheProductApi() throws Exception {

        mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.info.title").value("Product service API"))
                .andExpect(jsonPath("$.paths['/api/v1/products'].get").exists())
                .andExpect(jsonPath("$.paths['/api/v1/products'].post").exists())
                .andExpect(jsonPath("$.paths['/api/v1/products/{productId}'].get").exists())
                .andExpect(jsonPath("$.paths['/api/v1/products/{productId}'].patch").exists())
                .andExpect(jsonPath("$.components.securitySchemes.bearer-jwt.scheme").value("bearer"));
    }

    @Test
    void adminOperationsNeedABearerTokenAndReadsDont() throws Exception {

        mockMvc.perform(get("/v3/api-docs"))
                .andExpect(jsonPath("$.paths['/api/v1/products'].post.security[0].bearer-jwt").exists())
                .andExpect(jsonPath("$.paths['/api/v1/products/{productId}'].patch.security[0].bearer-jwt").exists())
                .andExpect(jsonPath("$.paths['/api/v1/products'].get.security").doesNotExist())
                // The caller's Authentication is resolved by Spring, not a request parameter.
                .andExpect(jsonPath("$.paths['/api/v1/products'].get.parameters[*].name", not(hasItem("caller"))));
    }

    @Test
    void errorResponsesAreProblemDocuments() throws Exception {

        mockMvc.perform(get("/v3/api-docs"))
                .andExpect(jsonPath("$.paths['/api/v1/products/{productId}'].patch.responses['409'].content['"
                        + PROBLEM + "'].schema.$ref").value("#/components/schemas/Problem"))
                .andExpect(jsonPath("$.components.schemas.Problem.properties.code").exists())
                .andExpect(jsonPath("$.components.schemas.Problem.properties.errors").exists());
    }

    @Test
    void swaggerUiIsServed() throws Exception {

        mockMvc.perform(get("/swagger-ui/index.html")).andExpect(status().isOk());
    }
}
