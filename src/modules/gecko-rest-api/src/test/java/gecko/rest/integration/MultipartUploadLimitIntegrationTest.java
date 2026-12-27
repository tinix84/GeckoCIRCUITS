package gecko.rest.integration;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.util.LinkedMultiValueMap;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** The servlet container enforces the multipart limit, so these tests use a real port. */
class MultipartUploadLimitIntegrationTest {

    private static ResponseEntity<Map> upload(TestRestTemplate http, int size) {
        var body = new LinkedMultiValueMap<String, Object>();
        body.add("file", new ByteArrayResource(new byte[size]) {
            @Override
            public String getFilename() {
                return "upload.ipes";
            }
        });
        return http.postForEntity("/api/v1/circuits/parse", body, Map.class);
    }

    @Nested
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
    class ConfiguredLimit {
        @Autowired private TestRestTemplate http;

        @Test
        void fileAboveTheSpringDefaultReachesTheParser() {
            var status = upload(http, 2 * 1024 * 1024).getStatusCode();
            assertTrue(status == HttpStatus.CREATED || status == HttpStatus.BAD_REQUEST, status.toString());
        }
    }

    @Nested
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
            properties = "spring.servlet.multipart.max-file-size=1KB")
    class ExceededLimit {
        @Autowired private TestRestTemplate http;

        @Test
        void fileAboveTheLimitReturnsPayloadTooLarge() {
            var response = upload(http, 2048);
            assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, response.getStatusCode());
            assertEquals(413, response.getBody().get("status"));
            assertNotNull(response.getBody().get("timestamp"));
            assertNotNull(response.getBody().get("error"));
            assertNotNull(response.getBody().get("message"));
        }
    }
}
