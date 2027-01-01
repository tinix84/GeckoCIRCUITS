package gecko.rest.integration;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import gecko.core.catalog.ComponentCatalog;
import gecko.rest.config.ApiIdentity;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {"gecko.api.auth-enabled=true", "gecko.api.keys=catalog-readonly"})
@AutoConfigureMockMvc
class ComponentCatalogIntegrationTest {
    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper mapper;

    @DynamicPropertySource static void role(DynamicPropertyRegistry registry) {
        registry.add("gecko.api.roles." + ApiIdentity.keyId("catalog-readonly"), () -> "READONLY");
    }

    @Test void readonlyCallerGetsEveryComponentType() throws Exception {
        var response = mvc.perform(get("/api/v1/catalog").header("X-API-Key", "catalog-readonly"))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andReturn().getResponse();
        assertEquals(ComponentCatalog.all(), mapper.readValue(response.getContentAsByteArray(),
                new TypeReference<List<ComponentCatalog.Component>>() { }));
    }

    @Test void callerWithoutKeyIsRejected() throws Exception {
        mvc.perform(get("/api/v1/catalog")).andExpect(status().isUnauthorized());
    }

    /** The contract names a schema by its simple class name, so two records with one name become one schema. */
    @Test void contractKeepsCatalogAndDraftTerminalsApart() throws Exception {
        var schemas = mapper.readTree(mvc.perform(get("/api-docs")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray()).at("/components/schemas");
        assertEquals(Set.of("output", "hidden", "x", "y", "domain", "label"),
                names(schemas.at("/ComponentTerminal/properties")));
        assertEquals(Set.of("part", "port"), names(schemas.at("/Terminal/properties")));
        assertEquals("#/components/schemas/ComponentTerminal",
                schemas.at("/Component/properties/terminals/items/$ref").asText());
    }

    /** The OpenAPI 3.1 writer ignores "type" of a schema annotation, so each binary schema needs an implementation class. */
    @Test void contractGivesTheTypeOfEachBinarySchema() throws Exception {
        var binary = mapper.readTree(mvc.perform(get("/api-docs")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray()).findParents("format").stream()
                .filter(schema -> "binary".equals(schema.path("format").asText())).toList();
        assertEquals(4, binary.size());
        for (var schema : binary) assertEquals("string", schema.path("type").asText(), schema.toString());
    }

    private Set<String> names(JsonNode node) {
        return mapper.convertValue(node, new TypeReference<Map<String, Object>>() { }).keySet();
    }
}
