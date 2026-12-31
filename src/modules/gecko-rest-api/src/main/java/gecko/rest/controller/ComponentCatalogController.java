package gecko.rest.controller;

import gecko.core.catalog.ComponentCatalog;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Serves the Component catalog of the simulation core. */
@RestController
@Tag(name = "Component Catalog", description = "Symbols, terminals and parameters of each component type")
public class ComponentCatalogController {

    /** @return every component type */
    @GetMapping(value = "/api/v1/catalog", produces = MediaType.APPLICATION_JSON_VALUE)
    @PreAuthorize("hasAnyRole('ADMIN', 'USER', 'READONLY')")
    @Operation(operationId = "getComponentCatalog", summary = "Get the Component catalog",
            description = "Returns every component type. The group and the prefix identify a type, because some types "
                    + "share a type number. Lengths are in grid units, with y down, for the default orientation and "
                    + "the default parameter values. The user cannot connect a hidden terminal, and its position has "
                    + "no meaning. A parameter with slot -1 is saved by name only.")
    @ApiResponse(responseCode = "200", description = "All component types")
    public List<ComponentCatalog.Component> catalog() {
        return ComponentCatalog.all();
    }
}
