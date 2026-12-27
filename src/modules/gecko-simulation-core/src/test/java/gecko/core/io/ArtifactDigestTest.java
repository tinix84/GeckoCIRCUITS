package gecko.core.io;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Random;
import org.junit.jupiter.api.Test;

class ArtifactDigestTest {
    @Test
    void pureJavaSha256MatchesMessageDigest() throws Exception {
        var random = new Random(1);
        // The lengths cover each padding case: 55, 56, 63, 64 and 65 bytes change the block count.
        for (int length : new int[] {0, 1, 55, 56, 63, 64, 65, 119, 120, 1000, 100_000}) {
            byte[] bytes = new byte[length];
            random.nextBytes(bytes);
            String expected = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            assertEquals(expected, ArtifactDigest.sha256(bytes), "length " + length);
        }
    }
}
