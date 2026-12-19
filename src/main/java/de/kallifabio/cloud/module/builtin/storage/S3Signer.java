package de.kallifabio.cloud.module.builtin.storage;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

/** AWS Signature Version 4 fuer S3 (Header-Variante). */
public final class S3Signer {

    private static final String ALGORITHM = "AWS4-HMAC-SHA256";
    private static final DateTimeFormatter AMZ_DATE =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    private S3Signer() {
    }

    /**
     * @param uri     Pfad und Query muessen bereits mit {@link #encode} kodiert sein
     * @param headers alle zu signierenden Header inklusive {@code host}
     * @return die Header plus {@code x-amz-date}, {@code x-amz-content-sha256} und {@code authorization}
     */
    public static Map<String, String> sign(String method, URI uri, Map<String, String> headers, String payloadHash,
                                           Instant time, String region, String accessKey, String secretKey) {
        String amzDate = AMZ_DATE.format(time);
        String date = amzDate.substring(0, 8);
        TreeMap<String, String> signed = new TreeMap<>();
        headers.forEach((name, value) -> signed.put(name.toLowerCase(Locale.ROOT), value.trim().replaceAll(" +", " ")));
        signed.put("x-amz-date", amzDate);
        signed.put("x-amz-content-sha256", payloadHash);

        String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
        String query = uri.getRawQuery() == null ? "" : Arrays.stream(uri.getRawQuery().split("&"))
                .map(pair -> pair.contains("=") ? pair.split("=", 2) : new String[]{pair, ""})
                .sorted((a, b) -> a[0].equals(b[0]) ? a[1].compareTo(b[1]) : a[0].compareTo(b[0]))
                .map(pair -> pair[0] + "=" + pair[1])
                .collect(Collectors.joining("&"));
        String headerNames = String.join(";", signed.keySet());
        StringBuilder canonical = new StringBuilder()
                .append(method).append('\n').append(path).append('\n').append(query).append('\n');
        signed.forEach((name, value) -> canonical.append(name).append(':').append(value).append('\n'));
        canonical.append('\n').append(headerNames).append('\n').append(payloadHash);

        String scope = date + "/" + region + "/s3/aws4_request";
        String stringToSign = ALGORITHM + "\n" + amzDate + "\n" + scope + "\n"
                + sha256Hex(canonical.toString().getBytes(StandardCharsets.UTF_8));
        byte[] key = hmac(("AWS4" + secretKey).getBytes(StandardCharsets.UTF_8), date);
        key = hmac(key, region);
        key = hmac(key, "s3");
        key = hmac(key, "aws4_request");
        String signature = HexFormat.of().formatHex(hmac(key, stringToSign));

        Map<String, String> result = new LinkedHashMap<>(signed);
        result.put("authorization", ALGORITHM + " Credential=" + accessKey + "/" + scope
                + ",SignedHeaders=" + headerNames + ",Signature=" + signature);
        return result;
    }

    /** URI-Kodierung nach SigV4: alles ausser A-Z a-z 0-9 - . _ ~ (und optional /). */
    public static String encode(String value, boolean keepSlash) {
        StringBuilder result = new StringBuilder();
        for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
            char c = (char) (b & 0xff);
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '.' || c == '_' || c == '~' || (keepSlash && c == '/')) {
                result.append(c);
            } else {
                result.append('%').append(String.format("%02X", b & 0xff));
            }
        }
        return result.toString();
    }

    static String sha256Hex(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] hmac(byte[] key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
