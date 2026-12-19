package de.kallifabio.cloud.module.builtin.storage;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Die veroeffentlichten Beispiele aus "Signature Calculations for the Authorization Header" (Amazon S3, SigV4). */
class S3SignerTest {

    private static final String ACCESS = "AKIAIOSFODNN7EXAMPLE";
    private static final String SECRET = "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY";
    private static final Instant TIME = Instant.parse("2013-05-24T00:00:00Z");
    private static final String EMPTY = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
    private static final String HOST = "examplebucket.s3.amazonaws.com";

    private static String signature(String method, String pathAndQuery, Map<String, String> extra, String payloadHash) {
        Map<String, String> headers = new LinkedHashMap<>(extra);
        headers.put("Host", HOST);
        String authorization = S3Signer.sign(method, URI.create("https://" + HOST + pathAndQuery), headers,
                payloadHash, TIME, "us-east-1", ACCESS, SECRET).get("authorization");
        return authorization.substring(authorization.indexOf("Signature=") + "Signature=".length());
    }

    @Test
    void getObjectWithRange() {
        assertEquals("f0e8bdb87c964420e857bd35b5d6ed310bd44f0170aba48dd91039c6036bdb41",
                signature("GET", "/test.txt", Map.of("Range", "bytes=0-9"), EMPTY));
    }

    @Test
    void putObject() {
        String hash = S3Signer.sha256Hex("Welcome to Amazon S3.".getBytes(StandardCharsets.UTF_8));
        assertEquals("44ce7dd67c959e0d3524ffac1771dfbba87d2b6b4b4e99e42034a8b803f8b072", hash);
        assertEquals("98ad721746da40c64f1a55b78f14c238d841ea1380cd77a1b5971af0ece108bd",
                signature("PUT", "/" + S3Signer.encode("test$file.text", true),
                        Map.of("Date", "Fri, 24 May 2013 00:00:00 GMT", "x-amz-storage-class", "REDUCED_REDUNDANCY"),
                        hash));
    }

    @Test
    void getBucketLifecycle() {
        assertEquals("fea454ca298b7da1c68078a5d1bdbfbbe0d65c699e0f91ac7a200a0136783543",
                signature("GET", "/?lifecycle", Map.of(), EMPTY));
    }

    @Test
    void listObjects() {
        assertEquals("34b48302e7b5fa45bde8084f4b7868a86f0a534bc59db6670ed5711ef69dc6f7",
                signature("GET", "/?max-keys=2&prefix=J", Map.of(), EMPTY));
    }

    @Test
    void queryOrderDoesNotChangeTheSignature() {
        assertEquals(signature("GET", "/?max-keys=2&prefix=J", Map.of(), EMPTY),
                signature("GET", "/?prefix=J&max-keys=2", Map.of(), EMPTY));
    }

    @Test
    void encodesEverythingButUnreservedCharacters() {
        assertEquals("a%20b%2Bc%3D%24/~._-%C3%A4", S3Signer.encode("a b+c=$/~._-\u00e4", true));
        assertEquals("a%2Fb", S3Signer.encode("a/b", false));
    }
}
